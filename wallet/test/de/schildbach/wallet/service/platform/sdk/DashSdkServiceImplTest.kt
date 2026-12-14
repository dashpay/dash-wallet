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

import android.content.Context
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.OuzoDevNetParams
import org.bitcoinj.params.RegTestParams
import org.bitcoinj.params.TestNet3Params
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.wallet.CoreTransactionBuilder.AccountType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Phase 3 scaffold guarantees (`docs/kotlin-sdk-migration-plan.md`):
 *
 * These tests run on the host JVM, where the SDK's native library
 * (`libdash_sdk`) cannot load. That is the point: they prove the
 * construction path of [DashSdkServiceImpl] performs no native/SDK/Room
 * initialization — if construction (or any of the passive accessors)
 * touched `Sdk.initialize()`, `DashDatabase.create` or `WalletStorage`,
 * these tests would die with `UnsatisfiedLinkError` or an Android runtime
 * error.
 *
 * Deliberately absent: any test calling [DashSdkService.ensureStarted] or
 * [DashSdkService.resolveUsername] — those require the native library and
 * belong in instrumented tests once Phase 3b wires real flows.
 */
class DashSdkServiceImplTest {

    private fun newService() = DashSdkServiceImpl(
        context = mockk<Context>(relaxed = true),
        mnemonicProvider = SecurityGuardMnemonicProvider(mockk(relaxed = true)),
        secretWriteFence = WalletSecretWriteFence(),
        protocolVersionLatch = inMemoryProtocolVersionLatch()
    )

    @Test
    fun verifiedProtocolVersion_aFailedProbeIsUnknownEvenThoughRefreshWouldReportTheSeed() {
        // The pinned SDK's refresh returns its cached version (the protocol-13
        // floor in a fresh process) when its own fetch fails; with no durable
        // protocol-14 mark that would price funding at the LEGACY fee.
        var refreshed = false
        val version = runBlocking {
            DashSdkServiceImpl.protocolVersionOrUnknown {
                DashSdkServiceImpl.verifiedProtocolVersion(
                    probe = { throw IllegalStateException("Failed to fetch epochs info: DAPI unreachable") },
                    refresh = { refreshed = true; 13 }
                )
            }
        }

        assertNull("an unverified seed must not be reported as the live version", version)
        assertFalse("the refresh result is never consulted without a proven probe", refreshed)
    }

    @Test
    fun verifiedProtocolVersion_aNullProbeIsUnknown() {
        assertNull(runBlocking { DashSdkServiceImpl.verifiedProtocolVersion(probe = { null }, refresh = { 13 }) })
    }

    @Test
    fun verifiedProtocolVersion_aSuccessfulProbeReturnsTheRefreshedVersion() {
        val version = runBlocking {
            DashSdkServiceImpl.verifiedProtocolVersion(
                probe = { """[{"index":0,"protocol_version":1}]""" },
                refresh = { 14 }
            )
        }

        assertEquals(14, version)
    }

    @Test
    fun liveRead_withAFailedProbeAndNoDurableMark_refusesFreshContestedFunding() {
        // End to end through the latch: protocol-13 seed, no durable 14, failed probe.
        val latch = inMemoryProtocolVersionLatch()
        val service = mockk<DashSdkService> {
            coEvery { currentProtocolVersion() } coAnswers {
                latch.latch(
                    DashSdkServiceImpl.protocolVersionOrUnknown {
                        DashSdkServiceImpl.verifiedProtocolVersion(
                            probe = { throw IllegalStateException("DAPI unreachable") },
                            refresh = { 13 }
                        )
                    }
                )
            }
        }

        assertThrows(ProtocolVersionUnavailableException::class.java) {
            runBlocking { ContestedUsernameFees.resolved(service) }
        }
    }

    @Test
    fun protocolVersionOrUnknown_mapsAMissingNativeLibraryToUnknown() {
        val version = runBlocking {
            DashSdkServiceImpl.protocolVersionOrUnknown { throw UnsatisfiedLinkError("no dash_sdk_jni") }
        }

        assertNull("a LinkageError must fall back to unknown, not escape to the UI coroutine", version)
    }

    @Test
    fun protocolVersionOrUnknown_mapsAQueryFailureToUnknown() {
        assertNull(runBlocking { DashSdkServiceImpl.protocolVersionOrUnknown { error("DAPI unreachable") } })
        assertEquals(14, runBlocking { DashSdkServiceImpl.protocolVersionOrUnknown { 14 } })
    }

