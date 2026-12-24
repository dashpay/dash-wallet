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

package de.schildbach.wallet.ui.shielded

import org.bitcoinj.core.Coin
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.money.MonetaryFormat
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.util.toBigDecimal
import org.dash.wallet.common.util.toFormattedString
import org.dash.wallet.common.util.toFormattedStringNoCode
import java.math.BigDecimal
import java.text.NumberFormat
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

/**
 * Shared UI model for the shielded-balances screens (Figma canvas 231:200
 * "Payments"). All screens sit on
 * [de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService] behind
 * the `USE_KOTLIN_SDK_SHIELDED` flag.
 */

/** Direction of the "Internal transfer" flow (Figma 1746:18463 / 1746:18480). */
enum class ShieldedTransferDirection {
    /**
     * Dash Wallet → Shielded balance: spends the L1 balance via an asset
     * lock + Type 18 `ShieldFromAssetLock`
     * ([de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService.shieldFromWallet]).
     */
    ToShielded,

    /** Shielded balance → Dash Wallet (up to ~10 min; Type 19 withdraw to Core). */
    FromShielded
}

/**
 * The write-contract UI states for a shielded spend, mirroring the
 * `SdkWriteResult` partition. [MayHaveGoneThrough] (from
 * `SdkWriteResult.Ambiguous`) is TERMINAL: the transfer may already be on
 * chain, so the UI must never offer a retry from that state.
 */
sealed class ShieldedSubmitState {
    object Idle : ShieldedSubmitState()

    /** Blocking Halo 2 proof + broadcast in flight (~30s, indeterminate). */
    object Proving : ShieldedSubmitState()

    /** `SdkWriteResult.Broadcast` — show success and leave the flow. */
    object Success : ShieldedSubmitState()

    /** `SdkWriteResult.NotBroadcast` — provably nothing was sent; retry is safe. */
    data class NotSent(val reason: String) : ShieldedSubmitState()

    /** `SdkWriteResult.Ambiguous` — terminal "may have gone through, do NOT retry". */
    object MayHaveGoneThrough : ShieldedSubmitState()

    /**
     * Dash Wallet → Shielded only: the L1 asset lock is out (the Dash
     * left the spendable balance) but the shield transition needs an
     * automatic retry (`ShieldFromWalletOutcome.SHIELD_PENDING_RETRY`).
     * TERMINAL like [MayHaveGoneThrough] — the funds are committed, so
     * the UI must never offer a manual "send again".
     */
    object LockedPendingShield : ShieldedSubmitState()

    /**
     * The stall watchdog fired: no terminal result within
     * [de.schildbach.wallet.ui.shielded.ShieldedTransferExecutor.STALL_TIMEOUT_MS]
     * (live incident: a Rust FFI deadlock kept the spend RUNNABLE inside
     * an uncancellable JNI frame for 11+ minutes). Funds-honest — we do
     * NOT know whether anything broadcast — so it is treated as
     * IN-FLIGHT for the no-resubmit rule (`canContinue` stays false; a
     * retry while the wedged call is still alive could double-submit
     * once the wedge clears) and it is sticky like [MayHaveGoneThrough]:
     * a fresh screen visit keeps it. [acknowledged] only hides the
     * on-screen overlay; the state itself is superseded only by a REAL
     * terminal outcome (the wedged call eventually returning) or a
     * process restart.
     */
    data class Stalled(val acknowledged: Boolean = false) : ShieldedSubmitState()
}

/** Platform credits per duff (1 DASH = 1e8 duffs = 1e11 credits). */
private const val CREDITS_PER_DUFF = 1_000L

/**
 * The amount in Platform credits, formatted with grouping separators, e.g. "100,000,000,000".
 * No overflow: max money (2.1e15 duffs) × 1000 stays well below Long.MAX_VALUE.
 */
fun Dash.toCreditsString(): String =
    NumberFormat.getIntegerInstance().format(duffs * CREDITS_PER_DUFF)

/**
 * Compact credits amount with a magnitude suffix, e.g. `115.5B` — used on the
 * More-screen "Shielded" balance card (Figma 1693:15853 shows "115.5ᴮ C").
 * One decimal, trailing ".0" trimmed.
 */
fun Dash.toCompactCreditsString(): String {
    val credits = duffs * CREDITS_PER_DUFF
    val (divisor, suffix) = when {
        credits >= 1_000_000_000_000L -> 1_000_000_000_000L to "T"
        credits >= 1_000_000_000L -> 1_000_000_000L to "B"
        credits >= 1_000_000L -> 1_000_000L to "M"
        credits >= 1_000L -> 1_000L to "K"
        else -> 1L to ""
    }
    val scaled = credits.toDouble() / divisor
    val text = String.format(java.util.Locale.US, "%.1f", scaled).removeSuffix(".0")
    return "$text$suffix"
}

private val DASH_FORMAT: MonetaryFormat = MonetaryFormat.BTC
    .minDecimals(2)
    .repeatOptionalDecimals(1, 6)
    .noCode()

/** "3.00"-style Dash string (min 2, max 8 decimals), matching the designs. */
fun Dash.toDisplayString(): String = DASH_FORMAT.format(Coin.valueOf(duffs)).toString()

