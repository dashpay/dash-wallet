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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.RegistrationKeys
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

// ── Detection model ───────────────────────────────────────────────────

/**
 * One persisted identity public-key row of the SDK's Room `public_keys`
 * table, reduced to what the DashPay key retrofit needs.
 *
 * [purposeRaw] / [keyTypeRaw] / [securityLevelRaw] are the DECIMAL STRINGS
 * the SDK's persistence bridge writes (`PlatformWalletPersistenceHandler`
 * stores `(purpose and 0xFF).toString()`), i.e. the DPP discriminants of
 * [KeyPurpose] / [KeyType] / [SecurityLevel] — never the enum names.
 */
internal data class PersistedIdentityKey(
    val keyId: Int,
    val purposeRaw: String,
    val keyTypeRaw: String,
    val securityLevelRaw: String,
    val disabled: Boolean,
    val publicKeyData: ByteArray,
    /** It has contract bounds, a budget or an expiry, so it cannot sign everything of its purpose. */
    val isLimited: Boolean = false
) {
    /** The key's type, or null when [keyTypeRaw] names none this SDK knows. */
    val keyType: KeyType? get() = keyTypeRaw.toIntOrNull()?.let { raw -> KeyType.entries.firstOrNull { it.ffiValue == raw } }

    /**
     * The key as a registration row, or null when a discriminant names no
     * value this SDK knows. Only its key id and data are read by
     * [dashPayPairRows]; the rest is carried so the row is the key's.
     */
    fun toIdentityPubkeyOrNull(): IdentityPubkey? {
        val type = keyType ?: return null
        val purpose = purposeRaw.toIntOrNull()?.let { raw -> KeyPurpose.entries.firstOrNull { it.ffiValue == raw } }
            ?: return null
        val level = securityLevelRaw.toIntOrNull()?.let { raw -> SecurityLevel.entries.firstOrNull { it.ffiValue == raw } }
            ?: return null
        return IdentityPubkey(
            keyId = keyId,
            keyType = type,
            purpose = purpose,
            securityLevel = level,
            pubkeyBytes = publicKeyData.copyOf()
        )
    }

    override fun equals(other: Any?): Boolean =
        other is PersistedIdentityKey &&
            keyId == other.keyId &&
            purposeRaw == other.purposeRaw &&
            keyTypeRaw == other.keyTypeRaw &&
            securityLevelRaw == other.securityLevelRaw &&
            disabled == other.disabled &&
            publicKeyData.contentEquals(other.publicKeyData)

    override fun hashCode(): Int {
        var result = keyId
        result = 31 * result + purposeRaw.hashCode()
        result = 31 * result + keyTypeRaw.hashCode()
        result = 31 * result + securityLevelRaw.hashCode()
        result = 31 * result + disabled.hashCode()
        result = 31 * result + publicKeyData.contentHashCode()
        return result
    }
}

/**
 * The SDK's local view of ONE managed identity's key set: its DIP-9
 * [identityIndex] (the slot every one of its keys is derived under) plus the
 * persisted key rows.
 */
internal data class IdentityKeySnapshot(
    val identityIndex: Int,
    val keys: List<PersistedIdentityKey>
)

/**
 * Whether the identity can act as the DIP-15 ECDH root of a DashPay contact
 * request — i.e. whether Rust's `select_own_encryption_key`
 * (`rs-platform-wallet/.../contact_requests.rs:989`) will find a key.
 */
enum class DashPayKeyState {
    /** An enabled ECDSA_SECP256K1 ENCRYPTION key exists — nothing to do. */
    PRESENT,

    /**
     * No encryption key AND the identity carries exactly its own registration
     * keys at key ids 0..n-1 (the four-key set every build before SDK
     * 5.2.0-int05 registered, or the set Rust picked for a later one), so the
     * DashPay pair can be safely appended at key ids n / n+1 (see
     * [SdkDashPayKeyProvisioning] for why the layout must be exact).
     */
    MISSING,

    /**
     * Undecidable or unsupported: the SDK has not persisted this identity's
     * keys yet, the key ids are not contiguous from 0, a key's type, purpose
     * or security level is one this build does not know, or an enabled ECDSA
     * DECRYPTION key exists without an ENCRYPTION one (half a pair already
     * on chain). Never provisioned — the caller keeps its existing behaviour.
     */
    UNKNOWN
}

