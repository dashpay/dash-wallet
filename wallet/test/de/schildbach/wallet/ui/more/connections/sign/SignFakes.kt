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

package de.schildbach.wallet.ui.more.connections.sign

import de.schildbach.wallet.service.platform.sdk.MissingKeys
import de.schildbach.wallet.service.platform.sdk.SendBalance
import io.mockk.every
import io.mockk.mockk
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel
import java.math.BigInteger

internal val TRANSITION = byteArrayOf(1, 2, 3)
internal val SIGNED_BYTES = byteArrayOf(1, 2, 3, 4)
internal const val PROCESS = "another run"
internal const val TX_ID = "a8c688dd1dbec19609467b54b041ee8f6f32fc47968fab346d630273c7bdde9e"
internal const val OWNER = "2GbdAouQuca93htg2Vd1baGfTvD5rrHYH9grazrk1s65"
internal const val WALLET = "0b"
internal val SCOPE = SignScope("testnet", WALLET)
internal const val OTHER_IDENTITY = "64VKCEsdQnHvaKxVobZ2x4u93JJzuWi1SSDFdsCbVR9s"

internal fun transfer(
    amount: ULong = 100_000_000_000uL,
    complete: Boolean = true,
    details: String? = null,
    feeIncrease: Int = 0
) = parsed(
    ParsedStateTransitionKind.CreditTransfer(ByteArray(32) { 1 }, ByteArray(32) { 2 }, amount),
    complete,
    details,
    feeIncrease
)

internal fun parsed(
    kind: ParsedStateTransitionKind,
    complete: Boolean = true,
    details: String? = null,
    feeIncrease: Int = 0,
    kindName: String = "Kind"
) = ParsedStateTransition(kindName, ByteArray(32) { 1 }, false, feeIncrease, complete, TRANSITION, details, kind)

internal class FakeSigner : AppTransitionSigner {
    var identityId = OWNER
    var transition: ParsedStateTransition = transfer()
    var key = ReviewedKey(3, KeyPurpose.TRANSFER, SecurityLevel.CRITICAL)
    var hash = byteArrayOf(7)
    var namedKeys: List<IdentityPubkey> = emptyList()
    var reviewError: Exception? = null
    var signError: Exception? = null
    var outcome: () -> SubmitOutcome = { SubmitOutcome.Confirmed }
    var onSign: () -> Unit = {}
    var onSubmit: suspend () -> Unit = {}

    var reviews = 0
    val signedWith = mutableListOf<Int>()
    val signedHashes = mutableListOf<ByteArray>()

    val submittedFor = mutableListOf<String>()

    /** Each submission's bytes and its "may have been sent" flag. */
    val submissions = mutableListOf<Pair<List<Byte>, Boolean>>()

    override suspend fun review(transition: ByteArray): TransitionReview {
        reviews++
        reviewError?.let { throw it }
        return TransitionReview(WALLET, identityId, this.transition, hash, key, namedKeys)
    }

    override suspend fun read(transition: ByteArray) = TransitionContent(this.transition, namedKeys)

    override suspend fun sign(transition: ByteArray, reviewed: TransitionReview): SignedTransition {
        signError?.let { throw it }
        signedWith += reviewed.key.id
        signedHashes += reviewed.hash
        onSign()
        return SignedTransition(SIGNED_BYTES, TX_ID)
    }

    override suspend fun submit(walletId: String, signedBytes: ByteArray, mayHaveBeenSent: Boolean): SubmitOutcome {
        submittedFor += walletId
        submissions += signedBytes.toList() to mayHaveBeenSent
        onSubmit()
        return outcome()
    }
}

/** Keeps records across "restarts": a new processor over the same store is a new process. */
internal class FakeStore : SignRecordStore {
    val records = mutableListOf<SignRecord>()
    val states = mutableListOf<SignRecordState>()
    var readError: Exception? = null
    var writeError: (SignRecordState?) -> Exception? = { null }

    override suspend fun find(scope: SignScope, hash: String): SignRecord? {
        readError?.let { throw it }
        return records.firstOrNull { it.scope == scope && it.hash == hash }
    }

    override suspend fun addIfAbsent(record: SignRecord): SignRecord {
        writeError(record.state)?.let { throw it }
        return find(record.scope, record.hash) ?: record.also {
            records += it
            states += it.state
            refusals.remove(it.scope to it.hash)
        }
    }

    override suspend fun update(
        record: SignRecord,
        state: SignRecordState,
        process: String,
        now: Long
    ): SignRecord? {
        writeError(state)?.let { throw it }
        val existing = find(record.scope, record.hash) ?: return null
        records -= existing
        states += state
        return existing.with(state, process, now).also { records += it }
    }

    private val refusals = mutableMapOf<Pair<SignScope, String>, Refusal>()

