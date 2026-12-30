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

package de.schildbach.wallet.service.platform.sdk

import android.annotation.SuppressLint
import android.content.Context

/**
 * One order's claim on an external address, given to it as its refund address. Several orders can have a
 * claim on the same address (one found again after a restore, or a full window): the address is free only
 * when all of them are [released].
 *
 * @property id names this reservation until its order exists. Null for one rebuilt from an order found
 *   again after a restore.
 * @property orderId the order it belongs to; null until the order exists. It is never guessed: one left
 *   null keeps its address reserved.
 * @property released no refund can come for its order any more. The address stays off the Receive screen
 *   either way.
 */
internal data class RefundReservation(
    val address: String,
    val id: String? = null,
    val orderId: String? = null,
    val released: Boolean = false
)

/** An address of the wallet's BIP-44 external chain, as the SDK's database stores it. */
data class ReceivePoolAddress(val address: String, val index: Int, val isUsed: Boolean)

/** The refund reservations of each SDK wallet, oldest first. Blocking. */
internal interface RefundReservationStore {
    fun load(walletIdHex: String): List<RefundReservation>

    /** False when the reservations could not be written to disk. */
    fun save(walletIdHex: String, reservations: List<RefundReservation>): Boolean

    /** Forgets every wallet's reservations; false when that could not be written to disk. */
    fun clear(): Boolean
}

internal class InMemoryRefundReservationStore : RefundReservationStore {
    private val saved = java.util.concurrent.ConcurrentHashMap<String, List<RefundReservation>>()

    override fun load(walletIdHex: String) = saved[walletIdHex].orEmpty()

    override fun save(walletIdHex: String, reservations: List<RefundReservation>): Boolean {
        saved[walletIdHex] = reservations
        return true
    }

    override fun clear(): Boolean {
        saved.clear()
        return true
    }
}

/** One line per reservation: `address|H or R|reservation id|order id`. */
@SuppressLint("ApplySharedPref") // a reservation is on disk before the order that uses it is sent
internal class PrefsRefundReservationStore(private val context: Context) : RefundReservationStore {
    private val prefs by lazy { context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE) }

    override fun load(walletIdHex: String): List<RefundReservation> =
        prefs.getString(walletIdHex, null).orEmpty().lines().mapNotNull { line ->
            val parts = line.split('|', limit = 4)
            if (parts.size != 4 || parts[0].isEmpty()) return@mapNotNull null
            RefundReservation(parts[0], parts[2].ifEmpty { null }, parts[3].ifEmpty { null }, parts[1] == RELEASED)
        }

    override fun save(walletIdHex: String, reservations: List<RefundReservation>): Boolean =
        prefs.edit().putString(
            walletIdHex,
            reservations.joinToString("\n") {
                "${it.address}|${if (it.released) RELEASED else HELD}|${it.id.orEmpty()}|${it.orderId.orEmpty()}"
            }
        ).commit()

    override fun clear(): Boolean = prefs.edit().clear().commit()

    private companion object {
        const val FILE_NAME = "refund_address_reservations"
        const val HELD = "H"
        const val RELEASED = "R"
    }
}

/**
 * Which external address the Receive screen shows and which one an order gets for its refund.
 *
 * The engine knows only which addresses were PAID, so its next unused address stays the same until a
 * payment lands on it. These rules hand out later addresses of the same chain instead, and never go
 * further than [GAP_LIMIT] unused addresses in a row, so any wallet restored from the same seed still
 * finds a refund.
 */
internal object RefundAddressPolicy {
    /** The BIP-44 gap limit: a restore stops looking after this many unused addresses in a row. */
    const val GAP_LIMIT = 20

    /**
     * The address to show to a payer: [engineNext], or the next unused one that no order has.
     * [engineNext] when every address of the window is reserved: a shared address is still this wallet's,
     * and receiving must not stop over it. Null when [engineNext] is reserved and the pool does not list it.
     */
    fun advertised(
        engineNext: String,
        pool: List<ReceivePoolAddress>,
        reservations: List<RefundReservation>
    ): String? {
        val reserved = reservations.mapTo(HashSet()) { it.address }
        if (engineNext !in reserved) return engineNext
        val window = window(engineNext, pool, GAP_LIMIT) ?: return null
        return window.firstOrNull { it.address !in reserved }?.address ?: engineNext
    }

    /**
     * The refund address of a new order, never the [advertised] one: first an address whose order is
     * done, then one no order had. When the window is full, orders have to share: the one reserved the
     * longest ago, first among those that no known order has. Null when the pool does not list [engineNext].
     */
    fun pick(engineNext: String, pool: List<ReceivePoolAddress>, reservations: List<RefundReservation>): String? {
        val advertised = advertised(engineNext, pool, reservations)
        // one short of the limit, which leaves the last address of it to the Receive screen
        val candidates = window(engineNext, pool, GAP_LIMIT - 1)
            ?.map { it.address }
            ?.filter { it != advertised }
            ?: return null
        val claims = reservations.groupBy { it.address }
        return candidates.firstOrNull { address -> claims[address]?.all { it.released } == true }
            ?: candidates.firstOrNull { it !in claims }
            ?: candidates.minWithOrNull(
                compareBy<String> { address -> claims.getValue(address).any { !it.released && it.orderId != null } }
                    .thenBy { address -> reservations.indexOfLast { it.address == address } }
            )
    }

    /**
     * [reservations] with [reservation] as the newest, without the ones already paid and the released ones
     * of its address. Another order's open claim on the address is kept.
     */
    fun reserve(
        reservation: RefundReservation,
        pool: List<ReceivePoolAddress>,
        reservations: List<RefundReservation>
    ): List<RefundReservation> {
        val used = pool.filter { it.isUsed }.mapTo(HashSet()) { it.address }
        return reservations.filter {
            it.address !in used && !(it.released && it.address == reservation.address)
        } + reservation
    }

    /** The unused addresses from [engineNext] up to [size] past the highest used one, in order. */
    private fun window(engineNext: String, pool: List<ReceivePoolAddress>, size: Int): List<ReceivePoolAddress>? {
        val next = pool.firstOrNull { it.address == engineNext }?.index ?: return null
        val highestUsed = maxOf(next - 1, pool.filter { it.isUsed }.maxOfOrNull { it.index } ?: -1)
        return pool.filter { !it.isUsed && it.index in next..highestUsed + size }.sortedBy { it.index }
    }
}
