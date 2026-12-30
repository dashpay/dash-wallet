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

import android.app.Application
import android.content.ContextWrapper
import de.schildbach.wallet.service.platform.sdk.CoreOutput
import de.schildbach.wallet.service.platform.sdk.OwnWithdrawal
import de.schildbach.wallet.ui.more.connections.DashConnectConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class DashPaySignConfigTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun store(files: File = temporaryFolder.newFolder()) =
        DashPaySignConfig(contextOf(files), mockk(relaxed = true))

    private fun connections() = DashConnectConfig(contextOf(temporaryFolder.newFolder()), mockk(relaxed = true))

    private fun contextOf(files: File) = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = files
    }

    private fun record(id: Int, state: SignRecordState, at: Long = 1) =
        SignRecord(SCOPE, "%064x".format(id), OWNER, TX_ID, SIGNED_BYTES, SignRecordState.SIGNED, PROCESS, at)
            .with(state, PROCESS, at)

    @Test
    fun `a record is read back as written and moves through its states`() = runBlocking {
        val store = store()
        val signed = record(1, SignRecordState.SIGNED)
        store.addIfAbsent(signed)
        val read = store.find(SCOPE, signed.hash)!!
        assertEquals(OWNER, read.identityId)
        assertEquals(TX_ID, read.transactionId)
        assertArrayEquals(SIGNED_BYTES, read.signedBytes)
        assertEquals(SignRecordState.SIGNED, read.state)
        assertEquals(PROCESS, read.process)

        store.update(read, SignRecordState.SENT, PROCESS, 2)
        assertEquals(SignRecordState.SENT, store.find(SCOPE, signed.hash)!!.state)
        store.update(read, SignRecordState.CONFIRMED, PROCESS, 3)
        assertEquals(0, store.find(SCOPE, signed.hash)!!.signedBytes.size)
        assertNull(store.find(SCOPE.copy(chain = "mainnet"), signed.hash))
        assertNull(store.find(SCOPE.copy(walletId = "0c"), signed.hash))
        store.refuse(read, SubmitResult.Stale)
        assertNull(store.find(SCOPE, signed.hash))
    }

    @Test
    fun `a refusal is remembered until the request is stored again or the wallet is reset`() = runBlocking {
        val store = store()
        val sent = record(1, SignRecordState.SENT)
        store.addIfAbsent(sent)
        store.refuse(sent, SubmitResult.Stale)
        assertEquals(SubmitResult.Stale, store.refusal(SCOPE, sent.hash)!!.result)
        assertEquals(OWNER, store.refusal(SCOPE, sent.hash)!!.identityId)
        assertNull(store.refusal(SCOPE.copy(walletId = "0c"), sent.hash))
        store.addIfAbsent(sent)
        assertNull(store.refusal(SCOPE, sent.hash))

        store.refuse(sent, SubmitResult.Stale)
        store.addIfAbsent(record(2, SignRecordState.SENT))
        store.onWalletWiped()
        store.refuse(record(2, SignRecordState.SENT), SubmitResult.Stale)
        assertNull(store.refusal(SCOPE, sent.hash))
        assertNull("an answer that comes after the reset", store.refusal(SCOPE, record(2, SignRecordState.SENT).hash))
    }

    @Test
    fun `an existing record is never replaced and a removed one never comes back`() = runBlocking {
        val store = store()
        val sent = record(1, SignRecordState.SENT)
        store.addIfAbsent(sent)
        assertEquals(SignRecordState.SENT, store.addIfAbsent(record(1, SignRecordState.SIGNED)).state)
        assertEquals(SignRecordState.SENT, store.find(SCOPE, sent.hash)!!.state)
        store.refuse(sent, SubmitResult.Stale)
        assertNull(store.update(sent, SignRecordState.CONFIRMED, PROCESS, 2))
        assertNull(store.find(SCOPE, sent.hash))
    }

    @Test
    fun `old confirmed records are dropped and unsettled ones never are`() = runBlocking {
        val store = store()
        store.addIfAbsent(record(0, SignRecordState.SENT, at = 0))
        (1..201).forEach { store.addIfAbsent(record(it, SignRecordState.CONFIRMED, at = it.toLong())) }
        assertNotNull(store.find(SCOPE, "%064x".format(0)))
        assertNull(store.find(SCOPE, "%064x".format(1)))
        assertNotNull(store.find(SCOPE, "%064x".format(2)))
        assertNotNull(store.find(SCOPE, "%064x".format(201)))
    }

    @Test
    fun `a damaged record throws instead of reading as another state`() {
        fun json() = encodeSignRecord(record(1, SignRecordState.SENT))
        assertEquals(SignRecordState.SENT, decodeSignRecord(json()).state)
        listOf<(JSONObject) -> Unit>(
            { it.put("state", "sent") }, { it.remove("state") }, { it.put("bytes", "") }, { it.put("bytes", "%") },
            { it.put("hash", "00") }, { it.put("transaction", "") }, { it.put("identity", "abc") },
            { it.remove("chain") }, { it.remove("wallet") }, { it.remove("updatedAt") }, { it.remove("process") }
        ).forEach { damage -> assertThrows(Exception::class.java) { decodeSignRecord(json().also(damage)) } }
    }

    @Test
    fun `an app killed while sending finds its bytes in the store it left behind`() = runBlocking {
        val files = temporaryFolder.newFolder()
        val leftBehind = temporaryFolder.newFolder()
        val signer = FakeSigner().apply {
            outcome = { SubmitOutcome.Pending }
            onSubmit = { File(files, "datastore").copyRecursively(File(leftBehind, "datastore")) }
        }
        val scope = CoroutineScope(SupervisorJob())
        SignRequestProcessor(signer, store(files), FakeHistory(), FakeAnalytics().sign, scope)
            .approve(SCOPE, TRANSITION, signer.review(TRANSITION), checkBeforeSigning = {})

        signer.onSubmit = {}
        signer.outcome = { SubmitOutcome.Confirmed }
        val reopened = SignRequestProcessor(signer, store(leftBehind), FakeHistory(), FakeAnalytics().sign, scope)
        val record = reopened.find(SCOPE, TRANSITION)!!
        assertEquals(SignRecordState.SENT, record.state)
        assertEquals(SubmitResult.Confirmed(TX_ID, alreadyDone = false), reopened.resume(record))
        assertEquals(listOf(SIGNED_BYTES.toList() to false, SIGNED_BYTES.toList() to true), signer.submissions)
        assertEquals(1, signer.signedWith.size)
        assertEquals(SignRecordState.CONFIRMED, reopened.find(SCOPE, TRANSITION)!!.state)
        scope.cancel()
    }

    @Test
    fun `an unreadable file is an error, not an empty store`() {
        val files = temporaryFolder.newFolder()
        File(files, "datastore").mkdirs()
        File(files, "datastore/${DashPaySignConfig.PREFERENCES_NAME}.preferences_pb").writeBytes(byteArrayOf(-1, -1, 7))
        assertThrows(Exception::class.java) { runBlocking { store(files).find(SCOPE, "%064x".format(1)) } }
    }

    @Test
    fun `the identity that signs is kept per wallet and network and goes with a reset`() = runBlocking {
        val store = store()
        val other = SCOPE.copy(walletId = "0c")
        assertNull(store.activeSigner(SCOPE))
        store.setActiveSigner(SCOPE, OTHER_IDENTITY)
        assertEquals(OTHER_IDENTITY, store.activeSigner(SCOPE))
        assertNull(store.activeSigner(other))
        store.onWalletWiped()
        assertNull(store.activeSigner(SCOPE))
    }

    @Test
    fun `a payout is recognised by its address and amount, with or without the Core fee`() = runBlocking {
        val store = store()
        suspend fun isPaidBy(address: String, duffs: Long) =
            store.isAnyPaidBy(listOf(CoreOutput("yC", 5), CoreOutput(address, duffs)))
        assertFalse(isPaidBy("yA", 1_000))
        store.add(OwnWithdrawal("yA", 1_000, maxCoreFee = 190))
        store.add(OwnWithdrawal("yB", 7_000, maxCoreFee = 190))
        assertTrue(isPaidBy("yA", 1_000) && isPaidBy("yA", 810) && isPaidBy("yB", 6_810))
        assertFalse("another payment to the same address", isPaidBy("yA", 1_001) || isPaidBy("yA", 809))
        assertFalse("the amount of the other one", isPaidBy("yA", 7_000))
        assertFalse(store.isAnyPaidBy(emptyList()))
    }

    @Test
    fun `awaited top-ups are kept per payment until settled or the wallet is reset`() = runBlocking {
        val store = store()
        val credits = BigInteger.TWO.pow(64)
        store.await("a", OWNER, credits)
        store.await("b", OWNER, BigInteger.ONE)
        store.await("c", OTHER_IDENTITY, BigInteger.ONE)
        store.forget("b")
        assertTrue("the other payment is still on its way", store.isAnyAwaited(OWNER))
        store.settle(OWNER, credits - BigInteger.ONE)
        assertTrue(store.isAnyAwaited(OWNER))
        store.settle(OWNER, credits)
        assertFalse(store.isAnyAwaited(OWNER))
        assertTrue(store.isAnyAwaited(OTHER_IDENTITY))

        val now = System.currentTimeMillis()
        store.clock = { now + 25 * 60 * 60 * 1000 }
        assertFalse("after a day it does not arrive any more", store.isAnyAwaited(OTHER_IDENTITY))
        store.clock = { now }
        store.onWalletWiped()
        assertFalse(store.isAnyAwaited(OTHER_IDENTITY))
    }

    @Test
    fun `a request holds its identity's keys back while its result is unknown, for an hour at most`() = runBlocking {
        val store = store()
        var isBusy = false
        val processor = mockk<SignRequestProcessor> { every { this@mockk.isBusy } answers { isBusy } }
        var now = 10_000_000L
        val connections = connections()
        val requests = SignedAppRequests(store, connections) { processor }.also { it.clock = { now } }
        SignRecordState.entries.filter { it != SignRecordState.SENT }
            .forEachIndexed { id, state -> store.addIfAbsent(record(id, state, at = now)) }
        assertFalse(requests.isAnyOnItsWay(OWNER))
        isBusy = true
        assertTrue("before anything is stored", requests.isAnyOnItsWay(OWNER))
        isBusy = false
        store.addIfAbsent(record(99, SignRecordState.SENT, at = now))
        assertTrue(requests.isAnyOnItsWay(OWNER))
        assertFalse(requests.isAnyOnItsWay(OTHER_IDENTITY))
        now += 60 * 60 * 1000
        assertFalse(requests.isAnyOnItsWay(OWNER))

        fun grant(state: String) = JSONObject().put("id", state).put("scope", "main::wallet:$OWNER")
            .put("state", state).put("updatedAt", now)
        listOf("prepared", "confirmed", "active", "disabled").forEach { connections.saveGrant(grant(it)) }
        assertFalse(requests.isAnyOnItsWay(OWNER))
        connections.saveGrant(grant("pending"))
        assertTrue("an approved connection", requests.isAnyOnItsWay(OWNER))
        assertFalse(requests.isAnyOnItsWay(OTHER_IDENTITY))
        now += 60 * 60 * 1000
        assertFalse(requests.isAnyOnItsWay(OWNER))
    }

    @Test
    fun `only requests without an outcome count as pending`() = runBlocking {
        val store = store()
        SignRecordState.entries.forEachIndexed { id, state -> store.addIfAbsent(record(id, state, at = id.toLong())) }
        assertEquals(listOf(SignRecordState.SENT.ordinal.toLong()), store.pendingSince())
    }

    @Test
    fun `nothing about the request shows when a record is printed`() {
        assertEquals("SignRecord(state=SENT)", record(1, SignRecordState.SENT).toString())
    }
}
