/*
 * Copyright (c) 2024. Dash Core Group.
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.schildbach.wallet.ui.more

import android.net.Uri
import android.os.PowerManager
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import com.google.common.base.Charsets
import com.google.common.base.Stopwatch
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.service.DashjDiagnosticSyncState
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.DashSdkServiceImpl
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import de.schildbach.wallet.service.platform.sdk.ParityReport
import de.schildbach.wallet.service.platform.sdk.PARITY_BREAKDOWN_REPORT_TIMEOUT_MS
import de.schildbach.wallet.service.platform.sdk.ReportParityBreakdown
import de.schildbach.wallet.service.platform.sdk.parityBreakdownReportSection
import de.schildbach.wallet.service.work.ReportCleanupWorker
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.util.CrashReporter
import de.schildbach.wallet.util.LogFiles
import de.schildbach.wallet.util.NativeLogBridge
import de.schildbach.wallet.util.StartupBreadcrumbs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.bitcoinj.core.AbstractBlockChain
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.script.ScriptException
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.WalletTransaction
import org.dash.wallet.common.BuildConfig
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.util.CredentialRedactor
import org.slf4j.LoggerFactory
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.inject.Inject

enum class ReportGenerationStatus {
    NotStarted,
    ContextualInfo,
    ApplicationInfo,
    StackTrace,
    DeviceInfo,
    Packages,
    ParityBreakdown,
    Logs,
    WalletDump,
    BackgroundTraces,
    Finishing,
    Complete
}

/**
 * Whether the report gets `dashJ-kotlin-parity-log.txt`: the dashj sync
 * diagnostic is on, it ran this launch (parity history exists), or a
 * breakdown applies to this report (the cutover is committed and the user
 * shares the application log — [ReportParityBreakdown.NOT_SHARED] is not
 * applicable, so it never attaches the parity log on its own).
 */
internal fun shouldAttachParityLog(
    diagnosticEnabled: Boolean,
    hasParityHistory: Boolean,
    breakdown: ReportParityBreakdown
): Boolean = diagnosticEnabled || hasParityHistory || breakdown.applicable

/**
 * Runs one section of the support report, and keeps a failure inside it.
 *
 * The report is what support asks for when something is already wrong, so no
 * section may take it down. The sections used to catch only [IOException]:
 * anything else (a runtime exception from the dashj wallet walk in the
 * application info, a [FileProvider] refusal, an [OutOfMemoryError] on a large
 * wallet) escaped the dialog's coroutine and crashed the app, which relaunched
 * to the home screen with no chooser and no report.
 *
 * On failure the section's result is [onFailure] of the throwable, so it can
 * say in the report text that it is missing. [OutOfMemoryError] is kept too:
 * the section that ran out is dropped, and the rest of the report is small.
 * Recovery from an exhausted heap is best effort: [onFailure] still allocates,
 * so the OOM path does no logging of its own (Logback has run out of memory
 * here before, see WalletApplication.initLogging).
 * Cancellation is rethrown. Pure — host-testable.
 *
 * The log line names the section and the exception's class only, never the
 * throwable: wallet.log is itself attached to the report, and an exception's
 * message or cause can carry paths, addresses or amounts.
 */
internal inline fun <T> reportSection(name: String, onFailure: (Throwable) -> T, block: () -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        reportSectionLog.warn(
            "support report: the {} section failed ({}); the report goes on without it",
            name,
            e.javaClass.simpleName
        )
        onFailure(e)
    } catch (e: OutOfMemoryError) {
        onFailure(e)
    }

internal val reportSectionLog = LoggerFactory.getLogger("ContactSupportReport")

/**
 * The line a failed section leaves in the report text: the section and the
 * exception's class, never its message (messages can carry paths, addresses
 * or amounts).
 */
internal fun reportSectionFailureLine(name: String, failure: Throwable): String =
    reportSectionFailureLine(name, failure.javaClass.simpleName)

internal fun reportSectionFailureLine(name: String, failureClass: String): String =
    "\n[$name not collected: $failureClass]\n"

/**
 * The report's "Last block seen" value: the SDK's header tip [height] and the
 * SDK's tip timestamp in UTC. The SDK publishes the two separately, so while
 * headers are catching up the time can be a later block's than [height]: they
 * are labelled as two readings, never as one block's height and time. The SDK
 * reports 0 for either while it does not know it, which is printed as unknown,
 * never as block 0 or 1970.
 */
internal fun sdkLastBlockSeen(height: Long, tipUnixSeconds: Long): String {
    val block = if (height > 0) height.toString() else "unknown"
    val time = if (tipUnixSeconds > 0) {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(tipUnixSeconds * 1000))
    } else {
        "unknown"
    }
    return "$block, tip time $time"
}

/**
 * The report sent when generating the full one failed outright: the user's
 * description, why the rest is missing, and nothing attached. A report that
 * says "generation failed" still reaches support; no report at all does not.
 */
internal fun fallbackReportText(userIssueDescription: String, failure: Throwable): String =
    fallbackReportText(userIssueDescription, failure.javaClass.simpleName)

internal fun fallbackReportText(userIssueDescription: String, failureClass: String): String =
    userIssueDescription + "\n\n\n=== report generation failed ===\n\n" +
        reportSectionFailureLine("report", failureClass)