/**
 * The detection decision table — pure, so it is unit-testable on the host
 * JVM without native/Room.
 *
 * 1. no snapshot / no persisted rows → [DashPayKeyState.UNKNOWN]: the SDK
 *    has not (yet) materialized this identity's keys, so "no encryption key"
 *    cannot be distinguished from "not read yet". Never spend credits on a
 *    guess.
 * 2. an ENABLED ECDSA_SECP256K1 ENCRYPTION key → [DashPayKeyState.PRESENT].
 *    This is the exact predicate Rust's `select_own_encryption_key` applies
 *    (purpose ENCRYPTION, key type ECDSA_SECP256K1, `disabled_at` null), so
 *    PRESENT means the contact-request build will not raise "Identity has no
 *    enabled ECDSA_SECP256K1 encryption key".
 * 3. an ENABLED ECDSA_SECP256K1 DECRYPTION key with no such ENCRYPTION key
 *    → [DashPayKeyState.UNKNOWN]: half a DashPay pair is already on chain,
 *    and adding another pair could put a second DECRYPTION key beside it.
 * 4. otherwise the key ids must be EXACTLY {0..n-1} for the identity's n
 *    keys, each key's discriminants known to this build, to be
 *    [DashPayKeyState.MISSING] (the pair then goes at n / n+1, where
 *    [RegistrationKeys.dashPayFirstKeyId] puts it on a fresh registration);
 *    anything else is [DashPayKeyState.UNKNOWN]. The four-key layout of
 *    every identity registered before SDK 5.2.0-int05 is n = 4. See
 *    [SdkDashPayKeyProvisioning]'s "keyId IS the derivation index" rule.
 */
internal fun classifyDashPayKeyState(snapshot: IdentityKeySnapshot?): DashPayKeyState {
    val keys = snapshot?.keys.orEmpty()
    if (keys.isEmpty()) return DashPayKeyState.UNKNOWN
    val encryptionPurpose = KeyPurpose.ENCRYPTION.ffiValue.toString()
    val decryptionPurpose = KeyPurpose.DECRYPTION.ffiValue.toString()
    val ecdsaType = KeyType.ECDSA_SECP256K1.ffiValue.toString()
    val hasEncryptionKey = keys.any {
        it.purposeRaw == encryptionPurpose && it.keyTypeRaw == ecdsaType && !it.disabled
    }
    if (hasEncryptionKey) return DashPayKeyState.PRESENT
    val hasDecryptionKey = keys.any {
        it.purposeRaw == decryptionPurpose && it.keyTypeRaw == ecdsaType && !it.disabled
    }
    if (hasDecryptionKey) return DashPayKeyState.UNKNOWN
    if (keys.map { it.keyId }.sorted() != (0 until keys.size).toList()) return DashPayKeyState.UNKNOWN
    if (keys.any { it.toIdentityPubkeyOrNull() == null }) return DashPayKeyState.UNKNOWN
    return DashPayKeyState.MISSING
}

// ── Source seam ───────────────────────────────────────────────────────

/**
 * Seam over the Kotlin SDK surfaces the retrofit needs (SDK Room reads, the
 * DIP-9 key derive, Keystore-backed private-key storage and the
 * `IdentityUpdate` add-key transition), so the orchestration in
 * [SdkDashPayKeyProvisioning] is host-JVM unit-testable — the real calls need
 * `libdash_sdk`.
 */
internal interface DashPayKeyProvisionSource {
    /**
     * The SDK's local key view of [identityId] (32 bytes), or null when the
     * identity has no persisted rows / cannot be read. Local Room read, no
     * network.
     */
    suspend fun identityKeySnapshot(identityId: ByteArray): IdentityKeySnapshot?

    /**
     * Derive the key of [keyType] at `(identityIndex, keyIndex)` of this
     * wallet's seed (`PlatformWalletManager.deriveIdentityKeyPair`): returns
     * `privateKey to publicKeyData`, the key's data as an identity holds it.
     * The caller zeroes the private key. Pure compute — no RPCs, nothing
     * persisted. Throws for a key type the wallet does not derive.
     */
    suspend fun deriveIdentityKeyPair(
        walletIdHex: String,
        keyType: KeyType,
        identityIndex: Int,
        keyIndex: Int
    ): Pair<ByteArray, ByteArray>

    /** Same contract as [TransparentUsernameSource.storeIdentityPrivateKey]. */
    suspend fun storeIdentityPrivateKey(walletIdHex: String, pubkeyHex: String, privateKey: ByteArray)

    /**
     * Submit an `IdentityUpdateTransition` adding [keys] to [identityId],
     * signed with the identity's MASTER key (keyId 0). Returns only on a
     * confirmed broadcast; throws otherwise.
     */
    suspend fun addIdentityKeys(walletIdHex: String, identityId: ByteArray, keys: List<IdentityPubkey>)

    /** The SDK wallet bound now, or null. */
    suspend fun boundWalletIdOrNull(): String?

    /** Reads the identity from Platform into the SDK's store, so that [identityKeySnapshot] is current. */
    suspend fun refreshIdentity(walletIdHex: String, identityId: ByteArray)

    suspend fun heldIdentityIds(walletIdHex: String): List<ByteArray>

