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

import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressFormatException
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.AddressUtils
import org.dash.wallet.common.payments.parsers.Base58
import org.dash.wallet.common.payments.parsers.PaymentURI

// Pure, host-testable model of the Advanced-mode "External Send" (MO-1121):
// which balance pays, what the typed destination is, and which pairs the
// wallet supports. No native, no Android, no I/O.

/**
 * The user's own balances. An Advanced-mode send can be paid from the first four;
 * [IDENTITY_SHIELDED] (MO-1269), the shielded account of the user's identity where payments to
 * their username land, is offered by the internal transfer only ([pickerBalances]): the
 * External Send neither lists it nor sends from it ([externalSendSupport]), and no external
 * destination is of its kind ([balanceKindOf]).
 */
enum class SendBalance { CORE, SHIELDED, PLATFORM, IDENTITY, IDENTITY_SHIELDED }

/** Whether [balance] is a shielded (Orchard) balance: the wallet's Shielded or Identity Shielded. */
fun isShieldedBalance(balance: SendBalance): Boolean =
    balance == SendBalance.SHIELDED || balance == SendBalance.IDENTITY_SHIELDED

/**
 * A fully validated external destination. [display] is the canonical form to show
 * the user; [toString] is redacted (addresses and identity ids are never logged).
 */
sealed class SendDestination {
    abstract val display: String

    /** A Core L1 base58 address of the wallet's network (P2PKH or P2SH). */
    data class Core(val address: String) : SendDestination() {
        override val display: String get() = address
        override fun toString(): String = "Core(<redacted>)"
    }

    /** A bech32m Orchard address (`dash1z…` / `tdash1z…`), lowercase. */
    data class Shielded(val address: String) : SendDestination() {
        override val display: String get() = address
        override fun toString(): String = "Shielded(<redacted>)"
    }

    /** A bech32m DIP-18 Platform address (`dash1k…` P2PKH / `dash1s…` P2SH, `tdash1…` off mainnet), lowercase. */
    data class Platform(val address: String) : SendDestination() {
        override val display: String get() = address
        override fun toString(): String = "Platform(<redacted>)"
    }

    /** An identity id: base58 of exactly 32 bytes. */
    data class Identity(val identityIdBase58: String) : SendDestination() {
        override val display: String get() = identityIdBase58
        override fun toString(): String = "Identity(<redacted>)"
    }
}

/** The kind of balance [destination] is paid into: what keys its fee, Max, icon and name. */
fun balanceKindOf(destination: SendDestination): SendBalance = when (destination) {
    is SendDestination.Core -> SendBalance.CORE
    is SendDestination.Shielded -> SendBalance.SHIELDED
    is SendDestination.Platform -> SendBalance.PLATFORM
    is SendDestination.Identity -> SendBalance.IDENTITY
}

/**
 * Whether the payments screens offer [balance] in the given mode. Advanced mode offers every
 * balance; Basic mode (Advanced mode off, or the setting not read yet) offers Core and
 * Shielded only: Platform addresses and identities are Advanced-mode features, so Basic mode
 * neither shows their addresses nor sends from or to them. Shared by Receive, the External
 * Send and the internal transfer.
 */
fun balanceAllowedInMode(balance: SendBalance, advancedMode: Boolean): Boolean =
    advancedMode || balance == SendBalance.CORE || isShieldedBalance(balance)

/**
 * The balances a source / From / To picker lists, in order: Identity only for a user known to
 * have an identity ([hasIdentity] true; unknown hides it), and only the balances
 * [advancedMode] allows ([balanceAllowedInMode]). Shielded is always listed (it shows disabled
 * when the feature is off). Shared by the External Send and the internal transfer. Identity
 * Shielded is listed only with [includeIdentityShielded] (the internal transfer, MO-1269) and,
 * like Identity, only for a user known to have an identity; it shows disabled while the
 * shielded feature is off.
 */
fun pickerBalances(
    hasIdentity: Boolean?,
    advancedMode: Boolean,
    includeIdentityShielded: Boolean = false
): List<SendBalance> =
    SendBalance.entries.filter {
        when (it) {
            SendBalance.IDENTITY -> hasIdentity == true
            SendBalance.IDENTITY_SHIELDED -> includeIdentityShielded && hasIdentity == true
            else -> true
        } && balanceAllowedInMode(it, advancedMode)
    }

