/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.service.platform.sdk.isUnknownDateHistoryRow
import de.schildbach.wallet.ui.transactions.TransactionRowView
import org.dash.wallet.common.util.ResourceString
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * A Home history list item: a [TransactionRowView], or a group header — dated
 * ([localDate]) or the trailing "Date unknown" group ([isDateUnknown]).
 */
open class HistoryRowView(
    open val title: ResourceString? = null,
    val localDate: LocalDate? = null,
    val isDateUnknown: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        return other is HistoryRowView && other.title == title && other.localDate == localDate &&
            other.isDateUnknown == isDateUnknown
    }

    override fun hashCode(): Int {
        var result = title?.hashCode() ?: 0
        result = 31 * result + (localDate?.hashCode() ?: 0)
        result = 31 * result + isDateUnknown.hashCode()
        return result
    }
}

/**
 * The group header [row] belongs under: its local date, or the "Date unknown"
 * header for a shielded row without a real time ([isUnknownDateHistoryRow];
 * those sort after every dated row). Two rows share a group exactly when their
 * headers are equal.
 */
fun historyGroupHeaderOf(row: TransactionRowView, zone: ZoneId = ZoneId.systemDefault()): HistoryRowView =
    if (isUnknownDateHistoryRow(row.id, row.time)) {
        HistoryRowView(null, null, isDateUnknown = true)
    } else {
        HistoryRowView(null, Instant.ofEpochMilli(row.time).atZone(zone).toLocalDate())
    }