/** How long a report's directory is kept: until a later report, an app start or [ReportCleanupWorker] removes it. */
internal const val REPORT_RETENTION_MS = 24L * 60 * 60 * 1000

/**
 * A new directory, under [reportsRoot] and named so no other report can share
 * it, for one report's attachments. Report directories older than
 * [retentionMs] are removed first.
 *
 * A share grant covers a URI, not a snapshot of the file: an app that received
 * an earlier report and still holds its grant could open a later report's copy
 * at the same path. So each report writes only into its own directory, and
 * attaches only files it wrote there.
 */
internal fun newReportDir(
    reportsRoot: File,
    now: Long = System.currentTimeMillis(),
    retentionMs: Long = REPORT_RETENTION_MS
): File {
    reportsRoot.mkdirs()
    pruneReportDirs(reportsRoot, now, retentionMs)
    return Files.createTempDirectory(reportsRoot.toPath(), "report-").toFile()
}

/** Removes what is under [reportsRoot] and older than [retentionMs]: whole reports, and older versions' loose files. */
internal fun pruneReportDirs(
    reportsRoot: File,
    now: Long = System.currentTimeMillis(),
    retentionMs: Long = REPORT_RETENTION_MS
) {
    reportsRoot.listFiles()?.forEach { entry ->
        if (now - entry.lastModified() > retentionMs) {
            runCatching { entry.deleteRecursively() }
        }
    }
}

/**
 * Copies [input] to [out] line by line through [CredentialRedactor.redact],
 * stopping after [maxBytes]. Returns the bytes written. Neither stream is
 * closed: the caller owns both.
 *
 * Every log a report attaches passes through here, so a credential that
 * reached a log before the HTTP loggers masked them does not leave the device.
 */
internal fun redactingCopy(input: InputStream, out: OutputStream, maxBytes: Long = Long.MAX_VALUE): Long {
    val reader = input.bufferedReader(Charsets.UTF_8)
    val sink = BufferedOutputStream(out)
    val redactor = CredentialRedactor.LineRedactor()
    val line = StringBuilder()
    var written = 0L
    // Each line keeps its own terminator, so text with nothing to mask is copied unchanged.
    fun emit() {
        val bytes = redactor.redact(line.toString()).toByteArray(Charsets.UTF_8)
        val take = minOf(bytes.size.toLong(), maxBytes - written).toInt()
        sink.write(bytes, 0, take)
        written += take
        line.setLength(0)
    }
    while (written < maxBytes) {
        val c = reader.read()
        if (c == -1) {
            if (line.isNotEmpty()) emit()
            break
        }
        line.append(c.toChar())
        if (c == '\n'.code) emit()
    }
    sink.flush()
    return written
}

/**
 * The app's log files, newest first, each with the name its copy gets in a
 * report. [legacyDir] is what an older version left ([LogFiles]); its files can
 * have the same names as the live ones, so their copies are named apart.
 */
internal fun reportLogFiles(liveDir: File, legacyDir: File): List<Pair<File, String>> {
    val live = liveDir.listFiles().orEmpty().map { it to it.name }
    val legacy = legacyDir.listFiles().orEmpty().map { it to "older-${it.name}" }
    return (live + legacy)
        .filter { (file, _) -> file.isFile && file.length() > 0 }
        .sortedByDescending { (file, _) -> file.lastModified() }
}

/**
 * Copies the LAST [maxBytes] of [source] into [dest] (whole file when it
 * fits), redacted ([redactingCopy]), as whole lines. The mask can be longer
 * than what it replaces, so the limit is applied again to the redacted text.
 * Returns [dest], or null when the copy came out empty. A read or write failure is thrown so the caller's report
 * section can say the file is missing; see [writingTo] for what is left behind.
 */
internal fun copyTail(source: File, dest: File, maxBytes: Long): File? {
    FileInputStream(source).use { fis ->
        val length = source.length()
        if (length > maxBytes) {
            // One byte early: if it ends a line, the line after it fits whole.
            var toSkip = length - maxBytes - 1
            while (toSkip > 0) {
                val skipped = fis.skip(toSkip)
                if (skipped <= 0) break
                toSkip -= skipped
            }
            // Start at a whole line: a cut inside a credential would leave its
            // value without the key the redactor needs to recognise it.
            var b: Int
            do {
                b = fis.read()
            } while (b != -1 && b != '\n'.code)
        }
        val redacted = ByteArrayOutputStream().also { redactingCopy(fis, it) }.toByteArray()
        var start = 0
        if (redacted.size > maxBytes) {
            start = (redacted.size - maxBytes - 1).toInt()
            while (start < redacted.size && redacted[start] != '\n'.code.toByte()) start++
            start = minOf(start + 1, redacted.size)
        }
        writingTo(dest) { fos -> fos.write(redacted, start, redacted.size - start) }
    }
    return if (dest.length() > 0) dest else null
}

/**
 * Copies the log [source] into [dest], redacted ([redactingCopy]). A `.gz`
 * archive is decompressed, redacted and compressed again. Returns [dest];
 * throws on failure, see [writingTo].
 */