/**
 * The source the External Send picks until the user picks one: the balance of the
 * destination's own kind ([destinationKind]: Core pays Core, Shielded pays Shielded, Platform
 * pays Platform, Identity pays an identity) when [ownKindFunded] (that balance, less the pair's
 * fee reserve if it keeps one ([afterOwnKindFeeReserve]), is known, above zero and covers the
 * amount asked), [sources] lists it and [isSupported] says the pair is supported; otherwise the
 * first supported source in [sources] order; otherwise the first source.
 */
fun defaultSendSource(
    sources: List<SendBalance>,
    destinationKind: SendBalance,
    ownKindFunded: Boolean,
    isSupported: (SendBalance) -> Boolean
): SendBalance =
    sources.firstOrNull { it == destinationKind && ownKindFunded && isSupported(it) }
        ?: sources.firstOrNull(isSupported)
        ?: sources.first()

/** Whether a send from [source] into a [destinationKind] balance involves a ~30 s shielded proof. */
fun hasShieldedLeg(source: SendBalance, destinationKind: SendBalance): Boolean =
    isShieldedBalance(source) || isShieldedBalance(destinationKind)

/** The result of [detectSendDestination]. */
sealed class DestinationParse {
    /**
     * A destination of the wallet's network. [amount] is set only for a `dash:` payment
     * URI that carried a positive one (any destination type, see [detectSendDestination]).
     */
    data class Valid(val destination: SendDestination, val amount: Dash? = null) : DestinationParse() {
        override fun toString(): String = "Valid($destination, amount=${if (amount == null) "none" else "<redacted>"})"
    }

    /** Blank input. */
    object Empty : DestinationParse()

    /** A well-formed address of another Dash network (mainnet vs testnet/devnet). */
    object WrongNetwork : DestinationParse()

    /** Anything else: bad checksum, unknown type, wrong length, a BIP70 `r=` link, … */
    object Invalid : DestinationParse()
}

/** DIP-18 bech32m type byte of a P2PKH Platform address (rs-dpp `PlatformAddress::P2PKH_TYPE`). */
internal const val PLATFORM_P2PKH_TYPE_BYTE = 0xb0

/** DIP-18 bech32m type byte of a P2SH Platform address (rs-dpp `PlatformAddress::P2SH_TYPE`). */
internal const val PLATFORM_P2SH_TYPE_BYTE = 0x80

/** DIP-18 bech32m type byte of an Orchard address. */
private const val ORCHARD_ADDRESS_TYPE_BYTE = 0x10

/** Orchard raw address length: 11-byte diversifier + 32-byte pk_d. */
private const val ORCHARD_RAW_LENGTH = 43

/** Platform address hash length (hash160). */
private const val PLATFORM_HASH_LENGTH = 20

/** Identity ids are 32 bytes. */
internal const val IDENTITY_ID_LENGTH = 32

/**
 * The longest base58 string of 32 bytes (an identity id): ceil(32 * log(256) / log(58)) = 44.
 * Checked BEFORE decoding: base58 decoding is quadratic in the input length and only
 * checks the decoded size afterwards, so a pasted megabyte would freeze the UI thread.
 */
internal const val MAX_IDENTITY_ID_BASE58_LENGTH = 44

/**
 * The longest base58check Core address (1 version + 20 hash160 + 4 checksum = 25 bytes):
 * ceil(25 * log(256) / log(58)) = 35. Checked before decoding, as above.
 */
private const val MAX_CORE_ADDRESS_BASE58_LENGTH = 35

private const val MAINNET_HRP = "dash"
private const val TESTNET_HRP = "tdash"

/** DIP-18 HRP of [network]: `dash` on mainnet, `tdash` everywhere else. */
internal fun platformHrp(network: AddressNetwork): String =
    if (network.id == AddressNetwork.ID_MAINNET) MAINNET_HRP else TESTNET_HRP

/**
 * A Platform address decoded to the SDK's storage shape: [addressType] 0 = P2PKH,
 * 1 = P2SH (the `FundingInput` / `CreditOutput` convention), [hash] its 20-byte hash.
 */
class PlatformAddressBytes(val addressType: Int, val hash: ByteArray) {
    override fun toString(): String = "PlatformAddressBytes(type=$addressType, <redacted>)"
}

/**
 * Decode a bech32m Platform address of [network], or null when it is not one (bad
 * checksum, other HRP, wrong length, unknown type byte).
 */