    @Test
    fun protocolVersionOrUnknown_letsOtherFatalErrorsAndCancellationThrough() {
        assertThrows(OutOfMemoryError::class.java) {
            runBlocking { DashSdkServiceImpl.protocolVersionOrUnknown { throw OutOfMemoryError("fatal") } }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { DashSdkServiceImpl.protocolVersionOrUnknown { throw CancellationException("cancelled") } }
        }
    }

    @Test
    fun widenedGapLimit_isTheRustMax() {
        assertEquals(1000, DashSdkServiceImpl.WIDENED_GAP_LIMIT)
    }

    @Test
    fun widenedFamily_mapsTheStoredAccountRows() {
        assertEquals(AccountType.BIP44, DashSdkServiceImpl.widenedFamily(accountType = 0, standardTag = 0))
        assertEquals(AccountType.BIP32, DashSdkServiceImpl.widenedFamily(accountType = 0, standardTag = 1))
        assertEquals(AccountType.COIN_JOIN, DashSdkServiceImpl.widenedFamily(accountType = 1, standardTag = 0))
        assertNull("identity registration is not widened", DashSdkServiceImpl.widenedFamily(2, 0))
        assertNull("platform payment is not widened", DashSdkServiceImpl.widenedFamily(14, 0))
    }

    @Test
    fun construction_isJvmSafe_andDoesNotStartSdk() {
        // Must not throw (no native lib load, no Room, no Keystore).
        val service = newService()

        assertFalse(service.isStarted)
        assertNull(service.sdkOrNull())
        assertNull(service.walletManagerOrNull())
    }

    @Test
    fun quiesceForWalletWipe_notStarted_isQuiescentAndRefusesRestartsUntilTheFenceIsLowered() {
        val fence = WalletSecretWriteFence()
        val service = DashSdkServiceImpl(
            context = mockk<Context>(relaxed = true),
            mnemonicProvider = SecurityGuardMnemonicProvider(mockk(relaxed = true)),
            secretWriteFence = fence,
            protocolVersionLatch = inMemoryProtocolVersionLatch()
        )

        assertTrue(runBlocking { service.quiesceForWalletWipe(1_000L) })
        assertTrue(fence.isSdkRuntimeHalted)
        // Every restart path goes through ensureStarted: refused before any
        // bootstrap (no native load is attempted on the JVM).
        assertThrows(WalletWipeInProgressException::class.java) {
            runBlocking { service.ensureStarted() }
        }
        assertFalse(service.isStarted)
    }

    @Test
    fun ensureStarted_afterTheFenceIsLowered_attemptsAFreshBootstrap() {
        val fence = WalletSecretWriteFence()
        val service = DashSdkServiceImpl(
            context = mockk<Context>(relaxed = true),
            mnemonicProvider = SecurityGuardMnemonicProvider(mockk(relaxed = true)),
            secretWriteFence = fence,
            protocolVersionLatch = inMemoryProtocolVersionLatch()
        )
        assertTrue(runBlocking { service.quiesceForWalletWipe(1_000L) })

        fence.lower()

        // No runtime is held after the wipe, so the next wallet setup goes
        // through a full bootstrap — which on the host JVM dies loading the
        // native library / Android stack, NOT on the wipe halt.
        val failure = runCatching { runBlocking { service.ensureStarted() } }.exceptionOrNull()
        assertFalse(
            "the halt must be lifted once the wipe completed, got $failure",
            failure is WalletWipeInProgressException
        )
        assertFalse(service.isStarted)
    }

    @Test
    fun stop_beforeStart_isSafeNoOp() {
        val service = newService()

        runBlocking { service.stop() }

        assertFalse(service.isStarted)
    }

    @Test
    fun toSdkNetwork_mapsFlavorNetworksToSdkNetworks() {
        assertEquals(Network.MAINNET, toSdkNetwork(MainNetParams.get()))
        assertEquals(Network.TESTNET, toSdkNetwork(TestNet3Params.get()))
        assertEquals(Network.DEVNET, toSdkNetwork(OuzoDevNetParams.get()))
        assertEquals(Network.REGTEST, toSdkNetwork(RegTestParams.get()))
    }

