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

import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.tokens.DashPayPaymentAddressUpdate
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the Phase 3e DashPay write facade: the
 * flag/preflight orchestration and — most importantly — the
 * no-double-broadcast decision table. No native calls; the SDK write
 * surface is faked via [SdkDashPayWriteSource].
 *
 * Invariant under test: the dashj fallback (a [SdkWriteResult.NotBroadcast]
 * return) is produced ONLY on outcomes where the SDK provably submitted
 * nothing; every unprovable failure is [SdkWriteResult.Ambiguous].
 */
class SdkDashPayWritesTest {

    private val ownUserId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val toUserId = Identifier.from(ByteArray(32) { 2 }).toString()
    private val walletId = "ab".repeat(32)

    private class FakeSource(
        var boundWalletId: () -> String? = { null },
        var identityManaged: (String, ByteArray) -> Boolean = { _, _ -> false },
        var onSendContactRequest: (String, ByteArray, ByteArray) -> Unit = { _, _, _ -> },
        var onCreateOrUpdateProfile: (String, ByteArray, String?, String?, String?, ByteArray?, Boolean) -> Unit =
            { _, _, _, _, _, _, _ -> },
        /** Fee-ledger balance read; throws by default — the writes must not care. */
        var onIdentityCreditBalance: suspend (String) -> Long? = { error("balance read unavailable") }
    ) : SdkDashPayWriteSource {
        var balanceCalls = 0
        var boundCalls = 0
        var managedCalls = 0
        var broadcastCalls = 0
        var lastSender: ByteArray? = null
        var lastAvatarBytes: ByteArray? = null
        var lastRecipient: ByteArray? = null
        var lastWalletId: String? = null
        var lastProfileArgs: List<Any?>? = null
        var lastShieldedAddress: DashPayPaymentAddressUpdate? = null
        var profileJson: String? = null

        override suspend fun boundWalletIdOrNull(): String? {
            boundCalls++
            return boundWalletId()
        }

        override suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray): Boolean {
            managedCalls++
            return identityManaged(walletIdHex, identityId)
        }

        override suspend fun sendContactRequest(
            walletIdHex: String,
            senderIdentityId: ByteArray,
            recipientIdentityId: ByteArray
        ) {
            broadcastCalls++
            lastWalletId = walletIdHex
            lastSender = senderIdentityId
            lastRecipient = recipientIdentityId
            onSendContactRequest(walletIdHex, senderIdentityId, recipientIdentityId)
        }

        override suspend fun createOrUpdateProfile(
            walletIdHex: String,
            identityId: ByteArray,
            displayName: String?,
            publicMessage: String?,
            avatarUrl: String?,
            avatarBytes: ByteArray?,
            doCreate: Boolean,
            shieldedAddress: DashPayPaymentAddressUpdate
        ): String? {
            broadcastCalls++
            lastWalletId = walletIdHex
            lastAvatarBytes = avatarBytes
            lastShieldedAddress = shieldedAddress
            lastProfileArgs = listOf(identityId, displayName, publicMessage, avatarUrl, doCreate)
            onCreateOrUpdateProfile(
                walletIdHex, identityId, displayName, publicMessage, avatarUrl, avatarBytes, doCreate
            )
            return profileJson
        }