internal fun decodePlatformAddress(address: String, network: AddressNetwork): PlatformAddressBytes? {
    val decoded = Bech32m.decode(address.trim()) ?: return null
    if (decoded.hrp != platformHrp(network)) return null
    val data = decoded.data
    if (data.size != 1 + PLATFORM_HASH_LENGTH) return null
    val type = when (data[0].toInt() and 0xff) {
        PLATFORM_P2PKH_TYPE_BYTE -> 0
        PLATFORM_P2SH_TYPE_BYTE -> 1
        else -> return null
    }
    return PlatformAddressBytes(type, data.copyOfRange(1, data.size))
}

/**
 * Whether [address] is a well-formed P2PKH Platform address (type byte
 * [PLATFORM_P2PKH_TYPE_BYTE], 20-byte hash) of either Dash HRP. False for P2SH and for
 * anything that is not a Platform address. The network is checked separately.
 */
internal fun isP2pkhPlatformAddress(address: String): Boolean {
    val decoded = Bech32m.decode(address.trim()) ?: return false
    if (decoded.hrp != MAINNET_HRP && decoded.hrp != TESTNET_HRP) return false
    val data = decoded.data
    return data.size == 1 + PLATFORM_HASH_LENGTH && (data[0].toInt() and 0xff) == PLATFORM_P2PKH_TYPE_BYTE
}

/** The 32 bytes of a base58 identity id, or null when [identityIdBase58] is not one. */
internal fun decodeIdentityId(identityIdBase58: String): ByteArray? {
    val trimmed = identityIdBase58.trim()
    if (trimmed.isEmpty() || trimmed.length > MAX_IDENTITY_ID_BASE58_LENGTH) return null
    val bytes = try {
        Base58.decode(trimmed)
    } catch (e: AddressFormatException) {
        return null
    }
    return bytes.takeIf { it.size == IDENTITY_ID_LENGTH }
}

private val DASH_NETWORKS = listOf(AddressNetwork.DASH_MAINNET, AddressNetwork.DASH_TESTNET)

/**
 * Classify what the user typed or scanned as an external send destination of
 * [network]. The WHOLE input is checked: the Core base58check checksum and version
 * byte; the bech32m checksum, HRP (= network), payload length and type byte for
 * Platform/Shielded; the decoded length (32) for an identity id. Leading and trailing
 * whitespace is ignored; bech32m must be all-lowercase or all-uppercase (BIP-350) and
 * is returned lowercase.
 *
 * A `dash:` payment URI resolves to its destination plus its optional amount: a Core
 * address through the shared [PaymentURI] parser; a Shielded, Platform or identity path
 * (what Advanced Receive's amount requests produce,
 * `ReceiveViewModel.amountRequestPayload`) through [detectNonCoreDashUri]. A URI that
 * carries a BIP70 payment request (`r=`) is [DestinationParse.Invalid] here: the
 * merchant's invoice flow owns it, and paying the fallback address would bypass the
 * invoice. So is a Core URI that carries what only the older Send screen honours
 * ([legacyFlowOwns]): a Bluetooth address (`bt`). Paying the bare address here would drop it.
 * A `label` or `message` is not one: that screen never saved either where the user sees it
 * (the label reached only the outgoing request, not the transaction's memo), so such a link is
 * paid here with its address and amount. A DashPay user (`user=`, what this
 * wallet's own Core receive QR carries) is a destination here: External Send resolves the user
 * ([coreUriUsername], `ContactPayeeLookup`) and pays a contact at their contact address.
 *
 * Pure and total: it never throws, whatever the input (anything unexpected is
 * [DestinationParse.Invalid]).
 */
fun detectSendDestination(input: String, network: AddressNetwork): DestinationParse = try {
    detectSendDestinationOrThrow(input, network)
} catch (e: Exception) {
    // A decoder bug on hostile input (scanned, typed or on the clipboard) must never
    // crash the screen; the input is simply not a destination.
    DestinationParse.Invalid
}

private fun detectSendDestinationOrThrow(input: String, network: AddressNetwork): DestinationParse {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return DestinationParse.Empty

    if (trimmed.startsWith("${AddressNetwork.DASH_SCHEME}:", ignoreCase = true)) {
        return detectDashUri(trimmed, network)
    }
    return detectPlainDestination(trimmed, network)
}

