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
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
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
 * Each report schedules its own run, so its files go even if no later report is
 * made and the app is not opened. [cleanUpAtStart] covers a run that never came,
 * because a wallet wipe cancels all scheduled work.
 */
class ReportCleanupWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    companion object {
        private val log = LoggerFactory.getLogger(ReportCleanupWorker::class.java)

        /** Past the retention, so the report that scheduled the run has expired when it comes. */
        private const val MARGIN_MS = 10L * 60 * 1000

        /** The directory that holds one directory per report. */
        fun reportsRoot(cacheDir: File) = File(cacheDir, "report")

        /** Schedules the cleanup of a report made now. A failure is logged and never costs the report. */
        fun schedule(context: Context) {
            try {
                val work = OneTimeWorkRequestBuilder<ReportCleanupWorker>()
                    .setInitialDelay(REPORT_RETENTION_MS + MARGIN_MS, TimeUnit.MILLISECONDS)
                    .build()
                WorkManager.getInstance(context).enqueue(work)
            } catch (e: Exception) {
                log.warn("could not schedule the report cleanup: {}", e.javaClass.simpleName)
            }
        }

        /** Removes expired reports, and expired logs of older versions, off the caller's thread. */
        @JvmStatic
        fun cleanUpAtStart(context: Context) {
            thread(name = "report-cleanup", isDaemon = true) { cleanUp(context) }
        }

        private fun cleanUp(context: Context) {
            try {
                pruneReportDirs(reportsRoot(context.cacheDir))
                LogFiles.pruneLegacy(LogFiles.legacyDir(context))
            } catch (e: Exception) {
                log.warn("report cleanup failed: {}", e.javaClass.simpleName)
            }
        }
    }

    override fun doWork(): Result {
        cleanUp(applicationContext)
        return Result.success()
    }
}