internal fun copyLogRedacted(source: File, dest: File): File {
    FileInputStream(source).use { fis ->
        if (source.name.endsWith(".gz")) {
            GZIPInputStream(fis).use { gzipIn ->
                writingTo(dest) { out -> GZIPOutputStream(out).use { gzipOut -> redactingCopy(gzipIn, gzipOut) } }
            }
        } else {
            writingTo(dest) { out -> redactingCopy(fis, out) }
        }
    }
    return dest
}

/**
 * Gzips [source], redacted ([redactingCopy]), into [dest] and returns [dest]
 * once both streams have closed — the gzip trailer is written on close, so
 * only then is the archive complete. Throws on failure; see [writingTo].
 */
internal fun gzipTo(source: File, dest: File): File {
    FileInputStream(source).use { fis ->
        writingTo(dest) { out -> GZIPOutputStream(out).use { gzipOS -> redactingCopy(fis, gzipOS) } }
    }
    reportSectionLog.info("{} compressed to {}", source.name, dest.name)
    return dest
}

/**
 * Opens [dest] for writing, runs [block] with it and closes it. If [block]
 * or the close fails, the partly written [dest] is deleted and the failure
 * rethrown.
 *
 * Callers open their source first, so a failure before [dest] is opened —
 * the source cannot be opened, logcat cannot start — creates no file.
 */
internal inline fun <T> writingTo(dest: File, block: (FileOutputStream) -> T): T {
    val out = FileOutputStream(dest)
    return try {
        out.use(block)
    } catch (t: Throwable) {
        runCatching { dest.delete() }
        throw t
    }
}