/** A bare (non-URI) destination: Core, then bech32m Platform/Orchard, then an identity id. */
private fun detectPlainDestination(input: String, network: AddressNetwork): DestinationParse {
    detectCoreAddress(input, network)?.let { return it }
    detectBech32mAddress(input, network)?.let { return it }
    decodeIdentityId(input)?.let {
        return DestinationParse.Valid(SendDestination.Identity(input))
    }
    return DestinationParse.Invalid
}

/** A base58check Core address: Valid / WrongNetwork, or null when the input is not one at all. */
private fun detectCoreAddress(input: String, network: AddressNetwork): DestinationParse? {
    // Too long to be one: never hand it to the quadratic base58 decoder.
    if (input.length > MAX_CORE_ADDRESS_BASE58_LENGTH) return null
    val decoded = try {
        AddressUtils.decode(input)
    } catch (e: AddressFormatException) {
        return null
    }
    if (network.acceptsVersion(decoded.version)) {
        return DestinationParse.Valid(SendDestination.Core(input))
    }
    // A valid base58check hash160 of ANOTHER Dash network is a wrong-network address;
    // any other version byte (a Bitcoin address, say) is simply invalid.
    return if (DASH_NETWORKS.any { it.acceptsVersion(decoded.version) }) {
        DestinationParse.WrongNetwork
    } else {
        DestinationParse.Invalid
    }
}

/** A bech32m Platform or Orchard address: Valid / WrongNetwork / Invalid, or null when not bech32m. */
private fun detectBech32mAddress(input: String, network: AddressNetwork): DestinationParse? {
    val decoded = Bech32m.decode(input) ?: return null
    if (decoded.hrp != MAINNET_HRP && decoded.hrp != TESTNET_HRP) return DestinationParse.Invalid
    val data = decoded.data
    if (data.isEmpty()) return DestinationParse.Invalid
    val type = data[0].toInt() and 0xff
    val kindIsShielded = when {
        type == ORCHARD_ADDRESS_TYPE_BYTE && data.size == 1 + ORCHARD_RAW_LENGTH -> true
        (type == PLATFORM_P2PKH_TYPE_BYTE || type == PLATFORM_P2SH_TYPE_BYTE) &&
            data.size == 1 + PLATFORM_HASH_LENGTH -> false
        else -> return DestinationParse.Invalid
    }
    if (decoded.hrp != platformHrp(network)) return DestinationParse.WrongNetwork
    val canonical = input.lowercase()
    return DestinationParse.Valid(
        if (kindIsShielded) SendDestination.Shielded(canonical) else SendDestination.Platform(canonical)
    )
}

private fun detectDashUri(input: String, network: AddressNetwork): DestinationParse {
    val body = input.substring(AddressNetwork.DASH_SCHEME.length + 1)
    val path = body.substringBefore('?')
    // A Core address (or no address at all) keeps the shared PaymentURI parser, unchanged; it
    // reads `dash://<address>` too, so the optional `//` is not part of the Core address.
    val corePath = path.removePrefix("//")
    if (corePath.isEmpty() || detectCoreAddress(corePath, network) != null) {
        return detectCoreDashUri(input, network)
    }
    val query = if ('?' in body) body.substringAfter('?') else ""
    return detectNonCoreDashUri(path, query, network)
}

/**
 * `dash:<shielded|platform|identity>[?amount=<DASH>]`. The query is read strictly (BIP21
 * rules): a BIP70 `r` or any unknown required (`req-…`) parameter is
 * [DestinationParse.Invalid], as is a repeated or malformed `amount`; other optional
 * parameters (label, message, …) are ignored.
 */
private fun detectNonCoreDashUri(path: String, query: String, network: AddressNetwork): DestinationParse {
    var amount: Dash? = null
    var amountSeen = false
    for (param in query.split('&')) {
        if (param.isEmpty()) continue
        val key = param.substringBefore('=')
        val value = param.substringAfter('=', missingDelimiterValue = "")
        when {
            key == "amount" -> {
                if (amountSeen) return DestinationParse.Invalid
                amountSeen = true
                val duffs = parseUriAmountDuffs(value, network) ?: return DestinationParse.Invalid
                amount = Dash(duffs).takeIf { it.isPositive }
            }
            key == "r" || key.startsWith("req-") -> return DestinationParse.Invalid
            else -> Unit
        }
    }
    return when (val destination = detectPlainDestination(path, network)) {
        is DestinationParse.Valid -> DestinationParse.Valid(destination.destination, amount)
        DestinationParse.WrongNetwork -> DestinationParse.WrongNetwork
        DestinationParse.Empty, DestinationParse.Invalid -> DestinationParse.Invalid
    }
}

