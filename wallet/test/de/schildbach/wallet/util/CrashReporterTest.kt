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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CrashReporterTest {

    @get:Rule
    val temp = TemporaryFolder()

    // 2026-12-06 23:18:44 UTC
    private val baseTime = 1_796_599_124_000L

    private fun file(dir: File, name: String, size: Int, modified: Long = baseTime): File {
        val file = File(dir, name)
        file.writeBytes(ByteArray(size))
        assertTrue(file.setLastModified(modified))
        return file
    }

    private fun listing(dir: File): List<String> {
        val report = StringBuilder()
        CrashReporter.appendDir(report, dir, 0)
        // Drop the line of the directory itself: its size and time are the file system's.
        return report.lines().drop(1).filter { it.isNotEmpty() }
    }

    @Test
    fun savedBackgroundTraces_goIntoEveryReport_untilTheyExpire() {
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            CrashReporter.init(temp.root)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }
        fun tracesAt(now: Long) = CrashReporter.savedBackgroundTraces(now).map { it.readText() }
        assertTrue(tracesAt(baseTime).isEmpty())
        val saved = File(temp.root, "background.trace")
        saved.writeText("first")
        // Saved long before any report: its age counts from the first one.
        assertTrue(saved.setLastModified(baseTime - 2 * CrashReporter.TRACE_RETENTION_MS))

        assertEquals(listOf("first"), tracesAt(baseTime))
        saved.writeText("second")
        val later = baseTime + 60_000
        assertEquals("a report that was not sent loses nothing", listOf("first", "second"), tracesAt(later))

        assertEquals(listOf("second"), tracesAt(baseTime + CrashReporter.TRACE_RETENTION_MS + 30_000))
        assertTrue(tracesAt(later + CrashReporter.TRACE_RETENTION_MS + 1_000).isEmpty())
    }

    @Test
    fun numberedSeries_becomesOneLineWithCountSizeRangeAndTimes() {
        val dir = temp.newFolder("block_headers")
        // Written out of order and with a gap, as the SDK leaves them.
        file(dir, "segment_000021.dat", 100, baseTime + 5_000)
        file(dir, "segment_000019.dat", 100, baseTime)
        file(dir, "segment_000258.dat", 100, baseTime + 60_000)
        file(dir, "segment_000020.dat", 100, baseTime + 1_000)
        file(dir, "segment_000022.dat", 50, baseTime + 2_000)

        assertEquals(
            listOf(
                "  - 5 files, 450 bytes, segment_000019.dat .. segment_000258.dat, " +
                    "modified 2026-12-06 23:18:44 .. 2026-12-06 23:19:44"
            ),
            listing(dir)
        )
    }

    @Test
    fun numberedSeries_isRangedByNumberNotByName() {
        val dir = temp.newFolder("unpadded")
        listOf(9, 10, 100, 11, 12).forEach { file(dir, "part$it.bin", 1) }

        assertEquals(
            "  - 5 files, 5 bytes, part9.bin .. part100.bin, modified 2026-12-06 23:18:44 .. 2026-12-06 23:18:44",
            listing(dir).single()
        )
    }

    @Test
    fun fewNumberedFiles_andOtherFiles_stayListedSortedByName() {
        val dir = temp.newFolder("files")
        file(dir, "wallet-protobuf", 186901)
        file(dir, "segment_000002.dat", 7)
        file(dir, "segment_000001.dat", 7)
        file(dir, "key-backup-protobuf", 15334)
        // Rolled logs carry more than one number, so they are never a series.
        (1..6).forEach { file(dir, "wallet.0.2026-12-0$it.log.gz", it) }

        assertEquals(
            listOf(
                "  - 2026-12-06 23:18:44    15334  key-backup-protobuf",
                "  - 2026-12-06 23:18:44        7  segment_000001.dat",
                "  - 2026-12-06 23:18:44        7  segment_000002.dat",
                "  - 2026-12-06 23:18:44   186901  wallet-protobuf",
                "  - 2026-12-06 23:18:44        1  wallet.0.2026-12-01.log.gz",
                "  - 2026-12-06 23:18:44        2  wallet.0.2026-12-02.log.gz",
                "  - 2026-12-06 23:18:44        3  wallet.0.2026-12-03.log.gz",
                "  - 2026-12-06 23:18:44        4  wallet.0.2026-12-04.log.gz",
                "  - 2026-12-06 23:18:44        5  wallet.0.2026-12-05.log.gz",
                "  - 2026-12-06 23:18:44        6  wallet.0.2026-12-06.log.gz"
            ),
            listing(dir)
        )
    }

    @Test
    fun series_areSummarizedBesideListedFilesAndSubdirectories() {
        val network = temp.newFolder("mainnet")
        val blocks = File(network, "blocks").apply { mkdir() }
        (1..8).forEach { file(blocks, "segment_00000$it.dat", 10) }
        val metadata = File(network, "metadata").apply { mkdir() }
        file(metadata, "best_chainlock.dat", 311)
        file(network, "version.json", 18)

        val lines = listing(network)

        assertEquals(5, lines.size)
        assertTrue(lines[0].endsWith("  blocks"))
        assertEquals(
            "  -   - 8 files, 80 bytes, segment_000001.dat .. segment_000008.dat, " +
                "modified 2026-12-06 23:18:44 .. 2026-12-06 23:18:44",
            lines[1]
        )
        assertTrue(lines[2].endsWith("  metadata"))
        assertEquals("  -   - 2026-12-06 23:18:44      311  best_chainlock.dat", lines[3])
        assertEquals("  - 2026-12-06 23:18:44       18  version.json", lines[4])
    }

    @Test
    fun directoryOfManyUnnumberedFiles_becomesOneLine() {
        val dir = temp.newFolder("cache")
        val count = CrashReporter.MAX_LISTED_FILES + 1
        (0 until count).forEach { file(dir, "entry-${('a' + it / 26)}${('a' + it % 26)}", 2) }

        assertEquals(
            "  - $count files, ${count * 2} bytes, entry-aa .. entry-by, " +
                "modified 2026-12-06 23:18:44 .. 2026-12-06 23:18:44",
            listing(dir).single()
        )
    }

    @Test
    fun directoryAtTheListingLimit_isListedInFull() {
        val dir = temp.newFolder("datastore")
        (0 until CrashReporter.MAX_LISTED_FILES).forEach { file(dir, "entry-${('a' + it / 26)}${('a' + it % 26)}", 2) }

        assertEquals(CrashReporter.MAX_LISTED_FILES, listing(dir).size)
    }
}
