/*
 * Copyright 2026 Dash Core Group.
 *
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

import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import de.schildbach.wallet.service.work.ReportCleanupWorker
import de.schildbach.wallet.util.LogFiles
import de.schildbach.wallet.service.platform.sdk.ReportParityBreakdown
import de.schildbach.wallet.service.platform.sdk.StoredParityBreakdown
import de.schildbach.wallet.service.platform.sdk.parityBreakdownReportSection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.util.CredentialRedactor.MASK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The support report's wallet acquisition. The recovery screen opens the report
 * on the main thread while a safe-mode retry may be loading the wallet, and
 * reading the wallet then waits for the retry's parse.
 */
class ContactSupportViewModelTest {

    private fun viewModel(
        application: WalletApplication,
        l1ShadowSyncService: L1ShadowSyncService = mockk(relaxed = true),
        packageInfoProvider: PackageInfoProvider = mockk(relaxed = true)
    ) = ContactSupportViewModel(
        configuration = mockk(relaxed = true),
        application = application,
        packageInfoProvider = packageInfoProvider,
        transactionMetadataDocumentDao = mockk(relaxed = true),
        dashPayConfig = mockk(relaxed = true),
        dashjDiagnosticSyncState = mockk(relaxed = true),
        l1ShadowSyncService = l1ShadowSyncService,
        sdkService = mockk(relaxed = true)
    )

    @Test
    fun safeModeRetryInProgress_takesNoWallet_andNeverReadsIt() {
        val application = mockk<WalletApplication> {
            every { isSafeModeRetryInProgress } returns true
            every { wallet } throws AssertionError("getWallet() would wait for the retry's parse")
        }

        val viewModel = viewModel(application)

        assertNull(viewModel.wallet)
        verify(exactly = 0) { application.wallet }
    }

    @Test
    fun degradedButNotRetrying_withAWalletAssigned_takesIt() {
        // publish or finalizeInitialization failed after the wallet was set:
        // the crash report wants that wallet.
        val assigned = mockk<Wallet>()
        val application = mockk<WalletApplication> {
            every { isSafeModeRetryInProgress } returns false
            every { isWalletLoadDegraded } returns true
            every { wallet } returns assigned
        }

        assertSame(assigned, viewModel(application).wallet)
    }

    @Test
    fun normalLaunch_takesTheLoadedWallet() {
        val loaded = mockk<Wallet>()
        val application = mockk<WalletApplication> {
            every { isSafeModeRetryInProgress } returns false
            every { isWalletLoadDegraded } returns false
            every { wallet } returns loaded
        }

        assertSame(loaded, viewModel(application).wallet)
    }