private val URI_AMOUNT = Regex("^[0-9]{1,8}(\\.[0-9]{1,8})?$")

/** A BIP21 `amount` (decimal DASH, at most 8 places, at most [AddressNetwork.maxMoney]) in duffs, or null. */
private fun parseUriAmountDuffs(value: String, network: AddressNetwork): Long? {
    if (!URI_AMOUNT.matches(value)) return null
    val duffs = java.math.BigDecimal(value).movePointRight(8).longValueExact()
    return duffs.takeIf { it <= network.maxMoney }
}

/**
 * Whether [input] is a payment request that the older Send screen (DashPaymentIntentParser →
 * SendCoins) owns and [detectSendDestination] therefore refuses: an AnyPay `pay:` link, a
 * serialized `DASH:-` request, a `dash:` URI with a BIP70 `r=`, or a Core `dash:` URI of
 * [network] that [legacyFlowOwns] (a Bluetooth address). Typed,
 * pasted or scanned, it is paid there, as the older "Send to address" screen did. Pure and total.
 */
fun isLegacyPaymentRequest(input: String, network: AddressNetwork): Boolean = try {
    val trimmed = input.trim()
    when {
        trimmed.startsWith("$ANYPAY_SCHEME:", ignoreCase = true) -> true
        trimmed.startsWith("${AddressNetwork.DASH_SCHEME.uppercase()}:-") -> true
        trimmed.startsWith("${AddressNetwork.DASH_SCHEME}:", ignoreCase = true) &&
            !uriAddressFitsCore(trimmed) -> false
        trimmed.startsWith("${AddressNetwork.DASH_SCHEME}:", ignoreCase = true) -> {
            val uri = PaymentURI(null, trimmed)
            uri.paymentRequestUrl != null ||
                (uri.address?.let { detectCoreAddress(it, network) } is DestinationParse.Valid && legacyFlowOwns(uri))
        }
        else -> false
    }
} catch (e: Exception) {
    // Unparseable: not a request, and the address page says it is invalid.
    false
}

/** `org.dash.wallet.common.util.Constants.ANYPAY_SCHEME`, kept here so this model stays pure. */
private const val ANYPAY_SCHEME = "pay"

/**
 * Whether a Core `dash:` URI carries what the older Send screen (`PaymentIntent.fromPaymentUri`
 * → SendCoins) honours and the external send cannot: a Bluetooth address (`bt`). A `label` is
 * not one (that screen never kept it as the transaction's memo), nor is a DashPay user (`user`):
 * see [coreUriUsername].
 */
private fun legacyFlowOwns(uri: PaymentURI): Boolean =
    uri.getParameterByName(BLUETOOTH_MAC_URI_PARAM) != null

/**
 * The DashPay username (`user=`) a `dash:` URI to a Core address of [network] names, or null:
 * for any other input, including a Shielded, Platform or identity link (their `user=` is never
 * read). External Send pays a Core link naming a user who has sent this wallet a contact
 * request at that contact's DIP-15 contact address (`ContactPayeeLookup`), and any other at the
 * link's address. Pure and total.
 */
fun coreUriUsername(input: String, network: AddressNetwork): String? = try {
    val trimmed = input.trim()
    if (!trimmed.startsWith("${AddressNetwork.DASH_SCHEME}:", ignoreCase = true)) {
        null
    } else if (!uriAddressFitsCore(trimmed)) {
        null
    } else {
        val uri = PaymentURI(null, trimmed)
        val address = uri.address
        if (address != null && detectCoreAddress(address, network) is DestinationParse.Valid) {
            uri.user?.takeIf { it.isNotBlank() }
        } else {
            null
        }
    }
} catch (e: Exception) {
    null
}

/** `org.dash.wallet.common.util.Bluetooth.MAC_URI_PARAM`, which this pure model cannot reach (Android). */
private const val BLUETOOTH_MAC_URI_PARAM = "bt"

/**
 * Whether the address part of a `dash:` URI (in either form [PaymentURI] reads: `dash:<address>?…`
 * or `dash://<address>?…`) is empty or no longer than a Core address. [PaymentURI] Base58-decodes
 * that part before anything bounds it, and decoding is quadratic in its length, so an oversized
 * pasted or prefilled link is refused here, before the parser runs. An addressless invoice
 * (`dash:?r=…`) and its query, however long, are unaffected.
 */
