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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.AppenderBase
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.payments.FundingSelectionLock
import de.schildbach.wallet.service.platform.DashPayProfileWriteLock
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.work.PublishWorkDecision
import de.schildbach.wallet.service.platform.work.publishWorkDecision
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.slf4j.LoggerFactory

/**
 * MO-1243: the automatic publish of the identity's shielded address on its DashPay profile.
 * The Platform profile is simulated by [FakeSource]: a write merges onto it like the SDK
 * (set fields overlay, unset ones stay, the avatar hashes stay with an unchanged URL).
 */
class ShieldedAddressPublisherTest {

    companion object {
        private const val NETWORK = "org.dash.dash.test"
        private val IDENTITY = Identifier.from(ByteArray(32) { 1 }).toString()
        private val OTHER_IDENTITY = Identifier.from(ByteArray(32) { 2 }).toString()
        private val WALLET = "ab".repeat(32)
        private val OTHER_WALLET = "cd".repeat(32)
        private val ADDRESS = ByteArray(43) { 3 }
        private val OTHER_ADDRESS = ByteArray(43) { 4 }
        private val CONTRACT = SdkProfileMapping.minimalDashPayContract(Identifier.from(ByteArray(32) { 9 }))
        private val AVATAR_HASH = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        private const val CREATED_AT = 1_700_000_000_000L

        /** A Platform profile as the SDK search returns it. */
        fun profile(
            shielded: ByteArray?,
            displayName: String? = "Alice",
            publicMessage: String? = "hi",
            avatarUrl: String? = "https://x/y.png",
            avatarHash: String? = AVATAR_HASH,
            createdAt: Long = CREATED_AT,
            owner: String = IDENTITY
        ): OwnProfileRead {
            val fields = buildList {
                add("\"\$id\":\"$OTHER_IDENTITY\"")
                add("\"\$ownerId\":\"$owner\"")
                add("\"\$createdAt\":$createdAt")
                add("\"\$updatedAt\":${createdAt + 1}")
                displayName?.let { add("\"displayName\":\"$it\"") }
                publicMessage?.let { add("\"publicMessage\":\"$it\"") }
                avatarUrl?.let { add("\"avatarUrl\":\"$it\"") }
                avatarHash?.let { add("\"avatarHash\":\"$it\"") }
                shielded?.let { add("\"shieldedAddress\":\"${java.util.Base64.getEncoder().encodeToString(it)}\"") }
            }
            return checkNotNull(
                SdkProfileMapping.ownProfileFromJson("[{${fields.joinToString(",")}}]", Identifier.from(owner), CONTRACT)
            )
        }
    }

    /** A publish write: the shielded address and nothing else (no text or avatar field). */
    private data class Write(
        val doCreate: Boolean,
        val address: ByteArray
    )

    private class FakeSource : ShieldedAddressPublishSource {
        override var network: String = NETWORK
        var enabled = true
        var identity: String? = IDENTITY
        var walletIdHex = WALLET

        /** The wallet bound now; null = the one [prepareAddress] reports. */
        var boundWallet: String? = null

        /** No single wallet bound right now (a recreate awaiting its rebind, or more than one). */
        var unbound = false
        var address = ADDRESS
        var runtimeReady = true
        var supported: () -> Boolean = { true }

        /** The profile on Platform; null = none. */
        @Volatile
        var platform: OwnProfileRead? = null
        var readFailure: Throwable? = null
        var beforeRead: suspend () -> Unit = {}
        var beforeWrite: suspend () -> Unit = {}

        /** The write's outcome; by default it lands on [platform] and is Broadcast. */
        var onWrite: suspend (Write) -> SdkWriteResult<String?> = { land(it) }

        var recorded: String? = null
        val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val writes = mutableListOf<Write>()
        val reconciled = mutableListOf<DashPayProfile>()

        fun land(write: Write): SdkWriteResult<String?> {
            val existing = platform
            check(write.doCreate == (existing == null)) { "create of an existing profile / update of none" }
            platform = profile(
                shielded = write.address,
                // Unset fields stay as Platform has them NOW (the SDK overlay).
                displayName = existing?.displayName,
                publicMessage = existing?.publicMessage,
                avatarUrl = existing?.avatarUrl,
                // The SDK keeps the stored hashes with an unchanged avatarUrl and no bytes.
                avatarHash = if (existing?.document?.data?.containsKey("avatarHash") == true) AVATAR_HASH else null,
                createdAt = existing?.document?.createdAt ?: (CREATED_AT + 5)
            )
            return SdkWriteResult.Broadcast("{}")
        }

        override suspend fun shieldedEnabled(): Boolean = enabled
        override suspend fun publishableIdentityId(): String? = identity

        override suspend fun boundWalletIdHex(): String? = if (unbound) null else boundWallet ?: walletIdHex

        override suspend fun prepareAddress(identityId: String): PreparedIdentityShieldedAddress? {
            calls += "prepare"
            return if (runtimeReady) PreparedIdentityShieldedAddress(walletIdHex, address) else null
        }