@HiltViewModel
class ContactSupportViewModel @Inject constructor(
    private val configuration: Configuration,
    private val application: WalletApplication,
    private val packageInfoProvider: PackageInfoProvider,
    private val transactionMetadataDocumentDao: TransactionMetadataDocumentDao,
    private val dashPayConfig: DashPayConfig,
    private val dashjDiagnosticSyncState: DashjDiagnosticSyncState,
    private val l1ShadowSyncService: L1ShadowSyncService,
    private val sdkService: DashSdkService
) : ViewModel() {
    companion object {
        private val log = LoggerFactory.getLogger(ContactSupportViewModel::class.java)
        private const val MAX_LOGS_SIZE = 12 * 1024 * 1024
        private const val MAX_WALLET_DUMP_SIZE = 4 * 1024 * 1024
        private const val MAX_WALLET_LOG_SIZE = 4 * 1024 * 1024

        /**
         * Per-crate tail budget for the SDK's tracing run.log (+ its
         * rotation) attached to the report — see the collection block in
         * [createReport]. Two crates are swept (platform_wallet, dash_spv),
         * so the SDK's total contribution stays at the 4 MB it was when only
         * one was collected.
         */
        private const val MAX_SDK_RUN_LOG_TAIL = 2L * 1024 * 1024

        /**
         * Caps for the app's own logcat ([collectLogcat]). Two independent
         * limits on purpose: `-t` bounds what logcat reads, the byte cap
         * bounds what a device with unusually long lines can hand back.
         */
        private const val MAX_LOGCAT_LINES = 20_000
        private const val MAX_LOGCAT_TAIL = 2L * 1024 * 1024
        private const val LOGCAT_TIMEOUT_SECS = 20L
    }

    /**
     * The wallet the report describes, or null. Read once when the dialog
     * opens and again when the report is generated, so a wallet that loaded
     * meanwhile is included. See [refreshWallet].
     */
    @Volatile
    var wallet: Wallet? = null
        private set

    /** [wallet] is null because a safe-mode retry was still loading it. */
    @Volatile
    private var walletSkippedForRetry = false

    /** The launch was degraded when [wallet] was taken (and no retry was running). */
    @Volatile
    private var walletLoadDegraded = false

    var contextualData: String? = null
    var stackTrace: String? = null
    var isCrash: Boolean = false

    /** The saved background traces the last report has a copy of. See [onReportHandedOff]. */
    @Volatile
    private var attachedTraces: List<File> = emptyList()
    private val _status = MutableStateFlow(ReportGenerationStatus.NotStarted)
    val status = _status.asStateFlow()

    init {
        refreshWallet()
    }

    /**
     * Takes the wallet without waiting for a safe-mode retry. This view model
     * is created on the main thread, and the recovery screen offers the report
     * while a retry loads the wallet; reading it then waits for the retry's
     * parse (minutes on a large wallet: an input-dispatch ANR on the main
     * thread, a report that never comes on the IO thread). So mid-retry the
     * report goes without the wallet sections and says why. Otherwise the
     * wallet is read as before, which does not wait for a degraded launch: a
     * wallet assigned before a failed publish or initialisation is exactly
     * what a crash report needs.
     *
     * MAIN THREAD ONLY, which is what makes the check-then-read safe: a retry
     * starts on the main thread (it sets the flag, then installs its gate),
     * so no retry can start between the two reads here. Off the main thread
     * one could, and the wallet read would then wait for the whole parse
     * (review, #1594). Outside a retry neither read waits on the main thread:
     * the launch's deferred load finished before the first activity
     * was created (onActivityPreCreated), and the only other gate is a retry's.
     * (A retry clears the flag inside its own main-thread completion, after
     * the parse, so a read there finds the load done and does not wait.)
     * The degraded state for the "no wallet" message is taken here for the
     * same reason.
     */
    @MainThread
    private fun refreshWallet() {
        val retrying = application.isSafeModeRetryInProgress
        walletSkippedForRetry = retrying
        wallet = if (retrying) null else application.wallet
        walletLoadDegraded = !retrying && application.isWalletLoadDegraded
    }

    /** [refreshWallet] from any caller, run on the main thread. */
    @VisibleForTesting
    internal suspend fun snapshotWallet() = withContext(Dispatchers.Main.immediate) {
        refreshWallet()
    }

    /**
     * Call once the report has gone to the chooser. The saved traces are the only copies, so a
     * report that fails, or is never handed over, leaves them for the next one.
     */
    fun onReportHandedOff() {
        attachedTraces.forEach { it.delete() }
        attachedTraces = emptyList()
    }

    suspend fun createReport(
        userIssueDescription: String,
        collectDeviceInfo: Boolean,
        collectInstalledPackages: Boolean,
        collectApplicationLog: Boolean,
        collectWalletDump: Boolean
    ): Pair<String, ArrayList<Uri>> {
        // A retry may have loaded the wallet since the dialog opened. Taken on
        // the main thread, serialized with a retry's start (see refreshWallet);
        // everything else is generated on IO.
        snapshotWallet()
        return generateReport(
            userIssueDescription,
            collectDeviceInfo,
            collectInstalledPackages,
            collectApplicationLog,
            collectWalletDump
        )
    }

    /**
     * [createReport], or — should it fail outright despite the per-section
     * guards — [fallbackReportText] with no attachments. Never throws except
     * cancellation, so the dialog always reaches the chooser.
     *
     * The out-of-memory fallback is built before any collector runs, so that
     * path returns it without allocating (building it in the catch would copy
     * the description on an exhausted heap). Still best effort: the chooser
     * itself needs memory.
     */
    suspend fun createReportOrFallback(
        userIssueDescription: String,
        collectDeviceInfo: Boolean,
        collectInstalledPackages: Boolean,
        collectApplicationLog: Boolean,
        collectWalletDump: Boolean
    ): Pair<String, ArrayList<Uri>> {
        val outOfMemoryFallback =
            fallbackReportText(userIssueDescription, OutOfMemoryError::class.java.simpleName) to ArrayList<Uri>()
        return reportSection(
            "report",
            onFailure = { e ->
                if (e is OutOfMemoryError) {
                    outOfMemoryFallback
                } else {
                    fallbackReportText(userIssueDescription, e) to ArrayList()
                }
            }
        ) {
            createReport(
                userIssueDescription,
                collectDeviceInfo,
                collectInstalledPackages,
                collectApplicationLog,
                collectWalletDump
            )
        }
    }

    private suspend fun generateReport(
        userIssueDescription: String,
        collectDeviceInfo: Boolean,
        collectInstalledPackages: Boolean,
        collectApplicationLog: Boolean,
        collectWalletDump: Boolean
    ): Pair<String, ArrayList<Uri>> = withContext(Dispatchers.IO) {
        log.info("createReport({})", collectWalletDump)
        val text = StringBuilder()
        val attachments = ArrayList<Uri>()
        attachedTraces = emptyList()
        val watch = Stopwatch.createStarted()

        // Every section runs under reportSection: a failure costs that section,
        // never the report (see its KDoc).
        val noteFailure = { name: String -> { e: Throwable -> text.append(reportSectionFailureLine(name, e)); Unit } }
        val ignoreFailure = { _: Throwable -> }

        // Only attachments need the directory: with a full or broken cache the
        // report still goes out with its text, and says that nothing is attached.
        val createdReportDir = reportSection(
            "report directory",
            { e ->
                noteFailure("report directory")(e)
                null
            }
        ) {
            newReportDir(ReportCleanupWorker.reportsRoot(application.cacheDir))
                .also { ReportCleanupWorker.schedule(application, it) }
        }
        fun reportDir(): File = createdReportDir ?: throw IOException("no report directory")

        reportSection("contextual data", noteFailure("contextual data")) {
            _status.value = ReportGenerationStatus.ContextualInfo
            val contextualData: CharSequence? = collectContextualData()
            if (contextualData != null) {
                text.append("\n\n\n=== contextual data ===\n\n")
                text.append(contextualData)
            }
        }

        reportSection("application info", noteFailure("application info")) {
            _status.value = ReportGenerationStatus.ApplicationInfo
            text.append("\n\n\n=== application info ===\n\n")
            val applicationInfo: CharSequence = collectApplicationInfo()
            text.append(applicationInfo)
        }

        reportSection("stack trace", noteFailure("stack trace")) {
            _status.value = ReportGenerationStatus.StackTrace
            val stackTrace: CharSequence? = collectStackTrace()
            if (stackTrace != null) {
                text.append("\n\n\n=== stack trace ===\n\n")
                text.append(stackTrace)
            }
        }

        if (collectDeviceInfo) {
            _status.value = ReportGenerationStatus.DeviceInfo
            reportSection("device info", noteFailure("device info")) {
                text.append("\n\n\n=== device info ===\n\n")
                val deviceInfo: CharSequence = collectDeviceInfo()
                text.append(deviceInfo)
            }
        }

        if (collectInstalledPackages) {
            _status.value = ReportGenerationStatus.Packages
            reportSection("installed packages", noteFailure("installed packages")) {
                text.append("\n\n\n=== installed packages ===\n\n")
                CrashReporter.appendInstalledPackages(text, application)
            }
        }

        // A fresh dashj ↔ SDK parity breakdown for the parity log, computed
        // BEFORE the logs are copied so its ParityBreakdown block is in the
        // attached wallet.log too. Bounded (it falls back to the last stored
        // result with the reason) and never fails the report. It lists txids
        // and amounts, so only when the user shares the application log.
        val parityBreakdown = reportSection(
            "parity breakdown",
            { e -> ReportParityBreakdown(stored = null, notRefreshedReason = "failed (${e.javaClass.simpleName})") }
        ) {
            parityBreakdownForReport(collectApplicationLog)
        }

        if (collectApplicationLog) {
            _status.value = ReportGenerationStatus.Logs
            // Top up wallet.log with whatever the native SDK has logged since
            // the bridge's last poll, so the attached log includes the tail of
            // the session and not just up-to-one-interval-old native output.
            // Blocking is fine here (Dispatchers.IO) and it never throws.
            reportSection("application logs", noteFailure("application logs")) {
                NativeLogBridge.drainNow()
                val dir = reportDir()
                var totalLogsSize = 0L
                val logFiles = reportLogFiles(LogFiles.liveDir(application), LogFiles.legacyDir(application))
                for ((logFile, name) in logFiles) {
                    if (totalLogsSize >= MAX_LOGS_SIZE) break
                    // One file's failure costs that file, not the logs after it.
                    reportSection(name, noteFailure(name)) {
                        // A redacted copy in this report's directory, never the
                        // live file. Compress wallet.log when it is larger than 4 MB.
                        val attached = if (logFile.name == "wallet.log" && logFile.length() > MAX_WALLET_LOG_SIZE) {
                            gzipTo(logFile, File(dir, "$name.gz"))
                        } else {
                            copyLogRedacted(logFile, File(dir, name))
                        }
                        attachments.add(
                            FileProvider.getUriForFile(
                                application,
                                application.packageName + ".file_attachment", attached
                            )
                        )
                        totalLogsSize += attached.length()
                    }
                }
            }

            // The SDK's Rust `tracing` output goes to its OWN files
            // (files/sdk-logs/<crate>/run.log — see
            // DashSdkServiceImpl.enableSdkFileLogging), outside the logback
            // dir swept above, so they are attached explicitly. Tail-capped:
            // the newest bytes carry the recent sessions, and the
            // session-start rotation's run.log.1 fills in when the live file
            // is still young.
            //
            // dash_spv is swept alongside platform_wallet because sync
            // stalls surface ONLY there: masternode/filter/header progress,
            // peer disconnects and the qrinfo request state all live in the
            // SPV log, and a report that omits it cannot diagnose a wallet
            // that never finishes syncing. Each crate gets its own budget so
            // a chatty one cannot starve the other.
            val sdkRoot = File(application.filesDir, DashSdkServiceImpl.SDK_LOG_DIR_NAME)
            for (crate in listOf("platform_wallet", "dash_spv")) {
                val sdkLogDir = File(sdkRoot, crate)
                var tailBudget = MAX_SDK_RUN_LOG_TAIL
                for (name in listOf("run.log", "run.log.1")) {
                    if (tailBudget <= 0L) break
                    val source = File(sdkLogDir, name)
                    if (!source.isFile || source.length() == 0L) continue
                    val section = "sdk-$crate-$name"
                    reportSection(section, noteFailure(section)) {
                        val copied = copyTail(source, File(reportDir(), section), tailBudget)
                        if (copied != null) {
                            attachments.add(
                                FileProvider.getUriForFile(
                                    application,
                                    application.packageName + ".file_attachment",
                                    copied
                                )
                            )
                            tailBudget -= copied.length()
                        }
                    }
                }
            }

            // THE APP'S OWN LOGCAT. wallet.log carries only what this app
            // logs through slf4j, so an entire class of evidence has never
            // reached a support report: the framework's own warnings about
            // THIS process. `SQLiteConnectionPool` refusing the SDK database,
            // ART's GC and "Suspending all threads took", StrictMode, the
            // ANR and low-memory notices — all logged under our pid, none of
            // them ours to write.
            //
            // That gap is not hypothetical. Section 34's database-lock lead —
            // a primary-connection wait on dash-sdk.db immediately before a
            // filter stall — is visible ONLY here, which means no tester
            // bundle we have collected could ever have shown it, on any
            // device, including both of the reference installs.
            //
            // Android has restricted `logcat` to the caller's own process
            // since Jelly Bean, so this needs no permission and can expose no
            // other app's data. `--pid` makes that explicit rather than
            // implicit.
            reportSection("logcat", noteFailure("logcat")) {
                val file = collectLogcat(reportDir())
                if (file != null) {
                    attachments.add(
                        FileProvider.getUriForFile(
                            application,
                            application.packageName + ".file_attachment", file
                        )
                    )
                    log.info("attached {} bytes of this process's logcat", file.length())
                }
            }
        }

        if (collectWalletDump) {
            _status.value = ReportGenerationStatus.WalletDump
            log.info("createReport - collecting wallet dump")
            reportSection("wallet dump", noteFailure("wallet dump")) {
                val walletDump: CharSequence = collectWalletDump()
                val file = File.createTempFile("wallet-dump.", ".txt", reportDir())
                OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8).use { writer ->
                    writer.write(walletDump.toString())
                }
                val attached = if (file.length() > MAX_WALLET_DUMP_SIZE) {
                    // compress the wallet dump
                    gzipTo(file, File(file.absolutePath + ".gz"))
                } else {
                    file
                }
                attachments.add(
                    FileProvider.getUriForFile(application, application.packageName + ".file_attachment", attached)
                )
            }
        }

        reportSection("background traces", noteFailure("background traces")) {
            _status.value = ReportGenerationStatus.BackgroundTraces
            CrashReporter.takeSavedBackgroundTraces().forEachIndexed { i, trace ->
                // An exception's message can carry private data, so only a redacted copy leaves.
                val name = if (i == 0) "background-traces.txt" else "background-traces-${i + 1}.txt"
                val redacted = copyLogRedacted(trace, File(reportDir(), name))
                attachments.add(
                    FileProvider.getUriForFile(application, application.packageName + ".file_attachment", redacted)
                )
                attachedTraces = attachedTraces + trace
            }
        }
        // only for development
        if (BuildConfig.DEBUG) {
            reportSection("transaction metadata", ignoreFailure) {
                val txMetadataEntries = File.createTempFile("tx-metadata-documents.", ".txt", reportDir())
                val listDocs = transactionMetadataDocumentDao.load()
                try {
                    FileWriter(txMetadataEntries).use { writer ->
                        writer.write("Transaction Metadata Documents\n")
                        listDocs.forEach {
                            writer.write("${it.id}, ${it.txId}, memo=${it.memo}, rate=${it.rate} ${it.currencyCode}, taxCat=${it.taxCategory}, service=${it.service}")
                            writer.write("\n")
                        }
                    }
                } catch (e: IOException) {
                    log.info("io error: ", e)
                }
                if (listDocs.isNotEmpty()) {
                    attachments.add(
                        FileProvider.getUriForFile(
                            application, application.packageName + ".file_attachment",
                            txMetadataEntries
                        )
                    )
                }
                txMetadataEntries.deleteOnExit()
            }
        }

        // dashJ ↔ Kotlin SDK parity diagnostic: attach only when the Tools
        // "dashj sync (diagnostic)" toggle is on, or the diagnostic ran at
        // some point this launch (parity history exists). Fully additive —
        // with the flag off and never used, no file is added.
        reportSection("parity log", noteFailure("parity log")) {
            val diagnosticEnabled = dashPayConfig.getDashjSyncDiagnostic()
            val parityHistory = dashjDiagnosticSyncState.parityHistory()
            if (shouldAttachParityLog(diagnosticEnabled, parityHistory.isNotEmpty(), parityBreakdown)) {
                val parityLogFile = File(reportDir(), "dashJ-kotlin-parity-log.txt")
                FileWriter(parityLogFile).use { writer ->
                    writer.write(buildDashjKotlinParityLog(diagnosticEnabled, parityHistory, parityBreakdown))
                }
                attachments.add(
                    FileProvider.getUriForFile(
                        application, application.packageName + ".file_attachment",
                        parityLogFile
                    )
                )
            }
        }

        // Launch-stage breadcrumbs: which numbered startup stage the current —
        // and, crucially, the previous CRASHED — launch reached. This is the
        // launch-crash diagnostic for installs with no adb and no usable
        // Crashlytics stack (e.g. a native crash or an LMK kill leaves no Java
        // trace at all). Tiny text, inlined into the report body.
        reportSection("launch breadcrumbs", noteFailure("launch breadcrumbs")) {
            text.append("\n\n\n=== launch breadcrumbs ===\n\n")
            text.append(StartupBreadcrumbs.reportText())
        }

        text.append("\n\nPUT ADDITIONAL COMMENTS TO THE TOP. DOWN HERE NOBODY WILL NOTICE.")
        log.info("create report: {}", watch)
        _status.value = ReportGenerationStatus.Finishing
        // The user's own words go as they are. The rest can carry a provider's
        // error text or an old crash trace, so it is redacted like the logs.
        val redactedText = CredentialRedactor.redactLines(text.toString())
        return@withContext Pair(userIssueDescription + "\n" + redactedText, attachments)
    }

    /**
     * This process's own logcat, tail-capped, or null when nothing could be
     * read.
     *
     * Deliberately NOT the whole buffer: `-t` asks logcat for the most recent
     * lines only, so the cost is bounded before a single byte crosses the
     * pipe, and the byte cap below bounds it again for a device whose lines
     * are unusually long.
     *
     * `main` and `crash` are the two buffers that carry app entries — `crash`
     * holds the fatal exception that `main` may have lost to rotation, which
     * is exactly the case a support report is sent about.
     *
     * Never blocks the report for long: the process is given a hard
     * [LOGCAT_TIMEOUT_SECS] and destroyed if it outstays it. A report without
     * logcat is worth far more than a report that never finishes. A failure to
     * run logcat or write its output is thrown (no partial file is left), so
     * the caller's report section can say logcat is missing; null means
     * logcat ran and had nothing to say.
     */
    private fun collectLogcat(reportDir: File): File? {
        val dest = File(reportDir, "logcat.txt")
        var process: Process? = null
        return try {
            // Started before dest is touched: if logcat cannot run, no file is created.
            val started = ProcessBuilder(
                "logcat", "-d", "-v", "time",
                "-b", "main", "-b", "crash",
                "-t", MAX_LOGCAT_LINES.toString(),
                "--pid=${android.os.Process.myPid()}"
            ).redirectErrorStream(true).start()
            process = started
            val written = writingTo(dest) { out ->
                started.inputStream.use { input -> redactingCopy(input, out, MAX_LOGCAT_TAIL) }
            }
            if (!started.waitFor(LOGCAT_TIMEOUT_SECS, TimeUnit.SECONDS)) {
                log.info("logcat did not exit within {}s — taking what it produced", LOGCAT_TIMEOUT_SECS)
            }
            if (written > 0L) dest else { dest.delete(); null }
        } finally {
            runCatching { process?.destroy() }
        }
    }

    fun subject(): CharSequence {
        @Suppress("ktlint:standard:wrapping")
        return (Constants.REPORT_SUBJECT_BEGIN + packageInfoProvider.versionName + " "
                + if (isCrash) Constants.REPORT_SUBJECT_CRASH else Constants.REPORT_SUBJECT_ISSUE)
    }

    /**
     * The content of the `dashJ-kotlin-parity-log.txt` support-log attachment:
     * the current diagnostic state (percent + verdict), the SDK wallet's
     * unspent/total TXO counts (500-input standard-tx cap check), the latest
     * [ParityReport] from the L1 shadow harness, the transaction-level
     * breakdown computed for this report ([parityBreakdownForReport]), and the
     * recent parity history recorded by [DashjDiagnosticSyncState.recordParity].
     */
    private fun buildDashjKotlinParityLog(
        diagnosticEnabled: Boolean,
        parityHistory: List<DashjDiagnosticSyncState.ParityHistoryEntry>,
        parityBreakdown: ReportParityBreakdown
    ): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US)
        fun formatReport(r: ParityReport): String =
            "reportTime=${dateFormat.format(Date(r.timestampMs))}" +
                " estimated sdk=${r.sdkDuffs} dashj=${r.dashjDuffs}" +
                " confirmed sdk=${r.sdkConfirmedDuffs} dashj=${r.dashjAvailableDuffs}" +
                " tx sdk=${r.sdkTxCount} dashj=${r.dashjTxCount}" +
                " sdkSynced=${r.sdkSynced}"

        val snapshot = dashjDiagnosticSyncState.state.value
        val latest = l1ShadowSyncService.latestParity.value
        val text = StringBuilder()
        text.append("=== dashJ / Kotlin SDK parity log ===\n")
        text.append("generated: ").append(dateFormat.format(Date())).append('\n')
        text.append("network: ").append(Constants.NETWORK_PARAMETERS.id).append('\n')
        text.append("app version: ").append(packageInfoProvider.versionName).append('\n')
        text.append("dashj version: ")
            .append(de.schildbach.wallet_test.BuildConfig.DASHJ_VERSION).append('\n')
        text.append("SDK AAR version: ")
            .append(de.schildbach.wallet_test.BuildConfig.DASH_SDK_VERSION).append('\n')
        text.append("diagnostic enabled now: ").append(diagnosticEnabled).append('\n')
        text.append("diagnostic state: active=").append(snapshot.active)
            .append(" percent=").append(snapshot.percent)
            .append(" verdict=").append(snapshot.parity)
            .append(" stage=").append(snapshot.stageName)
            .append('\n')
        // TXO counts straight from the SDK's own Room DB (dash-sdk.db).
        // Support-relevant because a standard transaction is capped at 500
        // inputs: a wallet whose UNSPENT-TXO count approaches/exceeds 500
        // cannot spend its full balance in one standard tx, which this line
        // lets support spot without any SDK change. The AAR's TxoDao has no
        // unspent-count query, so this is a raw COUNT over the same `txos`
        // table the DAO reads (isSpent = 0 mirrors observeUnspent). Blocking
        // is fine — createReport runs on Dispatchers.IO. Fail-soft: the line
        // is simply omitted when the SDK DB is not started or the query fails.
        try {
            sdkService.databaseOrNull()?.let { db ->
                fun countQuery(sql: String): Long? =
                    db.query(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                val unspent = countQuery("SELECT COUNT(*) FROM txos WHERE isSpent = 0")
                val total = countQuery("SELECT COUNT(*) FROM txos")
                if (unspent != null && total != null) {
                    text.append("unspent TXOs: ").append(unspent)
                        .append(" (total: ").append(total).append(")\n")
                }
            }
        } catch (x: Exception) {
            log.info("problem reading the SDK TXO counts for the parity log", x)
        }

        text.append("\n--- latest parity report ---\n")
        text.append(latest?.let { formatReport(it) } ?: "none").append('\n')

        text.append(parityBreakdownReportSection(parityBreakdown) { dateFormat.format(Date(it)) })

        text.append("\n--- parity history (oldest first, up to 50 entries) ---\n")
        if (parityHistory.isEmpty()) {
            text.append("none\n")
        } else {
            parityHistory.forEach { entry ->
                text.append(dateFormat.format(Date(entry.recordedAtMs)))
                    .append(" percent=").append(entry.percent)
                    .append(" verdict=").append(entry.verdict)
                entry.report?.let { text.append(' ').append(formatReport(it)) }
                text.append('\n')
            }
        }
        return text.toString()
    }

    /**
     * The breakdown for the parity log ([L1ShadowSyncService.parityBreakdownForReport]):
     * waits up to [PARITY_BREAKDOWN_REPORT_TIMEOUT_MS] under its own progress
     * step. Whatever goes wrong, the report goes on without it, with the
     * reason.
     *
     * The breakdown lists txids and amounts — application-log material — so
     * when the user unticks "Append application log" it is neither computed
     * nor shown ([ReportParityBreakdown.NOT_SHARED]), whatever else is shared.
     */
    @VisibleForTesting
    internal suspend fun parityBreakdownForReport(collectApplicationLog: Boolean): ReportParityBreakdown {
        if (!collectApplicationLog) return ReportParityBreakdown.NOT_SHARED
        return try {
            _status.value = ReportGenerationStatus.ParityBreakdown
            l1ShadowSyncService.parityBreakdownForReport()
        } catch (x: CancellationException) {
            throw x
        } catch (x: Exception) {
            // The class only: the reason is written into the parity log
            // attachment, and wallet.log is attached too.
            log.info("problem computing the parity breakdown for the report: {}", x.javaClass.simpleName)
            ReportParityBreakdown(stored = null, notRefreshedReason = "failed (${x.javaClass.simpleName})")
        }
    }

    @Throws(IOException::class)
    private fun collectApplicationInfo(): CharSequence {
        val applicationInfo = java.lang.StringBuilder()
        // The application info reads the dashj wallet on this IO thread; give
        // it the wallet's Context, as [collectWalletDump] does.
        val wallet = wallet
        wallet?.let { org.bitcoinj.core.Context.propagate(it.context) }
        CrashReporter.appendApplicationInfo(
            applicationInfo,
            packageInfoProvider,
            configuration,
            wallet,
            application.getSystemService(
                PowerManager::class.java
            ),
            // Read from what the SDK has already published: the report never
            // starts the SDK, so both are 0 while it is not running.
            sdkLastBlockSeen(
                l1ShadowSyncService.progress.value.headerHeight,
                sdkService.walletManagerOrNull()?.spvTipUnixSecondsFlow?.value ?: 0
            )
        )
        return applicationInfo
    }

    @Throws(IOException::class)
    private fun collectDeviceInfo(): CharSequence {
        val deviceInfo = java.lang.StringBuilder()
        CrashReporter.appendDeviceInfo(deviceInfo, application)
        return deviceInfo
    }

    // taken from Wallet.toStringHelper (private)
    private fun toStringHelper(
        builder: java.lang.StringBuilder,
        transactionMap: MutableMap<Sha256Hash, Transaction>,
        chain: AbstractBlockChain?,
        sortOrder: Comparator<Transaction>?
    ) {
        val txns: MutableCollection<Transaction>
        if (sortOrder != null) {
            txns = TreeSet(sortOrder)
            txns.addAll(transactionMap.values)
        } else {
            txns = transactionMap.values
        }
        for (tx in txns) {
            try {
                builder.append(tx.getValue(wallet).toFriendlyString())
                builder.append(" total value (sends ")
                builder.append(tx.getValueSentFromMe(wallet).toFriendlyString())
                builder.append(" and receives ")
                builder.append(tx.getValueSentToMe(wallet).toFriendlyString())
                builder.append(")\n")
            } catch (e: ScriptException) {
                // Ignore and don't print this line.
            }
            if (tx.hasConfidence()) builder.append("  confidence: ").append(tx.confidence).append('\n')
            builder.append(tx.toString(chain, "  "))
        }
    }

    private fun collectWalletDump(): CharSequence {
        return wallet?.let {
            org.bitcoinj.core.Context.propagate(it.context)
            val walletDump = it.toString(
                false,
                false,
                null,
                false, // don't include transactions here
                true,
                null,
                false
            )
            // only include pending and dead transactions
            val txDump = StringBuilder()
            txDump.append("\n\n")
            txDump.append("\n>>> PENDING:\n")
            toStringHelper(
                txDump,
                it.getTransactionPool(WalletTransaction.Pool.PENDING),
                null,
                Transaction.SORT_TX_BY_UPDATE_TIME
            )
            txDump.append("\n>>> DEAD:\n")
            toStringHelper(
                txDump,
                it.getTransactionPool(WalletTransaction.Pool.DEAD),
                null,
                Transaction.SORT_TX_BY_UPDATE_TIME
            )
            walletDump + txDump
        } ?: when {
            walletSkippedForRetry -> "No wallet loaded: a safe-mode retry was still loading it"
            walletLoadDegraded ->
                "No wallet loaded: degraded launch (the load failed, or safe mode skipped it and no retry has finished)"
            else -> "No wallet loaded"
        }
    }

    @Throws(IOException::class)
    private fun collectStackTrace(): CharSequence? {
        return stackTrace
    }

    @Throws(IOException::class)
    private fun collectContextualData(): CharSequence? {
        return contextualData
    }
}