private fun uriAddressFitsCore(uri: String): Boolean {
    val body = uri.substring(AddressNetwork.DASH_SCHEME.length + 1).removePrefix("//")
    return body.substringBefore('?').length <= MAX_CORE_ADDRESS_BASE58_LENGTH
}

private fun detectCoreDashUri(input: String, network: AddressNetwork): DestinationParse {
    // Parsed without a network expectation, so a wrong-network address is reported
    // as such instead of as a generic parse failure.
    if (!uriAddressFitsCore(input)) return DestinationParse.Invalid
    val uri = try {
        PaymentURI(null, input)
    } catch (e: PaymentURI.ParseException) {
        return DestinationParse.Invalid
    }
    if (uri.paymentRequestUrl != null) return DestinationParse.Invalid
    // The older Send screen owns it, as the invoice flow owns `r=` above.
    if (legacyFlowOwns(uri)) return DestinationParse.Invalid
    val address = uri.address ?: return DestinationParse.Invalid
    return when (val core = detectCoreAddress(address, network)) {
        is DestinationParse.Valid -> {
            val amount = uri.amount?.let { Dash(it.value) }?.takeIf { it.isPositive }
            DestinationParse.Valid(core.destination, amount)
        }
        null -> DestinationParse.Invalid
        else -> core
    }
}

/**
 * The fee reserve, in credits, a Platform → Platform payment keeps out of its balance
 * ([afterOwnKindFeeReserve]): 0.001 DASH, the iOS wallet's conservative maximum of an
 * address-to-address transfer. Rust meters the real fee at execution and the SDK offers no
 * preflight for the pair.
 */
internal const val PLATFORM_TO_PLATFORM_FEE_RESERVE_CREDITS = 100_000_000L

/**
 * The fee reserve, in credits, an Identity → Identity credit transfer keeps out of its balance
 * ([afterOwnKindFeeReserve]). DPP's `credit_transfer` minimum fee (100 000 credits,
 * `STATE_TRANSITION_MIN_FEES_VERSION1`) is no bound on the metered processing and storage cost,
 * which the wallet cannot compute, and the SDK offers no preflight for the pair; so the reserve
 * errs high, at 0.001 DASH (a thousand times that minimum). It only lowers what may be sent.
 */
internal const val IDENTITY_TO_IDENTITY_FEE_RESERVE_CREDITS = 100_000_000L

/**
 * What a payment of the destination's own kind can send out of [balance] when the pair has no
 * pre-send Max ([ExternalSendService.maxSendable] is null) yet charges its fee on top of the
 * amount, so a balance that only equals the amount cannot pay it: Platform → Platform
 * ([PLATFORM_TO_PLATFORM_FEE_RESERVE_CREDITS]) and Identity → Identity
 * ([IDENTITY_TO_IDENTITY_FEE_RESERVE_CREDITS]). The amount page bounds the amount by it and
 * judges the own kind by it when picking the default source. Null for any other pair or an
 * unknown balance; never below zero. Pure.
 */
internal fun afterOwnKindFeeReserve(source: SendBalance, destinationKind: SendBalance, balance: Dash?): Dash? {
    if (balance == null || source != destinationKind) return null
    val reserveCredits = when (source) {
        SendBalance.PLATFORM -> PLATFORM_TO_PLATFORM_FEE_RESERVE_CREDITS
        SendBalance.IDENTITY -> IDENTITY_TO_IDENTITY_FEE_RESERVE_CREDITS
        SendBalance.CORE, SendBalance.SHIELDED, SendBalance.IDENTITY_SHIELDED -> return null
    }
    return Dash((balance.duffs - ceilCreditsToDuffs(reserveCredits)).coerceAtLeast(0))
}

/**
 * Whether [ExternalSendService.maxSendable] of the pair is the largest amount its send
 * accepts, so the amount page must be bounded by it and never by the raw balance (unknown
 * blocks Continue). Platform → Core and Platform → Identity: the first-sorting input keeps a
 * fee reserve (about 0.004 DASH), far more than the fee finally charged, so the balance
 * overstates what can be sent.
 */
fun maxBoundsAmount(source: SendBalance, destinationKind: SendBalance): Boolean =
    source == SendBalance.PLATFORM && (destinationKind == SendBalance.CORE || destinationKind == SendBalance.IDENTITY)