/** Plain decimal string with trailing zeros trimmed — used to seed the keypad text. */
fun Dash.toKeypadString(): String {
    if (isZero) return "0"
    return toBigDecimal().stripTrailingZeros().toPlainString()
}

/** Parses keypad text as a Dash amount; null when unparseable or negative. */
fun parseDashOrNull(text: String): Dash? = try {
    val value = Dash.parse(text.ifBlank { "0" }.trimEnd('.'))
    if (value.isNegative) null else value
} catch (e: Exception) {
    null
}

/** Parses keypad text as a plain decimal; null when unparseable or negative. */
fun parseDecimalOrNull(text: String): BigDecimal? = try {
    val value = BigDecimal(text.ifBlank { "0" }.trimEnd('.'))
    if (value.signum() < 0) null else value
} catch (e: Exception) {
    null
}

/**
 * Dash → fiat at [rate] (fiat value of 1 DASH); null when no rate or one that is not
 * positive (no usable rate), or when the fiat value is more than a `Long` of fiat units holds (a
 * huge amount): never a crash.
 */
fun Dash.toFiatAt(rate: Fiat?): Fiat? = rate?.takeIf { it.isPositive }?.let {
    try {
        org.bitcoinj.utils.ExchangeRate(Coin.COIN, it.toDashjFiat()).coinToFiat(Coin.valueOf(duffs)).toNeutralFiat()
    } catch (e: ArithmeticException) {
        null
    }
}

/**
 * Fiat → Dash at [rate] (fiat value of 1 DASH); null when no rate or one that is not
 * positive (no usable rate), when [rate] is of another currency (a rate not yet updated after the
 * currency changed), or when the amount is more Dash than a `Long` of duffs holds (a huge typed
 * fiat amount): never a crash.
 */
fun Fiat.toDashAt(rate: Fiat?): Dash? = rate?.takeIf { it.isPositive }?.let {
    try {
        Dash(org.bitcoinj.utils.ExchangeRate(Coin.COIN, it.toDashjFiat()).fiatToCoin(this.toDashjFiat()).value)
    } catch (e: ArithmeticException) {
        null
    } catch (e: IllegalArgumentException) {
        // ExchangeRate.fiatToCoin refuses a fiat in another currency than the rate's.
        null
    }
}

/**
 * Typed fiat [text] in [fiatCode] as Dash at [rate]: null when it does not parse, without a
 * rate, or when it is not a whole number of fiat units or more than a `Long` holds (in fiat
 * units or in duffs). Exact: a huge amount is never wrapped into another one.
 */
internal fun fiatTextToDashOrNull(text: String, fiatCode: String, rate: Fiat?): Dash? {
    val value = parseDecimalOrNull(text) ?: return null
    val units = try {
        // BigDecimal's own: BigInteger.longValueExact is missing before Android 12 (API 31).
        value.scaleByPowerOfTen(Fiat.SMALLEST_UNIT_EXPONENT).longValueExact()
    } catch (e: ArithmeticException) {
        return null
    }
    return Fiat.valueOf(fiatCode, units).toDashAt(rate)
}

/**
 * Whether fiat [text], shown in [fiatCode], can stand for this exact (Max or pinned) amount at
 * [rate]: false when the amount has no fiat value there, or [rate] is of another currency (the
 * currency just changed). Without a rate [text] is still its rendering at the last one, unless it
 * is zero (nothing could be rendered, or the currency changed since) or its currency
 * is not read yet (it would show as DASH).
 */
internal fun Dash.isShownAsFiat(text: String, fiatCode: String?, rate: Fiat?): Boolean =
    if (rate != null) {
        toFiatAt(rate)?.currencyCode == fiatCode
    } else {
        fiatCode != null && (parseDecimalOrNull(text)?.signum() ?: 0) > 0
    }

/** "$50.00"-style formatted fiat string. */
fun Fiat.toDisplay(): String = toFormattedString()

/**
 * "50.00"-style formatted fiat string, two decimals and no currency symbol — for the
 * amount-entry secondary line, which renders its own currency symbol separately.
 */
fun Fiat.toDisplayNoCode(): String = toFormattedStringNoCode()

private val FIAT_KEYPAD_TWO_DECIMALS_FORMAT: MonetaryFormat =
    MonetaryFormat().minDecimals(2).optionalDecimals().noCode()

/**
 * "300.03"-style fiat string, two decimals, with the same locale-neutral `.` separator as
 * [Dash.toKeypadString] (this format never calls `.withLocale()`, unlike [toDisplayNoCode]) — for
 * the EDITABLE keypad field (Max tap and currency toggle), which must stay parseable by
 * [parseDecimalOrNull]/[processAmountKeyInput] on a comma-decimal device locale, and must match the
 * keypad's own two-decimal fiat precision so the resulting text is immediately editable.
 */
fun Fiat.toKeypadStringTwoDecimals(): String {
    if (isZero) return "0"
    return FIAT_KEYPAD_TWO_DECIMALS_FORMAT.format(this).toString()
}

/** Ellipsized middle of a long address for one-line display. */
fun String.ellipsizeAddress(head: Int = 10, tail: Int = 6): String =
    if (length <= head + tail + 1) this else "${take(head)}…${takeLast(tail)}"