    /**
     * The report's re-read runs on the main thread, where a retry starts, so
     * no retry can start between the "is a retry running" check and the
     * wallet read (review, #1594: on IO one could, and the read would then
     * wait for the whole parse).
     */
    private fun onMain(mainThread: Thread) = if (Thread.currentThread() === mainThread) "main" else "off-main"

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun reportSnapshot_readsTheWalletOnTheMainThread() {
        lateinit var mainThread: Thread
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "fake-main").also { t -> mainThread = t } }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val readThreads = Collections.synchronizedList(ArrayList<String>())
            val application = mockk<WalletApplication> {
                every { isSafeModeRetryInProgress } answers {
                    readThreads.add("retry:" + onMain(mainThread))
                    false
                }
                every { wallet } answers {
                    readThreads.add("wallet:" + onMain(mainThread))
                    null
                }
                every { isWalletLoadDegraded } answers {
                    readThreads.add("degraded:" + onMain(mainThread))
                    true
                }
            }
            // Created on the main thread, as the dialog does.
            val viewModel = mainExecutor.submit<ContactSupportViewModel> { viewModel(application) }.get()
            readThreads.clear()

            runBlocking(Dispatchers.IO) { viewModel.snapshotWallet() }

            assertEquals(listOf("retry:main", "wallet:main", "degraded:main"), readThreads)
        } finally {
            Dispatchers.resetMain()
            mainDispatcher.close()
        }
    }

    @Test
    fun parityLog_isAttachedWhenTheDiagnosticRan_orABreakdownApplies() {
        val applies = ReportParityBreakdown(null, "SDK not synced")
        val notApplicable = ReportParityBreakdown.NOT_APPLICABLE
        // Committed cutover: a breakdown applies even with the diagnostic off.
        assertTrue(shouldAttachParityLog(diagnosticEnabled = false, hasParityHistory = false, breakdown = applies))
        assertTrue(shouldAttachParityLog(diagnosticEnabled = true, hasParityHistory = false, breakdown = notApplicable))
        assertTrue(shouldAttachParityLog(diagnosticEnabled = false, hasParityHistory = true, breakdown = notApplicable))
        // Before the cutover, diagnostic off and never run: no parity log.
        assertFalse(shouldAttachParityLog(diagnosticEnabled = false, hasParityHistory = false, breakdown = notApplicable))
    }

    /**
     * The breakdown lists txids and amounts. With "Append application log"
     * (and "Append wallet dump") unticked it is not computed, the parity
     * log's section reads "omitted", and it does not attach the parity log
     * on its own — even though the cutover is committed and a fresh
     * breakdown would apply.
     */
    @Test
    fun applicationLogNotShared_breakdownIsNeitherComputedNorAttached() = runBlocking {
        val applicable = ReportParityBreakdown(
            StoredParityBreakdown("cd".repeat(32), 42L, "ParityBreakdown … 2222…2222 net=-5"),
            notRefreshedReason = null
        )
        val l1 = mockk<L1ShadowSyncService> {
            coEvery { parityBreakdownForReport(any()) } returns applicable
        }
        val application = mockk<WalletApplication>(relaxed = true) {
            every { isSafeModeRetryInProgress } returns false
        }
        val viewModel = viewModel(application, l1)

        val notShared = viewModel.parityBreakdownForReport(collectApplicationLog = false)
        assertEquals(ReportParityBreakdown.NOT_SHARED, notShared)
        coVerify(exactly = 0) { l1.parityBreakdownForReport(any()) }
        // Diagnostic off, never ran: no parity log at all.
        assertFalse(shouldAttachParityLog(diagnosticEnabled = false, hasParityHistory = false, breakdown = notShared))
        // Diagnostic on: the parity log carries its totals as before, and the
        // breakdown section says why it is missing.
        assertTrue(shouldAttachParityLog(diagnosticEnabled = true, hasParityHistory = false, breakdown = notShared))
        val section = parityBreakdownReportSection(notShared) { "unused" }
        assertEquals("\n--- latest parity breakdown ---\nomitted (application log not shared)\n", section)

        // Application log shared: computed and attached.
        val shared = viewModel.parityBreakdownForReport(collectApplicationLog = true)
        assertEquals(applicable, shared)
        coVerify(exactly = 1) { l1.parityBreakdownForReport(any()) }
        assertTrue(shouldAttachParityLog(diagnosticEnabled = false, hasParityHistory = false, breakdown = shared))
    }

    // ── The report never takes the app down ──────────────────────────────

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun reportSection_keepsARuntimeFailure_andReturnsTheFallback() {
        val failures = ArrayList<Throwable>()
        val result = reportSection("application info", { e -> failures.add(e); "fallback" }) {
            throw IllegalStateException("wallet walk failed")
        }
        assertEquals("fallback", result)
        assertEquals(IllegalStateException::class.java, failures.single().javaClass)
    }

    @Test
    fun reportSection_keepsAnOutOfMemoryError() {
        val result = reportSection("wallet dump", { "dropped" }) { throw OutOfMemoryError() }
        assertEquals("dropped", result)
    }

    @Test
    fun reportSection_rethrowsCancellation() {
        try {
            reportSection("logs", { fail("cancellation must not be kept") }) {
                throw CancellationException("dialog closed")
            }
            fail("cancellation was swallowed")
        } catch (expected: CancellationException) {
            // rethrown
        }
    }

    @Test
    fun reportSection_passesTheResultThrough() {
        assertEquals(42, reportSection("x", { -1 }) { 42 })
    }

    @Test
    fun failureLines_nameTheSectionAndClass_butNotTheMessage() {
        val failure = IllegalArgumentException("/data/user/0/secret/path")
        assertEquals("\n[device info not collected: IllegalArgumentException]\n", reportSectionFailureLine("device info", failure))
        val fallback = fallbackReportText("Sends fail", failure)
        assertTrue(fallback.startsWith("Sends fail"))
        assertTrue(fallback.contains("report generation failed"))
        assertFalse(fallback.contains("secret"))
        assertEquals(fallback, fallbackReportText("Sends fail", "IllegalArgumentException"))
    }

    /**
     * Regression: a runtime exception in a section (here the application info,
     * which walks the dashj wallet) escaped createReport, and with it the
     * dialog's coroutine — the app crashed and relaunched to the home screen
     * with no chooser. Now the section is dropped with a note and the report
     * still comes back.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aFailingSection_stillProducesTheReport() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val application = mockk<WalletApplication>(relaxed = true) {
                every { isSafeModeRetryInProgress } returns false
                every { isWalletLoadDegraded } returns false
                every { wallet } returns null
                every { cacheDir } returns tmp.root
            }
            val packageInfoProvider = mockk<PackageInfoProvider>(relaxed = true) {
                every { packageInfo } throws IllegalStateException("package manager died")
            }
            val viewModel = viewModel(application, packageInfoProvider = packageInfoProvider)
            viewModel.stackTrace = "the stack"

            val (text, attachments) = runBlocking {
                viewModel.createReportOrFallback(
                    "Sends fail",
                    collectDeviceInfo = false,
                    collectInstalledPackages = false,
                    collectApplicationLog = false,
                    collectWalletDump = false
                )
            }

            assertTrue(text.startsWith("Sends fail"))
            assertTrue(text.contains("[application info not collected: "))
            // The sections after the failing one still ran.
            assertTrue(text.contains("=== stack trace ===\n\nthe stack"))
            assertFalse(text.contains("report generation failed"))
            assertTrue(attachments.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** A full or broken cache costs the attachments, never the text sections. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anUnusableCache_keepsTheTextSections_andRedactsThem() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val application = mockk<WalletApplication>(relaxed = true) {
                every { isSafeModeRetryInProgress } returns false
                every { isWalletLoadDegraded } returns false
                every { wallet } returns null
                // A file where the cache directory should be: nothing can be created under it.
                every { cacheDir } returns tmp.newFile("not-a-directory")
                every { filesDir } returns tmp.root
                every { noBackupFilesDir } returns tmp.root
            }
            val viewModel = viewModel(application)
            viewModel.stackTrace = "java.io.IOException: GET https://u:p@pay.example/i/private?token=t1"

            val (text, attachments) = runBlocking {
                viewModel.createReportOrFallback(
                    "My password=typed by me",
                    collectDeviceInfo = false,
                    collectInstalledPackages = false,
                    collectApplicationLog = true,
                    collectWalletDump = false
                )
            }

            assertTrue(text, text.startsWith("My password=typed by me\n"))
            assertTrue(text, text.contains("[report directory not collected: "))
            assertTrue(text, text.contains("=== stack trace ===\n\njava.io.IOException: GET https://pay.example\n"))
            assertTrue(text, text.contains("=== launch breadcrumbs ==="))
            assertFalse(text, text.contains("report generation failed"))
            assertTrue(attachments.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** The backstop: createReport failing outright still yields a report to send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anOutrightFailure_sendsTheDescriptionWithTheReason() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val application = mockk<WalletApplication>(relaxed = true) {
                // The view model's own read, then the report's.
                every { isSafeModeRetryInProgress } returns false andThenThrows SecurityException("refused")
                every { isWalletLoadDegraded } returns false
                every { wallet } returns null
            }
            val viewModel = viewModel(application)

            val (text, attachments) = runBlocking {
                viewModel.createReportOrFallback(
                    "Sends fail",
                    collectDeviceInfo = false,
                    collectInstalledPackages = false,
                    collectApplicationLog = false,
                    collectWalletDump = false
                )
            }

            assertTrue(text.startsWith("Sends fail"))
            assertTrue(text.contains("[report not collected: SecurityException]"))
            assertTrue(attachments.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Out of memory outright: the fallback built before the collectors ran comes back. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anOutrightOutOfMemory_sendsThePrebuiltFallback() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val application = mockk<WalletApplication>(relaxed = true) {
                every { isSafeModeRetryInProgress } returns false andThenThrows OutOfMemoryError("heap")
                every { isWalletLoadDegraded } returns false
                every { wallet } returns null
            }
            val viewModel = viewModel(application)

            val (text, attachments) = runBlocking {
                viewModel.createReportOrFallback(
                    "Sends fail",
                    collectDeviceInfo = false,
                    collectInstalledPackages = false,
                    collectApplicationLog = false,
                    collectWalletDump = false
                )
            }

            assertEquals(fallbackReportText("Sends fail", "OutOfMemoryError"), text)
            assertTrue(attachments.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun gzipTo_writesACompleteArchive() {
        val source = tmp.newFile("wallet.log").apply { writeText("line\n".repeat(10_000)) }
        val dest = File(tmp.root, "wallet.log.gz")

        assertEquals(dest, gzipTo(source, dest))

        // Reading to the end checks the trailer (CRC and size) as well.
        assertEquals(source.readText(), GZIPInputStream(dest.inputStream()).use { it.readBytes().decodeToString() })
    }

    @Test
    fun gzipTo_keepsAnEarlierReportsArchive_whenTheSourceIsGone() {
        // An earlier report's archive, which its share target may not have opened yet.
        val dest = tmp.newFile("wallet.log.gz").apply { writeText("earlier report") }

        assertThrows(IOException::class.java) { gzipTo(File(tmp.root, "missing.log"), dest) }
        assertEquals("earlier report", dest.readText())
    }

    @Test
    fun copyTail_keepsAnEarlierReportsCopy_whenTheSourceIsGone() {
        val dest = tmp.newFile("sdk-dash_spv-run.log").apply { writeText("earlier report") }

        assertThrows(IOException::class.java) { copyTail(File(tmp.root, "missing.log"), dest, maxBytes = 4) }
        assertEquals("earlier report", dest.readText())
    }

    @Test
    fun copyTail_keepsTheNewestWholeLines() {
        val source = tmp.newFile("run.log").apply { writeText("line1\nline2\n") }
        val dest = File(tmp.root, "sdk-run.log")

        // The cut lands inside line1, whose remainder is dropped.
        assertEquals(dest, copyTail(source, dest, maxBytes = 8))
        assertEquals("line2\n", dest.readText())
    }

    @Test
    fun copyTail_keepsALineThatFitsExactly() {
        val source = tmp.newFile("exact.log").apply { writeText("line1\nline2\n") }
        val dest = File(tmp.root, "sdk-exact.log")

        // The cut lands on line2's first byte.
        copyTail(source, dest, maxBytes = 6)

        assertEquals("line2\n", dest.readText())
    }

    @Test
    fun copyTail_staysWithinTheLimit_whenMaskingMakesTheTextLonger() {
        val source = tmp.newFile("grows.log").apply { writeText("otp=1\n".repeat(100)) }
        val dest = File(tmp.root, "sdk-grows.log")

        copyTail(source, dest, maxBytes = 300)

        assertTrue("${dest.length()} bytes", dest.length() in 1..300)
        assertTrue(dest.readLines().all { it == "otp=$MASK" })
    }

    @Test
    fun copyTail_dropsACredentialCutFromItsKey() {
        val source = tmp.newFile("cut.log").apply { writeText("{\"refreshToken\":\"live-token-value\"}\nok\n") }
        val dest = File(tmp.root, "sdk-cut.log")

        // The cut lands inside the value, after its key.
        copyTail(source, dest, maxBytes = 15)

        assertEquals("ok\n", dest.readText())
    }

    @Test
    fun copyTail_returnsNull_forAnEmptyCopy() {
        val source = tmp.newFile("empty.log")

        assertNull(copyTail(source, File(tmp.root, "sdk-empty.log"), maxBytes = 4))
    }

    @Test
    fun writingTo_removesThePartialFile_andRethrows() {
        val dest = tmp.newFile("partial.txt").apply { writeText("earlier report") }

        val thrown = assertThrows(IllegalStateException::class.java) {
            writingTo(dest) { out ->
                out.write("half written".toByteArray())
                throw IllegalStateException("disk full")
            }
        }
        assertEquals("disk full", thrown.message)
        assertFalse(dest.exists())
    }

    @Test
    fun writingTo_keepsAnEarlierReportsFile_whenDestCannotBeOpened() {
        // A directory stands in for a dest whose open fails (EMFILE, EACCES).
        val dest = tmp.newFolder("logcat.txt")
        File(dest, "earlier").writeText("earlier report")

        assertThrows(IOException::class.java) { writingTo(dest) { fail("never opened") } }
        assertTrue(File(dest, "earlier").exists())
    }

    @Test
    fun newReportDir_givesEachReportItsOwnDirectory() {
        val root = File(tmp.root, "report")

        val first = newReportDir(root)
        val second = newReportDir(root)

        assertNotEquals(first, second)
        assertTrue(first.isDirectory && second.isDirectory)
        assertEquals(root, first.parentFile)
    }

    @Test
    fun newReportDir_removesOnlyExpiredReports() {
        val root = File(tmp.root, "report")
        val now = System.currentTimeMillis()
        val expired = newReportDir(root).also { File(it, "logcat.txt").writeText("old") }
        expired.setLastModified(now - REPORT_RETENTION_MS - 1_000)
        // A fixed-name file left directly under report/ by an older version.
        val legacy = File(root, "logcat.txt").apply { writeText("legacy") }
        legacy.setLastModified(now - REPORT_RETENTION_MS - 1_000)
        val recent = newReportDir(root)

        newReportDir(root, now)

        assertFalse(expired.exists())
        assertFalse(legacy.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun pruneReportDirs_removesExpiredReports_withoutANewOne() {
        val root = File(tmp.root, "report")
        val expired = newReportDir(root).also { File(it, "wallet.log").writeText("old") }
        val recent = newReportDir(root)
        expired.setLastModified(System.currentTimeMillis() - REPORT_RETENTION_MS - 1_000)

        pruneReportDirs(root)

        assertEquals(listOf(recent), root.listFiles()?.toList())
        pruneReportDirs(File(tmp.root, "never-created"))
    }

    @Test
    fun aReportsCleanup_runsOnceItHasExpired() {
        val report = newReportDir(File(tmp.root, "report"))
        val made = report.lastModified()

        assertTrue(ReportCleanupWorker.delayFor(report, made) > REPORT_RETENTION_MS)
        // Scheduled again half a day later, after a wipe cancelled it: still a day after it was made.
        val half = REPORT_RETENTION_MS / 2
        val full = ReportCleanupWorker.delayFor(report, made)
        assertEquals(full - half, ReportCleanupWorker.delayFor(report, made + half))
        assertEquals(0L, ReportCleanupWorker.delayFor(report, made + 2 * REPORT_RETENTION_MS))
    }

    @Test
    fun aReportsCleanup_deletesIt_evenIfAFileWasWrittenLate() {
        val root = File(tmp.root, "report")
        val report = newReportDir(root)
        val other = newReportDir(root)
        File(report, "wallet.log").writeText("written long after the directory was made")

        ReportCleanupWorker.deleteReport(root, null)
        assertTrue(report.exists())
        ReportCleanupWorker.deleteReport(root, report.name)

        assertFalse(report.exists())
        assertTrue(other.exists())
    }

    @Test
    fun reportLogFiles_takesBothDirectories_newestFirst_withDistinctNames() {
        val live = tmp.newFolder("live")
        val legacy = tmp.newFolder("legacy")
        val old = File(legacy, "wallet.log").apply { writeText("old"); setLastModified(1_000_000) }
        val new = File(live, "wallet.log").apply { writeText("new"); setLastModified(2_000_000) }
        File(live, "empty.log").createNewFile()

        assertEquals(listOf(new to "wallet.log", old to "older-wallet.log"), reportLogFiles(live, legacy))
        assertEquals(listOf(new to "wallet.log"), reportLogFiles(live, File(tmp.root, "gone")))
    }

    @Test
    fun legacyLogs_areDeletedOnceAsOldAsTheOldestArchive() {
        val legacy = tmp.newFolder("legacy-log")
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000
        val expired = File(legacy, "wallet.0.log.gz").apply { writeText("a") }
        expired.setLastModified(now - (LogFiles.MAX_HISTORY_DAYS + 1) * day)
        val kept = File(legacy, "wallet.log").apply { writeText("b") }
        kept.setLastModified(now - day)

        LogFiles.pruneLegacy(legacy, now)
        assertEquals(listOf(kept), legacy.listFiles()?.toList())

        LogFiles.pruneLegacy(legacy, now + LogFiles.MAX_HISTORY_DAYS * day)
        assertFalse(legacy.exists())
    }

    /** The provider may serve report copies, never the live log or an older version's. */
    @Test
    fun fileProvider_servesNoLogDirectory() {
        val paths = listOf(File("res/xml/file_provider.xml"), File("wallet/res/xml/file_provider.xml"))
            .first { it.exists() }.readText()

        assertTrue(paths.contains("path=\"report/\""))
        assertFalse(paths.contains("<files-path") || paths.contains("<root-path") || paths.contains("log"))
    }

    @Test
    fun redactingCopy_masksCredentials_andKeepsOtherBytes() {
        val text = "plain line\n{\"accessToken\":\"a1\"}\r\nAuthorization: Bearer b1\nno newline at end"
        val out = ByteArrayOutputStream()

        redactingCopy(text.byteInputStream(), out)

        assertEquals(
            "plain line\n{\"accessToken\":\"$MASK\"}\r\nAuthorization: $MASK\nno newline at end",
            out.toString(Charsets.UTF_8.name())
        )
    }

    @Test
    fun redactingCopy_stopsAtMaxBytes() {
        val out = ByteArrayOutputStream()

        assertEquals(6L, redactingCopy("abc\ndef\nghi\n".byteInputStream(), out, maxBytes = 6))
        assertEquals("abc\nde", out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun copyLogRedacted_masksAPlainLog() {
        val source = tmp.newFile("wallet.log").apply { writeText("refresh_token=r1&x=1\nok\n") }
        val dest = File(tmp.newFolder("report-1"), "wallet.log")

        assertEquals(dest, copyLogRedacted(source, dest))
        assertEquals("refresh_token=$MASK&x=1\nok\n", dest.readText())
    }

    @Test
    fun copyLogRedacted_masksARotatedArchive_andKeepsItCompressed() {
        val source = File(tmp.root, "wallet.0.2026-12-01.log.gz")
        GZIPOutputStream(source.outputStream()).use { it.write("{\"password\":\"p1\"}\n".toByteArray()) }
        val dest = File(tmp.newFolder("report-2"), source.name)

        copyLogRedacted(source, dest)

        assertEquals(
            "{\"password\":\"$MASK\"}\n",
            GZIPInputStream(dest.inputStream()).use { it.readBytes().decodeToString() }
        )
    }

    @Test
    fun gzipTo_andCopyTail_redact() {
        val source = tmp.newFile("big.log").apply { writeText("x-api-key: k1\n") }

        val gz = gzipTo(source, File(tmp.root, "big.log.gz"))
        val tail = copyTail(source, File(tmp.root, "tail.log"), maxBytes = 1_000)

        assertEquals("x-api-key: $MASK\n", GZIPInputStream(gz.inputStream()).use { it.readBytes().decodeToString() })
        assertEquals("x-api-key: $MASK\n", tail?.readText())
    }

    @Test
    fun redactingCopy_masksJsonSplitAcrossLines() {
        val out = ByteArrayOutputStream()

        redactingCopy("{\"refreshToken\":\n\"live-refresh-token\"}\n".byteInputStream(), out)

        assertEquals("{\"refreshToken\":\n\"$MASK\"}\n", out.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun sdkLastBlockSeen_printsTheHeightAndTheTipTimeInUtcAsTwoReadings() {
        assertEquals("2584123, tip time 2026-12-07 16:00:32 UTC", sdkLastBlockSeen(2_584_123, 1_796_659_232))
    }

    @Test
    fun sdkLastBlockSeen_saysUnknown_forEachReadingTheSdkDoesNotHave() {
        // 0 is the SDK's "not known": never block 0, never 1970.
        assertEquals("unknown, tip time unknown", sdkLastBlockSeen(0, 0))
        assertEquals("unknown, tip time 2026-12-07 16:00:32 UTC", sdkLastBlockSeen(0, 1_796_659_232))
        assertEquals("2584123, tip time unknown", sdkLastBlockSeen(2_584_123, 0))
    }
}