/**
 * The least amount (as confirmed: what the recipient is sent, a Max included) a send from
 * [source] to [destinationKind] accepts, built only from the protocol minimums
 * [ExternalSendService.send] enforces. Null when the pair has no such minimum, or when it cannot
 * be known (below). The amount pages block Continue below it, and the send refuses it before
 * anything is selected or signed.
 *
 * - Core, Platform or Identity → Platform: [PLATFORM_MIN_OUTPUT_CREDITS] (500 duffs). DPP's
 *   `min_output_amount` bounds every explicit Platform-address output: the asset-lock funding
 *   (Core), the address funds transfer (Platform) and the identity credit transfer to addresses
 *   (Identity). Shielded or Identity Shielded → Platform (the unshield) has no output minimum
 *   in DPP.
 * - Shielded, Identity Shielded, Platform or Identity → Core (a withdrawal): the gross withdrawal must reach
 *   [platformMinWithdrawalCredits] ([coreWithdrawalCreditsOrNull]). Every amount, a Max
 *   included, has [withdrawalCoreFeeCredits] withdrawn on top, so it needs 1 000 duffs. Both
 *   figures come from the SDK's Core fee rate ([WithdrawalCoreFeeRate]): while it is unreadable
 *   the minimum is unknown (null; never thrown from a UI getter). The fee and Max of those
 *   pairs are unknown then too, and the send refuses them (NotSent), so nothing is sent below
 *   a minimum the page could not show.
 * - Platform → Identity: DPP's [PLATFORM_MIN_IDENTITY_FUNDING_CREDITS] (200 duffs).
 * - Every other pair: null. Core → Core is no withdrawal; its dust limit
 *   ([CORE_PAYMENT_DUST_LIMIT_DUFFS]) is applied to a Max by the Max computation, and the Core
 *   top-up minimum ([CORE_MIN_IDENTITY_TOP_UP_DUFFS]) gates only a new lock, not a resumed one,
 *   so the amount pages add it per destination ([coreTopUpMinimumAmount]).
 */
internal fun minimumSendAmount(source: SendBalance, destinationKind: SendBalance): Dash? {
    val credits = when (destinationKind) {
        SendBalance.PLATFORM -> PLATFORM_MIN_OUTPUT_CREDITS.takeIf { !isShieldedBalance(source) }
        SendBalance.CORE -> if (source == SendBalance.CORE || WithdrawalCoreFeeRate.duffsPerByteOrNull() == null) {
            null
        } else {
            // The rate was read above: these reads return the cached rate and cannot throw.
            platformMinWithdrawalCredits() - withdrawalCoreFeeCredits()
        }
        SendBalance.IDENTITY -> PLATFORM_MIN_IDENTITY_FUNDING_CREDITS.takeIf { source == SendBalance.PLATFORM }
        SendBalance.SHIELDED, SendBalance.IDENTITY_SHIELDED -> null
    }
    return credits?.let { Dash(ceilCreditsToDuffs(it)) }
}

/**
 * The Core identity top-up's minimum for a [source] → [destinationKind] pair, given what the
 * top-up would do now ([route], [ExternalSendService.coreTopUpRoute]): [CORE_MIN_IDENTITY_TOP_UP_DUFFS]
 * for a Core → Identity send that builds a new lock ([CoreTopUpRoute.NEW_LOCK]). Null for every
 * other pair, for a resumed lock, and while the route is unknown or not yet read (null, treated as
 * [CoreTopUpRoute.UNKNOWN]: nothing waits for it): only a confirmed new lock is held to it on the
 * amount page; otherwise [SdkTransparentTopUp]'s send-time check decides. Not part of
 * [minimumSendAmount] (static, and applied again by the send); the send's own check stays in
 * [SdkTransparentTopUp].
 */
internal fun coreTopUpMinimumAmount(source: SendBalance, destinationKind: SendBalance, route: CoreTopUpRoute?): Dash? =
    if (source == SendBalance.CORE && destinationKind == SendBalance.IDENTITY && route == CoreTopUpRoute.NEW_LOCK) {
        Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)
    } else {
        null
    }

/** Whether a pair can be sent, and if not, why (the UI maps each to its own copy). */
enum class SendSupport {
    SUPPORTED,