        override suspend fun identityCreditBalance(identityIdBase58: String): Long? {
            balanceCalls++
            return onIdentityCreditBalance(identityIdBase58)
        }
    }

    private fun config(enabled: Boolean?): DashPayConfig = mockk {
        if (enabled == null) {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES) } throws
                IllegalStateException("datastore unavailable")
        } else {
            coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES) } returns enabled
        }
    }

    /** A source in the fully-ready state: wallet bound, identity managed. */
    private fun readySource() = FakeSource(
        boundWalletId = { walletId },
        identityManaged = { _, _ -> true }
    )

    private fun writes(source: FakeSource, enabled: Boolean? = true) =
        SdkDashPayWrites(source, config(enabled))

    // ── classifyBroadcastFailure: the decision table itself ──────────────

    @Test
    fun classify_preBroadcastValidationErrors_areNotBroadcast() {
        val definitelyNotBroadcast = listOf(
            DashSdkError.InvalidParameter("bad id"),
            DashSdkError.InvalidState("wallet closed"),
            DashSdkError.NotFound("identity not found"),
            DashSdkError.NotImplemented("nope"),
            DashSdkError.PlatformWallet.InvalidHandle("stale handle"),
            // Documented by the SDK as definitive non-execution with
            // reservations released.
            DashSdkError.PlatformWallet.ShieldedBroadcastFailed("relay rejected"),
            DashSdkError.PlatformWallet.ShieldedNoRecordedAnchor("tree mid-block")
        )
        for (error in definitelyNotBroadcast) {
            val result = classifyBroadcastFailure(error)
            assertTrue(
                "${error.javaClass.simpleName} must be NotBroadcast",
                result is SdkWriteResult.NotBroadcast
            )
            assertSame(error, (result as SdkWriteResult.NotBroadcast).cause)
        }
    }

    @Test
    fun classify_identityKeyValidation_isNotBroadcast() {
        // The live S21 failure: the FFI validates the SENDER identity's key
        // set while BUILDING a contact request (before signing/submission)
        // and rejects identities without an ENCRYPTION-purpose key — every
        // dashj-created identity and Type-20 shielded-created identities.
        // Nothing was broadcast, and the dashj fallback derives DIP-15
        // encryption keys from the seed, so falling back is sufficient.
        val liveShape = DashSdkError.PlatformWallet.Generic(
            5000,
            "Invalid identity data: Identity has no enabled ECDSA_SECP256K1 encryption key"
        )
        val result = classifyBroadcastFailure(liveShape)
        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertSame(liveShape, (result as SdkWriteResult.NotBroadcast).cause)
    }

    /**
     * MO-973: the reason string must carry the ENGINE's message, because
     * "Invalid identity data" is overloaded and the classifier cannot tell
     * which one it has.
     *
     * The old reason stopped at "pre-broadcast identity-key validation
     * failure" — the contact-request reading — and that label was then
     * reported verbatim for a DPNS name registration, which needs no
     * encryption key at all. The field report (2026-09-10, testnet 12000007,
     * SM-A536B) therefore showed only our gloss, and because
     * `RestoreIdentityWorker` also threw via `error(...)` (no cause), the real
     * reason was unrecoverable from the log.
     *
     * That the message is overloaded is not a guess: the invitation
     * amount-cap rejection arrives with the same "Invalid identity data"
     * prefix (see InviteCreationFailureTest). Two different failures must not
     * produce the same reason.
     */
    @Test
    fun classify_invalidIdentityData_reasonCarriesTheEngineMessage() {
        val missingEncryptionKey = DashSdkError.PlatformWallet.Generic(
            5000,
            "Invalid identity data: Identity has no enabled ECDSA_SECP256K1 encryption key"
        )
        val amountCap = DashSdkError.PlatformWallet.Generic(
            5000,
            "Invalid identity data: invitation amount 25000000 exceeds the cap 5000000 duffs"
        )

        val a = classifyBroadcastFailure(missingEncryptionKey) as SdkWriteResult.NotBroadcast
        val b = classifyBroadcastFailure(amountCap) as SdkWriteResult.NotBroadcast

        assertTrue(
            "the reason must name the actual engine failure, got: ${a.reason}",
            a.reason.contains("no enabled ECDSA_SECP256K1 encryption key")
        )
        assertTrue(
            "the reason must name the actual engine failure, got: ${b.reason}",
            b.reason.contains("exceeds the cap")
        )
        assertFalse(
            "two different invalid-identity-data failures must not read alike",
            a.reason == b.reason
        )
    }

    /**
     * MO-972: the reason must not ASSERT an expiry nobody measured. Field log
     * (2026-09-10, testnet 12000007, HONOR PTP-N49): biometric authentication
     * at 11:49:16, this failure at 11:49:17 — one second — reported as
     * "Keystore auth window expired". There was no window to expire: this app
     * runs KeySecurityPolicy.DEVICE_BOUND, which has no auth gate. What that
     * OEM actually denies is the UNLOCKED_DEVICE_REQUIRED gate, which Android
     * reports with the identical exception — the same defect family as the
     * false-locked master alias. The label sent diagnosis the wrong way for
     * weeks. Nor may it claim the opposite: legacy blobs under the old
     * auth-gated alias reach this same arm, and for them the window is real.
     */
    @Test
    fun classify_userNotAuthenticated_doesNotClaimTheWindowExpired() {
        val liveShape = DashSdkError.PlatformWallet.Generic(
            5000,
            "SDK error: Protocol error: Generic Error: User not authenticated"
        )

        val result = classifyBroadcastFailure(liveShape) as SdkWriteResult.NotBroadcast

        assertFalse(
            "must not state an expiry as fact, got: ${result.reason}",
            result.reason.contains("expired")
        )
        assertFalse(
            "must not deny an auth window the legacy alias does have, got: ${result.reason}",
            result.reason.contains("no auth window")
        )
        assertTrue(
            "must still be recognisable as the auth-gate refusal, got: ${result.reason}",
            result.reason.contains("unauthenticated")
        )
        assertTrue(
            "must carry the engine message, got: ${result.reason}",
            result.reason.contains("User not authenticated")
        )
    }

    /**
     * MO-972, the other half: dashpay/platform#4643 classifies the
     * unlocked-device denial SDK-side, so the message that reaches us names
     * the alias and the KeyguardManager state instead of saying "User not
     * authenticated". Without an arm of its own this shape falls through to
     * the generic handling and the failure gets LESS legible than before the
     * SDK fix.
     */
    @Test
    fun classify_keystoreDeviceLockedDenial_isNotBroadcastAndNamesTheGate() {
        // Verbatim shape of KeystoreDeviceLockedException's message, as it
        // arrives wrapped by the FFI.
        val liveShape = DashSdkError.PlatformWallet.Generic(
            5000,
            "SDK error: Protocol error: Generic Error: Keystore denied 'decrypt' on " +
                "lock-bound alias 'org.dashfoundation.wallet.keys.devicebound' as " +
                "device-locked; KeyguardManager at throw time: isDeviceLocked=false " +
                "isKeyguardLocked=false (FALSE-LOCKED: device reports unlocked but " +
                "Keystore denied — Keystore2 lock-state misreporting; retryable " +
                "immediately)"
        )

        val result = classifyBroadcastFailure(liveShape)

        assertTrue("must be NotBroadcast, got $result", result is SdkWriteResult.NotBroadcast)
        val reason = (result as SdkWriteResult.NotBroadcast).reason
        assertTrue(
            "must say the device was considered locked, got: $reason",
            reason.contains("considers the device locked")
        )
        assertFalse(
            "must not blame an auth window this policy does not have, got: $reason",
            reason.contains("auth window expired")
        )
        assertTrue(
            "must carry the alias so the log says WHICH key, got: $reason",
            reason.contains("keys.devicebound")
        )
        assertSame(liveShape, result.cause)
    }

    /**
     * MO-1023: the transparent username path auto-resumes a tracked asset lock
     * only on the FALSE-LOCKED class. The predicates must agree with the
     * classifier's Keystore arms and tell the two lock states apart.
     */
    @Test
    fun keystoreRefusalPredicates_matchTheClassifierAndSplitLockState() {
        val falseLocked = DashSdkError.PlatformWallet.Generic(
            5000,
            "SDK error: Protocol error: Generic Error: Keystore denied 'decrypt' on " +
                "lock-bound alias 'org.dashfoundation.wallet.keys.devicebound' as " +
                "device-locked; KeyguardManager at throw time: isDeviceLocked=false " +
                "isKeyguardLocked=false (FALSE-LOCKED: device reports unlocked but " +
                "Keystore denied — Keystore2 lock-state misreporting; retryable " +
                "immediately)"
        )
        val genuinelyLocked = DashSdkError.PlatformWallet.Generic(
            5000,
            "SDK error: Protocol error: Generic Error: Keystore denied 'decrypt' on " +
                "lock-bound alias 'org.dashfoundation.wallet.keys.devicebound' as " +
                "device-locked; KeyguardManager at throw time: isDeviceLocked=true " +
                "isKeyguardLocked=true (genuinely locked — retry after unlock)"
        )
        val unauthenticated = RuntimeException("Generic Error: User not authenticated")
        val unrelated = RuntimeException("connection reset")

        for (t in listOf(falseLocked, genuinelyLocked, unauthenticated)) {
            assertTrue("$t must be a Keystore refusal", isKeystoreSigningRefusal(t))
            assertTrue(
                "the classifier must agree it is pre-broadcast: $t",
                classifyBroadcastFailure(t) is SdkWriteResult.NotBroadcast
            )
        }
        assertFalse(isKeystoreSigningRefusal(unrelated))

        assertTrue(isKeystoreFalseLockedRefusal(falseLocked))
        assertFalse("a genuinely locked device must not spin", isKeystoreFalseLockedRefusal(genuinelyLocked))
        assertFalse("no lock-state sample → never false-locked", isKeystoreFalseLockedRefusal(unauthenticated))
        assertFalse(isKeystoreFalseLockedRefusal(unrelated))
    }

    @Test
    fun classify_keystoreAuthWindowExpiry_isNotBroadcast() {
        // Pre-#4643 AAR lines (denial still unclassified), plus the genuinely
        // auth-gated paths that survive on an install predating the
        // DEVICE_BOUND switch. Signing runs during transition construction,
        // strictly before broadcast, so nothing was submitted and the dashj
        // fallback is safe.
        val liveShapes = listOf<Throwable>(
            DashSdkError.PlatformWallet.Generic(
                5000,
                "SDK error: Protocol error: Generic Error: User not authenticated"
            ),
            DashSdkError.ProtocolError("Generic Error: User not authenticated"),
            RuntimeException("User not authenticated")
        )
        for (error in liveShapes) {
            val result = classifyBroadcastFailure(error)
            assertTrue(
                "${error.javaClass.simpleName}(${error.message}) must be NotBroadcast",
                result is SdkWriteResult.NotBroadcast
            )
            assertSame(error, (result as SdkWriteResult.NotBroadcast).cause)
        }
    }

    @Test
    fun classify_shieldedNoteSelectionFailures_areNotBroadcast() {
        // The live Max-withdraw failure: rs-platform-wallet's shielded note
        // selection rejects the spend while CHOOSING notes — strictly before
        // proof generation or broadcast, with the selected notes released —
        // so it must surface as the retryable NotSent, not the terminal
        // "may have gone through" Ambiguous. Message-matched until the SDK
        // exposes typed errors.
        val liveShapes = listOf<Throwable>(
            // verbatim from the on-device incident log
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded withdraw failed: Insufficient shielded balance: " +
                    "available 29787148800, required 30062339200"
            ),
            // the sibling failure on the same note-selection path
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded withdraw failed: No unspent shielded notes available"
            )
        )
        for (error in liveShapes) {
            val result = classifyBroadcastFailure(error)
            assertTrue(
                "${error.javaClass.simpleName}(${error.message}) must be NotBroadcast",
                result is SdkWriteResult.NotBroadcast
            )
            assertSame(error, (result as SdkWriteResult.NotBroadcast).cause)
        }
    }

    @Test
    fun classify_assetLockCoinSelectionShort_isNotBroadcast() {
        // The live Max-shield failure: rs-platform-wallet's asset-lock coin
        // selection rejects the spend while BUILDING the asset-lock
        // transaction (asset_lock/build.rs map_builder_error promotes the
        // builder's InsufficientFunds shapes) — strictly before any
        // broadcast, nothing submitted — so it must surface as the
        // retryable NotSent, not the terminal "may have gone through"
        // Ambiguous. Note available == required: the message's `required`
        // excludes the L1 fee. Message-matched until the SDK exposes typed
        // errors.
        val liveShape = DashSdkError.PlatformWallet.WalletOperation(
            "shielded fund-from-asset-lock failed: asset lock coin selection is short: " +
                "available 58999510 duffs, required 58999510 duffs"
        )
        val result = classifyBroadcastFailure(liveShape)
        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertSame(liveShape, (result as SdkWriteResult.NotBroadcast).cause)
    }

    @Test
    fun classify_assetLockBuilderSigningFailure_isNotBroadcast() {
        // MO-1099 live shape (build 37, CoinJoin shield while the phone was
        // locked): the asset-lock BUILDER could not sign its L1 transaction,
        // so nothing was built or submitted. It used to fall through to
        // Ambiguous, leaving the migration waiting for a transfer that never
        // existed and then reporting it "unconfirmed".
        val liveShape = DashSdkError.PlatformWallet.Generic(
            99,
            "Asset lock transaction failed: Asset lock builder failed: Transaction builder error: " +
                "Signing failed: mnemonic resolver failed with code 3"
        )
        val result = classifyBroadcastFailure(liveShape)
        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(REASON_PRE_BROADCAST_ASSET_LOCK_SIGNING, (result as SdkWriteResult.NotBroadcast).reason)
        assertSame(liveShape, result.cause)

        // A signer failure in a LATER stage (the lock is already out) must not
        // be read as "nothing was broadcast".
        val laterStage = DashSdkError.PlatformWallet.WalletOperation(
            "shielded resume fund-from-asset-lock failed: SDK error: Protocol error: External signer " +
                "error: signer failed: mnemonic resolver failed with code 3"
        )
        assertTrue(classifyBroadcastFailure(laterStage) is SdkWriteResult.Ambiguous)
    }

    @Test
    fun classify_typedShortfalls_areNotBroadcast_withRetryableReasons() {
        // The int19+ AAR line raises TYPED shortfall errors where older
        // lines used WalletOperation message strings. Both types must land
        // on the NAMED retryable reasons the MAX top-up's one-shot
        // fee-adjusted retry keys off — a typed shortfall classified as
        // Ambiguous (or as an unnamed NotBroadcast reason) silently disables
        // that retry, which is exactly how the first live MAX test failed
        // on a message-shape mismatch. The classification must hold even if
        // a future engine empties the message text: the TYPE alone decides.
        val typedShapes = mapOf<Throwable, String>(
            DashSdkError.PlatformWallet.CoreInsufficientFunds(
                "Insufficient funds: available 100000, required 200000"
            ) to REASON_PRE_BROADCAST_BUILD_SHORTFALL,
            DashSdkError.PlatformWallet.AssetLockInsufficientFunds(
                "asset lock coin selection is short: available 58999510 duffs, " +
                    "required 58999510 duffs"
            ) to REASON_PRE_BROADCAST_ASSET_LOCK_SELECTION,
            // Message drift armor: same types, unrecognizable message.
            DashSdkError.PlatformWallet.CoreInsufficientFunds(
                ""
            ) to REASON_PRE_BROADCAST_BUILD_SHORTFALL,
            DashSdkError.PlatformWallet.AssetLockInsufficientFunds(
                "future engine wording"
            ) to REASON_PRE_BROADCAST_ASSET_LOCK_SELECTION
        )
        for ((error, expectedReason) in typedShapes) {
            val result = classifyBroadcastFailure(error)
            assertTrue(
                "${error.javaClass.simpleName}(${error.message}) must be NotBroadcast",
                result is SdkWriteResult.NotBroadcast
            )
            result as SdkWriteResult.NotBroadcast
            assertEquals(expectedReason, result.reason)
            assertSame(error, result.cause)
        }
    }

    @Test
    fun classify_shieldedBuildInputValidation_isNotBroadcast() {
        // The live invite-claim failure: a pre-v13 0.3 DASH invite note was
        // requested as the exit denomination, and rs-platform-wallet's
        // select_notes_for_denomination refused it against the active set —
        // BEFORE the Orchard build, the proof and the broadcast, with no note
        // reservation taken. Classifying this as Ambiguous told the user the
        // identity might be on chain and left the flow un-retryable in spirit;
        // it is provably terminal NotBroadcast.
        val liveShapes = listOf<Throwable>(
            // verbatim from the on-device claim log
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded identity-create-from-one-time-key failed: Shielded build error: " +
                    "denomination 30000000000 is not a member of the allowed exit-denomination " +
                    "set [3000000000, 10000000000, 25000000000, 50000000000, 100000000000]"
            ),
            // the sibling refusal on the same function: the denomination must
            // exceed the metered identity-create fee
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded identity-create-from-pool failed: Shielded build error: denomination " +
                    "3000000000 does not exceed the predicted identity-create fee 3100000000; " +
                    "the new identity would be created with a non-positive balance"
            ),
            // address decode / network guards, run before the operation starts
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded unshield failed: Shielded build error: invalid platform address: bad hrp"
            ),
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded unshield failed: Shielded build error: platform address network " +
                    "mismatch: mainnet address, wallet Testnet"
            ),
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded withdraw failed: Shielded build error: invalid core address: base58 error"
            ),
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded withdraw failed: Shielded build error: core address network mismatch: x"
            ),
            // note-value arithmetic guards in select_notes
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded transfer failed: Shielded build error: amount + fee overflows u64"
            ),
            // a third-party shield (Type 15 / 21) to this wallet's own Orchard address,
            // refused by resolve_shield_recipient before anything is built
            DashSdkError.PlatformWallet.WalletOperation(
                "shielded shield failed: Shielded build error: recipient belongs to this shielded " +
                    "account; use the self-shield entry point (no recipient) instead"
            ),
            // an earlier identity shield is unresolved: this one was never built
            DashSdkError.PlatformWallet.ShieldedIdentityDebitPending("earlier identity debit unresolved")
        )
        for (error in liveShapes) {
            val result = classifyBroadcastFailure(error)
            assertTrue(
                "${error.javaClass.simpleName}(${error.message}) must be NotBroadcast",
                result is SdkWriteResult.NotBroadcast
            )
            assertSame(error, (result as SdkWriteResult.NotBroadcast).cause)
        }
    }

    /**
     * The reason the rule above matches SPECIFIC refusals and not the
     * "Shielded build error" family: `identity_create_from_one_time_key` also
     * raises ShieldedBuildError AFTER a successful broadcast, when it
     * synthesizes the identity from an unexpected proof-result variant
     * (rs-platform-wallet shielded/operations.rs). That one MUST stay
     * Ambiguous — the identity is on chain.
     */
    @Test
    fun classify_postBroadcastShieldedBuildError_staysAmbiguous() {
        val postBroadcast = DashSdkError.PlatformWallet.WalletOperation(
            "shielded identity-create-from-one-time-key failed: Shielded build error: " +
                "invalid identity structure for the derived id"
        )
        val result = classifyBroadcastFailure(postBroadcast)
        assertTrue(result is SdkWriteResult.Ambiguous)
        assertSame(postBroadcast, (result as SdkWriteResult.Ambiguous).cause)
    }

    @Test
    fun classify_everythingElse_isAmbiguous() {
        val possiblyBroadcast = listOf<Throwable>(
            DashSdkError.NetworkError("connection reset"),
            DashSdkError.Timeout("dapi timeout"),
            DashSdkError.SerializationError("bad response payload"),
            DashSdkError.CryptoError("proof verification failed"),
            DashSdkError.ProtocolError("consensus error"),
            DashSdkError.DriveInternalError("drive error"),
            DashSdkError.InternalError("unknown"),
            DashSdkError.PlatformWallet.WalletOperation("wallet op failed"),
            DashSdkError.PlatformWallet.Generic(999, "generic"),
            // Documented by the SDK itself as "may already be on chain".
            DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("ambiguous"),
            DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("ambiguous"),
            RuntimeException("JNI blew up")
        )
        for (error in possiblyBroadcast) {
            val result = classifyBroadcastFailure(error)
            assertTrue(
                "${error.javaClass.simpleName} must be Ambiguous",
                result is SdkWriteResult.Ambiguous
            )
            assertSame(error, (result as SdkWriteResult.Ambiguous).cause)
        }
    }

    @Test
    fun classify_typedUnconfirmed_isAmbiguous_whateverItsDiagnosticSays() {
        // dashpay/platform#5556: the typed unconfirmed outcome embeds the SDK's unproven
        // diagnostic, which may read exactly like a pre-broadcast refusal.
        val preBroadcastLooking = listOf(
            "no private key stored for key 1",
            "Invalid identity data: no encryption key",
            "Insufficient funds: available 1, required 2",
            "asset lock coin selection is short",
            "SPV client not started",
            "invalid platform address",
            "User not authenticated"
        )
        for (diagnostic in preBroadcastLooking) {
            val errors = listOf<Throwable>(
                DashSdkError.StateTransitionResultUnconfirmed(diagnostic),
                DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed(diagnostic),
                DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed(diagnostic),
                DashSdkError.PlatformWallet.MasternodeWithdrawalUnconfirmed(diagnostic),
                RuntimeException(diagnostic, DashSdkError.StateTransitionResultUnconfirmed(diagnostic))
            )
            for (error in errors) {
                assertTrue("$diagnostic must stay unconfirmed", isSubmissionOutcomeUnconfirmed(error))
                val result = classifyBroadcastFailure(error)
                assertTrue("${error.javaClass.simpleName}($diagnostic) must be Ambiguous", result is SdkWriteResult.Ambiguous)
                assertSame(error, (result as SdkWriteResult.Ambiguous).cause)
            }
        }
        assertFalse(isSubmissionOutcomeUnconfirmed(DashSdkError.Timeout("dapi timeout")))
        assertFalse(isSubmissionOutcomeUnconfirmed(DashSdkError.PlatformWallet.PublicContactRequestUnconfirmed("held")))
        assertFalse(isSubmissionOutcomeUnconfirmed(RuntimeException("state transition outcome is unconfirmed")))
    }

    @Test
    fun classify_platformShieldCapacityExceeded_isNotBroadcast_directAndWrapped() {
        val direct = DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded("capacity exceeded")
        val wrapped = RuntimeException("shield failed", direct)
        for (error in listOf<Throwable>(direct, wrapped)) {
            val result = classifyBroadcastFailure(error)
            assertTrue("${error.javaClass.simpleName} must be NotBroadcast", result is SdkWriteResult.NotBroadcast)
            result as SdkWriteResult.NotBroadcast
            assertEquals(REASON_PLATFORM_SHIELD_CAPACITY_EXCEEDED, result.reason)
            assertSame(error, result.cause)
        }
    }

    @Test
    fun classify_unconfirmedWrappingPlatformShieldCapacityExceeded_staysAmbiguous() {
        val capacity = DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded("capacity exceeded")
        val errors = listOf<Throwable>(
            DashSdkError.StateTransitionResultUnconfirmed("unproven", capacity),
            DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("unproven", capacity),
            // The capacity error outermost, an unconfirmed outcome deeper in the chain.
            DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded(
                "capacity exceeded",
                DashSdkError.StateTransitionResultUnconfirmed("unproven")
            )
        )
        for (error in errors) {
            val result = classifyBroadcastFailure(error)
            assertTrue("${error.javaClass.simpleName} must be Ambiguous", result is SdkWriteResult.Ambiguous)
            assertSame(error, (result as SdkWriteResult.Ambiguous).cause)
        }
    }

    /**
     * The 5.2 SDK's typed shielded-spend refusals, all raised before any note is reserved or
     * anything built (so before submission): each is NotBroadcast with its own reason, and the
     * External Send maps it to an editable NotSent. Messages are the Rust Display texts.
     */
    @Test
    fun classify_typedShieldedPreSubmissionRefusals_areNotBroadcast() {
        val cases = listOf(
            Triple(
                DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange(
                    "Shielded withdrawal amount 1 is outside the allowed range 2 to 3"
                ),
                REASON_SHIELDED_WITHDRAWAL_AMOUNT_OUT_OF_RANGE,
                NotSentReason.GENERIC
            ),
            Triple(
                DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes(
                    "Shielded spend needs 7 notes, more than the 6 one transition can spend"
                ),
                REASON_SHIELDED_SPEND_TOO_MANY_NOTES,
                NotSentReason.GENERIC
            ),
            Triple(
                DashSdkError.PlatformWallet.ShieldedMerkleWitnessUnavailable(
                    "Shielded Merkle witness unavailable: no checkpoint of the commitment tree covers the note"
                ),
                REASON_SHIELDED_MERKLE_WITNESS_UNAVAILABLE,
                NotSentReason.NOT_SYNCED
            ),
            Triple(
                DashSdkError.PlatformWallet.ShieldedPlanChanged("Shielded spend plan changed"),
                REASON_SHIELDED_PLAN_CHANGED,
                NotSentReason.BALANCE_CHANGED
            )
        )
        for ((error, reason, notSent) in cases) {
            val result = classifyBroadcastFailure(error)
            assertTrue("${error.javaClass.simpleName} must be NotBroadcast", result is SdkWriteResult.NotBroadcast)
            result as SdkWriteResult.NotBroadcast
            assertEquals(reason, result.reason)
            assertSame(error, result.cause)
            assertEquals(error.javaClass.simpleName, notSent, notSentReasonFor(result))
        }
    }

    /** An unconfirmed submission still wins over each typed refusal, wherever it sits in the chain. */
    @Test
    fun classify_unconfirmedOutcome_winsOverTypedShieldedRefusals() {
        val refusals = listOf<(Throwable?) -> Throwable>(
            { DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange("out of range", it) },
            { DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes("too many notes", it) },
            { DashSdkError.PlatformWallet.ShieldedMerkleWitnessUnavailable("no witness", it) }
        )
        for (refusal in refusals) {
            val errors = listOf(
                DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("unproven", refusal(null)),
                refusal(DashSdkError.StateTransitionResultUnconfirmed("unproven"))
            )
            for (error in errors) {
                val result = classifyBroadcastFailure(error)
                assertTrue("${error.javaClass.simpleName} must be Ambiguous", result is SdkWriteResult.Ambiguous)
                assertSame(error, (result as SdkWriteResult.Ambiguous).cause)
            }
        }
    }

    @Test
    fun classify_insufficientAddressBalance_isNotBroadcast_withStaticReason() {
        // dpp AddressNotEnoughFundsError as rs-sdk fetch_inputs_with_nonce raises it when a
        // cached Platform-address balance is stale; the Display names the address.
        val address = "tdash1kzm3e3vqq5h3wtwm6kj4r8xsjv3mnfqx7cvv8g"
        val shapes = listOf<Throwable>(
            DashSdkError.ProtocolError(
                "Protocol error: consensus error: Insufficient address balance for $address: " +
                    "has 1000, requires at least 2000"
            ),
            DashSdkError.PlatformWallet.WalletOperation(
                "Failed to top up identity from addresses: Insufficient address balance for " +
                    "$address: has 1000, requires at least 2000"
            )
        )
        for (error in shapes) {
            val result = classifyBroadcastFailure(error)
            assertTrue("${error.javaClass.simpleName} must be NotBroadcast", result is SdkWriteResult.NotBroadcast)
            result as SdkWriteResult.NotBroadcast
            assertEquals(REASON_PRE_BROADCAST_BUILD_SHORTFALL, result.reason)
            assertFalse("the reason must not carry the address", result.reason.contains(address))
            assertFalse(result.reason.contains("Insufficient address balance"))
            assertSame(error, result.cause)
        }
    }

    @Test
    fun classify_insufficientIdentityCredits_isNotBroadcast_withStaticReason() {
        val identityId = "8tB4nDJdwZ6r5n5o5GkZ5W5YH9K3XB3vZ2q6Wc6tqGQX"
        val error = DashSdkError.PlatformWallet.InsufficientIdentityCredits(
            identityId = identityId,
            requiredCredits = 2_000_000uL,
            availableCredits = 1_000_000uL
        )
        val result = classifyBroadcastFailure(error)
        assertTrue(result is SdkWriteResult.NotBroadcast)
        result as SdkWriteResult.NotBroadcast
        assertEquals(REASON_PRE_BROADCAST_BUILD_SHORTFALL, result.reason)
        assertFalse("the reason must not carry the identity", result.reason.contains(identityId))
        assertSame(error, result.cause)
    }

    @Test
    fun classify_identityShieldNonceFetchFailure_isNotBroadcast() {
        val error = DashSdkError.PlatformWallet.WalletOperation(
            "shielded shield from identity to recipient failed: Shielded build error: " +
                "fetch identity nonce: Dapi client error: no available addresses to use"
        )
        val result = classifyBroadcastFailure(error)
        assertTrue(result is SdkWriteResult.NotBroadcast)
        result as SdkWriteResult.NotBroadcast
        assertEquals("pre-broadcast shielded build-input validation failure", result.reason)
        assertSame(error, result.cause)
    }

    @Test
    fun classify_newPreBroadcastShapes_wrappedInUnconfirmed_stayAmbiguous() {
        // The unconfirmed arm runs first: a possibly executed submission whose diagnostic
        // reads like one of the new pre-broadcast refusals must stay Ambiguous.
        val credits = DashSdkError.PlatformWallet.InsufficientIdentityCredits(
            identityId = "id",
            requiredCredits = 2uL,
            availableCredits = 1uL
        )
        val errors = listOf<Throwable>(
            DashSdkError.StateTransitionResultUnconfirmed("Insufficient address balance for a: has 1, requires at least 2"),
            DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("Insufficient address balance for a"),
            DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("fetch identity nonce: timeout"),
            DashSdkError.StateTransitionResultUnconfirmed("unproven", credits),
            DashSdkError.PlatformWallet.InsufficientIdentityCredits(
                identityId = "id",
                requiredCredits = 2uL,
                availableCredits = 1uL,
                cause = DashSdkError.StateTransitionResultUnconfirmed("unproven")
            )
        )
        for (error in errors) {
            val result = classifyBroadcastFailure(error)
            assertTrue("${error.javaClass.simpleName}(${error.message}) must be Ambiguous", result is SdkWriteResult.Ambiguous)
            assertSame(error, (result as SdkWriteResult.Ambiguous).cause)
        }
    }

    // ── Preflight: everything before the broadcast is NotBroadcast ───────

    @Test
    fun flagOff_isNotBroadcast_andNeverTouchesSdk() = runBlocking {
        val source = readySource()
        val writes = writes(source, enabled = false)

        assertTrue(writes.sendContactRequest(ownUserId, toUserId) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.boundCalls + source.managedCalls + source.broadcastCalls)
    }

    @Test
    fun flagOff_editProfile_stillWritesThroughTheSdk() = runBlocking {
        // Edit Profile has no dashj path any more: the flag no longer gates it.
        for (enabled in listOf(false, null)) {
            val source = readySource()
            val result = writes(source, enabled = enabled).createOrUpdateProfile(
                ownUserId, "d", null, null, avatarBytes = null, doCreate = true
            )
            assertTrue(result is SdkWriteResult.Broadcast)
            assertEquals(1, source.broadcastCalls)
        }
    }

    @Test
    fun flagReadFailure_isNotBroadcast_andNeverTouchesSdk() = runBlocking {
        val source = readySource()
        val writes = writes(source, enabled = null)

        assertTrue(writes.sendContactRequest(ownUserId, toUserId) is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.boundCalls + source.managedCalls + source.broadcastCalls)
    }

    @Test
    fun malformedIdentityIds_areNotBroadcast_withoutSdkCalls() = runBlocking {
        val source = readySource()
        val writes = writes(source)

        assertTrue(writes.sendContactRequest("not-base58!!", toUserId) is SdkWriteResult.NotBroadcast)
        assertTrue(writes.sendContactRequest(ownUserId, "not-base58!!") is SdkWriteResult.NotBroadcast)
        assertTrue(
            writes.createOrUpdateProfile("not-base58!!", null, null, null, null, true)
                is SdkWriteResult.NotBroadcast
        )
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun walletNotBound_isNotBroadcast_withoutBroadcastAttempt() = runBlocking {
        val source = FakeSource(boundWalletId = { null })
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun boundLookupFailure_isNotBroadcast_withoutBroadcastAttempt() = runBlocking {
        val source = FakeSource(boundWalletId = { throw IllegalStateException("bootstrap failed") })
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun identityNotManaged_isNotBroadcast_withoutBroadcastAttempt() = runBlocking {
        val source = FakeSource(
            boundWalletId = { walletId },
            identityManaged = { _, _ -> false }
        )
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.managedCalls)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun identityManagedCheckFailure_isNotBroadcast_withoutBroadcastAttempt() = runBlocking {
        val source = FakeSource(
            boundWalletId = { walletId },
            identityManaged = { _, _ -> throw DashSdkError.InternalError("snapshot failed") }
        )
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(0, source.broadcastCalls)
    }

    @Test
    fun avatarWithoutBytes_goesThroughTheSdk_withNullBytes() = runBlocking {
        // An unchanged avatarUrl without bytes keeps the stored hashes (the SDK overlay);
        // Edit Profile refuses a changed one before it gets here.
        val source = readySource()
        val result = writes(source).createOrUpdateProfile(
            ownUserId, "name", "msg", "https://a/b.png", avatarBytes = null, doCreate = false
        )

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.broadcastCalls)
        assertNull(source.lastAvatarBytes)
        assertEquals("https://a/b.png", source.lastProfileArgs?.get(3))
        assertSame(DashPayPaymentAddressUpdate.Keep, source.lastShieldedAddress)
    }

    // ── Broadcast attempt outcomes ────────────────────────────────────────

    @Test
    fun sendContactRequest_success_isBroadcast_withMappedIds() = runBlocking {
        val source = readySource()
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.broadcastCalls)
        assertEquals(walletId, source.lastWalletId)
        assertArrayEquals(Identifier.from(ownUserId).toBuffer(), source.lastSender)
        assertArrayEquals(Identifier.from(toUserId).toBuffer(), source.lastRecipient)
    }

    @Test
    fun createOrUpdateProfile_success_isBroadcast_withMappedArgs() = runBlocking {
        val source = readySource()
        val result = writes(source).createOrUpdateProfile(
            ownUserId, "Alice", null, "https://a/b.png",
            avatarBytes = null, doCreate = true
        )

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.broadcastCalls)
        val (identityId, displayName, publicMessage, avatarUrl, doCreate) = source.lastProfileArgs!!
        assertArrayEquals(Identifier.from(ownUserId).toBuffer(), identityId as ByteArray)
        assertEquals("Alice", displayName)
        assertNull(publicMessage)
        assertEquals("https://a/b.png", avatarUrl)
        assertEquals(true, doCreate)
    }

    // ── Fee ledger (log-only credit snapshots) ───────────────────────────

    @Test
    fun feeLedger_snapshotsAroundABroadcastWrite() = runBlocking {
        val balances = ArrayDeque(listOf(2_693_390_540L, 2_683_390_540L))
        val source = readySource().apply { onIdentityCreditBalance = { balances.removeFirst() } }

        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(2, source.balanceCalls)
    }

    @Test
    fun feeLedger_skipsThePostReadWhenProvablyNothingWasSubmitted() = runBlocking {
        val source = readySource().apply {
            onIdentityCreditBalance = { 1_000L }
            onSendContactRequest = { _, _, _ -> throw DashSdkError.InvalidParameter("bad recipient") }
        }

        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.balanceCalls)
    }

    @Test
    fun feeLedger_readFailuresNeverChangeTheResult() = runBlocking {
        // readySource()'s default balance read throws.
        val source = readySource().apply {
            onCreateOrUpdateProfile = { _, _, _, _, _, _, _ -> throw DashSdkError.NetworkError("dropped") }
        }

        val result = writes(source).createOrUpdateProfile(
            ownUserId, "Alice", null, null,
            avatarBytes = null, doCreate = false
        )

        assertTrue(result is SdkWriteResult.Ambiguous)
        assertEquals(1, source.broadcastCalls)
        assertEquals(2, source.balanceCalls)
    }

    // ── Accept direction (Phase 3g) ───────────────────────────────────────
    //
    // Accepting an incoming contact request in this app IS the reciprocal
    // sendContactRequest (every accept UI action funnels into
    // PlatformDocumentBroadcastService.sendContactRequest with
    // toUserId = the requester), so the accept write is served by the same
    // facade method. These tests lock in that contract: the reciprocal
    // direction maps ids exactly like a plain send, and a pre-broadcast SDK
    // rejection of the reciprocal still falls back cleanly to dashj.

    @Test
    fun acceptDirection_reciprocalSend_isBroadcast_withRequesterAsRecipient() = runBlocking {
        // The accept flow calls sendContactRequest(own = us, to = requester):
        // the original REQUESTER becomes the recipient of the reciprocal.
        val requesterUserId = Identifier.from(ByteArray(32) { 7 }).toString()
        val source = readySource()
        val result = writes(source).sendContactRequest(ownUserId, requesterUserId)

        assertTrue(result is SdkWriteResult.Broadcast)
        assertEquals(1, source.broadcastCalls)
        assertArrayEquals(Identifier.from(ownUserId).toBuffer(), source.lastSender)
        assertArrayEquals(Identifier.from(requesterUserId).toBuffer(), source.lastRecipient)
    }

    @Test
    fun acceptDirection_preBroadcastRejection_isNotBroadcast_dashjFallbackSafe() = runBlocking {
        // If the SDK ever rejects a reciprocal send pre-broadcast (e.g. it
        // wants its dedicated accept API instead), the accept flow must fall
        // back to the unchanged dashj path — not error out.
        val requesterUserId = Identifier.from(ByteArray(32) { 7 }).toString()
        val source = readySource().apply {
            onSendContactRequest = { _, _, _ ->
                throw DashSdkError.InvalidState("incoming request pending; use accept")
            }
        }
        val result = writes(source).sendContactRequest(ownUserId, requesterUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun broadcastValidationFailure_isNotBroadcast_dashjFallbackSafe() = runBlocking {
        val source = readySource().apply {
            onSendContactRequest = { _, _, _ -> throw DashSdkError.InvalidParameter("bad recipient") }
        }
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun acceptDirection_keystoreAuthWindowExpiry_isNotBroadcast_dashjFallbackSafe() = runBlocking {
        // Pressing Accept outside the 30 s Keystore auth window must fall
        // back to the legacy dashj path instead of dead-ending as Ambiguous.
        val requesterUserId = Identifier.from(ByteArray(32) { 7 }).toString()
        val source = readySource().apply {
            onSendContactRequest = { _, _, _ ->
                throw DashSdkError.PlatformWallet.Generic(
                    5000,
                    "SDK error: Protocol error: Generic Error: User not authenticated"
                )
            }
        }
        val result = writes(source).sendContactRequest(ownUserId, requesterUserId)

        assertTrue(result is SdkWriteResult.NotBroadcast)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun broadcastNetworkFailure_isAmbiguous_noDashjFallback() = runBlocking {
        val source = readySource().apply {
            onSendContactRequest = { _, _, _ -> throw DashSdkError.NetworkError("conn dropped mid-submit") }
        }
        val result = writes(source).sendContactRequest(ownUserId, toUserId)

        assertTrue(result is SdkWriteResult.Ambiguous)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun profileBroadcastTimeout_isAmbiguous_noDashjFallback() = runBlocking {
        val source = readySource().apply {
            onCreateOrUpdateProfile = { _, _, _, _, _, _, _ -> throw DashSdkError.Timeout("submit timeout") }
        }
        val result = writes(source).createOrUpdateProfile(
            ownUserId, "Alice", null, null,
            avatarBytes = null, doCreate = false
        )

        assertTrue(result is SdkWriteResult.Ambiguous)
        assertEquals(1, source.broadcastCalls)
    }

    @Test
    fun everyOutcome_makesAtMostOneBroadcastAttempt() = runBlocking {
        // The facade must never retry internally — retries are the caller's
        // (and only for NotBroadcast, via the dashj path).
        val outcomes = listOf<(String, ByteArray, ByteArray) -> Unit>(
            { _, _, _ -> },
            { _, _, _ -> throw DashSdkError.InvalidParameter("x") },
            { _, _, _ -> throw DashSdkError.NetworkError("x") },
            { _, _, _ -> throw RuntimeException("x") }
        )
        for (outcome in outcomes) {
            val source = readySource().apply { onSendContactRequest = outcome }
            writes(source).sendContactRequest(ownUserId, toUserId)
            assertEquals(1, source.broadcastCalls)
        }
    }

    @Test
    fun resultTypes_partitionCorrectly() {
        // Compile-time-ish sanity: Broadcast is success, the other two are
        // failures with distinct fallback semantics.
        val broadcast: SdkWriteResult<Unit> = SdkWriteResult.Broadcast(Unit)
        val notBroadcast: SdkWriteResult<Unit> = SdkWriteResult.NotBroadcast("flag off")
        val ambiguous: SdkWriteResult<Unit> = SdkWriteResult.Ambiguous(RuntimeException())

        assertTrue(broadcast is SdkWriteResult.Broadcast)
        assertFalse(notBroadcast is SdkWriteResult.Ambiguous)
        assertFalse(ambiguous is SdkWriteResult.NotBroadcast)
    }

    // ── Shielded address publish (MO-1243) ───────────────────────────────

    @Test
    fun editProfile_keepsThePublishedShieldedAddress() = runBlocking {
        val source = readySource()
        writes(source).createOrUpdateProfile(
            ownUserId, "Alice", null, null, avatarBytes = null, doCreate = false
        )
        assertSame(DashPayPaymentAddressUpdate.Keep, source.lastShieldedAddress)
    }

    @Test
    fun publishShieldedAddress_setsOnlyTheAddress_noTextOrAvatarFields_andIgnoresTheWritesFlag() = runBlocking {
        val address = ByteArray(43) { 5 }
        val source = readySource().apply { profileJson = """{"shieldedAddress":"05"}""" }

        val result = writes(source, enabled = false).publishShieldedAddress(
            ownUserId, doCreate = false, shieldedAddress = address
        )

        assertEquals(SdkWriteResult.Broadcast<String?>("""{"shieldedAddress":"05"}"""), result)
        assertEquals(DashPayPaymentAddressUpdate.Set(address), source.lastShieldedAddress)
        assertNull(source.lastAvatarBytes)
        val (identityId, displayName, publicMessage, avatarUrl, doCreate) = source.lastProfileArgs!!
        assertArrayEquals(Identifier.from(ownUserId).toBuffer(), identityId as ByteArray)
        // Null text and avatar fields: the SDK overlay keeps what Platform holds.
        assertNull(displayName)
        assertNull(publicMessage)
        assertNull(avatarUrl)
        assertEquals(false, doCreate)
    }

    @Test
    fun publishShieldedAddress_create_sendsTheAddressAlone() = runBlocking {
        val address = ByteArray(43) { 6 }
        val source = readySource()

        writes(source).publishShieldedAddress(ownUserId, doCreate = true, shieldedAddress = address)

        assertEquals(DashPayPaymentAddressUpdate.Set(address), source.lastShieldedAddress)
        assertNull(source.lastAvatarBytes)
        val (_, displayName, publicMessage, avatarUrl, doCreate) = source.lastProfileArgs!!
        assertNull(displayName)
        assertNull(publicMessage)
        assertNull(avatarUrl)
        assertEquals(true, doCreate)
    }

    @Test
    fun editProfile_returnsTheMergedProfileJsonTheSdkWrote() = runBlocking {
        val source = readySource().apply { profileJson = """{"displayName":"Alice"}""" }

        val result = writes(source).createOrUpdateProfile(
            ownUserId, null, null, null, avatarBytes = null, doCreate = false
        )

        assertEquals(SdkWriteResult.Broadcast<String?>("""{"displayName":"Alice"}"""), result)
    }

    @Test
    fun publishShieldedAddress_aDroppedConnection_isAmbiguous() = runBlocking {
        val source = readySource().apply {
            onCreateOrUpdateProfile = { _, _, _, _, _, _, _ -> throw DashSdkError.NetworkError("dropped") }
        }

        val result = writes(source).publishShieldedAddress(
            ownUserId, doCreate = true, shieldedAddress = ByteArray(43)
        )

        assertTrue(result is SdkWriteResult.Ambiguous)
    }
}