    // ── bindAppWallet helpers (the native-free logic of Phase 3b) ─────

    @Test
    fun joinMnemonicWords_joinsAndTrims() {
        assertEquals(
            "weapon elder job",
            joinMnemonicWords(listOf(" weapon", "elder ", "job"))
        )
    }

    @Test
    fun joinMnemonicWords_rejectsEmptyAndMalformedInput() {
        assertThrows(IllegalArgumentException::class.java) {
            joinMnemonicWords(emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            joinMnemonicWords(listOf("weapon", ""))
        }
        // A whole phrase smuggled in as one "word".
        val exception = assertThrows(IllegalArgumentException::class.java) {
            joinMnemonicWords(listOf("weapon elder job"))
        }
        // Error messages must never leak seed material.
        assertFalse(exception.message!!.contains("weapon"))
    }

    @Test
    fun normalizeMnemonic_collapsesWhitespaceOnly() {
        assertEquals("weapon elder job", normalizeMnemonic("  weapon\telder  job \n"))
        assertEquals("weapon", normalizeMnemonic("weapon"))
    }

    @Test
    fun sdkBirthHeightFor_delegatesToTheResolverAndStaysConservative() {
        // Phase 5a: a known birth time maps through the resolver…
        assertEquals(571_968u, sdkBirthHeightFor(1_650_000_000L) { 571_968u })
        // …but anything unresolvable stays at the genesis full scan — a
        // too-high guess would silently hide funds.
        assertEquals(0u, sdkBirthHeightFor(null) { fail("resolver must not run for a null birth time"); 1u })
        assertEquals(0u, sdkBirthHeightFor(0L) { fail("resolver must not run for a non-positive birth time"); 1u })
        assertEquals(0u, sdkBirthHeightFor(-5L) { 1u })
        // A resolver bug (the contract is never-throw) must not kill the bind.
        assertEquals(0u, sdkBirthHeightFor(1_650_000_000L) { throw IllegalStateException("boom") })
    }

    @Test
    fun walletIdFromHex_roundTripsAndRejectsMalformed() {
        val hex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        val bytes = walletIdFromHex(hex)!!
        assertEquals(32, bytes.size)
        assertArrayEquals(
            byteArrayOf(0x00, 0x11, 0x22, 0x33),
            bytes.copyOfRange(0, 4)
        )

        assertNull(walletIdFromHex(""))
        assertNull(walletIdFromHex(hex.dropLast(2))) // 31 bytes
        assertNull(walletIdFromHex(hex.dropLast(1) + "zz".drop(1))) // non-hex
    }

    @Test
    fun findBoundWalletId_matchesStoredMnemonicIgnoringWhitespace() = runBlocking {
        val stored = mapOf(
            "aa".repeat(32) to null, // watch-only: no stored phrase
            "bb".repeat(32) to "weapon  elder\tjob ", // ragged whitespace
            "cc".repeat(32) to "other seed phrase"
        )

        val match = findBoundWalletId(stored.keys, "weapon elder job") { stored[it] }

        assertEquals("bb".repeat(32), match)
    }

    @Test
    fun findBoundWalletId_returnsNullWhenNothingMatches() = runBlocking {
        assertNull(
            findBoundWalletId(listOf("aa".repeat(32)), "weapon elder job") { null }
        )
        assertNull(
            findBoundWalletId(emptyList(), "weapon elder job") { "weapon elder job" }
        )
        assertNull(
            findBoundWalletId(listOf("aa".repeat(32)), "weapon elder job") { "different phrase" }
        )
    }

    // ── the "Wallet already exists" bind recovery (SDK issue #11) ──────

    @Test
    fun walletIdFromAlreadyExistsError_extractsTheHexId() {
        val id = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

        // bare message and the full live error string both extract
        assertEquals(id, walletIdFromAlreadyExistsError("Wallet already exists: $id"))
        assertEquals(
            id,
            walletIdFromAlreadyExistsError(
                "DashSdkError\$PlatformWallet\$Generic: SDK error: Wallet already exists: $id"
            )
        )

        // mixed-case hex is normalized to the manager's lowercase keys
        assertEquals(id, walletIdFromAlreadyExistsError("Wallet already exists: ${id.uppercase()}"))
    }

    @Test
    fun walletIdFromAlreadyExistsError_rejectsEverythingElse() {
        val id = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

        assertNull(walletIdFromAlreadyExistsError(null))
        assertNull(walletIdFromAlreadyExistsError("some other failure: $id"))
        assertNull(walletIdFromAlreadyExistsError("Wallet already exists"))
        // too short / too long / non-hex ids never extract
        assertNull(walletIdFromAlreadyExistsError("Wallet already exists: ${id.dropLast(1)}"))
        assertNull(walletIdFromAlreadyExistsError("Wallet already exists: ${id}0"))
        assertNull(walletIdFromAlreadyExistsError("Wallet already exists: ${id.dropLast(1)}z"))
    }

    // ── ensureRecoveredMnemonicStored (the already-exists mnemonic heal) ──

    @Test
    fun ensureRecoveredMnemonicStored_phrasePresent_probesOnly_neverStores() = runBlocking {
        val idHex = "ab".repeat(32)
        var probedId: ByteArray? = null

        val restored = ensureRecoveredMnemonicStored(
            walletIdHex = idHex,
            mnemonic = "weapon elder job",
            hasMnemonic = { probedId = it; true },
            storeMnemonic = { _, _ -> error("must not store") }
        )

        assertTrue(!restored)
        assertTrue(walletIdFromHex(idHex).contentEquals(probedId))
    }

    @Test
    fun ensureRecoveredMnemonicStored_phraseMissing_storesItForTheDecodedId() = runBlocking {
        // The live incident: the wallet is registered but an earlier bind
        // died before persisting the phrase — the recovery must re-store it.
        val idHex = "cd".repeat(32)
        var storedId: ByteArray? = null
        var storedPhrase: String? = null

        val restored = ensureRecoveredMnemonicStored(
            walletIdHex = idHex,
            mnemonic = "weapon elder job",
            hasMnemonic = { false },
            storeMnemonic = { id, phrase ->
                storedId = id
                storedPhrase = phrase
            }
        )

        assertTrue(restored)
        assertTrue(walletIdFromHex(idHex).contentEquals(storedId))
        assertEquals("weapon elder job", storedPhrase)
    }

    @Test
    fun ensureRecoveredMnemonicStored_probeFailure_fallsThroughToTheIdempotentStore() = runBlocking {
        var stored = false

        val restored = ensureRecoveredMnemonicStored(
            walletIdHex = "ef".repeat(32),
            mnemonic = "weapon elder job",
            hasMnemonic = { throw IllegalStateException("datastore unavailable") },
            storeMnemonic = { _, _ -> stored = true }
        )

        assertTrue(restored)
        assertTrue(stored)
    }

    @Test
    fun ensureRecoveredMnemonicStored_storeFailure_propagates_soTheBindPassFailsRetryable() {
        // Keystore unavailable (locked/dozing device): the store throw must
        // reach bindAppWallet's caller so the pass fails WITHOUT binding to
        // a wallet that cannot derive — the next trigger retries the heal.
        val thrown = try {
            runBlocking {
                ensureRecoveredMnemonicStored(
                    walletIdHex = "12".repeat(32),
                    mnemonic = "weapon elder job",
                    hasMnemonic = { false },
                    storeMnemonic = { _, _ -> throw IllegalStateException("Keystore unavailable") }
                )
            }
            null
        } catch (e: IllegalStateException) {
            e
        }

        assertEquals("Keystore unavailable", thrown?.message)
    }

    // ── healIdentityKeys (the native-free logic of Phase 3f-b) ─────────

    private fun key(id: Int, byte: Byte = id.toByte()) =
        IdentityKeyCandidate(keyId = id, publicKeyData = ByteArray(33) { byte })

    @Test
    fun healIdentityKeys_alreadyStoredKeys_areHealthy_neverRederived() = runBlocking {
        var derives = 0
        val report = healIdentityKeys(
            candidates = listOf(key(0), key(1)),
            hasPrivateKey = { true },
            deriveKeyPair = { _, _ -> derives++; error("must not derive") },
            storePrivateKey = { _, _ -> error("must not store") }
        )

        assertEquals(0, derives)
        assertEquals(
            IdentityKeyHealReport(2, healthy = 2, repaired = 0, watchOnly = 0, failed = 0),
            report
        )
        assertTrue(report.allSignable)
        assertTrue(report.settled)
    }

    @Test
    fun healIdentityKeys_missingKey_derivedVerifiedAndStored_scalarScrubbed() = runBlocking {
        val candidate = key(2)
        val scalar = ByteArray(32) { 9 }
        var storedHex: String? = null
        var storedKey: ByteArray? = null

        val report = healIdentityKeys(
            candidates = listOf(candidate),
            hasPrivateKey = { false },
            deriveKeyPair = { keyIndex, keyType ->
                assertEquals(2, keyIndex) // slot = the on-chain key id
                assertEquals(KeyType.ECDSA_SECP256K1, keyType) // the row's own type
                scalar to candidate.publicKeyData.copyOf()
            },
            storePrivateKey = { hex, priv ->
                storedHex = hex
                storedKey = priv.copyOf() // snapshot before the scrub
            }
        )

        assertEquals(candidate.publicKeyHex, storedHex)
        assertArrayEquals(ByteArray(32) { 9 }, storedKey)
        // The only scalar copy that escaped the derive is zero-filled.
        assertArrayEquals(ByteArray(32), scalar)
        assertEquals(
            IdentityKeyHealReport(1, healthy = 0, repaired = 1, watchOnly = 0, failed = 0),
            report
        )
        assertTrue(report.allSignable)
    }

    @Test
    fun healIdentityKeys_deriveMismatch_staysWatchOnly_nothingStored_scalarScrubbed() = runBlocking {
        val scalar = ByteArray(32) { 9 }
        var stored = false

        val report = healIdentityKeys(
            candidates = listOf(key(0)),
            hasPrivateKey = { false },
            // Derived public key differs from the on-chain key: foreign key.
            deriveKeyPair = { _, _ -> scalar to ByteArray(33) { 0x7F } },
            storePrivateKey = { _, _ -> stored = true }
        )

        assertFalse(stored)
        assertArrayEquals(ByteArray(32), scalar)
        assertEquals(
            IdentityKeyHealReport(1, healthy = 0, repaired = 0, watchOnly = 1, failed = 0),
            report
        )
        assertFalse(report.allSignable)
        assertTrue(report.settled) // deterministic — no retry can fix it
    }

    @Test
    fun healIdentityKeys_readOnlyAndDisabledRows_watchOnly_neverDerived() = runBlocking {
        val report = healIdentityKeys(
            candidates = listOf(
                key(0).copy(readOnly = true),
                key(1).copy(disabled = true)
            ),
            hasPrivateKey = { false },
            deriveKeyPair = { _, _ -> error("must not derive") },
            storePrivateKey = { _, _ -> error("must not store") }
        )

        assertEquals(
            IdentityKeyHealReport(2, healthy = 0, repaired = 0, watchOnly = 2, failed = 0),
            report
        )
        assertTrue(report.settled)
    }

    @Test
    fun healIdentityKeys_transientFailure_isContained_otherKeysStillHealed() = runBlocking {
        // Key 1's store dies (e.g. Keystore auth window expired); keys 0/2
        // must still be processed and the report must stay unsettled so the
        // binder retries.
        val report = healIdentityKeys(
            candidates = listOf(key(0), key(1), key(2)),
            hasPrivateKey = { false },
            deriveKeyPair = { keyIndex, _ -> ByteArray(32) to ByteArray(33) { keyIndex.toByte() } },
            storePrivateKey = { hex, _ ->
                if (hex == key(1).publicKeyHex) throw RuntimeException("UserNotAuthenticated")
            }
        )

        assertEquals(
            IdentityKeyHealReport(3, healthy = 0, repaired = 2, watchOnly = 0, failed = 1),
            report
        )
        assertFalse(report.allSignable)
        assertFalse(report.settled)
    }

    @Test
    fun healIdentityKeys_derivesEachRowInItsOwnKeyType() = runBlocking {
        // An int05 identity: ML-DSA-65 own keys beside an ECDSA DashPay key.
        val mlDsa = IdentityKeyCandidate(keyId = 0, publicKeyData = ByteArray(32) { 1 }, keyType = KeyType.ML_DSA_65)
        val ecdsa = IdentityKeyCandidate(keyId = 1, publicKeyData = ByteArray(33) { 2 })
        val derived = mutableListOf<Pair<Int, KeyType>>()

        val report = healIdentityKeys(
            candidates = listOf(mlDsa, ecdsa),
            hasPrivateKey = { false },
            deriveKeyPair = { keyIndex, keyType ->
                derived += keyIndex to keyType
                val data = if (keyIndex == 0) mlDsa.publicKeyData else ecdsa.publicKeyData
                ByteArray(32) to data.copyOf()
            },
            storePrivateKey = { _, _ -> }
        )

        assertEquals(listOf(0 to KeyType.ML_DSA_65, 1 to KeyType.ECDSA_SECP256K1), derived)
        assertEquals(IdentityKeyHealReport(2, healthy = 0, repaired = 2, watchOnly = 0, failed = 0), report)
    }

    @Test
    fun healIdentityKeys_unknownKeyType_watchOnly_neverDerived() = runBlocking {
        val report = healIdentityKeys(
            candidates = listOf(key(0).copy(keyType = null)),
            hasPrivateKey = { false },
            deriveKeyPair = { _, _ -> error("must not derive") },
            storePrivateKey = { _, _ -> error("must not store") }
        )

        assertEquals(IdentityKeyHealReport(1, healthy = 0, repaired = 0, watchOnly = 1, failed = 0), report)
    }

    @Test
    fun healIdentityKeys_emptyCandidateList_isNotSettled() = runBlocking {
        val report = healIdentityKeys(
            candidates = emptyList(),
            hasPrivateKey = { false },
            deriveKeyPair = { _, _ -> error("must not derive") },
            storePrivateKey = { _, _ -> error("must not store") }
        )

        assertEquals(IdentityKeyHealReport(0, 0, 0, 0, 0), report)
        assertFalse(report.allSignable)
        assertFalse(report.settled)
    }

    // ── computeDashPayReceivalCoverage (dark-contact drain diagnostics) ──

    private fun contactId(seed: Int) = ByteArray(32) { seed.toByte() }

    @Test
    fun receivalCoverage_contactsWithoutAccounts_areDark_andSampled() {
        val coverage = computeDashPayReceivalCoverage(
            receivedContactIds = listOf(contactId(1), contactId(2), contactId(3)),
            receivalAccountFriendIds = listOf(contactId(2))
        )

        assertEquals(3, coverage.establishedContacts)
        assertEquals(1, coverage.receivalAccounts)
        assertEquals(2, coverage.darkContacts)
        // Byte-equality match, base58 sample, contact order preserved.
        assertEquals(
            listOf(
                org.bitcoinj.core.Base58.encode(contactId(1)),
                org.bitcoinj.core.Base58.encode(contactId(3))
            ),
            coverage.darkContactIdSample
        )
    }

    @Test
    fun receivalCoverage_fullyCovered_hasNoDarkContacts() {
        val coverage = computeDashPayReceivalCoverage(
            receivedContactIds = listOf(contactId(1), contactId(2)),
            receivalAccountFriendIds = listOf(contactId(1), contactId(2))
        )

        assertEquals(0, coverage.darkContacts)
        assertTrue(coverage.darkContactIdSample.isEmpty())
    }

    @Test
    fun receivalCoverage_duplicateContactRows_collapse() {
        // The SDK can hold several request rows per contact pair; the
        // receival-account universe is DISTINCT contact identities.
        val coverage = computeDashPayReceivalCoverage(
            receivedContactIds = listOf(contactId(1), contactId(1), contactId(2)),
            receivalAccountFriendIds = emptyList()
        )

        assertEquals(2, coverage.establishedContacts)
        assertEquals(2, coverage.darkContacts)
    }

    @Test
    fun receivalCoverage_sampleIsCappedAtFive_countStaysComplete() {
        val coverage = computeDashPayReceivalCoverage(
            receivedContactIds = (1..9).map { contactId(it) },
            receivalAccountFriendIds = listOf(contactId(9))
        )

        assertEquals(8, coverage.darkContacts) // the full delta…
        assertEquals(5, coverage.darkContactIdSample.size) // …named up to the cap
    }

    @Test
    fun receivalCoverage_accountForAnUnknownFriend_doesNotHideAnyContact() {
        // A receival account whose friend id matches no received request
        // (stale row, direction quirk) must not mask a genuinely dark one.
        val coverage = computeDashPayReceivalCoverage(
            receivedContactIds = listOf(contactId(1)),
            receivalAccountFriendIds = listOf(contactId(7))
        )

        assertEquals(1, coverage.darkContacts)
        assertEquals(1, coverage.receivalAccounts)
    }
}
