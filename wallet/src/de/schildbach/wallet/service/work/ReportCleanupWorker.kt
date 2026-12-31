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

package de.schildbach.wallet.service.work

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import de.schildbach.wallet.ui.more.REPORT_RETENTION_MS
import de.schildbach.wallet.ui.more.pruneReportDirs
import de.schildbach.wallet.util.LogFiles
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Deletes a support report's or CSV export's files a day after they were made.
 *
 * Each report has its own run, so its files go even if no later report is made
 * and the app is not opened. A wallet wipe cancels all scheduled work but leaves
 * the reports, and an older version's reports never had a run: [cleanUp] deletes
 * what has expired and schedules what has not, at app start and after a wipe.
 */
class ReportCleanupWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    companion object {
        private val log = LoggerFactory.getLogger(ReportCleanupWorker::class.java)
        private const val WORK_NAME = "ReportCleanupWorker."
        private const val REPORT = "report"

        /** Past the retention, so the report has expired when its run comes. */
        private const val MARGIN_MS = 10L * 60 * 1000

        /** The directory that holds one directory per report. */
        fun reportsRoot(cacheDir: File) = File(cacheDir, "report")

        /** How long from [now] until [report]'s run. */
        internal fun delayFor(report: File, now: Long = System.currentTimeMillis()): Long =
            (report.lastModified() + REPORT_RETENTION_MS + MARGIN_MS - now)
                .coerceIn(0, REPORT_RETENTION_MS + MARGIN_MS)

        /** Schedules [report]'s cleanup, once. A failure is logged and never costs the report. */
        fun schedule(context: Context, report: File) {
            try {
                val work = OneTimeWorkRequestBuilder<ReportCleanupWorker>()
                    .setInitialDelay(delayFor(report), TimeUnit.MILLISECONDS)
                    .setInputData(workDataOf(REPORT to report.name))
                    .build()
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(WORK_NAME + report.name, ExistingWorkPolicy.KEEP, work)
            } catch (e: Exception) {
                log.warn("could not schedule the report cleanup: {}", e.javaClass.simpleName)
            }
        }

        /**
         * Deletes the report [name] at its run, whatever its age says: a file written late makes its
         * directory look younger, and nothing would run for it again.
         */
        internal fun deleteReport(reportsRoot: File, name: String?) {
            reportsRoot.listFiles()?.firstOrNull { it.name == name }?.deleteRecursively()
        }

        /** [cleanUp], off the caller's thread. Call after anything that cancels all scheduled work, too. */
        @JvmStatic
        fun cleanUpAsync(context: Context) {
            thread(name = "report-cleanup", isDaemon = true) { cleanUp(context) }
        }

        /** Removes expired reports and expired logs of older versions, and schedules the reports that remain. */
        private fun cleanUp(context: Context) {
            try {
                val root = reportsRoot(context.cacheDir)
                pruneReportDirs(root)
                root.listFiles()?.forEach { schedule(context, it) }
                LogFiles.pruneLegacy(LogFiles.legacyDir(context))
            } catch (e: Exception) {
                log.warn("report cleanup failed: {}", e.javaClass.simpleName)
            }
        }
    }

    override fun doWork(): Result {
        deleteReport(reportsRoot(applicationContext.cacheDir), inputData.getString(REPORT))
        cleanUp(applicationContext)
        return Result.success()
    }
}