    /** Stores the private keys of [identityId] that this wallet derives and the signer does not have yet. */
    suspend fun makeKeysSignable(walletIdHex: String, identityId: ByteArray)

    /** The identity's credits, or null when unknown. */
    suspend fun balanceCredits(identityId: ByteArray): Long?
}

/** Production [DashPayKeyProvisionSource]: boots the SDK on demand. */
internal class DashSdkDashPayKeyProvisionSource(
    private val service: DashSdkService
) : DashPayKeyProvisionSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    private suspend fun wallet(walletIdHex: String): org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet =
        checkNotNull(manager().wallets.value[walletIdHex]) { "SDK wallet not loaded" }

    private fun walletId(walletIdHex: String): ByteArray =
        checkNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }

    override suspend fun identityKeySnapshot(identityId: ByteArray): IdentityKeySnapshot? {
        service.ensureStarted()
        val database = service.databaseOrNull() ?: return null
        // The dashj-registered app identity lives at DIP-9 identity index 0;
        // a missing row (persist race) means we cannot pin the slot, so the
        // caller must treat it as undecidable rather than assume 0.
        val identityIndex = database.identityDao().getByIdentityId(identityId)?.identityIndex ?: return null
        // PublicKeyEntity rows are keyed by the identity's base58 id — the
        // same encoding the persistence bridge and `ensureIdentityKeysSignable`
        // use.
        val identityBase58 = org.bitcoinj.core.Base58.encode(identityId)
        val rows = database.publicKeyDao().getByIdentityId(identityBase58)
        return IdentityKeySnapshot(
            identityIndex = identityIndex,
            keys = rows.map {
                PersistedIdentityKey(
                    keyId = it.keyId,
                    purposeRaw = it.purpose,
                    keyTypeRaw = it.keyType,
                    securityLevelRaw = it.securityLevel,
                    disabled = it.disabledAt != null,
                    publicKeyData = it.publicKeyData,
                    isLimited = it.contractBoundsData != null || it.totalBudget != null || it.expiresAt != null
                )
            }
        )
    }

    override suspend fun deriveIdentityKeyPair(
        walletIdHex: String,
        keyType: KeyType,
        identityIndex: Int,
        keyIndex: Int
    ): Pair<ByteArray, ByteArray> =
        manager().deriveIdentityKeyPair(walletId(walletIdHex), keyType, identityIndex, keyIndex)

    override suspend fun storeIdentityPrivateKey(
        walletIdHex: String,
        pubkeyHex: String,
        privateKey: ByteArray
    ) {
        service.storeIdentityPrivateKey(pubkeyHex, privateKey, walletId(walletIdHex))
    }

    override suspend fun addIdentityKeys(
        walletIdHex: String,
        identityId: ByteArray,
        keys: List<IdentityPubkey>
    ) {
        val manager = manager()
        manager.identityUpdates.update(
            walletHandle = wallet(walletIdHex).handle,
            identityId = identityId,
            addPublicKeys = keys,
            disablePublicKeyIds = emptyList(),
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun boundWalletIdOrNull(): String? = service.boundWalletIdOrNull()

    override suspend fun refreshIdentity(walletIdHex: String, identityId: ByteArray) =
        manager().identityUpdates.refreshIdentity(wallet(walletIdHex).handle, identityId)

    override suspend fun heldIdentityIds(walletIdHex: String): List<ByteArray> = service.heldIdentityIds(walletIdHex)

    override suspend fun makeKeysSignable(walletIdHex: String, identityId: ByteArray) {
        service.ensureIdentityKeysSignable(walletIdHex, identityId)
    }

    override suspend fun balanceCredits(identityId: ByteArray): Long? =
        fetchIdentityCreditBalance(service, org.bitcoinj.core.Base58.encode(identityId))
}

// ── Service ───────────────────────────────────────────────────────────

/**
 * RETROFIT the DashPay ENCRYPTION + DECRYPTION pair onto an EXISTING Dash
 * Platform identity, at the key ids after its own keys (4 / 5 for the four-key
 * layout every identity registered before SDK 5.2.0-int05 carries), so its
 * contact requests stop falling back to dashj.
 *
 * ## The problem
 *
 * Every identity registered before the six-key registration change carries
 * only the base key set (keyIds 0..3). Rust's `select_own_encryption_key`
 * (`rs-platform-wallet/.../contact_requests.rs:989`) demands an ENABLED
 * ECDSA_SECP256K1 ENCRYPTION key as the DIP-15 ECDH root and throws
 * "Invalid identity data: Identity has no enabled ECDSA_SECP256K1 encryption
 * key" while BUILDING the contact request — strictly pre-broadcast, so
 * [classifyBroadcastFailure] classifies it [SdkWriteResult.NotBroadcast] and
 * [SdkDashPayWrites] falls back to dashj on every single contact request,
 * forever. Fresh registrations already commit the pair
 * ([SdkTransparentUsernameCreation]); an identity whose key set is already on
 * chain can only grow it with an `IdentityUpdateTransition`.
 *
 * ## The load-bearing invariant: keyId IS the DIP-9 key index
 *
 * The contact-request path does NOT look the ECDH scalar up by public key —
 * it RE-DERIVES it, at
 * `identity_auth_derivation_path(network, ECDSA, identity_index, key.id())`
 * (`contact_requests.rs:534`), i.e. `m/9'/coin'/5'/0'/0'/identity_index'/keyId'`.
 * The SDK's post-broadcast local apply stamps the same breadcrumb
 * (`network/update.rs:231`: `(wallet_id, identity_index, key.id())`).
 *
 * So a key added at on-chain keyId N is only usable if its private half is the
 * DIP-9 key at INDEX N of the same identity slot. Consequences, all enforced
 * below:
 *
 * - the pair's private keys are the ECDSA keys at key indices n / n+1 of the
 *   same identity slot ([RegistrationKeys.DASHPAY_KEY_TYPE] at
 *   `(identityIndex, keyId)`), n being the identity's own key count — where
 *   [RegistrationKeys.dashPayFirstKeyId] puts the pair on a fresh registration;
 * - the rows are stamped by [RegistrationKeys.buildRegistrationRows] (via
 *   [dashPayPairRows]): ENCRYPTION at n, DECRYPTION at n+1, both bound to the
 *   DashPay `contactRequest` document type — byte-for-byte what a fresh
 *   registration commits;
 * - provisioning runs ONLY when the identity's key ids are EXACTLY {0..n-1}
 *   ([classifyDashPayKeyState]). On any other layout the next free key ids
 *   would not be n / n+1, keyId would stop equalling the derivation index, and
 *   the added keys would be permanently unusable (and un-re-derivable after a
 *   restart). Those identities are left alone — [DashPayKeyState.UNKNOWN];
 * - before submitting, every existing key is re-derived BY ITS OWN KEY TYPE at
 *   its key id and VERIFIED to reproduce the identity's persisted on-chain
 *   key. That proves this seed + identity index really is the slot the
 *   identity was registered from; a mismatch aborts WITHOUT submitting
 *   anything (the same guard [healIdentityKeys] applies before storing a
 *   scalar).
 *
 * ## Trigger, idempotency and cost
 *
 * Driven lazily from [SdkDashPayWrites]'s contact-request preflight — the one
 * write that needs the key — and therefore only when
 * `USE_KOTLIN_SDK_DASHPAY_WRITES` is on, the wallet is bound and the identity
 * is managed. It is FIRE-AND-FORGET: the triggering contact request is NOT
 * blocked; it takes the unchanged dashj fallback while the transition lands,
 * and the NEXT contact request routes through the SDK.
 *
 * Idempotency is guaranteed by the DETECTION itself, not by a flag: a
 * successful update makes the SDK persist the pair's `public_keys` rows
 * (`network/update.rs:230` → `ManagedIdentity::add_key`), after which
 * [classifyDashPayKeyState] reports [DashPayKeyState.PRESENT] forever — across
 * process restarts, with no app-side bookkeeping to drift. A per-process memo
 * ([outcomes]) additionally short-circuits the Room read once satisfied, and a
 * [Mutex]-guarded in-flight set makes concurrent triggers single-flight.
 *
 * An `IdentityUpdateTransition` costs credits from the identity's own balance,
 * so failures must not spam:
 * - [SdkWriteResult.NotBroadcast] (provably pre-broadcast — validation,
 *   derive/store failure, insufficient credits) is retryable but capped at
 *   [MAX_ATTEMPTS] per process;
 * - [SdkWriteResult.Ambiguous] (the transition MAY have landed) is STICKY for
 *   the process — never re-submitted, because a duplicate keyId would be
 *   rejected on chain after paying the fee. The next process start re-reads
 *   the key rows, so a landed-but-unapplied update self-heals via detection
 *   once the SDK re-syncs the identity.
 * Once blocked, [state] reports [DashPayKeyState.UNKNOWN] so the write path
 * behaves exactly as it did before this class existed.
 */
@Singleton
class SdkDashPayKeyProvisioning internal constructor(
    private val source: DashPayKeyProvisionSource,
    /** Scope for [requestProvisioning]; null (tests' default) makes it inert. */
    private val executorScope: CoroutineScope?,
    /**
     * Reset Wallet's fence over old-wallet secret writes: the key persist and
     * the update transition run under its permit, and each run's job is
     * registered so the wipe can cancel and join it. A fresh (lowered) fence
     * by default keeps the host-JVM tests unaffected.
     */
    private val secretWriteFence: WalletSecretWriteFence = WalletSecretWriteFence(),
    private val appRequests: AppRequests = AppRequests.None
) : MissingKeys {
    @Inject
    constructor(
        sdkService: DashSdkService,
        applicationScope: CoroutineScope,
        secretWriteFence: WalletSecretWriteFence,
        appRequests: AppRequests
    ) : this(
        source = DashSdkDashPayKeyProvisionSource(sdkService),
        executorScope = applicationScope,
        secretWriteFence = secretWriteFence,
        appRequests = appRequests
    )

    /** Test seam: the update transition blocks on network I/O — keep it off main. */
    var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /** Per-process retry/short-circuit memo, keyed by identity id hex. */
    private sealed class Memo {
        /** The DashPay pair is on chain — never look again this process. */
        object Satisfied : Memo()

        /** [count] retryable failures so far. */
        data class Retryable(val count: Int) : Memo()

        /** Terminal for this process: attempts exhausted, or an update that [mayHaveLanded]. */
        data class Blocked(val reason: String, val mayHaveLanded: Boolean = false) : Memo()
    }

    private val lock = Mutex()
    private val outcomes = HashMap<String, Memo>()
    private val inFlight = HashSet<String>()

    /** An open request asked for keys while another run was going on, which may give way to that very request. */
    private val waiting = HashSet<String>()

    /** How often [forget] was called for an identity. What was read before the last call is not remembered. */
    private val keyChanges = HashMap<String, Int>()

    /**
     * Whether [identityId] (32 bytes) can act as a DashPay ECDH root.
     * Cheap: a per-process memo hit, otherwise ONE local SDK Room read (no
     * network). Contained — any failure reads as [DashPayKeyState.UNKNOWN],
     * which leaves the caller's behaviour unchanged.
     */
    suspend fun state(walletIdHex: String, identityId: ByteArray): DashPayKeyState {
        val key = identityKey(identityId)
        val (memo, changes) = lock.withLock { outcomes[key] to keyChanges[key] }
        when (memo) {
            is Memo.Satisfied -> return DashPayKeyState.PRESENT
            is Memo.Blocked -> return DashPayKeyState.UNKNOWN
            else -> Unit
        }
        val classified = try {
            classifyDashPayKeyState(source.identityKeySnapshot(identityId))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("DashPay key detection failed for identity {}…", key.take(8), t)
            return DashPayKeyState.UNKNOWN
        }
        if (classified == DashPayKeyState.PRESENT) {
            lock.withLock { if (keyChanges[key] == changes) outcomes[key] = Memo.Satisfied }
        }
        return classified
    }

    /**
     * Start (at most one) background provisioning run for [identityId] on the
     * application scope. Returns false — and does NOTHING — when there is no
     * scope, a run is already in flight, or the identity is memoized
     * Satisfied/Blocked. Never throws, never blocks the caller.
     */
    suspend fun requestProvisioning(walletIdHex: String, identityId: ByteArray): Boolean = launchOnce(
        identityId,
        isDone = { outcomes[it].let { memo -> memo is Memo.Satisfied || memo is Memo.Blocked } },
        run = { provision(walletIdHex, identityId) },
        record = ::recordOutcome
    )

    /** Identities that lack no key, or whose last update may have landed: not looked at again in this process. */
    private val completeKeys = HashSet<String>()

    override suspend fun request(identityIdBase58: String) =
        request(org.bitcoinj.core.Base58.decode(identityIdBase58), isForOpenRequest = true)

    override suspend fun requestAll() {
        val identities = try {
            source.boundWalletIdOrNull()?.let { source.heldIdentityIds(it) }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("the wallet's identities are not known yet: {}", e.javaClass.simpleName)
            return
        }
        identities.forEach { request(it, isForOpenRequest = false) }
    }

    private suspend fun request(identityId: ByteArray, isForOpenRequest: Boolean) {
        launchOnce(
            identityId,
            isForOpenRequest = isForOpenRequest,
            // An update of the other kind that may have landed blocks this one too: both use the next key id.
            isDone = { it in completeKeys || (outcomes[it] as? Memo.Blocked)?.mayHaveLanded == true },
            run = { addMissingKeys(identityId, isForOpenRequest) },
            record = { key, result ->
                // A failure that sent nothing is tried again on the next sync.
                if (result !is SdkWriteResult.NotBroadcast) completeKeys += key
                if (result is SdkWriteResult.Ambiguous) recordOutcome(key, result)
            }
        )
    }

    /** What is remembered about [identityId]'s keys no longer holds: something else changed them on Platform. */
    suspend fun forget(identityId: ByteArray) = lock.withLock {
        val key = identityKey(identityId)
        keyChanges[key] = (keyChanges[key] ?: 0) + 1
        completeKeys -= key
        if (outcomes[key] is Memo.Satisfied) outcomes -= key
        Unit
    }

    /**
     * One `IdentityUpdateTransition` with every key [identityId] lacks ([missingKeyRoles]), paid from its
     * credits. The same rules as [provision] apply: each new key goes at the next free key id and is
     * derived at that index, and this seed has to reproduce the MASTER key that signs first.
     */
    internal suspend fun addMissingKeys(
        identityId: ByteArray,
        isForOpenRequest: Boolean = false
    ): SdkWriteResult<Int> {
        val idHex = identityKey(identityId)
        if (hasToGiveWay(identityId, isForOpenRequest)) return notBroadcast(idHex, REASON_APP_REQUEST, null)
        val walletIdHex = source.boundWalletIdOrNull() ?: return notBroadcast(idHex, "no single bound wallet", null)
        source.refreshIdentity(walletIdHex, identityId)
        val snapshot = source.identityKeySnapshot(identityId)
            ?: return notBroadcast(idHex, "identity keys not known yet", null)
        val own = snapshot.keys.filter { isDerivedHere(walletIdHex, snapshot.identityIndex, it) }
        val roles = missingKeyRoles(snapshot, own.map { it.keyId }.toSet())
        if (roles.isEmpty()) return SdkWriteResult.Broadcast(0)
        if (own.none { !it.disabled && it.securityLevelRaw == SecurityLevel.MASTER.ffiValue.toString() }) {
            return notBroadcast(idHex, "this wallet does not hold the MASTER key", null)
        }
        val credits = source.balanceCredits(identityId)
        if (credits == null || credits < roles.size * ADDED_KEY_COST_CREDITS) {
            return notBroadcast(idHex, "not enough credits for ${roles.size} key(s)", null)
        }
        // The MASTER key of an identity the app never used is known but not stored for signing.
        source.makeKeysSignable(walletIdHex, identityId)
        val firstKeyId = snapshot.keys.maxOf { it.keyId } + 1
        val pairs = ArrayList<Pair<ByteArray, ByteArray>>(roles.size)
        try {
            for (index in roles.indices) {
                pairs += source.deriveIdentityKeyPair(
                    walletIdHex,
                    KeyType.ECDSA_SECP256K1,
                    snapshot.identityIndex,
                    firstKeyId + index
                )
            }
            val rows = roles.mapIndexed { index, role -> ownKeyRow(role, firstKeyId + index, pairs[index].second) }
            return storeAndAdd(walletIdHex, identityId, pairs, rows, isForOpenRequest)
        } finally {
            pairs.forEach { it.first.fill(0) }
        }
    }

    private suspend fun isDerivedHere(walletIdHex: String, identityIndex: Int, key: PersistedIdentityKey): Boolean {
        val keyType = key.keyType ?: return false
        return try {
            reproduces(walletIdHex, identityIndex, keyType, key.keyId, key.publicKeyData)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun reproduces(
        walletIdHex: String,
        identityIndex: Int,
        keyType: KeyType,
        keyId: Int,
        expected: ByteArray
    ): Boolean {
        val (privateKey, publicKey) = source.deriveIdentityKeyPair(walletIdHex, keyType, identityIndex, keyId)
        privateKey.fill(0)
        return publicKey.contentEquals(expected)
    }

    /**
     * Runs [run] for [identityId] on the application scope, one run of any kind at a time for each identity.
     * [record] is called under [lock], but not for a success whose keys were changed meanwhile, nor for a
     * run that gave way to an app's request, which is no failure. [isForOpenRequest]: asked for by the open
     * request, so when another run is going on, the missing keys are looked at again after it.
     */
    private suspend fun launchOnce(
        identityId: ByteArray,
        isDone: (key: String) -> Boolean,
        run: suspend () -> SdkWriteResult<Int>,
        record: (key: String, SdkWriteResult<Int>) -> Unit,
        isForOpenRequest: Boolean = false
    ): Boolean {
        val scope = executorScope ?: return false
        if (secretWriteFence.isRaised) return false
        val key = identityKey(identityId)
        val (start, changes) = lock.withLock {
            val isWanted = !isDone(key)
            val isFree = isWanted && inFlight.add(key)
            if (isWanted && !isFree && isForOpenRequest) waiting += key
            isFree to keyChanges[key]
        }
        if (!start) return false
        // LAZY + tracked before start: the run can never execute unfenced.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = try {
                    withContext(ioDispatcher) { run() }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // A run contains the failures of its write; anything escaping
                    // came before it — count it, never crash the app scope.
                    SdkWriteResult.NotBroadcast("provisioning run failed", t)
                }
                lock.withLock {
                    val isOutdated = result is SdkWriteResult.Broadcast && keyChanges[key] != changes
                    val gaveWay = result is SdkWriteResult.NotBroadcast && result.reason == REASON_APP_REQUEST
                    if (!isOutdated && !gaveWay) record(key, result)
                }
            } finally {
                // NonCancellable: a cancelled scope must still release the
                // single-flight slot, or the identity is wedged for the process.
                withContext(NonCancellable) { lock.withLock { inFlight.remove(key) } }
            }
            if (lock.withLock { waiting.remove(key) }) request(identityId, isForOpenRequest = true)
        }
        // A job cancelled before it started never runs its finally: release
        // the single-flight slot here too (idempotent).
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                scope.launch(NonCancellable) {
                    lock.withLock {
                        inFlight.remove(key)
                        waiting.remove(key)
                    }
                }
            }
        }
        secretWriteFence.track(job)
        job.start()
        return true
    }

    private fun recordOutcome(key: String, result: SdkWriteResult<Int>) {
        outcomes[key] = when (result) {
            is SdkWriteResult.Broadcast -> Memo.Satisfied
            is SdkWriteResult.Ambiguous ->
                Memo.Blocked("outcome unconfirmed — never re-submitted this process", mayHaveLanded = true)
            is SdkWriteResult.NotBroadcast -> {
                val attempts = ((outcomes[key] as? Memo.Retryable)?.count ?: 0) + 1
                if (attempts >= MAX_ATTEMPTS) {
                    Memo.Blocked("gave up after $attempts attempt(s): ${result.reason}")
                } else {
                    Memo.Retryable(attempts)
                }
            }
        }
    }

    /**
     * The provisioning pipeline for ONE identity — a single
     * `IdentityUpdateTransition` adding the ENCRYPTION key at key id n and
     * the DECRYPTION key at n+1, n being the identity's own key count.
     * Re-runs detection first, so a stale caller decision can
     * never cause a duplicate submission. Returns the number of keys added on
     * success; the [SdkWriteResult] three-valued contract holds
     * ([SdkWriteResult.Ambiguous] is never retried by anyone).
     */
    suspend fun provision(walletIdHex: String, identityId: ByteArray): SdkWriteResult<Int> {
        val idHex = identityKey(identityId)

        val snapshot = try {
            source.identityKeySnapshot(identityId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast(idHex, "identity key snapshot read failed", t)
        }
        when (classifyDashPayKeyState(snapshot)) {
            // Already satisfied (a concurrent run landed, or the caller's
            // decision was stale). Reported as Broadcast(0) — zero keys added
            // — so the memo records SATISFIED rather than burning a retry.
            DashPayKeyState.PRESENT -> return SdkWriteResult.Broadcast(0)
            DashPayKeyState.UNKNOWN ->
                return notBroadcast(idHex, "identity key layout not eligible for the DashPay retrofit", null)
            DashPayKeyState.MISSING -> Unit
        }
        val existing = checkNotNull(snapshot)

        // The identity's own rows (MISSING guarantees ids 0..n-1, all parseable).
        val ownRows = existing.keys.sortedBy { it.keyId }.map {
            checkNotNull(it.toIdentityPubkeyOrNull()) { "unparseable key row after classification" }
        }
        val firstKeyId = RegistrationKeys.dashPayFirstKeyId(ownRows)

        // PROOF-OF-SLOT GUARD. Re-derive each EXISTING key by its own type at its
        // key id and require it to reproduce the on-chain key. This proves the
        // wallet seed + identityIndex really is the slot this identity was
        // registered from, so the keys we are about to commit at n / n+1 will
        // re-derive at (identityIndex, n) / (identityIndex, n+1) for every
        // future contact request. A mismatch means we would put permanently
        // unusable keys on chain — abort without submitting.
        for (row in ownRows) {
            val reproduced = try {
                reproduces(walletIdHex, existing.identityIndex, row.keyType, row.keyId, row.pubkeyBytes)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return notBroadcast(idHex, "existing key #${row.keyId} could not be re-derived", t)
            }
            if (!reproduced) {
                return notBroadcast(
                    idHex,
                    "slot ${existing.identityIndex} does not reproduce existing key #${row.keyId}; " +
                        "refusing to add un-derivable DashPay keys",
                    null
                )
            }
        }

        // The pair: the ECDSA keys at key indices n / n+1 of the same slot.
        val pair = ArrayList<Pair<ByteArray, ByteArray>>(RegistrationKeys.DASHPAY_KEY_COUNT)
        // Everything past this point runs inside the scrub `finally` — the pair
        // carries raw private keys.
        try {
            try {
                for (keyId in firstKeyId until firstKeyId + RegistrationKeys.DASHPAY_KEY_COUNT) {
                    pair += source.deriveIdentityKeyPair(
                        walletIdHex,
                        RegistrationKeys.DASHPAY_KEY_TYPE,
                        existing.identityIndex,
                        keyId
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return notBroadcast(idHex, "DashPay key derivation failed", t)
            }

            // Canonical rows: ENCRYPTION at n, DECRYPTION at n+1, DashPay
            // contract bounds — the SDK's own builder, as a fresh registration.
            val dashPayRows = dashPayPairRows(ownRows, pair.map { it.second })
            check(dashPayRows.map { it.keyId } == listOf(firstKeyId, firstKeyId + 1)) {
                "unexpected DashPay row key ids ${dashPayRows.map { it.keyId }}"
            }

            return storeAndAdd(walletIdHex, identityId, pair, dashPayRows)
        } finally {
            // Every derived private key leaves no unscrubbed material behind,
            // on every exit path.
            pair.forEach { it.first.fill(0) }
        }
    }

    /**
     * Stores the new private keys, then submits the update that adds [rows]. The caller scrubs [pairs].
     */
    private suspend fun storeAndAdd(
        walletIdHex: String,
        identityId: ByteArray,
        pairs: List<Pair<ByteArray, ByteArray>>,
        rows: List<IdentityPubkey>,
        isForOpenRequest: Boolean = false
    ): SdkWriteResult<Int> {
        val idHex = identityKey(identityId)
        // MANDATORY KEY PERSIST before the transition — the FFI signer
        // resolves identity signing keys by LOOKUP (retrievePrivateKey by
        // pubkey hex), never by derivation, so an unstored key throws
        // SigningKeyUnavailable the moment anything tries to sign with it.
        // Only the new rows are stored; the identity's own keys are
        // already in the store (and are healed by
        // `ensureIdentityKeysSignable`, not here).
        //
        // WIPE FENCE: the persist AND the transition run under one permit,
        // so a Reset Wallet either refuses them or waits for them before
        // it verifies/erases the SDK secrets store.
        if (!secretWriteFence.tryAcquire("identity key update")) {
            return SdkWriteResult.NotBroadcast(REASON_WALLET_WIPE_IN_PROGRESS)
        }
        try {
            try {
                pairs.forEach { (privateKey, publicKey) ->
                    source.storeIdentityPrivateKey(walletIdHex, hexOf(publicKey), privateKey)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                // Nothing was submitted — provably pre-broadcast, retry-safe.
                return notBroadcast(idHex, "key persist failed", t)
            }
            if (secretWriteFence.isRaised) return SdkWriteResult.NotBroadcast(REASON_WALLET_WIPE_IN_PROGRESS)

            if (hasToGiveWay(identityId, isForOpenRequest)) return notBroadcast(idHex, REASON_APP_REQUEST, null)

            // THE state transition. Signed with a MASTER key Rust-side —
            // DPP accepts nothing else for an identity update.
            return try {
                source.addIdentityKeys(walletIdHex, identityId, rows)
                log.info(
                    "added keys (ids {}) to identity {}…",
                    rows.map { it.keyId },
                    idHex.take(8)
                )
                SdkWriteResult.Broadcast(rows.size)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                when (val classified = classifyBroadcastFailure(t)) {
                    is SdkWriteResult.NotBroadcast -> {
                        log.warn(
                            "identity key update for {}… rejected pre-broadcast",
                            idHex.take(8),
                            t
                        )
                        classified
                    }
                    else -> {
                        log.error(
                            "identity key update for {}… outcome unconfirmed — the IdentityUpdate MAY " +
                                "be on chain; NOT re-submitting this process (a duplicate key id would be " +
                                "rejected after paying the fee)",
                            idHex.take(8), t
                        )
                        SdkWriteResult.Ambiguous(t)
                    }
                }
            }
        } finally {
            secretWriteFence.release()
        }
    }

    /** [isForOpenRequest]: the open request is the one that waits for the keys. Unknown counts as yes. */
    private suspend fun hasToGiveWay(identityId: ByteArray, isForOpenRequest: Boolean): Boolean = try {
        appRequests.isAnyOpen && !isForOpenRequest ||
            appRequests.isAnyOnItsWay(org.bitcoinj.core.Base58.encode(identityId))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("the requests of apps cannot be read: {}", e.javaClass.simpleName)
        true
    }

    private fun notBroadcast(idHex: String, reason: String, cause: Throwable?): SdkWriteResult.NotBroadcast {
        log.info("identity key update for {}… not attempted ({})", idHex.take(8), reason, cause)
        return SdkWriteResult.NotBroadcast(reason, cause)
    }

    private fun identityKey(identityId: ByteArray): String =
        identityId.joinToString("") { "%02x".format(it) }

    companion object {
        private val log = LoggerFactory.getLogger(SdkDashPayKeyProvisioning::class.java)
        private const val REASON_APP_REQUEST = "an app's request comes first"

        /**
         * Retryable (provably pre-broadcast) provisioning attempts allowed per
         * process. Bounds the credit spend of a persistently failing identity
         * without wedging a wallet that hits one transient failure.
         */
        internal const val MAX_ATTEMPTS = 3
    }
}