        override suspend fun shieldedAddressSupported(walletIdHex: String): Boolean {
            calls += "support"
            return supported()
        }

        override suspend fun readProfile(identityId: String): OwnProfileRead? {
            calls += "read"
            beforeRead()
            readFailure?.let { throw it }
            return platform
        }

        override suspend fun writeProfile(
            identityId: String,
            doCreate: Boolean,
            address: ByteArray
        ): SdkWriteResult<String?> {
            calls += "write"
            beforeWrite()
            val write = Write(doCreate, address.copyOf())
            writes += write
            return onWrite(write)
        }

        override suspend fun reconcileLocal(identityId: String, profile: OwnProfileRead) {
            calls += "reconcile"
            reconciled += DashPayProfile.fromDocument(profile.document, "alice")
        }

        override suspend fun recordedKey(): String? = recorded

        override suspend fun record(key: String) {
            calls += "record"
            recorded = key
        }
    }

    private val lock = DashPayProfileWriteLock()

    private val funding = FundingSelectionLock()

    private fun publisher(source: FakeSource) = ShieldedAddressPublisher(source, lock, funding)

    private fun target(network: String = NETWORK, wallet: String = WALLET, identity: String = IDENTITY) =
        ShieldedAddressPublishTarget(network, wallet, identity)

    // ── AC1: publishes ───────────────────────────────────────────────────

