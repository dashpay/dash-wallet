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

import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.Date
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Context
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutPoint
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.script.ScriptBuilder
import org.dashfoundation.dashsdk.keywallet.DecodedTransaction
import org.dashfoundation.dashsdk.keywallet.TransactionDecoder
import org.dashfoundation.dashsdk.persistence.DashDatabase
import org.dashfoundation.dashsdk.persistence.WalletTransaction
import org.dashfoundation.dashsdk.persistence.dao.TransactionDao
import org.dashfoundation.dashsdk.persistence.entities.TransactionEntity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.money.Coin as NeutralCoin
import org.dash.wallet.common.transactions.TransactionCategory

/**
 * Host-JVM tests for the Step B1 decode → detail-model mapping
 * ([buildSdkTxDetail] + helpers) — the pure core behind
 * [SdkTxDetailProvider].
 *
 * The fixture is a REAL raw transaction: built and consensus-serialized
 * with dashj (the app's reference implementation), then re-parsed from its
 * raw bytes, and the [DecodedTransaction] input is constructed to mirror
 * exactly what the SDK's `transaction_decode` binding returns for those
 * bytes (txids in consensus/wire order, per-output address/value/script —
 * the byte-level binding contract is pinned cross-language by the SDK's
 * own `TransactionDecoderTest` / Rust `fixture_blob_hex_is_pinned_for_kotlin`).
 */
class SdkTxDetailTest {

    private val params = TestNet3Params.get()

    /**
     * The bound wallet's accounting row for a mocked store row (platform#7456: the
     * shared `transactions` row no longer exposes amount, direction or fee). A row
     * with no entry has no accounting yet.
     */
    private class Accounting {
        var net: Long? = null
        var fee: Long? = null
        var direction: Int? = null
    }

    private val accountingRows = java.util.IdentityHashMap<TransactionEntity, Accounting>()

    /** Called from inside a `mockk<TransactionEntity> { }` block with `this`. */
    private fun accountingOf(entity: TransactionEntity): Accounting =
        accountingRows.getOrPut(entity) { Accounting() }

    /**
     * [SdkTxDetailProvider] whose wallet accounting comes from [accountingRows], keyed by
     * the row the test's own `getByTxid` mock returns. The walker seams keep the
     * production defaults unless a test passes its own.
     */
    private fun testProvider(
        sdkService: DashSdkService,
        txDisplayCacheDao: de.schildbach.wallet.database.dao.TxDisplayCacheDao,
        assetLockKindResolver: AssetLockKindResolver,
        walletRecordsFor: (suspend (DashDatabase, Collection<String>) -> Map<String, L1TxUiRecord>)? = null,
        walletRecordFor: (suspend (DashDatabase, String) -> L1TxUiRecord?)? = null
    ): SdkTxDetailProvider {
        val walletTransactionsFor: suspend (DashDatabase, List<ByteArray>) -> List<WalletTransaction> =
            { db, wireTxids ->
                wireTxids.mapNotNull { wire ->
                    db.transactionDao().getByTxid(wire)?.let { row ->
                        accountingRows[row]?.let { WalletTransaction(row, it.net, it.direction, it.fee) }
                    }
                }
            }
        return when {
            walletRecordsFor != null && walletRecordFor != null -> SdkTxDetailProvider(
                sdkService, txDisplayCacheDao, assetLockKindResolver,
                walletTransactionsFor = walletTransactionsFor,
                walletRecordsFor = walletRecordsFor,
                walletRecordFor = walletRecordFor
            )
            walletRecordFor != null -> SdkTxDetailProvider(
                sdkService, txDisplayCacheDao, assetLockKindResolver,
                walletTransactionsFor = walletTransactionsFor,
                walletRecordFor = walletRecordFor
            )
            walletRecordsFor != null -> SdkTxDetailProvider(
                sdkService, txDisplayCacheDao, assetLockKindResolver,
                walletTransactionsFor = walletTransactionsFor,
                walletRecordsFor = walletRecordsFor
            )
            else -> SdkTxDetailProvider(
                sdkService, txDisplayCacheDao, assetLockKindResolver,
                walletTransactionsFor = walletTransactionsFor
            )
        }
    }

    private lateinit var rawTxBytes: ByteArray
    private lateinit var decoded: DecodedTransaction
    private lateinit var recipientAddress: String
    private lateinit var changeAddress: String

    private val prevTxId: Sha256Hash =
        Sha256Hash.wrap("1111111111111111111111111111111111111111111111111111111111111111")

    @Before
    fun setUp() {
        Context.propagate(Context(params))

        recipientAddress = Address.fromKey(params, ECKey()).toBase58()
        changeAddress = Address.fromKey(params, ECKey()).toBase58()

        // Fixture raw tx: 1 input spending 11…11:3, outputs =
        // 70_000 duffs to the recipient, 25_000 duffs change, one OP_RETURN.
        val tx = Transaction(params)
        tx.addInput(
            TransactionInput(params, null, ByteArray(0), TransactionOutPoint(params, 3L, prevTxId))
        )
        tx.addOutput(
            TransactionOutput(params, tx, Coin.valueOf(70_000), Address.fromBase58(params, recipientAddress))
        )
        tx.addOutput(
            TransactionOutput(params, tx, Coin.valueOf(25_000), Address.fromBase58(params, changeAddress))
        )
        tx.addOutput(
            TransactionOutput(
                params, tx, Coin.ZERO,
                ScriptBuilder.createOpReturnScript(byteArrayOf(1, 2, 3)).program
            )
        )
        rawTxBytes = tx.unsafeBitcoinSerialize()

        // Re-parse from the raw bytes (proving the fixture is a valid
        // consensus-serialized transaction) and mirror the decode result.
        val parsed = Transaction(params, rawTxBytes)
        decoded = DecodedTransaction(
            txid = parsed.txId.reversedBytes, // wire order, as transaction_decode returns
            inputs = parsed.inputs.map {
                DecodedTransaction.Input(
                    prevTxid = it.outpoint.hash.reversedBytes,
                    prevVout = it.outpoint.index.toInt(),
                    address = null // empty scriptSig — no P2PKH sender hint
                )
            },
            outputs = parsed.outputs.map { out ->
                val script = out.scriptBytes
                val address = if (script.isNotEmpty() && script[0] == 0x6a.toByte()) {
                    null // OP_RETURN — transaction_decode returns no address
                } else {
                    runCatching { out.scriptPubKey.getToAddress(params, true).toBase58() }.getOrNull()
                }
                DecodedTransaction.Output(address, out.value.value, script)
            }
        )
    }

    private fun record(
        netAmountDuffs: Long,
        feeDuffs: Long? = null,
        contextCode: Int = 1, // instantSend
        directionCode: Int,
        firstSeenSec: Long = 1_770_000_000L
    ) = l1TxUiRecord(
        txidWireBytes = decoded.txid,
        netAmountDuffs = netAmountDuffs,
        feeDuffs = feeDuffs,
        contextCode = contextCode,
        directionCode = directionCode,
        firstSeenSec = firstSeenSec,
        blockTimestampSec = 0
    )

    // ── Core → Shielded payment (detail sheet) ───────────────────────

    @Test
    fun `a shield send's sheet reads Amount locked with the lock amount and the full recipient`() {
        val lock = ShieldLockDetail(recipientAddress = "tdash1fullrecipientaddress", amountDuffs = 300_000L, maxStatusRaw = 2)
        for (kind in listOf(AssetLockKind.SHIELD_EXTERNAL, AssetLockKind.SHIELD_UNDECIDED)) {
            val detail = buildSdkTxDetail(
                record = record(netAmountDuffs = -300_241, feeDuffs = 241, directionCode = 2),
                decoded = decoded,
                myOutputAddresses = emptySet(),
                inputTxoAddresses = listOf(null),
                inputTxoValues = listOf(null),
                assetLockKind = kind,
                shieldLock = lock
            )
            assertTrue(detail.isSent)
            assertFalse("never the moved-internally presentation", detail.isInternal)
            val sheet = detail.shieldSendSheet()
            assertNotNull(sheet)
            assertEquals(de.schildbach.wallet_test.R.string.transaction_details_amount_locked, sheet?.headingRes)
            assertEquals(300_000L, sheet?.amountDuffs)
            assertEquals("tdash1fullrecipientaddress", sheet?.toAddress)
        }
    }