    /** The SDK (or the wallet) cannot do this pair yet. */
    NOT_SUPPORTED_YET,

    /** A Core-funded identity top-up is only possible for an identity this wallet manages. */
    NEEDS_OWN_IDENTITY,

    /** The source is the identity balance and the user has no identity. */
    NO_IDENTITY
}

/**
 * The one support matrix of the external send, enforced by the UI AND by
 * [ExternalSendService.send]:
 *
 * | From \ To | Core | Shielded | Platform | Identity |
 * |---|---|---|---|---|
 * | Core | yes | yes | yes, P2PKH only (1) | own identity only (2) |
 * | Shielded | yes | yes | yes | yes |
 * | Platform | yes (3) | yes (4) | yes | yes (6) |
 * | Identity | yes | yes (5) | yes | yes, not to itself |
 *
 * 1. `ManagedPlatformWallet.fundFromAssetLockExternal`: the payee gets the explicit
 *    amount, the wallet's own Platform address the remainder (and pays the fee). The SDK
 *    takes P2PKH recipients only, so a P2SH (`dash1s…`) destination is
 *    [SendSupport.NOT_SUPPORTED_YET] here and refused by [ExternalSendService.send]
 *    before anything is built. A lock interrupted after it was built is resumed with its
 *    persisted recipients ([PendingPlatformFunding]).
 * 2. The Core top-up's resume gate keys on the managed identity's registration index;
 *    for someone else's identity a killed attempt could not be resumed (double-pay
 *    risk). [destinationIsOwnIdentity] null (could not tell) fails closed.
 * 3. The partial-amount `ManagedPlatformWallet.withdrawCredits(coreAddress, inputs, …)`
 *    with inputs the wallet selects ([selectPlatformWithdrawalInputs]); amounts below the
 *    withdrawal minimum ([platformMinWithdrawalCredits], over the amount plus the Core
 *    fee withdrawn on top, [coreWithdrawalCreditsOrNull]) are refused before signing.
 * 4. `shieldedShieldToRecipient` (Type 15 to a third party's Orchard address; the SDK
 *    selects the Platform-address inputs).
 * 5. `shieldedShieldFromIdentityToRecipient` (Type 21 to a third party's Orchard address).
 *
 * 6. An identity this wallet manages: `identityCredits.topUpFromAddresses`. Any other
 *    identity: `identityCredits.topUpIdentityFromAddresses` (platform#5860; Rust
 *    fetches it from Platform, and an identity Platform does not have fails `NotFound`
 *    before anything is signed). Supported either way here; [ExternalSendService.send]
 *    picks the call from the managed set and refuses (Not sent) when that set is
 *    unreadable, never guessing.
 *
 * In 4 and 5 the SDK refuses an Orchard address the wallet's own shielded account
 * recognizes (a self-shield is not an external send) before building anything.
 */
fun externalSendSupport(
    source: SendBalance,
    destination: SendDestination,
    hasIdentity: Boolean,
    destinationIsOwnIdentity: Boolean?
): SendSupport {
    if (source == SendBalance.IDENTITY && !hasIdentity) return SendSupport.NO_IDENTITY
    return when (source) {
        SendBalance.CORE -> when (destination) {
            is SendDestination.Core, is SendDestination.Shielded -> SendSupport.SUPPORTED
            is SendDestination.Platform ->
                if (isP2pkhPlatformAddress(destination.address)) SendSupport.SUPPORTED else SendSupport.NOT_SUPPORTED_YET
            is SendDestination.Identity ->
                if (destinationIsOwnIdentity == true) SendSupport.SUPPORTED else SendSupport.NEEDS_OWN_IDENTITY
        }
        SendBalance.SHIELDED -> SendSupport.SUPPORTED
        SendBalance.PLATFORM -> SendSupport.SUPPORTED
        // Not an External Send source yet (the rest of MO-1269): only the internal transfer
        // spends it.
        SendBalance.IDENTITY_SHIELDED -> SendSupport.NOT_SUPPORTED_YET
        SendBalance.IDENTITY -> when (destination) {
            is SendDestination.Core, is SendDestination.Shielded, is SendDestination.Platform -> SendSupport.SUPPORTED
            // A transfer from the user's identity to itself moves nothing and pays a fee.
            is SendDestination.Identity ->
                if (destinationIsOwnIdentity == true) SendSupport.NOT_SUPPORTED_YET else SendSupport.SUPPORTED
        }
    }
}