    @Test
    fun newUsername_publishes_verifies_reconciles_andRecords() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.Published, outcome)
        assertEquals(1, source.writes.size)
        assertArrayEquals(ADDRESS, source.writes.single().address)
        assertArrayEquals(ADDRESS, source.platform?.shieldedAddress)
        // read, write, read back, then the local row and the record
        assertEquals(listOf("prepare", "support", "read", "write", "read", "reconcile", "record"), source.calls)
        assertEquals(ShieldedAddressPublishRecord.key(target(), ADDRESS), source.recorded)
    }

    @Test
    fun existingUsernameOnUpgrade_publishesOnce_andARepeatLaunchDoesNotWriteOrAskPlatform() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }
        val publisher = publisher(source)

        assertEquals(ShieldedAddressPublishOutcome.Published, publisher.publish(target()))
        source.calls.clear()
        assertEquals(ShieldedAddressPublishOutcome.AlreadyRecorded, publisher.publish(target()))

        assertEquals(1, source.writes.size)
        assertEquals(listOf("prepare"), source.calls)
    }

    @Test
    fun theSameAddressAlreadyPublished_noWrite_successRecorded() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = ADDRESS) }

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.AlreadyPublished, outcome)
        assertTrue(source.writes.isEmpty())
        assertEquals(ShieldedAddressPublishRecord.key(target(), ADDRESS), source.recorded)
        assertEquals(1, source.reconciled.size)
    }

    @Test
    fun aDifferentAddressPublished_isLeftAsItIs_noWrite_nothingRecorded_notRetried() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = OTHER_ADDRESS) }
        val publisher = publisher(source)

        val outcome = publisher.publish(target())

        assertEquals(
            ShieldedAddressPublishOutcome.Skipped(ShieldedAddressPublisher.SKIPPED_DIFFERENT_ADDRESS),
            outcome
        )
        // Terminal for this trigger: the worker ends without a WorkManager retry.
        assertEquals(PublishWorkDecision.SUCCESS, publishWorkDecision(outcome, 0))
        assertTrue(source.writes.isEmpty())
        assertNull(source.recorded)
        assertTrue(source.reconciled.isEmpty())
        assertArrayEquals(OTHER_ADDRESS, source.platform?.shieldedAddress)
        assertEquals(listOf("prepare", "support", "read"), source.calls)

        // The next trigger (a launch, a wallet reload) reads once and skips again.
        source.calls.clear()
        assertEquals(outcome, publisher.publish(target()))
        assertEquals(listOf("prepare", "support", "read"), source.calls)
        assertTrue(source.writes.isEmpty())
        assertNull(source.recorded)
    }

    @Test
    fun aDifferentAddressWrittenByAnotherDeviceAfterTheWrite_isLeftAsItIs_andNotRecorded() = runBlocking {
        val source = FakeSource().apply {
            platform = profile(shielded = null)
            // Another device publishes its own address right after this pass's write.
            onWrite = { write ->
                val result = land(write)
                platform = profile(shielded = OTHER_ADDRESS)
                result
            }
        }

        val outcome = publisher(source).publish(target())

        assertEquals(
            ShieldedAddressPublishOutcome.Skipped(ShieldedAddressPublisher.SKIPPED_DIFFERENT_ADDRESS),
            outcome
        )
        assertEquals(PublishWorkDecision.SUCCESS, publishWorkDecision(outcome, 0))
        assertEquals(1, source.writes.size)
        assertNull(source.recorded)
        assertTrue(source.reconciled.isEmpty())
        assertArrayEquals(OTHER_ADDRESS, source.platform?.shieldedAddress)
    }

    @Test
    fun aProfileWithoutAShieldedAddress_getsIt_andTheOtherFieldsArePreserved() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.Published, outcome)
        val write = source.writes.single()
        assertFalse(write.doCreate)
        val after = checkNotNull(source.platform)
        assertArrayEquals(ADDRESS, after.shieldedAddress)
        assertEquals("Alice", after.displayName)
        assertEquals("hi", after.publicMessage)
        assertEquals("https://x/y.png", after.avatarUrl)
        assertArrayEquals(ByteArray(32) { 7 }, DashPayProfile.fromDocument(after.document, "alice").avatarHash)
        assertEquals(CREATED_AT, after.document.createdAt)
    }

    @Test
    fun noProfileYet_createsIt_thenReconcilesTheLocalRowWithItsCreatedAt() = runBlocking {
        val source = FakeSource()

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.Published, outcome)
        val write = source.writes.single()
        assertTrue(write.doCreate)
        assertNull(source.platform?.displayName)
        val local = source.reconciled.single()
        assertEquals(IDENTITY, local.userId)
        // A later Edit Profile sees createdAt != 0 and updates instead of creating.
        assertNotEquals(0L, local.createdAt)
    }

    // ── Unsupported, offline, ambiguous ──────────────────────────────────

    @Test
    fun networkUnsupported_noWrite_nothingRecorded_andALaterLaunchTriesAgain() = runBlocking {
        val source = FakeSource().apply { supported = { false } }
        val publisher = publisher(source)

        val outcome = publisher.publish(target())

        assertEquals(ShieldedAddressPublishOutcome.NetworkUnsupported, outcome)
        assertEquals(PublishWorkDecision.SUCCESS, publishWorkDecision(outcome, 0))
        assertTrue(source.writes.isEmpty())
        assertFalse(source.calls.contains("read"))
        assertNull(source.recorded)

        source.supported = { true }
        assertEquals(ShieldedAddressPublishOutcome.Published, publisher.publish(target()))
    }

    @Test
    fun offline_aFailedReadOrSupportCheck_isRetried_withoutAWrite() = runBlocking {
        val readFails = FakeSource().apply { readFailure = DashSdkError.NetworkError("offline") }
        val outcome = publisher(readFails).publish(target())
        assertEquals(ShieldedAddressPublishOutcome.Retry::class, outcome::class)
        assertFalse((outcome as ShieldedAddressPublishOutcome.Retry).mayHaveBeenWritten)
        assertEquals(PublishWorkDecision.RETRY, publishWorkDecision(outcome, 0))
        assertTrue(readFails.writes.isEmpty())
        assertNull(readFails.recorded)

        val supportFails = FakeSource().apply { supported = { throw DashSdkError.Timeout("offline") } }
        assertTrue(publisher(supportFails).publish(target()) is ShieldedAddressPublishOutcome.Retry)
        assertTrue(supportFails.writes.isEmpty())
    }

    @Test
    fun aWriteThatSubmittedNothing_isRetried() = runBlocking {
        val source = FakeSource().apply {
            onWrite = { SdkWriteResult.NotBroadcast("app wallet not bound to the SDK") }
        }

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.Retry("not submitted: app wallet not bound to the SDK", false), outcome)
        assertNull(source.recorded)
    }

    @Test
    fun anAmbiguousWrite_isRetried_andTheRetryReReadsBeforeAnyWrite() = runBlocking {
        // The write executed on Platform, but its outcome came back unknown.
        val source = FakeSource().apply {
            onWrite = { write ->
                land(write)
                SdkWriteResult.Ambiguous(DashSdkError.StateTransitionResultUnconfirmed("unconfirmed"))
            }
        }
        val publisher = publisher(source)

        val first = publisher.publish(target())
        assertEquals(ShieldedAddressPublishOutcome.Retry("outcome unknown", mayHaveBeenWritten = true), first)
        assertEquals(PublishWorkDecision.RETRY, publishWorkDecision(first, 0))
        assertNull(source.recorded)

        source.calls.clear()
        val second = publisher.publish(target())

        assertEquals(ShieldedAddressPublishOutcome.AlreadyPublished, second)
        assertEquals(1, source.writes.size)
        assertEquals(listOf("prepare", "support", "read", "reconcile", "record"), source.calls)
    }

    @Test
    fun aWriteNotVisibleOnPlatformAfterwards_isNotSuccess() = runBlocking {
        val source = FakeSource().apply { onWrite = { SdkWriteResult.Broadcast(null) } }

        val outcome = publisher(source).publish(target())

        assertEquals(
            ShieldedAddressPublishOutcome.Retry("written, but Platform does not show the address yet", true),
            outcome
        )
        assertNull(source.recorded)
    }

    // ── AC2: insufficient credits ────────────────────────────────────────

    @Test
    fun insufficientCredits_isATypedOutcome_notRetried_andNothingRecorded() = runBlocking {
        val source = FakeSource().apply {
            onWrite = {
                SdkWriteResult.NotBroadcast(
                    REASON_PRE_BROADCAST_BUILD_SHORTFALL,
                    DashSdkError.PlatformWallet.InsufficientIdentityCredits(IDENTITY, 50_000uL, 1_000uL)
                )
            }
        }

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.InsufficientCredits(50_000L, 1_000L), outcome)
        assertEquals(PublishWorkDecision.SUCCESS, publishWorkDecision(outcome, 0))
        assertNull(source.recorded)
    }

    @Test
    fun anUnconfirmedSubmission_isNeverReadAsInsufficientCredits() {
        val unconfirmed = DashSdkError.StateTransitionResultUnconfirmed(
            "unconfirmed",
            DashSdkError.PlatformWallet.InsufficientIdentityCredits(IDENTITY, 2uL, 1uL)
        )
        assertNull(insufficientCreditsOf(unconfirmed))
        assertNull(insufficientCreditsOf(DashSdkError.NetworkError("down")))
        assertNull(insufficientCreditsOf(null))
    }

    // ── Serialized against Edit Profile ──────────────────────────────────

    @Test
    fun thePublish_waitsForAnEditProfileThatHoldsTheProfileLock() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }
        val editHolds = CompletableDeferred<Unit>()
        val editMayFinish = CompletableDeferred<Unit>()
        val edit = launch(Dispatchers.Default) {
            lock.withLock {
                editHolds.complete(Unit)
                editMayFinish.await()
                // Edit Profile changes the display name while it holds the lock.
                source.platform = profile(shielded = null, displayName = "Bob")
            }
        }
        editHolds.await()

        val publish = async(Dispatchers.Default) { publisher(source).publish(target()) }
        withTimeout(5_000) { while (!source.calls.contains("support")) yield() }
        // Parked on the lock: it has not read the profile.
        assertFalse(source.calls.contains("read"))

        editMayFinish.complete(Unit)
        edit.join()
        assertEquals(ShieldedAddressPublishOutcome.Published, withTimeout(5_000) { publish.await() })
        // The edit's name stays.
        assertEquals("Bob", source.platform?.displayName)
    }

    @Test
    fun anEditFromAnotherDeviceBetweenTheReadAndTheWrite_isKept() = runBlocking {
        val source = FakeSource().apply {
            platform = profile(shielded = null)
            // Another device renames the profile after this pass read it.
            beforeWrite = { platform = profile(shielded = null, displayName = "Carol", publicMessage = "new") }
        }

        assertEquals(ShieldedAddressPublishOutcome.Published, publisher(source).publish(target()))

        val after = checkNotNull(source.platform)
        assertEquals("Carol", after.displayName)
        assertEquals("new", after.publicMessage)
        assertArrayEquals(ADDRESS, after.shieldedAddress)
    }

    @Test
    fun thePublish_holdsTheProfileLock_fromItsReadThroughItsRecord() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }
        val heldAt = mutableListOf<Boolean>()
        source.beforeRead = { heldAt += lock.isLocked }

        publisher(source).publish(target())

        assertEquals(listOf(true, true), heldAt)
        assertFalse(lock.isLocked)
    }

    // ── Switches, gates ──────────────────────────────────────────────────

    @Test
    fun aSwitchedWalletNetworkOrIdentity_doesNotMatchTheRecord_andPublishesAgain() = runBlocking {
        val base = ShieldedAddressPublishRecord.key(target(), ADDRESS)
        assertNotEquals(base, ShieldedAddressPublishRecord.key(target(wallet = OTHER_WALLET), ADDRESS))
        assertNotEquals(base, ShieldedAddressPublishRecord.key(target(network = "org.dash.dash.main"), ADDRESS))
        assertNotEquals(base, ShieldedAddressPublishRecord.key(target(identity = OTHER_IDENTITY), ADDRESS))
        assertNotEquals(base, ShieldedAddressPublishRecord.key(target(), OTHER_ADDRESS))
        assertFalse("the record never holds the address", base.contains(ADDRESS.joinToString("") { "%02x".format(it) }))

        val source = FakeSource().apply { platform = profile(shielded = null) }
        val publisher = publisher(source)
        assertEquals(ShieldedAddressPublishOutcome.Published, publisher.publish(target()))

        // Another wallet (another seed, another identity address) on the same install.
        source.walletIdHex = OTHER_WALLET
        source.address = OTHER_ADDRESS
        source.platform = profile(shielded = null)
        assertEquals(ShieldedAddressPublishOutcome.Published, publisher.publish(target(wallet = OTHER_WALLET)))
        assertEquals(2, source.writes.size)

        // The same wallet on another network.
        source.network = "org.dash.dash.main"
        source.platform = profile(shielded = null)
        assertEquals(
            ShieldedAddressPublishOutcome.Published,
            publisher.publish(target(network = "org.dash.dash.main", wallet = OTHER_WALLET))
        )
        assertEquals(3, source.writes.size)
    }

    @Test
    fun aPassForAWalletOrIdentityThatIsNoLongerCurrent_isSkipped() = runBlocking {
        val source = FakeSource()

        assertTrue(publisher(source).publish(target(wallet = OTHER_WALLET)) is ShieldedAddressPublishOutcome.Skipped)
        assertTrue(publisher(source).publish(target(identity = OTHER_IDENTITY)) is ShieldedAddressPublishOutcome.Skipped)
        assertTrue(source.writes.isEmpty())
        assertNull(source.recorded)
    }

    @Test
    fun flagOff_orNoConfirmedUsername_doesNothing() = runBlocking {
        val off = FakeSource().apply { enabled = false }
        assertEquals(ShieldedAddressPublishOutcome.Skipped("shielded flag off"), publisher(off).publish())
        assertTrue(off.calls.isEmpty())

        val noName = FakeSource().apply { identity = null }
        assertTrue(publisher(noName).publish() is ShieldedAddressPublishOutcome.Skipped)
        assertTrue(noName.calls.isEmpty())
    }

    @Test
    fun aRuntimeNotReady_isRetried_andAttemptsAreBounded() = runBlocking {
        val source = FakeSource().apply { runtimeReady = false }

        val outcome = publisher(source).publish(target())

        assertTrue(outcome is ShieldedAddressPublishOutcome.Retry)
        assertEquals(PublishWorkDecision.RETRY, publishWorkDecision(outcome, 0))
        assertEquals(
            PublishWorkDecision.SUCCESS,
            publishWorkDecision(outcome, de.schildbach.wallet.service.platform.work.PublishShieldedAddressWorker.MAX_ATTEMPTS - 1)
        )
    }

    @Test
    fun publishableIdentity_needsAConfirmedUsername() {
        assertEquals(IDENTITY, publishableIdentity(IDENTITY, "DONE", "alice"))
        assertEquals(IDENTITY, publishableIdentity(IDENTITY, "DONE_AND_DISMISS", "alice"))
        // A contested name in its vote, with no confirmed instant secondary name: not yet.
        assertNull(publishableIdentity(IDENTITY, "VOTING", "alice"))
        assertNull(publishableIdentity(IDENTITY, "VOTING", "alice", "alice2", null))
        assertNull(publishableIdentity(IDENTITY, "VOTING", "alice", "alice2", "NOT_PRESENT"))
        assertNull(publishableIdentity(IDENTITY, "VOTING", "alice", " ", "CONFIRMED"))
        assertNull(publishableIdentity(IDENTITY, "VOTING", "alice", null, "CONFIRMED"))
        // ...with a confirmed secondary name the identity is usable (hasUsername): publish.
        assertEquals(IDENTITY, publishableIdentity(IDENTITY, "VOTING", "alice", "alice2", "CONFIRMED"))
        // A confirmed secondary name counts only while the vote runs.
        assertNull(publishableIdentity(IDENTITY, "USERNAME_REGISTERING", "alice", "alice2", "CONFIRMED"))
        assertNull(publishableIdentity(" ", "VOTING", "alice", "alice2", "CONFIRMED"))
        // An unknown secondary status is unknown, not "unconfirmed".
        assertNotNull(runCatching { publishableIdentity(IDENTITY, "VOTING", "alice", "alice2", "BOGUS") }.exceptionOrNull())
        assertNull(publishableIdentity(IDENTITY, "USERNAME_REGISTERING", "alice"))
        assertNull(publishableIdentity(IDENTITY, "DONE", null))
        assertNull(publishableIdentity(IDENTITY, "DONE", " "))
        assertNull(publishableIdentity(" ", "DONE", "alice"))
        assertNull(publishableIdentity(null, "DONE", "alice"))
        // An unknown state is unknown, not "no identity".
        assertNotNull(runCatching { publishableIdentity(IDENTITY, "BOGUS", "alice") }.exceptionOrNull())
    }

    @Test
    fun publishableIdentity_ofTheStoredRecord_readsTheSecondaryName() = runBlocking {
        val config = storedRecord("VOTING")

        assertEquals(IDENTITY, config.publishableIdentityOrThrow())
        assertEquals(IDENTITY, config.observePublishableIdentity().first())
    }

    /** The stored record of "alice" (contested) with the confirmed instant name "alice2". */
    private fun storedRecord(state: String): BlockchainIdentityConfig {
        val values: List<Pair<androidx.datastore.preferences.core.Preferences.Key<String>, String>> = listOf(
            Pair(BlockchainIdentityConfig.IDENTITY_ID, IDENTITY),
            Pair(BlockchainIdentityConfig.CREATION_STATE, state),
            Pair(BlockchainIdentityConfig.USERNAME, "alice"),
            Pair(BlockchainIdentityConfig.USERNAME_SECONDARY, "alice2"),
            Pair(BlockchainIdentityConfig.USERNAME_SECONDARY_REGISTRATION_STATUS, "CONFIRMED")
        )
        val config = mockk<BlockchainIdentityConfig>()
        for ((key, value) in values) {
            coEvery { config.getPreservingErrors(key) } returns value
            every { config.observePreservingErrors(key) } returns flowOf(value)
        }
        return config
    }

    // ── The local row (production source) ────────────────────────────────

    /** The username of the row [DashSdkShieldedAddressPublishSource.reconcileLocal] stores. */
    private suspend fun reconciledUsername(config: BlockchainIdentityConfig, row: DashPayProfile?): String {
        val repository = mockk<IdentityRepository> { coEvery { getLocalUserProfile() } returns row }
        val stored = mutableListOf<DashPayProfile>()
        val platformRepo = mockk<PlatformRepo> {
            coEvery { updateDashPayProfile(capture(stored)) } returns Unit
        }
        DashSdkShieldedAddressPublishSource(
            dashPayConfig = mockk(),
            identityConfig = config,
            shieldedBalanceService = mockk(),
            sdkService = mockk(),
            sdkProfileQueries = mockk(),
            sdkDashPayWrites = mockk(),
            identityRepository = repository,
            platformRepo = platformRepo
        ).reconcileLocal(IDENTITY, profile(shielded = ADDRESS))
        return stored.single().username
    }

    @Test
    fun aMissingLocalRow_takesTheConfirmedSecondaryName_whileThePrimaryIsInItsVote() = runBlocking {
        assertEquals("alice2", reconciledUsername(storedRecord("VOTING"), row = null))
        // Another identity's row, or one without a name, is no better than none.
        assertEquals("alice2", reconciledUsername(storedRecord("VOTING"), DashPayProfile(OTHER_IDENTITY, "bob")))
        assertEquals("alice2", reconciledUsername(storedRecord("VOTING"), DashPayProfile(IDENTITY, "")))
    }

    @Test
    fun aMissingLocalRow_takesThePrimaryName_onceItIsOwned_andAnExistingRowKeepsItsName() = runBlocking {
        assertEquals("alice", reconciledUsername(storedRecord("DONE"), row = null))
        assertEquals("Al1ce", reconciledUsername(storedRecord("DONE"), DashPayProfile(IDENTITY, "Al1ce")))
    }

    @Test
    fun aMissingLocalRow_withAnUnreadableRecord_throws() = runBlocking {
        val config = storedRecord("VOTING")
        coEvery {
            config.getPreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY)
        } throws java.io.IOException("unreadable")

        val failure = runCatching { reconciledUsername(config, row = null) }.exceptionOrNull()

        assertTrue("$failure", failure is java.io.IOException)
    }

    // ── Reset Wallet ─────────────────────────────────────────────────────

    @Test
    fun aWipeRaisedBeforeThePass_noReadNoWrite_nothingRecorded_notRetried() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }
        funding.raiseWipeBarrier()

        val outcome = publisher(source).publish(target())

        assertEquals(ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = false), outcome)
        assertEquals(PublishWorkDecision.FAILURE, publishWorkDecision(outcome, 0))
        assertTrue(source.calls.isEmpty())
        assertNull(source.recorded)
    }

    @Test
    fun aWipeRaisedWhileThePassWaitsForTheProfileLock_refusesIt_beforeAnyRead() = runBlocking {
        val source = FakeSource().apply { platform = profile(shielded = null) }
        val editHolds = CompletableDeferred<Unit>()
        val editMayFinish = CompletableDeferred<Unit>()
        val edit = launch(Dispatchers.Default) {
            lock.withLock {
                editHolds.complete(Unit)
                editMayFinish.await()
            }
        }
        editHolds.await()
        val publish = async(Dispatchers.Default) { publisher(source).publish(target()) }
        withTimeout(5_000) { while (!source.calls.contains("support")) yield() }

        funding.raiseWipeBarrier()
        editMayFinish.complete(Unit)
        edit.join()

        assertEquals(
            ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = false),
            withTimeout(5_000) { publish.await() }
        )
        assertFalse(source.calls.contains("read"))
        assertTrue(source.writes.isEmpty())
        assertNull(source.recorded)
        assertFalse(lock.isLocked)
    }

    @Test
    fun aWipeDuringTheWrite_cancelsIt_drains_andIsNeverSuccess() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val source = FakeSource().apply {
            platform = profile(shielded = null)
            onWrite = {
                writing.complete(Unit)
                never.await() // the native write, until the wipe cancels it
                SdkWriteResult.Broadcast("{}")
            }
        }
        val publish = async(Dispatchers.Default) { publisher(source).publish(target()) }
        withTimeout(5_000) { writing.await() }

        funding.raiseWipeBarrier()
        withTimeout(5_000) { funding.awaitWipeDrained() }

        val outcome = withTimeout(5_000) { publish.await() }
        assertEquals(ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = true), outcome)
        assertEquals(PublishWorkDecision.FAILURE, publishWorkDecision(outcome, 0))
        assertNull(source.recorded)
        assertTrue(source.reconciled.isEmpty())
        assertFalse(lock.isLocked)
    }

    @Test
    fun aTargetThatChangedWhileThePassWaitedForTheLock_isSkipped_withoutAWrite() = runBlocking {
        suspend fun waitThenSwitch(switch: FakeSource.() -> Unit): Pair<FakeSource, ShieldedAddressPublishOutcome> {
            val source = FakeSource().apply { platform = profile(shielded = null) }
            val editHolds = CompletableDeferred<Unit>()
            val editMayFinish = CompletableDeferred<Unit>()
            val edit = launch(Dispatchers.Default) {
                lock.withLock {
                    editHolds.complete(Unit)
                    editMayFinish.await()
                }
            }
            editHolds.await()
            val publish = async(Dispatchers.Default) { publisher(source).publish(target()) }
            withTimeout(5_000) { while (!source.calls.contains("support")) yield() }
            source.switch()
            editMayFinish.complete(Unit)
            edit.join()
            return source to withTimeout(5_000) { publish.await() }
        }

        val (identitySwitched, identityOutcome) = waitThenSwitch { identity = OTHER_IDENTITY }
        assertEquals(ShieldedAddressPublishOutcome.Skipped("identity switched"), identityOutcome)
        assertFalse(identitySwitched.calls.contains("read"))
        assertTrue(identitySwitched.writes.isEmpty())

        val (walletSwitched, walletOutcome) = waitThenSwitch { boundWallet = OTHER_WALLET }
        assertEquals(ShieldedAddressPublishOutcome.Skipped("wallet or network switched"), walletOutcome)
        assertTrue(walletSwitched.writes.isEmpty())

        val (flagOff, flagOutcome) = waitThenSwitch { enabled = false }
        assertEquals(ShieldedAddressPublishOutcome.Skipped("shielded flag off"), flagOutcome)
        assertTrue(flagOff.writes.isEmpty())
        assertNull(flagOff.recorded)

        // No wallet bound while the pass waited (a recreate awaiting its rebind): unknown, not
        // a switch, so the worker retries instead of ending the publish until the next launch.
        val (unbound, unboundOutcome) = waitThenSwitch { this.unbound = true }
        assertEquals(
            ShieldedAddressPublishOutcome.Retry(ShieldedAddressPublisher.REASON_NO_WALLET_BOUND, false),
            unboundOutcome
        )
        assertEquals(PublishWorkDecision.RETRY, publishWorkDecision(unboundOutcome, 0))
        assertFalse(unbound.calls.contains("read"))
        assertTrue(unbound.writes.isEmpty())
        assertNull(unbound.recorded)

        // Once the wallet is bound again, the retried pass publishes.
        unbound.unbound = false
        assertEquals(ShieldedAddressPublishOutcome.Published, publisher(unbound).publish(target()))
    }

    // ── Scheduler ────────────────────────────────────────────────────────

    @Test
    fun scheduler_anEnqueueThatFailsOnce_isRetried_withoutANewEligibilityEmission() = runBlocking<Unit> {
        var attempts = 0
        val enqueued = CompletableDeferred<ShieldedAddressPublishTarget>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = ShieldedAddressPublishScheduler(
            eligibility = { MutableStateFlow(true to IDENTITY) },
            boundWalletId = { WALLET },
            network = NETWORK,
            enqueue = { target ->
                yield() // a suspend seam, as WorkManager's stored-result await is
                // WorkManager could not store the request (its database insert failed).
                if (attempts++ == 0) throw IllegalStateException("SQLiteFullException")
                enqueued.complete(target)
            },
            scope = scope,
            retryDelayMs = 0
        )

        scheduler.start()

        assertEquals(target(), withTimeout(5_000) { enqueued.await() })
        assertEquals(2, attempts)
        scheduler.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun enqueue_appendsOrReplaces_soATriggerBehindAFinishingPassIsNotSwallowed() {
        assertEquals(
            androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE,
            de.schildbach.wallet.service.platform.work.PublishShieldedAddressWorker.ENQUEUE_POLICY
        )
    }

    @Test
    fun scheduler_aWalletManagerReplacedWhileItWaits_isFollowed_andThePublishIsEnqueued() = runBlocking<Unit> {
        // The first manager has no wallet loaded yet; the SDK then reloads the manager, and the
        // new one loads the wallet. The old manager never emits again.
        val generation = MutableStateFlow(0L)
        val oldManagerWallets = MutableStateFlow(emptySet<String>())
        val newManagerWallets = MutableStateFlow(emptySet<String>())
        val enqueued = CompletableDeferred<ShieldedAddressPublishTarget>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = ShieldedAddressPublishScheduler(
            eligibility = { MutableStateFlow(true to IDENTITY) },
            boundWalletId = {
                singleBoundWalletId(generation) {
                    if (generation.value == 0L) oldManagerWallets else newManagerWallets
                }
            },
            network = NETWORK,
            enqueue = { enqueued.complete(it) },
            scope = scope
        )

        scheduler.start()
        withTimeout(5_000) { oldManagerWallets.subscriptionCount.first { it > 0 } }
        generation.value = 1L
        withTimeout(5_000) { newManagerWallets.subscriptionCount.first { it > 0 } }
        assertEquals(0, oldManagerWallets.subscriptionCount.value)
        newManagerWallets.value = setOf(WALLET)

        assertEquals(target(), withTimeout(5_000) { enqueued.await() })
        scheduler.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun scheduler_aWalletLookupThatFailsOnce_isRetried_withoutANewEligibilityEmission() = runBlocking<Unit> {
        var lookups = 0
        val enqueued = CompletableDeferred<ShieldedAddressPublishTarget>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = ShieldedAddressPublishScheduler(
            eligibility = { MutableStateFlow(true to IDENTITY) },
            boundWalletId = {
                if (lookups++ == 0) throw IllegalStateException("SDK not started")
                WALLET
            },
            network = NETWORK,
            enqueue = { enqueued.complete(it) },
            scope = scope,
            retryDelayMs = 0
        )

        scheduler.start()

        assertEquals(target(), withTimeout(5_000) { enqueued.await() })
        assertEquals(2, lookups)
        scheduler.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun scheduler_enqueuesWhenAUsernameIsConfirmed_andForEachNewIdentity() = runBlocking<Unit> {
        val state = MutableStateFlow(true to (null as String?))
        val enqueued = mutableListOf<ShieldedAddressPublishTarget>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scheduler = ShieldedAddressPublishScheduler(
            eligibility = { state },
            boundWalletId = { WALLET },
            network = NETWORK,
            enqueue = { enqueued += it },
            scope = scope
        )
        scheduler.start()
        scheduler.start() // idempotent
        assertTrue(enqueued.isEmpty())

        state.value = true to IDENTITY // the username is confirmed
        assertEquals(listOf(target()), enqueued)

        state.value = false to IDENTITY // flag off
        assertEquals(1, enqueued.size)

        state.value = true to OTHER_IDENTITY
        assertEquals(listOf(target(), target(identity = OTHER_IDENTITY)), enqueued)

        scheduler.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun scheduler_enqueuesAtLaunch_forAnExistingUsername() = runBlocking<Unit> {
        val enqueued = mutableListOf<ShieldedAddressPublishTarget>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scheduler = ShieldedAddressPublishScheduler(
            eligibility = { MutableStateFlow(true to IDENTITY) },
            boundWalletId = { WALLET },
            network = NETWORK,
            enqueue = { enqueued += it },
            scope = scope
        )

        scheduler.start()

        assertEquals(listOf(target()), enqueued)
        assertEquals("PublishShieldedAddress:$NETWORK:$WALLET:$IDENTITY", enqueued.single().uniqueWorkName)
        scheduler.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    // ── Logs ─────────────────────────────────────────────────────────────

    @Test
    fun aFailedPublishOrEnqueue_logsTheErrorClasses_butNoIdentifier() = runBlocking<Unit> {
        // What an SDK message can carry; the classifier copies this one into the result's reason.
        val addressHex = ADDRESS.joinToString("") { "%02x".format(it) }
        val identifiers = "identity $IDENTITY, document $OTHER_IDENTITY, alice, $addressHex"
        val failure = DashSdkError.PlatformWallet.Generic(
            5000,
            "Invalid identity data: $identifiers",
            IllegalStateException("caused by $identifiers")
        )
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val appender = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                lines += event.formattedMessage + " " +
                    event.throwableProxy?.let { ThrowableProxyUtil.asString(it) }.orEmpty()
            }
        }
        val loggers = listOf(ShieldedAddressPublisher::class.java, ShieldedAddressPublishScheduler::class.java)
            .map { LoggerFactory.getLogger(it) as Logger }
        appender.start()
        loggers.forEach { it.addAppender(appender) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            publisher(FakeSource().apply { readFailure = failure }).publish(target())
            publisher(FakeSource().apply { onWrite = { classifyBroadcastFailure(failure) } }).publish(target())

            val enqueued = CompletableDeferred<Unit>()
            var attempts = 0
            val scheduler = ShieldedAddressPublishScheduler(
                eligibility = { MutableStateFlow(true to IDENTITY) },
                boundWalletId = { WALLET },
                network = NETWORK,
                enqueue = { if (attempts++ == 0) throw failure else enqueued.complete(Unit) },
                scope = scope,
                retryDelayMs = 1
            )
            scheduler.start()
            withTimeout(5_000) { enqueued.await() }
            scheduler.stop()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            loggers.forEach { it.detachAppender(appender) }
        }

        val log = lines.joinToString("\n")
        listOf(IDENTITY, OTHER_IDENTITY, "alice", addressHex).forEach { assertFalse("$it in:\n$log", log.contains(it)) }
        listOf(
            "publish failed; will retry (Generic(code 5000) <- IllegalStateException)",
            "not submitted: pre-broadcast identity data rejected",
            "could not enqueue the shielded address publish; retrying (Generic(code 5000) <- IllegalStateException)"
        ).forEach { assertTrue("missing $it in:\n$log", log.contains(it)) }
    }
}