    override suspend fun refuse(record: SignRecord, result: SubmitResult) {
        writeError(null)?.let { throw it }
        if (records.removeAll { it.scope == record.scope && it.hash == record.hash }) {
            refusals[record.scope to record.hash] = Refusal(record.identityId, result)
        }
    }

    override fun refusal(scope: SignScope, hash: String): Refusal? = refusals[scope to hash]

    override suspend fun isPending(identityId: String, sentAfter: Long) = records.any {
        it.state == SignRecordState.SENT && it.identityId == identityId && it.updatedAt > sentAfter
    }

    override suspend fun pendingSince() = records.filter { it.state == SignRecordState.SENT }.map { it.updatedAt }

    fun reset() {
        records.clear()
        refusals.clear()
    }
}

internal class FakeHistory : SignHistory {
    val added = mutableListOf<SignRecord>()
    val topUps = mutableListOf<Dash>()
    var error: Exception? = null

    override suspend fun add(record: SignRecord, isKept: suspend () -> Boolean) {
        error?.let { throw it }
        if (isKept()) added += record
    }

    override suspend fun addTopUp(walletId: String, amount: Dash) {
        error?.let { throw it }
        topUps += amount
    }
}

internal class FakeWallet : SignWallet {
    var scope = SCOPE
    var available: Boolean? = true
    var active: String? = OWNER
    val held = mutableListOf(OWNER)
    val names = mutableMapOf(OWNER to "bob")
    val contacts = mutableSetOf<String>()

    /** In credits; plenty unless a test says otherwise. */
    var balance: BigInteger? = BigInteger.TEN.pow(15)
    var beforeActive: suspend () -> Unit = {}

    override suspend fun isAvailable() = available
    override suspend fun scope() = scope
    override suspend fun activeIdentityId(): String? {
        beforeActive()
        return active
    }

    override suspend fun switchTo(identityId: String) {
        check(identityId in held)
        active = identityId
    }

    override suspend fun username(identityId: String) = names[identityId]
    override suspend fun people(identityIds: List<String>) =
        identityIds.associateWith { SignPerson(names[it], it in contacts) }

    override suspend fun balance(identityId: String) = balance
}

/** Offers what a real top-up would, from [sources], and pays by raising the balance of [wallet]. */
internal class FakeTopUp(private val wallet: FakeWallet) : SignTopUp {
    var sources = listOf(SendBalance.CORE, SendBalance.SHIELDED)
    var result = TopUpResult.ARRIVED
    var onPay: suspend () -> Unit = {}
    var beforeCheck: () -> Unit = {}
    val paid = mutableListOf<Pair<SendBalance, Dash>>()

    var mayRepeat = false

    override suspend fun offer(identityId: String, cost: SignCost, balance: BigInteger) =
        topUpAmounts(cost, balance)?.let { (shortfall, amount) -> 
            TopUpOffer(shortfall, amount, sources.map { TopUpSource(it, Dash(100_000_000)) }, mayRepeat)
        }

    override suspend fun pay(
        walletId: String,
        identityId: String,
        source: SendBalance,
        amount: Dash,
        needed: BigInteger,
        checkBeforePaying: suspend () -> Unit
    ): TopUpResult {
        beforeCheck()
        if (result != TopUpResult.NOT_NEEDED) checkBeforePaying()
        paid += source to amount
        onPay()
        if (result == TopUpResult.ARRIVED) wallet.balance = needed
        return result
    }
}

internal class FakeAwaited : AwaitedTopUps {
    /** Identity and credits by payment. */
    val marks = mutableMapOf<String, Pair<String, BigInteger>>()
    var error: Exception? = null

    override suspend fun isAnyAwaited(identityId: String) = marks.values.any { it.first == identityId }

    override suspend fun await(payment: String, identityId: String, credits: BigInteger) {
        error?.let { throw it }
        marks[payment] = identityId to credits
    }

    override suspend fun forget(payment: String) {
        marks -= payment
    }

    override suspend fun settle(identityId: String, balance: BigInteger) {
        marks.values.removeAll { (identity, credits) -> identity == identityId && credits <= balance }
    }
}

internal class FakeMissingKeys : MissingKeys {
    val requested = mutableListOf<String>()

    override suspend fun request(identityIdBase58: String) {
        requested += identityIdBase58
    }

    override suspend fun requestAll() = Unit
}

/** Collects what is counted as `event value value`. */
internal class FakeAnalytics {
    val events = mutableListOf<String>()
    val sign = SignAnalytics(
        mockk {
            every { logEvent(any(), any()) } answers {
                val values = secondArg<Map<AnalyticsConstants.Parameter, Any>>().values
                events += (listOf(firstArg<String>().removePrefix("dashconnect_sign_")) + values).joinToString(" ")
            }
        }
    )
}
