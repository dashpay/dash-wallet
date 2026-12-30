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

package de.schildbach.wallet.util

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Where wallet.log and its rotated archives live.
 *
 * The app writes to [liveDir], which no FileProvider root covers. Older versions
 * wrote to [legacyDir] and shared the live file itself, so an app that got an
 * earlier report may still hold a grant to a path there: nothing is written to
 * it any more and the provider no longer serves it. What an older version left
 * stays readable for a support report until it is as old as the oldest archive
 * the app keeps.
 */
object LogFiles {
    /** Days a rotated log is kept, by the rolling policy and in [legacyDir]. */
    const val MAX_HISTORY_DAYS = 20

    @JvmStatic
    fun liveDir(context: Context): File = File(context.noBackupFilesDir, "log")

    @JvmStatic
    fun legacyDir(context: Context): File = File(context.filesDir, "log")

    /** Deletes the files in [legacyDir] older than [MAX_HISTORY_DAYS], then the empty directory. */
    fun pruneLegacy(legacyDir: File, now: Long = System.currentTimeMillis()) {
        val files = legacyDir.listFiles() ?: return
        files.filter { now - it.lastModified() > TimeUnit.DAYS.toMillis(MAX_HISTORY_DAYS.toLong()) }
            .forEach { it.delete() }
        // Fails, as it should, while a file is left.
        legacyDir.delete()
    }
}