    @Test
    fun `an own shield keeps its sheet and drops a shield lock it was handed`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -300_241, feeDuffs = 241, directionCode = 2),
            decoded = decoded,
            myOutputAddresses = emptySet(),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null),
            assetLockKind = AssetLockKind.SHIELD,
            shieldLock = ShieldLockDetail("tdash1own", 300_000L, 4)
        )
        assertNull(detail.shieldLock)
        assertNull(detail.shieldSendSheet())
    }

    @Test
    fun `a shield send without a readable lock keeps the transaction amount and outputs`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -300_241, feeDuffs = 241, directionCode = 2),
            decoded = decoded,
            myOutputAddresses = emptySet(),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null),
            assetLockKind = AssetLockKind.SHIELD_EXTERNAL
        )
        val sheet = detail.shieldSendSheet()
        assertEquals(300_241L, sheet?.amountDuffs)
        assertNull(sheet?.toAddress)
    }

    /**
     * Stubs [knownWalletAddressesAmong]'s scoped `core_addresses` JOIN `accounts`
     * raw query on [db] as if [ownAddresses] were this wallet's own tracked
     * addresses: whichever of the query's bound IN-list candidates are in
     * [ownAddresses] come back as rows, same as the real join would filter them.
     */
    private fun stubKnownWalletAddresses(db: DashDatabase, ownAddresses: Set<String>) {
        every { db.openHelper.readableDatabase.query(any<SupportSQLiteQuery>()) } answers {
            val boundAddresses = mutableListOf<String>()
            firstArg<SupportSQLiteQuery>().bindTo(
                object : SupportSQLiteProgram {
                    override fun bindNull(index: Int) = Unit
                    override fun bindLong(index: Int, value: Long) = Unit
                    override fun bindDouble(index: Int, value: Double) = Unit
                    override fun bindString(index: Int, value: String) { boundAddresses += value }
                    override fun bindBlob(index: Int, value: ByteArray) = Unit
                    override fun clearBindings() = Unit
                    override fun close() = Unit
                }
            )
            val matched = boundAddresses.filter { it in ownAddresses }
            var cursorIndex = -1
            mockk<android.database.Cursor>(relaxed = true) {
                every { moveToNext() } answers { cursorIndex++; cursorIndex < matched.size }
                every { getString(0) } answers { matched[cursorIndex] }
            }
        }
    }

    // ── Outgoing send ─────────────────────────────────────────────────

    @Test
    fun `outgoing send derives fee from inputs minus outputs when all inputs known`() {
        val myInputAddress = Address.fromKey(params, ECKey()).toBase58()
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, directionCode = 1),
            decoded = decoded,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(myInputAddress),
            inputTxoValues = listOf(95_247L) // Σin 95_247 − Σout 95_000 = 247
        )

        assertEquals(decoded.txidDisplayHex, detail.txIdDisplayHex)
        assertTrue(detail.isSent)
        assertFalse(detail.isInternal)
        assertEquals(247L, detail.feeDuffs)
        assertEquals(listOf(recipientAddress), detail.outputAddresses) // change filtered out
        assertEquals(listOf(myInputAddress), detail.inputAddresses)
        assertTrue(detail.hasOpReturn)
        assertEquals(L1TxUiStatus.INSTANT_LOCKED, detail.status)
        assertEquals(1_770_000_000_000L, detail.timestampMs)
        assertFalse(detail.decodeFailed)
    }

    @Test
    fun `recorded SDK fee wins over the derived fee`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, feeDuffs = 300L, directionCode = 1),
            decoded = decoded,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(95_247L)
        )
        assertEquals(300L, detail.feeDuffs)
    }

    @Test
    fun `fee is absent when any input value is unknown`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, directionCode = 1),
            decoded = decoded,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null) // wallet never tracked the spent output
        )
        assertNull("no fabricated fee", detail.feeDuffs)
    }

    @Test
    fun `negative derived fee is rejected as inconsistent`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_000, directionCode = 1),
            decoded = decoded,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(10_000L) // Σin < Σout — impossible data
        )
        assertNull(detail.feeDuffs)
    }

    @Test
    fun `entirely-self send falls back to showing all output addresses`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -247, directionCode = 1),
            decoded = decoded,
            myOutputAddresses = setOf(recipientAddress, changeAddress), // every output is ours
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null)
        )
        assertEquals(listOf(recipientAddress, changeAddress), detail.outputAddresses)
    }

    @Test
    fun `outgoing send with an unresolved recipient output never falls back to the change address`() {
        // Stands in for a P2PK (or other non-standard) recipient output:
        // Address::from_script has no arm for it, so transaction_decode
        // returns no address for that output — not OP_RETURN, just unresolved.
        val unresolved = DecodedTransaction(
            txid = decoded.txid,
            inputs = decoded.inputs,
            outputs = listOf(
                DecodedTransaction.Output(null, decoded.outputs[0].valueDuffs, decoded.outputs[0].scriptPubkey),
                decoded.outputs[1], // change — decodes fine
                decoded.outputs[2] // OP_RETURN
            )
        )

        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, directionCode = 1),
            decoded = unresolved,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null)
        )

        assertTrue(
            "an unresolved recipient must not be mistaken for an entirely-self move",
            detail.outputAddresses.isEmpty()
        )
    }

    @Test
    fun `an address mark sees every standard output, read without starting the SDK`() {
        // A deposit to a marked exchange address next to a P2PK-like output: the sheet withholds
        // its recipients, but the mark (Transfer Out) is matched against every standard output.
        // A metadata read can run once per transaction, so it never starts the SDK.
        val mixed = DecodedTransaction(
            txid = decoded.txid,
            inputs = decoded.inputs,
            outputs = listOf(
                decoded.outputs[0],
                DecodedTransaction.Output(null, 1_000L, decoded.outputs[0].scriptPubkey),
                decoded.outputs[1]
            )
        )
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = -71_247L
            accountingOf(this).fee = 247L
            every { context } returns 1
            accountingOf(this).direction = 1 // outgoing
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val db = mockk<DashDatabase> {
            every { transactionDao() } returns mockk<TransactionDao> { coEvery { getByTxid(any()) } returns entity }
            every { txoDao() } returns mockk { coEvery { getByOutpoint(any()) } returns null }
        }
        val sdkService = mockk<DashSdkService> { every { databaseOrNull() } returns db }
        val provider = testProvider(sdkService, mockk(), mockk(relaxed = true)) { _, _ -> null }
        val txId = org.dash.wallet.common.data.TxId.wrap(org.bitcoinj.core.Sha256Hash.wrap(decoded.txidDisplayHex).bytes)

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns mixed

            val addresses = runBlocking { provider.addressesOf(txId) }

            assertNotNull(addresses)
            assertEquals(listOf(recipientAddress, changeAddress), addresses!!.outputAddresses)
            coVerify(exactly = 0) { sdkService.ensureStarted() }
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `one resolved and one unresolved external recipient never shows only the resolved one`() {
        // Two external recipients — one standard, one P2PK-like (no decoded address) —
        // plus change. A naive `external.isNotEmpty()` check short-circuits on the
        // resolved recipient before the unresolved one is ever noticed, silently
        // dropping it. Both must be treated as unresolved (emptyList, so the caller's
        // dashj-derived fallback — which does resolve P2PK — is used) rather than
        // presenting the resolved address as if it were the only recipient.
        val mixed = DecodedTransaction(
            txid = decoded.txid,
            inputs = decoded.inputs,
            outputs = listOf(
                decoded.outputs[0], // recipientAddress — resolves fine, external
                DecodedTransaction.Output(null, 1_000L, decoded.outputs[0].scriptPubkey), // 2nd external, unresolved
                decoded.outputs[1], // change — decodes fine, ours
                decoded.outputs[2] // OP_RETURN
            )
        )

        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -71_247, directionCode = 1),
            decoded = mixed,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null)
        )

        assertTrue(
            "a partially-resolved recipient list must not be shown as if it were complete",
            detail.outputAddresses.isEmpty()
        )
    }

    // ── Incoming receive ──────────────────────────────────────────────

    @Test
    fun `incoming receive shows only provably-ours outputs and no senders`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = 70_000, directionCode = 0),
            decoded = decoded,
            myOutputAddresses = setOf(recipientAddress), // ours; change is the sender's
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null)
        )

        assertFalse(detail.isSent)
        assertEquals(listOf(recipientAddress), detail.outputAddresses)
        assertTrue("received txs show no sender addresses", detail.inputAddresses.isEmpty())
        assertNull("input values unknown for receives — no fee", detail.feeDuffs)
    }

    @Test
    fun `incoming receive never displays foreign change as received-at`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = 70_000, directionCode = 0),
            decoded = decoded,
            myOutputAddresses = emptySet(), // TXO rows missing (unexpected)
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null)
        )
        assertTrue("no fallback to third-party addresses", detail.outputAddresses.isEmpty())
    }

    @Test
    fun `an incoming receive is pending while ownership is unknown and settled once it is known`() {
        fun received(outputs: DecodedTransaction, mine: Set<String>, ownershipUnknown: Boolean) = buildSdkTxDetail(
            record = record(netAmountDuffs = 70_000, directionCode = 0),
            decoded = outputs,
            myOutputAddresses = mine,
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null),
            ownershipUnknown = ownershipUnknown
        )

        val unknown = received(decoded, emptySet(), ownershipUnknown = true)
        assertTrue(unknown.outputAddresses.isEmpty())
        assertTrue(unknown.recipientsPendingMirror)

        val known = received(decoded, setOf(recipientAddress), ownershipUnknown = false)
        assertEquals(listOf(recipientAddress), known.outputAddresses)
        assertFalse(known.recipientsPendingMirror)

        // The sender's change pays a P2PK script, which never resolves to an address: our own
        // address is still worth a retry, and the output alone keeps nothing pending.
        val unresolvable = DecodedTransaction(
            txid = decoded.txid,
            inputs = decoded.inputs,
            outputs = decoded.outputs.mapIndexed { i, output ->
                if (i == 1) DecodedTransaction.Output(null, output.valueDuffs, byteArrayOf(0x21, 0x02)) else output
            }
        )
        assertTrue(received(unresolvable, emptySet(), ownershipUnknown = true).recipientsPendingMirror)
        assertFalse(received(unresolvable, setOf(recipientAddress), ownershipUnknown = false).recipientsPendingMirror)
    }

    @Test
    fun `an outgoing send whose recipient can never be resolved is not pending`() {
        val unresolvable = DecodedTransaction(
            txid = decoded.txid,
            inputs = decoded.inputs,
            outputs = listOf(
                DecodedTransaction.Output(null, 70_000, byteArrayOf(0x21, 0x02)),
                decoded.outputs[1]
            )
        )
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, directionCode = 1),
            decoded = unresolvable,
            myOutputAddresses = emptySet(),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null),
            ownershipUnknown = true
        )
        assertTrue(detail.outputAddresses.isEmpty())
        assertFalse(detail.recipientsPendingMirror)
    }

    // ── Internal / degraded ───────────────────────────────────────────

    @Test
    fun `internal direction lists all output addresses`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -247, directionCode = 2),
            decoded = decoded,
            myOutputAddresses = setOf(recipientAddress, changeAddress),
            inputTxoAddresses = listOf(changeAddress),
            inputTxoValues = listOf(95_247L)
        )
        assertTrue(detail.isInternal)
        assertTrue(detail.isSent)
        assertEquals(listOf(recipientAddress, changeAddress), detail.outputAddresses)
        assertEquals(listOf(changeAddress), detail.inputAddresses)
    }

    @Test
    fun `decode failure degrades to row-only fields without fabricating addresses`() {
        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, feeDuffs = 247L, directionCode = 1),
            decoded = null,
            myOutputAddresses = emptySet(),
            inputTxoAddresses = emptyList(),
            inputTxoValues = emptyList()
        )
        assertTrue(detail.decodeFailed)
        assertEquals(247L, detail.feeDuffs) // row-recorded fee still shown
        assertTrue(detail.outputAddresses.isEmpty())
        assertTrue(detail.inputAddresses.isEmpty())
        assertFalse(detail.hasOpReturn)
    }

    @Test
    fun `p2pkh scriptSig hint fills sender gaps for outgoing but never for incoming`() {
        val hint = Address.fromKey(params, ECKey()).toBase58()
        val withHint = DecodedTransaction(
            txid = decoded.txid,
            inputs = listOf(DecodedTransaction.Input(decoded.inputs[0].prevTxid, 3, hint)),
            outputs = decoded.outputs
        )

        val outgoing = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, directionCode = 1),
            decoded = withHint,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(null), // no TXO row — hint fills in
            inputTxoValues = listOf(null)
        )
        assertEquals(listOf(hint), outgoing.inputAddresses)

        val incoming = buildSdkTxDetail(
            record = record(netAmountDuffs = 70_000, directionCode = 0),
            decoded = withHint,
            myOutputAddresses = setOf(recipientAddress),
            inputTxoAddresses = listOf(null),
            inputTxoValues = listOf(null)
        )
        assertTrue("unauthenticated hint never shown on receives", incoming.inputAddresses.isEmpty())
    }

    @Test
    fun `foreign mirrored input is excluded from sender addresses, hint included, unresolved input keeps its hint`() {
        val myInputAddress = Address.fromKey(params, ECKey()).toBase58()
        val foreignInputAddress = Address.fromKey(params, ECKey()).toBase58()
        val hint = Address.fromKey(params, ECKey()).toBase58()
        val threeInputs = DecodedTransaction(
            txid = decoded.txid,
            inputs = listOf(
                DecodedTransaction.Input(decoded.inputs[0].prevTxid, 3, address = null),
                // Foreign mirrored TXO: resolved, with its own real address — must
                // still be excluded, not just left to fall through the elvis below.
                DecodedTransaction.Input(decoded.inputs[0].prevTxid, 4, address = foreignInputAddress),
                // Genuinely unresolved — no TXO row at all — keeps its decoded hint.
                DecodedTransaction.Input(decoded.inputs[0].prevTxid, 5, address = hint)
            ),
            outputs = decoded.outputs
        )

        val detail = buildSdkTxDetail(
            record = record(netAmountDuffs = -70_247, directionCode = 1),
            decoded = threeInputs,
            myOutputAddresses = setOf(changeAddress),
            inputTxoAddresses = listOf(myInputAddress, foreignInputAddress, null),
            inputTxoValues = listOf(95_000L, null, null),
            inputTxoForeign = listOf(false, true, false)
        )

        assertEquals(
            "own input listed, foreign input dropped even though resolved, unresolved input's hint kept",
            listOf(myInputAddress, hint),
            detail.inputAddresses
        )
    }

    // ── Wire-format helpers ───────────────────────────────────────────

    @Test
    fun `display txid converts to wire bytes and back`() {
        val displayHex = decoded.txidDisplayHex
        val wire = displayTxIdToWireBytes(displayHex)!!
        assertArrayEquals(decoded.txid, wire)
        assertEquals(
            displayHex,
            wire.reversedArray().joinToString("") { "%02x".format(it) }
        )
        assertNull(displayTxIdToWireBytes("nonsense"))
        assertNull(displayTxIdToWireBytes("ab".repeat(31)))
    }

    @Test
    fun `txo outpoint is wire txid plus little-endian vout`() {
        val wire = ByteArray(32) { it.toByte() }
        val outpoint = txoOutpoint(wire, 3)
        assertEquals(36, outpoint.size)
        assertArrayEquals(wire, outpoint.copyOfRange(0, 32))
        assertArrayEquals(byteArrayOf(3, 0, 0, 0), outpoint.copyOfRange(32, 36))

        val bigVout = txoOutpoint(wire, 0x0102_0304)
        assertArrayEquals(byteArrayOf(4, 3, 2, 1), bigVout.copyOfRange(32, 36))
    }

    // ── Native-lib failure hardening ──────────────────────────────────

    @Test
    fun `native decode UnsatisfiedLinkError degrades to row-only detail without crashing`() {
        // The AAR ships only arm64-v8a + x86_64; on any other ABI the JNI
        // load throws UnsatisfiedLinkError (an Error, not an Exception).
        // The provider must catch it and serve the same row-only detail
        // as a decode failure — never let it escape and crash the sheet.
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = -70_247L
            accountingOf(this).fee = 247L
            every { context } returns 1 // instantSend
            accountingOf(this).direction = 1 // outgoing
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val txDao = mockk<TransactionDao> {
            coEvery { getByTxid(any()) } returns entity
        }
        val db = mockk<DashDatabase> {
            every { transactionDao() } returns txDao
            every { txoDao() } returns mockk()
        }
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
        }

        mockkObject(TransactionDecoder)
        try {
            every {
                TransactionDecoder.decode(any(), any())
            } throws UnsatisfiedLinkError("dlopen failed: library not found for this ABI")

            // No tx_display_cache row for this txid (pre-cutover / non-contact
            // tx): the provider consults the dao before decoding, and an empty
            // result must leave the SDK row's direction/amount unchanged.
            val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
                coEvery { getEntriesByIds(any()) } returns emptyList()
            }
            val detail = runBlocking {
                testProvider(sdkService, displayCacheDao, mockk(relaxed = true))
                    .load(decoded.txidDisplayHex)
            }

            assertNotNull("row-only detail, not a crash or null", detail)
            assertTrue(detail!!.decodeFailed)
            assertEquals(decoded.txidDisplayHex, detail.txIdDisplayHex)
            assertEquals(-70_247L, detail.netAmountDuffs)
            assertEquals(247L, detail.feeDuffs) // row-recorded fee still shown
            assertEquals(L1TxUiStatus.INSTANT_LOCKED, detail.status)
            assertTrue(detail.outputAddresses.isEmpty())
            assertTrue(detail.inputAddresses.isEmpty())
            assertFalse(detail.hasOpReturn)
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `the SDK's TXO-parent stub is no detail yet, not a received zero`() {
        // When an output lands before its transaction the SDK writes an empty parent row: net 0,
        // direction 0 (incoming), both timestamps 0. A sheet following the SDK must keep waiting
        // for the real transaction instead of showing "Received +0".
        val stub = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns ByteArray(0)
            accountingOf(this).net = 0L
            accountingOf(this).fee = null
            every { context } returns 0
            accountingOf(this).direction = 0
            every { firstSeen } returns 0L
            every { blockTimestamp } returns 0
        }
        val db = mockk<DashDatabase> {
            every { transactionDao() } returns mockk<TransactionDao> { coEvery { getByTxid(any()) } returns stub }
            every { txoDao() } returns mockk()
        }
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        val provider = testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
        val detail = runBlocking { provider.load(decoded.txidDisplayHex) }
        // nor a metadata row dated 1970 with a zero value: a caller's fallback row is used instead
        val txId = org.dash.wallet.common.data.TxId.wrap(org.bitcoinj.core.Sha256Hash.wrap(decoded.txidDisplayHex).bytes)
        val metadata = runBlocking { provider.defaultMetadataFor(txId) }
        val batch = runBlocking { provider.defaultMetadataFor(listOf(txId)) }

        assertNull(detail)
        assertNull(metadata)
        assertTrue(batch.isEmpty())
    }

    // ── Foreign-contact TXO exclusion (MO-1108 round-3 regression) ────

    @Test
    fun `foreignContactTxoExclusion degrades without crashing when more than one SDK wallet is loaded`() {
        // A post-restore orphan not yet pruned: more than one wallet id is loaded,
        // so singleOrNull() can't pick one — the same state
        // SdkTxContactResolver.foreignExclusionContext already handles by degrading
        // (with a log line). Must never crash and must still degrade cleanly here.
        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(
                mapOf("01".repeat(32) to mockk(relaxed = true), "02".repeat(32) to mockk(relaxed = true))
            )
        }
        val sdkService = mockk<DashSdkService> { every { walletManagerOrNull() } returns manager }
        val db = mockk<DashDatabase>()

        val exclusion = runBlocking { foreignContactTxoExclusion(sdkService, db) }

        // Unknown, not "nothing to exclude": a caller that read this as an empty
        // exclusion would wrongly count a contact's own output as ours.
        assertNull(exclusion)
    }

    @Test
    fun `load withholds the recipient list rather than guess when ownership is unknown`() {
        // Same ambiguous-wallet state as above, but end-to-end through load():
        // an OUTGOING send must show no "Sent to" list rather than risk the
        // entirely-self fallback showing a contact's output as ours.
        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(
                mapOf("01".repeat(32) to mockk(relaxed = true), "02".repeat(32) to mockk(relaxed = true))
            )
        }
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = -70_247L
            accountingOf(this).fee = 247L
            every { context } returns 1
            accountingOf(this).direction = 1
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val db = mockk<DashDatabase>(relaxed = true)
        every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            val detail = requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                        .load(decoded.txidDisplayHex)
                }
            )
            assertTrue(
                "ownership unknown must withhold the recipient list, not fall back to all addresses",
                detail.outputAddresses.isEmpty()
            )
            assertTrue(
                "withholding for an ambiguous wallet count is reload-able, same as the mirror-lag case",
                detail.recipientsPendingMirror
            )
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `load withholds the recipient list for INCOMING too when ownership is unknown`() {
        // Same ambiguous-wallet state as the test above (more than one SDK
        // wallet loaded, so foreignContactTxoExclusion returns null). Real TXO
        // rows exist for both outputs, but without the exclusion sets neither
        // can be told apart from a contact's foreign output, so the OUTPUT
        // walk must not run at all: BOTH directions stay fail-closed, not just
        // OUTGOING — closing the gap where a foreign DashPay watch-only output
        // could render under "Received at" (DW-1658). The INPUT walk is
        // unconditional (load() always resolves input TXOs to show the sender),
        // so it still runs exactly once, for the fixture's one input.
        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(
                mapOf("01".repeat(32) to mockk(relaxed = true), "02".repeat(32) to mockk(relaxed = true))
            )
        }
        val recipientTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns null
            every { address } returns recipientAddress
        }
        val changeTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns null
            every { address } returns changeAddress
        }
        val outpointToTxo = mapOf(
            org.bitcoinj.core.Utils.HEX.encode(txoOutpoint(decoded.txid, 0)) to recipientTxo,
            org.bitcoinj.core.Utils.HEX.encode(txoOutpoint(decoded.txid, 1)) to changeTxo
        )
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        fun loadWithDirection(
            directionCode: Int
        ): Pair<SdkTxDetail, org.dashfoundation.dashsdk.persistence.dao.TxoDao> {
            val entity = mockk<TransactionEntity> {
                every { txid } returns decoded.txid
                every { transactionData } returns rawTxBytes
                accountingOf(this).net = -70_247L
                accountingOf(this).fee = 247L
                every { context } returns 1
                accountingOf(this).direction = directionCode
                every { firstSeen } returns 1_770_000_000L
                every { blockTimestamp } returns 0
            }
            val txoDao = mockk<org.dashfoundation.dashsdk.persistence.dao.TxoDao> {
                coEvery { getByOutpoint(any()) } answers {
                    outpointToTxo[org.bitcoinj.core.Utils.HEX.encode(firstArg<ByteArray>())]
                }
            }
            val db = mockk<DashDatabase>(relaxed = true)
            every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
            every { db.txoDao() } returns txoDao
            val sdkService = mockk<DashSdkService> {
                coEvery { ensureStarted() } returns Unit
                every { databaseOrNull() } returns db
                every { walletManagerOrNull() } returns manager
            }
            val detail = requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                        .load(decoded.txidDisplayHex)
                }
            )
            return detail to txoDao
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded

            val (incoming, incomingTxoDao) = loadWithDirection(0)
            assertTrue(
                "INCOMING must withhold the recipient list, not attribute outputs from an " +
                    "unexcluded raw TXO walk, when ownership is unknown",
                incoming.outputAddresses.isEmpty()
            )
            assertTrue(
                "INCOMING withholding is reload-able too, or \"Received at\" would stay empty",
                incoming.recipientsPendingMirror
            )
            // The OUTPUT walk (the gap this fix closes) must not run at all — scoped to the
            // two output outpoints, since the UNCONDITIONAL input walk below still calls
            // getByOutpoint once, for the fixture's one input, and `any()` would wrongly
            // match that call too.
            coVerify(exactly = 0) { incomingTxoDao.getByOutpoint(txoOutpoint(decoded.txid, 0)) }
            coVerify(exactly = 0) { incomingTxoDao.getByOutpoint(txoOutpoint(decoded.txid, 1)) }
            coVerify(exactly = 1) {
                incomingTxoDao.getByOutpoint(
                    txoOutpoint(decoded.inputs[0].prevTxid, decoded.inputs[0].prevVout)
                )
            }

            val (outgoing, outgoingTxoDao) = loadWithDirection(1)
            assertTrue(
                "OUTGOING must stay fail-closed on ownershipUnknown regardless of what the walk found",
                outgoing.outputAddresses.isEmpty()
            )
            assertTrue(
                "fail-closed OUTGOING withholding is reload-able once the wallet binding settles",
                outgoing.recipientsPendingMirror
            )
            coVerify(exactly = 0) { outgoingTxoDao.getByOutpoint(txoOutpoint(decoded.txid, 0)) }
            coVerify(exactly = 0) { outgoingTxoDao.getByOutpoint(txoOutpoint(decoded.txid, 1)) }
            coVerify(exactly = 1) {
                outgoingTxoDao.getByOutpoint(
                    txoOutpoint(decoded.inputs[0].prevTxid, decoded.inputs[0].prevVout)
                )
            }
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `a null-accountId foreign TXO is still excluded from myOutputAddresses via its coreAddressId`() {
        // SdkTxContactResolver.signedNetsFor's NULL-accountId classification: a
        // friendship-send TXO persists with accountId NULL, so coreAddressId (the
        // core_addresses PK, always populated) is the only way to recognize it as
        // the contact's. load() must apply the same classification, or the
        // contact's own output is wrongly counted as ours, external filters to
        // empty, and the entirely-self fallback shows it as a second recipient
        // (finding 2, reopened).
        val walletIdHex = "01".repeat(32)
        val contactAccountId = 13L
        val contactCoreAddressId = "contact-core-address-id"

        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf(walletIdHex to mockk(relaxed = true)))
        }
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = -70_247L
            accountingOf(this).fee = 247L
            every { context } returns 1
            accountingOf(this).direction = 1
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        // Output 0 (recipientAddress): the DashPay contact's own watch-only
        // output, persisted with accountId NULL — coreAddressId is the only signal.
        val contactTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns contactCoreAddressId
            every { address } returns recipientAddress
        }
        // Output 1 (changeAddress): this wallet's own change.
        val ourTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns null
            every { address } returns changeAddress
        }
        val outpointToTxo = mapOf(
            org.bitcoinj.core.Utils.HEX.encode(txoOutpoint(decoded.txid, 0)) to contactTxo,
            org.bitcoinj.core.Utils.HEX.encode(txoOutpoint(decoded.txid, 1)) to ourTxo
        )
        val db = mockk<DashDatabase>(relaxed = true)
        every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
        // ByteArray's equals() is reference-based, so outpoints can't be matched
        // as literal `coEvery` arguments — dispatch on content inside `answers`
        // (same convention as CoinJoinConsolidationTest's txoDao mocks).
        coEvery { db.txoDao().getByOutpoint(any()) } answers {
            outpointToTxo[org.bitcoinj.core.Utils.HEX.encode(firstArg<ByteArray>())]
        }
        val externalAccountType = SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL
        every { db.accountDao().observeByWalletAndType(any(), externalAccountType) } returns
            flowOf(
                listOf(
                    org.dashfoundation.dashsdk.persistence.entities.AccountEntity(
                        id = contactAccountId,
                        walletId = ByteArray(32),
                        accountType = externalAccountType,
                        accountIndex = 0,
                        accountTypeName = "DashpayExternalAccount"
                    )
                )
            )
        every { db.coreAddressDao().observeByAccount(contactAccountId) } returns flowOf(
            listOf(
                org.dashfoundation.dashsdk.persistence.entities.CoreAddressEntity(
                    contactCoreAddressId,
                    poolTypeTag = 0,
                    addressIndex = 0,
                    derivationPath = "",
                    accountId = contactAccountId
                )
            )
        )
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            val detail = requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                        .load(decoded.txidDisplayHex)
                }
            )
            assertEquals(listOf(recipientAddress), detail.outputAddresses)
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `incoming tx with a foreign mirrored input shows no fee`() {
        // DW-1658 round 2 finding 2: load()'s input walk fed every resolved input
        // TXO's value into derivedFeeDuffs unconditionally, with no exclusion at
        // all. A contact later spending the watch-only mirror output this PR's
        // output-side fix already excludes ([isForeignTxo]) must have that
        // input's value excluded too, or the incoming receive shows a fee built
        // from the contact's own coin instead of null (its own KDoc's contract:
        // "incoming txs, whose input values the wallet never tracked").
        val walletIdHex = "01".repeat(32)
        val contactAccountId = 13L
        val externalAccountType = SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL

        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf(walletIdHex to mockk(relaxed = true)))
        }
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = 70_000L
            accountingOf(this).fee = null
            every { context } returns 1
            accountingOf(this).direction = 0 // incoming
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        // The single input is the contact's own watch-only mirror of the money
        // it later spends back to us — foreign by accountId, the exact row
        // class SdkTxStoreWalker's isForeignTxo/txoIsForeignSql unify.
        val foreignInputTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns contactAccountId
            every { coreAddressId } returns null
            every { address } returns "contact-mirror-address"
            every { amount } returns 95_247L
        }
        val inputOutpoint = txoOutpoint(decoded.inputs.single().prevTxid, decoded.inputs.single().prevVout)
        val db = mockk<DashDatabase>(relaxed = true)
        every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
        coEvery { db.txoDao().getByOutpoint(any()) } answers {
            if (firstArg<ByteArray>().contentEquals(inputOutpoint)) foreignInputTxo else null
        }
        every { db.accountDao().observeByWalletAndType(any(), externalAccountType) } returns
            flowOf(
                listOf(
                    org.dashfoundation.dashsdk.persistence.entities.AccountEntity(
                        id = contactAccountId,
                        walletId = ByteArray(32),
                        accountType = externalAccountType,
                        accountIndex = 0,
                        accountTypeName = "DashpayExternalAccount"
                    )
                )
            )
        every { db.coreAddressDao().observeByAccount(contactAccountId) } returns flowOf(emptyList())
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            val detail = requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                        .load(decoded.txidDisplayHex)
                }
            )
            assertNull(
                "a foreign (contact-mirrored) input must not fund the derived fee",
                detail.feeDuffs
            )
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    // ── Mirror-completeness guard for a not-yet-mirrored own output (DW-1659) ─

    @Test
    fun `load withholds the recipient list when the change TXO row has not landed yet`() {
        // The timing race DW-1659 fixes: txoDao.getByOutpoint returns null for
        // the change output because its async mirror write has not landed —
        // exactly what a genuine external payee's output also looks like —
        // but this address IS the wallet's own, so the walk must withhold the
        // recipient list instead of reporting the change as a second recipient
        // alongside the real payee (MO-1108's symptom, reached via this race).
        val walletIdHex = "01".repeat(32)

        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf(walletIdHex to mockk(relaxed = true)))
        }
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = -70_247L
            accountingOf(this).fee = 247L
            every { context } returns 1
            accountingOf(this).direction = 1 // outgoing
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        // Output 0 (recipientAddress): settled, external — already has its row.
        val recipientTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns null
            every { address } returns recipientAddress
        }
        // Output 1 (changeAddress): ours, but its mirror row has not landed yet —
        // no entry below, so the lookup falls through to null.
        val outpointToTxo = mapOf(
            org.bitcoinj.core.Utils.HEX.encode(txoOutpoint(decoded.txid, 0)) to recipientTxo
        )
        val db = mockk<DashDatabase>(relaxed = true)
        every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
        coEvery { db.txoDao().getByOutpoint(any()) } answers {
            outpointToTxo[org.bitcoinj.core.Utils.HEX.encode(firstArg<ByteArray>())]
        }
        val externalAccountType = SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL
        every { db.accountDao().observeByWalletAndType(any(), externalAccountType) } returns flowOf(emptyList())
        stubKnownWalletAddresses(db, ownAddresses = setOf(changeAddress))
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            val detail = requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                        .load(decoded.txidDisplayHex)
                }
            )
            assertTrue(
                "a not-yet-mirrored OWN output must withhold the recipient list, not show the " +
                    "change address as a second recipient",
                detail.outputAddresses.isEmpty()
            )
            assertTrue(
                "withholding for a not-yet-mirrored own output is reload-able once the write lands",
                detail.recipientsPendingMirror
            )
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `load keeps an incoming receive pending until its own TXO row lands, then shows the address`() {
        val walletIdHex = "01".repeat(32)
        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf(walletIdHex to mockk(relaxed = true)))
        }
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = 70_000L
            every { context } returns 1
            accountingOf(this).direction = 0 // incoming
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val ownTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns null
            every { address } returns recipientAddress
        }
        var landed = false
        val db = mockk<DashDatabase>(relaxed = true)
        every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
        // Output 0 is ours; output 1 is the sender's change, which never gets a row.
        coEvery { db.txoDao().getByOutpoint(any()) } answers {
            ownTxo.takeIf { landed && firstArg<ByteArray>().contentEquals(txoOutpoint(decoded.txid, 0)) }
        }
        val externalAccountType = SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL
        every { db.accountDao().observeByWalletAndType(any(), externalAccountType) } returns flowOf(emptyList())
        stubKnownWalletAddresses(db, ownAddresses = setOf(recipientAddress))
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            val provider = testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }

            val pending = requireNotNull(runBlocking { provider.load(decoded.txidDisplayHex) })
            assertTrue(pending.outputAddresses.isEmpty())
            assertTrue(pending.recipientsPendingMirror)

            landed = true
            val settled = requireNotNull(runBlocking { provider.load(decoded.txidDisplayHex) })
            assertEquals(listOf(recipientAddress), settled.outputAddresses)
            assertFalse(settled.recipientsPendingMirror)
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `load still shows the real recipient when only a genuinely external output has no TXO row`() {
        // The common, permanent case the guard must not regress: an external
        // payee's output never gets a txos row at all. Here the change row IS
        // mirrored, so the walk has no reason to doubt the recipient's absence
        // — the guard must not blank the recipient list on every ordinary send.
        val walletIdHex = "01".repeat(32)

        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf(walletIdHex to mockk(relaxed = true)))
        }
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = -70_247L
            accountingOf(this).fee = 247L
            every { context } returns 1
            accountingOf(this).direction = 1 // outgoing
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val changeTxo = mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
            every { accountId } returns null
            every { coreAddressId } returns null
            every { address } returns changeAddress
        }
        val outpointToTxo = mapOf(
            org.bitcoinj.core.Utils.HEX.encode(txoOutpoint(decoded.txid, 1)) to changeTxo
        )
        val db = mockk<DashDatabase>(relaxed = true)
        every { db.transactionDao() } returns mockk { coEvery { getByTxid(any()) } returns entity }
        coEvery { db.txoDao().getByOutpoint(any()) } answers {
            outpointToTxo[org.bitcoinj.core.Utils.HEX.encode(firstArg<ByteArray>())]
        }
        val externalAccountType = SdkTxContactResolver.ACCOUNT_TYPE_DASHPAY_EXTERNAL
        every { db.accountDao().observeByWalletAndType(any(), externalAccountType) } returns flowOf(emptyList())
        stubKnownWalletAddresses(db, ownAddresses = setOf(changeAddress))
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            val detail = requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                        .load(decoded.txidDisplayHex)
                }
            )
            assertEquals(listOf(recipientAddress), detail.outputAddresses)
            assertFalse(
                "an ordinary send with its recipient resolved has nothing pending a reload",
                detail.recipientsPendingMirror
            )
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    // ── Metadata source (SDK-only txs) ────────────────────────────────

    @Test
    fun `defaultMetadataFor builds a received row from the SDK store without starting the SDK`() {
        // The 2026-10-02 field case: a DashPay one-way-contact receive the SDK's
        // contact backfill found, held only by the SDK store.
        val txIdHex = "e5169bfc4989585abd4b0476188611b981e3c750539da5b8a39fe135e3bbb957"
        val entity = mockk<TransactionEntity> {
            every { txid } returns displayTxIdToWireBytes(txIdHex)!!
            accountingOf(this).net = 100_000L
            accountingOf(this).fee = null
            every { context } returns 2 // in block
            accountingOf(this).direction = 0 // incoming
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val txDao = mockk<TransactionDao> {
            coEvery { getByTxid(any()) } returns entity
        }
        val db = mockk<DashDatabase> { every { transactionDao() } returns txDao }
        val sdkService = mockk<DashSdkService> { every { databaseOrNull() } returns db }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }

        val row = runBlocking {
            testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> null }
                .defaultMetadataFor(TxId.wrap(txIdHex))
        }

        assertNotNull(row)
        assertEquals(TxId.wrap(txIdHex), row!!.txId)
        assertEquals(NeutralCoin.valueOf(100_000L), row.value)
        assertEquals(TransactionCategory.Received, row.type)
        assertEquals(1_770_000_000_000L, row.timestamp)
        assertEquals("", row.memo)
        assertNull(row.taxCategory)
        coVerify(exactly = 0) { sdkService.ensureStarted() }
    }

    @Test
    fun `defaultMetadataFor is null when the SDK store is not open`() {
        val sdkService = mockk<DashSdkService> { every { databaseOrNull() } returns null }

        val row = runBlocking {
            testProvider(sdkService, mockk(), mockk(relaxed = true)) { _, _ -> null }
                .defaultMetadataFor(TxId.wrap("e5169bfc4989585abd4b0476188611b981e3c750539da5b8a39fe135e3bbb957"))
        }

        assertNull(row)
        coVerify(exactly = 0) { sdkService.ensureStarted() }
    }

    @Test
    fun `presenceOf tells a missing tx apart from a store that cannot be consulted`() {
        val txId = TxId.wrap("e5169bfc4989585abd4b0476188611b981e3c750539da5b8a39fe135e3bbb957")
        fun presence(sdkService: DashSdkService) = runBlocking {
            testProvider(sdkService, mockk(), mockk(relaxed = true)) { _, _ -> null }.presenceOf(txId)
        }
        fun storeWith(lookup: TransactionDao.() -> Unit) = mockk<DashSdkService> {
            every { databaseOrNull() } returns mockk<DashDatabase> {
                every { transactionDao() } returns mockk<TransactionDao>(block = lookup)
            }
        }

        val closed = mockk<DashSdkService> { every { databaseOrNull() } returns null }
        assertEquals(SdkTxPresence.UNAVAILABLE, presence(closed))
        coVerify(exactly = 0) { closed.ensureStarted() }
        assertEquals(
            SdkTxPresence.UNAVAILABLE,
            presence(storeWith { coEvery { getByTxid(any()) } throws IllegalStateException("db closed") })
        )
        assertEquals(SdkTxPresence.ABSENT, presence(storeWith { coEvery { getByTxid(any()) } returns null }))
        assertEquals(
            SdkTxPresence.HELD,
            presence(storeWith { coEvery { getByTxid(any()) } returns mockk<TransactionEntity>() })
        )
    }

    @Test
    fun `defaultMetadataFor follows the walker record over a misattributed store row`() {
        // A contact send the store row records as INCOMING +change; the walker
        // reattributes it to OUTGOING with the whole-wallet net. The metadata row
        // must match what the history list shows, not the raw store row.
        val txIdHex = decoded.txidDisplayHex
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            accountingOf(this).net = 4_000L
            accountingOf(this).fee = null
            every { context } returns 3
            accountingOf(this).direction = 0 // incoming (misattributed)
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val db = mockk<DashDatabase> {
            every { transactionDao() } returns mockk<TransactionDao> { coEvery { getByTxid(any()) } returns entity }
        }
        val sdkService = mockk<DashSdkService> { every { databaseOrNull() } returns db }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }
        val walkerRecord = L1TxUiRecord(
            txidHex = txIdHex,
            netAmountDuffs = -10_000_227L,
            feeDuffs = 227L,
            timestampMs = 1_770_000_000_000L,
            status = L1TxUiStatus.CHAINLOCKED,
            direction = L1TxUiDirection.OUTGOING
        )

        val row = runBlocking {
            testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, _ -> walkerRecord }
                .defaultMetadataFor(TxId.wrap(txIdHex))
        }

        assertNotNull(row)
        assertEquals(TransactionCategory.Sent, row!!.type)
        assertEquals(NeutralCoin.valueOf(-10_000_227L), row.value)
        coVerify(exactly = 0) { sdkService.ensureStarted() }
    }

    @Test
    fun `batch defaultMetadataFor reads wallet records and cache rows once per batch`() {
        val received = "e5169bfc4989585abd4b0476188611b981e3c750539da5b8a39fe135e3bbb957"
        val contactSend = decoded.txidDisplayHex
        val notInStore = "00000000000000000000000000000000000000000000000000000000000000aa"
        fun entityFor(hex: String, net: Long) = mockk<TransactionEntity> {
            every { txid } returns displayTxIdToWireBytes(hex)!!
            accountingOf(this).net = net
            accountingOf(this).fee = null
            every { context } returns 3
            accountingOf(this).direction = 0 // incoming, as stored
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val entities = mapOf(received to entityFor(received, 100_000L), contactSend to entityFor(contactSend, 4_000L))
        val txDao = mockk<TransactionDao> {
            coEvery { getByTxid(any()) } answers {
                val hex = firstArg<ByteArray>().reversedArray().joinToString("") { "%02x".format(it) }
                entities[hex]
            }
        }
        val db = mockk<DashDatabase> { every { transactionDao() } returns txDao }
        val sdkService = mockk<DashSdkService> { every { databaseOrNull() } returns db }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns emptyList()
        }
        val batchCalls = mutableListOf<Collection<String>>()
        var singleCalls = 0
        val provider = testProvider(
            sdkService,
            displayCacheDao,
            mockk(relaxed = true),
            walletRecordsFor = { _, hexes ->
                batchCalls.add(hexes.toList())
                // The walker reattributes the contact send; the receive is as stored.
                mapOf(
                    contactSend to L1TxUiRecord(
                        txidHex = contactSend,
                        netAmountDuffs = -10_000_227L,
                        feeDuffs = 227L,
                        timestampMs = 1_770_000_000_000L,
                        status = L1TxUiStatus.CHAINLOCKED,
                        direction = L1TxUiDirection.OUTGOING
                    )
                )
            },
            walletRecordFor = { _, _ -> singleCalls++; null }
        )

        val rows = runBlocking {
            provider.defaultMetadataFor(listOf(TxId.wrap(received), TxId.wrap(contactSend), TxId.wrap(notInStore)))
        }

        assertEquals(setOf(TxId.wrap(received), TxId.wrap(contactSend)), rows.keys)
        assertEquals(TransactionCategory.Received, rows.getValue(TxId.wrap(received)).type)
        assertEquals(NeutralCoin.valueOf(100_000L), rows.getValue(TxId.wrap(received)).value)
        assertEquals(TransactionCategory.Sent, rows.getValue(TxId.wrap(contactSend)).type)
        assertEquals(NeutralCoin.valueOf(-10_000_227L), rows.getValue(TxId.wrap(contactSend)).value)
        // One wallet pass for the txids the store holds; no per-txid walker lookups.
        assertEquals(listOf(listOf(received, contactSend)), batchCalls)
        assertEquals(0, singleCalls)
        coVerify(exactly = 1) { displayCacheDao.getEntriesByIds(any()) }
        coVerify(exactly = 0) { sdkService.ensureStarted() }
    }

    // ── D-M-01: the fee is never counted twice ────────────────────────

    /**
     * [SdkTxDetailProvider.load] for a send whose history row holds [cachedValue],
     * with the SDK row's [storedNet]/[storedFee]. With [inputTxoAmount] null the decode
     * is forced to fail, so only the row-to-net reconstruction is under test; with it
     * set, the fixture decodes and its one input is a wallet TXO of that amount.
     */
    private fun detailFor(
        cachedValue: Long,
        storedNet: Long,
        storedFee: Long?,
        storedDirection: Int,
        contactUserId: String? = null,
        storedContext: Int = 3,
        inputTxoAmount: Long? = null
    ): SdkTxDetail {
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = storedNet
            accountingOf(this).fee = storedFee
            every { context } returns storedContext
            accountingOf(this).direction = storedDirection
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val db = mockk<DashDatabase> {
            every { transactionDao() } returns mockk<TransactionDao> { coEvery { getByTxid(any()) } returns entity }
            every { txoDao() } returns mockk<org.dashfoundation.dashsdk.persistence.dao.TxoDao> {
                val inputOutpoint = txoOutpoint(decoded.inputs.single().prevTxid, decoded.inputs.single().prevVout)
                coEvery { getByOutpoint(any()) } answers {
                    if (inputTxoAmount != null && firstArg<ByteArray>().contentEquals(inputOutpoint)) {
                        mockk<org.dashfoundation.dashsdk.persistence.entities.TxoEntity> {
                            every { accountId } returns null
                            every { coreAddressId } returns null
                            every { amount } returns inputTxoAmount
                            every { address } returns "input-address"
                        }
                    } else {
                        null
                    }
                }
            }
            // No external (DashPay watch-only) accounts in this fixture's wallet, so the
            // single input TXO above is never foreign — resolved so load()'s fail-closed
            // exclusion handling (DW-1658 round 2 finding 2) does not null the derived fee
            // this test exercises.
            every { accountDao() } returns mockk {
                every { observeByWalletAndType(any(), any()) } returns flowOf(emptyList())
            }
        }
        val manager = mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
            every { wallets } returns MutableStateFlow(mapOf("01".repeat(32) to mockk(relaxed = true)))
        }
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
            every { walletManagerOrNull() } returns manager
        }
        val row = de.schildbach.wallet.database.entity.TxDisplayCacheEntry(
            rowId = decoded.txidDisplayHex,
            title = "Sent",
            valueSatoshis = cachedValue,
            iconType = de.schildbach.wallet.database.entity.TxDisplayCacheEntry.ICON_SENT,
            iconBgType = de.schildbach.wallet.database.entity.TxDisplayCacheEntry.BG_SENT,
            statusText = "",
            comment = "",
            transactionAmount = 1,
            time = 1_770_000_000_000L,
            hasErrors = false,
            service = null,
            exchangeRateFiatCode = null,
            exchangeRateFiatValue = null,
            contactUsername = contactUserId?.let { "friend" },
            contactDisplayName = null,
            contactAvatarUrl = null,
            contactUserId = contactUserId,
            filterFlags = de.schildbach.wallet.database.entity.TxDisplayCacheEntry.FLAG_SENT
        )
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns listOf(row)
        }
        mockkObject(TransactionDecoder)
        try {
            if (inputTxoAmount == null) {
                every { TransactionDecoder.decode(any(), any()) } throws UnsatisfiedLinkError("no decode in this test")
            } else {
                every { TransactionDecoder.decode(any(), any()) } returns decoded
            }
            return requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true))
                        .load(decoded.txidDisplayHex)
                }
            )
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    private fun detailNetFor(
        cachedValue: Long,
        storedNet: Long,
        storedFee: Long?,
        storedDirection: Int,
        contactUserId: String? = null
    ): Long = detailFor(cachedValue, storedNet, storedFee, storedDirection, contactUserId).netAmountDuffs

    @Test
    fun `pending send whose fee is only known in memory shows the amount with its fee`() {
        // Not yet confirmed: the walker recovers the 247-duff fee from the input
        // reservation and serves the fee-free row (−70 000), but the store's fee stays
        // NULL. The sheet derives the same fee from the input TXO instead of reading 0.
        val detail = detailFor(
            cachedValue = -70_000L, storedNet = -70_247L, storedFee = null, storedDirection = 1,
            storedContext = 0, inputTxoAmount = 95_247L
        )
        assertEquals(-70_247L, detail.netAmountDuffs) // not −70 000
        assertEquals(247L, detail.feeDuffs)
    }

    @Test
    fun `contact send keeps its fee-inclusive net once the walker recovers the fee`() {
        // The SDK row shows only the +change; the history row holds the engine's
        // signed net, fee included. Before and after the fee is persisted.
        val before = detailNetFor(-10_000_227L, storedNet = 499_773L, storedFee = null, storedDirection = 0, contactUserId = "id")
        val after = detailNetFor(-10_000_227L, storedNet = 499_773L, storedFee = 227L, storedDirection = 0, contactUserId = "id")
        assertEquals(-10_000_227L, before)
        assertEquals(-10_000_227L, after) // not −10 000 454
    }

    @Test
    fun `send still cached with its fee is not counted twice`() {
        // Fee persisted, history row not yet corrected by the next planner pass.
        assertEquals(-10_000_227L, detailNetFor(-10_000_227L, storedNet = -10_000_227L, storedFee = 227L, storedDirection = 1))
    }

    @Test
    fun `fee-free send gets its fee back for the detail sheet`() {
        assertEquals(-10_000_227L, detailNetFor(-10_000_000L, storedNet = -10_000_227L, storedFee = 227L, storedDirection = 1))
    }

    // ── D-M-01: a contact row's amount is read from the wallet record ─

    /**
     * [SdkTxDetailProvider.load] for the history [row] of a send whose stored SDK row is
     * the misattributed INCOMING +change (what a contact send persists), with the
     * walker's corrected [walletRecord] supplied through the provider's seam.
     */
    private fun loadContactSend(row: de.schildbach.wallet.database.entity.TxDisplayCacheEntry, walletRecord: L1TxUiRecord): SdkTxDetail {
        val entity = mockk<TransactionEntity> {
            every { txid } returns decoded.txid
            every { transactionData } returns rawTxBytes
            accountingOf(this).net = 499_773L
            accountingOf(this).fee = null
            every { context } returns 0
            accountingOf(this).direction = 0
            every { firstSeen } returns 1_770_000_000L
            every { blockTimestamp } returns 0
        }
        val db = mockk<DashDatabase> {
            every { transactionDao() } returns mockk<TransactionDao> { coEvery { getByTxid(any()) } returns entity }
            every { txoDao() } returns mockk()
        }
        val sdkService = mockk<DashSdkService> {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
        }
        val displayCacheDao = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
            coEvery { getEntriesByIds(any()) } returns listOf(row)
        }
        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } throws UnsatisfiedLinkError("no decode in this test")
            return requireNotNull(
                runBlocking {
                    testProvider(sdkService, displayCacheDao, mockk(relaxed = true)) { _, hex ->
                        walletRecord.takeIf { it.txidHex == hex }
                    }.load(decoded.txidDisplayHex)
                }
            )
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    /** The walker's record: the pending contact send reattributed OUTGOING, fee recovered in memory. */
    private fun reattributedContactSend() = l1TxUiRecord(
        txidWireBytes = decoded.txid,
        netAmountDuffs = -10_000_227L,
        feeDuffs = 227L,
        contextCode = 0,
        directionCode = 1,
        firstSeenSec = 1_770_000_000L,
        blockTimestampSec = 0
    )

    private val friend = ResolvedTxContact(username = "friend", displayName = null, avatarUrl = null, userId = "friend-id")

    @Test
    fun `contact send planned without the engine net shows its fee in details`() {
        // After a restart with the send still pending, no engine net is known, so the
        // planner writes the fee-free principal — and still attaches the contact.
        val record = reattributedContactSend()
        val row = planL1DisplaySync(
            records = listOf(record), existingByRowId = emptyMap(), groupedTxIds = emptySet(),
            resolve = { "str:$it" }, nowMs = 1_770_000_000_000L,
            contactByTxid = mapOf(record.txidHex to friend)
        ).inserts.single()
        assertEquals(-10_000_000L, row.valueSatoshis)
        assertEquals("friend-id", row.contactUserId)

        val detail = loadContactSend(row, record)
        assertEquals(-10_000_227L, detail.netAmountDuffs) // not −10 000 000
        assertEquals(227L, detail.feeDuffs)
    }

    @Test
    fun `contact send planned from the engine net is not counted twice`() {
        val record = reattributedContactSend()
        val row = planL1DisplaySync(
            records = listOf(record), existingByRowId = emptyMap(), groupedTxIds = emptySet(),
            resolve = { "str:$it" }, nowMs = 1_770_000_000_000L,
            contactByTxid = mapOf(record.txidHex to friend),
            signedNetByTxid = mapOf(record.txidHex to -10_000_227L)
        ).inserts.single()
        assertEquals(-10_000_227L, row.valueSatoshis)

        val detail = loadContactSend(row, record)
        assertEquals(-10_000_227L, detail.netAmountDuffs) // not −10 000 454
        assertEquals(227L, detail.feeDuffs)
    }

    // ── Per-wallet accounting (platform#7456) ─────────────────────────

    /** A stored row with real timestamps whose wallet accounting a test decides. */
    private fun heldRow(hex: String): TransactionEntity = mockk {
        every { txid } returns displayTxIdToWireBytes(hex)!!
        every { transactionData } returns rawTxBytes
        every { context } returns 2
        every { firstSeen } returns 1_770_000_000L
        every { blockTimestamp } returns 0
    }

    private fun storeOf(vararg rows: TransactionEntity): DashSdkService {
        val byHex = rows.associateBy { displayHexOf(it.txid) }
        val db = mockk<DashDatabase>(relaxed = true) {
            every { transactionDao() } returns mockk {
                coEvery { getByTxid(any()) } answers { byHex[displayHexOf(firstArg())] }
            }
        }
        return mockk {
            coEvery { ensureStarted() } returns Unit
            every { databaseOrNull() } returns db
        }
    }

    private val noCache = mockk<de.schildbach.wallet.database.dao.TxDisplayCacheDao> {
        coEvery { getEntriesByIds(any()) } returns emptyList()
    }

    @Test
    fun `a wallet transaction maps to its record, and is unknown until its accounting row is written`() {
        val row = heldRow(decoded.txidDisplayHex)
        val sent = walletStoreRecordOf(WalletTransaction(row, -70_247L, 1, 247L))!!
        assertEquals(-70_247L, sent.netAmountDuffs)
        assertEquals(247L, sent.feeDuffs)
        assertEquals(L1TxUiDirection.OUTGOING, sent.direction)
        assertEquals(L1TxUiStatus.IN_BLOCK, sent.status)

        // A receipt: the fee is not this wallet's to know, and stays null rather than 0.
        val received = walletStoreRecordOf(WalletTransaction(row, 70_000L, 0, null))!!
        assertEquals(L1TxUiDirection.INCOMING, received.direction)
        assertNull(received.feeDuffs)

        // No accounting yet: unknown, never a zero amount or a direction guessed from a sign.
        assertNull(walletStoreRecordOf(WalletTransaction(row, null, null, null)))
        assertNull(walletStoreRecordOf(WalletTransaction(row, -70_247L, null, 247L)))
        assertNull(walletStoreRecordOf(WalletTransaction(row, null, 1, 247L)))
        // A known zero is a real amount.
        assertEquals(0L, walletStoreRecordOf(WalletTransaction(row, 0L, 2, null))!!.netAmountDuffs)
    }

    @Test
    fun `with no accounting row and no walker record the sheet and metadata show nothing, not zero`() {
        val row = heldRow(decoded.txidDisplayHex)
        accountingOf(row) // a row Rust has not written yet: net, direction and fee all null
        val sdkService = storeOf(row)
        val provider = testProvider(sdkService, noCache, mockk(relaxed = true)) { _, _ -> null }
        val txId = TxId.wrap(decoded.txidDisplayHex)

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            assertNull(runBlocking { provider.load(decoded.txidDisplayHex) })
            assertNull(runBlocking { provider.defaultMetadataFor(txId) })
            assertTrue(runBlocking { provider.defaultMetadataFor(listOf(txId)) }.isEmpty())
            // Whether to read a send's inputs depends on the direction: unknown, so no addresses.
            assertNull(runBlocking { provider.addressesOf(txId) })
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    @Test
    fun `with no accounting row the walker's record still drives the sheet and metadata`() {
        val row = heldRow(decoded.txidDisplayHex)
        val walker = L1TxUiRecord(
            txidHex = decoded.txidDisplayHex,
            netAmountDuffs = -70_247L,
            feeDuffs = 247L,
            timestampMs = 1_770_000_000_000L,
            status = L1TxUiStatus.IN_BLOCK,
            direction = L1TxUiDirection.OUTGOING
        )
        val sdkService = storeOf(row)
        val provider = testProvider(
            sdkService, noCache, mockk(relaxed = true),
            walletRecordsFor = { _, hexes -> hexes.associateWith { walker } },
            walletRecordFor = { _, _ -> walker }
        )
        val txId = TxId.wrap(decoded.txidDisplayHex)

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decoded
            // The single read finds no accounting at all (not even an unwritten row).
            val detail = requireNotNull(runBlocking { provider.load(decoded.txidDisplayHex) })
            assertEquals(-70_247L, detail.netAmountDuffs)
            assertEquals(247L, detail.feeDuffs)
            val metadata = requireNotNull(runBlocking { provider.defaultMetadataFor(txId) })
            assertEquals(TransactionCategory.Sent, metadata.type)
        } finally {
            unmockkObject(TransactionDecoder)
        }

        // The batch only names transactions the wallet's read returned, so give it the
        // unwritten row; the walker's record then stands in for the missing amount.
        accountingOf(row)
        val rows = runBlocking { provider.defaultMetadataFor(listOf(txId)) }
        assertEquals(TransactionCategory.Sent, rows.getValue(txId).type)
        assertEquals(NeutralCoin.valueOf(-70_247L), rows.getValue(txId).value)
    }

    /** [SdkTxDetailProvider.addressesOf] for [row], with [walker] as the walker's answer. */
    private fun addressesFor(
        row: TransactionEntity,
        walker: suspend (DashDatabase, String) -> L1TxUiRecord?
    ): SdkTxAddresses? {
        val sdkService = storeOf(row)
        val db = requireNotNull(sdkService.databaseOrNull())
        // No TXO row for the input: its address comes from the decoded scriptSig hint.
        every { db.txoDao() } returns mockk { coEvery { getByOutpoint(any()) } returns null }
        val provider = testProvider(sdkService, noCache, mockk(relaxed = true), walletRecordFor = walker)

        mockkObject(TransactionDecoder)
        try {
            every { TransactionDecoder.decode(any(), any()) } returns decodedWithInputAddress()
            return runBlocking { provider.addressesOf(TxId.wrap(decoded.txidDisplayHex)) }
        } finally {
            unmockkObject(TransactionDecoder)
        }
    }

    private fun decodedWithInputAddress() = DecodedTransaction(
        txid = decoded.txid,
        inputs = decoded.inputs.map { DecodedTransaction.Input(it.prevTxid, it.prevVout, "yInputAddress") },
        outputs = decoded.outputs
    )

    private fun walkerRecordOf(net: Long, direction: L1TxUiDirection) = L1TxUiRecord(
        txidHex = decoded.txidDisplayHex,
        netAmountDuffs = net,
        feeDuffs = null,
        timestampMs = 1_770_000_000_000L,
        status = L1TxUiStatus.IN_BLOCK,
        direction = direction
    )

    @Test
    fun `with no accounting row the walker's direction decides which addresses are read`() {
        val row = heldRow(decoded.txidDisplayHex)
        accountingOf(row) // Rust has not written the wallet's figures yet
        val outputs = listOf(recipientAddress, changeAddress)

        val received = addressesFor(row) { _, _ -> walkerRecordOf(70_000L, L1TxUiDirection.INCOMING) }
        assertEquals(SdkTxAddresses(emptyList(), outputs), received)

        val sent = addressesFor(row) { _, _ -> walkerRecordOf(-70_247L, L1TxUiDirection.OUTGOING) }
        assertEquals(SdkTxAddresses(listOf("yInputAddress"), outputs), sent)

        // Neither source knows the direction: no addresses rather than a guess.
        assertNull(addressesFor(row) { _, _ -> null })
    }

    @Test
    fun `the address read leaves the walker alone when the accounting row is written`() {
        val row = heldRow(decoded.txidDisplayHex)
        accountingOf(row).net = 70_000L
        accountingOf(row).direction = 0 // incoming
        var walkerReads = 0

        val addresses = addressesFor(row) { _, _ ->
            walkerReads++
            walkerRecordOf(-70_247L, L1TxUiDirection.OUTGOING)
        }

        assertEquals(SdkTxAddresses(emptyList(), listOf(recipientAddress, changeAddress)), addresses)
        assertEquals(0, walkerReads)
    }

    @Test
    fun `the bound wallet's transactions are read only when exactly one wallet is loaded`() {
        val walletHex = "01".repeat(32)
        val wire = displayTxIdToWireBytes(decoded.txidDisplayHex)!!
        val row = heldRow(decoded.txidDisplayHex)
        val txDao = mockk<TransactionDao> {
            coEvery { getWalletTransactions(any(), any()) } returns listOf(WalletTransaction(row, -1L, 1, 1L))
        }
        val db = mockk<DashDatabase> { every { transactionDao() } returns txDao }
        fun serviceWith(walletIds: Set<String>?) = mockk<DashSdkService> {
            every { walletManagerOrNull() } returns walletIds?.let { ids ->
                mockk<org.dashfoundation.dashsdk.wallet.PlatformWalletManager> {
                    every { wallets } returns MutableStateFlow(ids.associateWith { mockk(relaxed = true) })
                }
            }
        }

        // Manager down, no wallet, or a post-restore orphan beside the wallet: no wallet's
        // figures rather than a guess at which wallet's.
        assertTrue(runBlocking { boundWalletTransactions(serviceWith(null), db, listOf(wire)) }.isEmpty())
        assertTrue(runBlocking { boundWalletTransactions(serviceWith(emptySet()), db, listOf(wire)) }.isEmpty())
        assertTrue(
            runBlocking {
                boundWalletTransactions(serviceWith(setOf(walletHex, "02".repeat(32))), db, listOf(wire))
            }.isEmpty()
        )
        coVerify(exactly = 0) { txDao.getWalletTransactions(any(), any()) }

        val one = runBlocking { boundWalletTransactions(serviceWith(setOf(walletHex)), db, listOf(wire)) }
        assertEquals(1, one.size)
        coVerify(exactly = 1) {
            txDao.getWalletTransactions(match { it.contentEquals(walletIdFromHex(walletHex)!!) }, any())
        }
    }
}
