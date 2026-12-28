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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the profile reads: the SDK-JSON → [PlatformProfile] mapping, the row the
 * wallet stores from it, and what each read answers when the SDK cannot. No native calls: the
 * native query surface is faked via [SdkProfileSource].
 *
 * Fixture JSON mirrors the shape produced by the SDK's FFI layer
 * (`rs-sdk-ffi/src/document/queries/search.rs`): each document is dpp `to_object()` output,
 * `$id`/`$ownerId` base58, `$createdAt`/`$updatedAt` millis, profile properties at the root with
 * byte fields (`avatarHash`/`avatarFingerprint`) base64-encoded. The FFI wraps the array as
 * `{"documents":[…],"total_count":N}`; the JNI docs promise a bare array. Both shapes are
 * accepted.
 */
class SdkProfileQueriesTest {

    private val identityId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val otherIdentityId = Identifier.from(ByteArray(32) { 2 }).toString()

    // 32-byte avatar hash / fingerprint as base64 (what dpp to_object emits).
    private val avatarHashBase64 = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val fingerprintBase64 = java.util.Base64.getEncoder().encodeToString(ByteArray(8) { 9 })

    private fun profileJson(
        ownerId: String = identityId,
        displayName: String? = "Alice",
        withAvatarBytes: Boolean = true
    ): String {
        val avatar = if (withAvatarBytes) {
            ""","avatarHash":"$avatarHashBase64","avatarFingerprint":"$fingerprintBase64""""
        } else {
            ""
        }
        val display = displayName?.let { ""","displayName":"$it"""" } ?: ""
        return """
            {"${'$'}id":"$otherIdentityId","${'$'}ownerId":"$ownerId","${'$'}revision":2,
             "${'$'}createdAt":1700000000000,"${'$'}updatedAt":1700000001000
             $display,"publicMessage":"hi","avatarUrl":"https://x/y.png"$avatar}
        """.trimIndent()
    }

    // ── SdkProfileMapping: where clauses ─────────────────────────────────

    @Test
    fun whereClauses_nameTheOwner() {
        val ids = listOf(Identifier.from(identityId), Identifier.from(otherIdentityId))
        assertEquals(
            """[{"field":"${'$'}ownerId","operator":"in","value":["$identityId","$otherIdentityId"]}]""",
            SdkProfileMapping.whereOwnerIdIn(ids)
        )
        assertEquals(
            """[{"field":"${'$'}ownerId","operator":"=","value":"$identityId"}]""",
            SdkProfileMapping.whereOwnerIdEquals(Identifier.from(identityId))
        )
        assertEquals(
            """[{"field":"${'$'}ownerId","ascending":true}]""",
            SdkProfileMapping.ORDER_BY_OWNER_ID
        )
    }

    // ── SdkProfileMapping: profile mapping ───────────────────────────────

    @Test
    fun profileJson_bareArray_mapsEveryField_andTheStoredRow() {
        val profiles = SdkProfileMapping.profilesFromJson("[${profileJson()}]")

        assertNotNull(profiles)
        assertEquals(1, profiles!!.size)

        val profile = profiles[0]
        assertEquals(Identifier.from(identityId), profile.ownerId)
        assertEquals("Alice", profile.displayName)
        assertEquals("hi", profile.publicMessage)
        assertEquals("https://x/y.png", profile.avatarUrl)
        assertArrayEquals(ByteArray(32) { 7 }, profile.avatarHash)
        assertArrayEquals(ByteArray(8) { 9 }, profile.avatarFingerprint)
        assertEquals(1700000000000L, profile.createdAt)
        assertEquals(1700000001000L, profile.updatedAt)

        // The row every caller stores:
        val row = profile.toDashPayProfile("alice")
        assertEquals(identityId, row.userId)
        assertEquals("alice", row.username)
        assertEquals("Alice", row.displayName)
        assertEquals("hi", row.publicMessage)
        assertEquals("https://x/y.png", row.avatarUrl)
        assertArrayEquals(ByteArray(32) { 7 }, row.avatarHash)
        assertArrayEquals(ByteArray(8) { 9 }, row.avatarFingerprint)
        assertEquals(1700000000000L, row.createdAt)
        assertEquals(1700000001000L, row.updatedAt)
    }

    @Test
    fun profileJson_wrappedObject_isAccepted() {
        val json = """{"documents":[${profileJson()}],"total_count":1}"""

        val profiles = SdkProfileMapping.profilesFromJson(json)

        assertNotNull(profiles)
        assertEquals(1, profiles!!.size)
        assertEquals(Identifier.from(identityId), profiles[0].ownerId)
    }

    @Test
    fun profileJson_minimalFields_mapsToABlankProfile() {
        // A profile that sets nothing: empty texts, no digests, no times.
        val json = """[{"${'$'}ownerId":"$identityId"}]"""

        val profiles = SdkProfileMapping.profilesFromJson(json)!!
        assertEquals(1, profiles.size)

        val row = profiles[0].toDashPayProfile("alice")
        assertEquals("", row.displayName)
        assertEquals("", row.publicMessage)
        assertEquals("", row.avatarUrl)
        assertNull(row.avatarHash)
        assertNull(row.avatarFingerprint)
        assertEquals(0L, row.createdAt)
        assertEquals(0L, row.updatedAt)
    }

    @Test
    fun profileJson_dataNestedProperties_areRead() {
        val json = """
            [{"${'$'}ownerId":"$identityId",
              "data":{"displayName":"Nested","publicMessage":"m","avatarUrl":"u",
                      "avatarHash":"$avatarHashBase64"}}]
        """.trimIndent()

        val profile = SdkProfileMapping.profilesFromJson(json)!![0]

        assertEquals("Nested", profile.displayName)
        assertEquals("m", profile.publicMessage)
        assertEquals("u", profile.avatarUrl)
        assertArrayEquals(ByteArray(32) { 7 }, profile.avatarHash)
        assertNull(profile.avatarFingerprint)
    }

    @Test
    fun profileJson_anEntryThatCannotBeRead_makesTheWholeAnswerUnknown() {
        // Skipped, such an entry would read as "no profile" for whichever identity it is the
        // profile of, and a blank row would replace the profile that identity has.
        val unreadable = listOf(
            """{"displayName":"no-owner"}""",
            """{"${'$'}ownerId":"###bad###","displayName":"bad-owner"}""",
            """{"${'$'}ownerId":42}""",
            """"not-an-object""""
        )
        for (entry in unreadable) {
            assertNull(entry, SdkProfileMapping.profilesFromJson("[${profileJson()},$entry]"))
            assertNull(entry, SdkProfileMapping.profilesFromJson("[$entry]"))
        }
    }

    @Test
    fun profileJson_malformed_isUnknown() {
        assertNull(SdkProfileMapping.profilesFromJson("garbage{"))
        assertNull(SdkProfileMapping.profilesFromJson(""""a string""""))
        assertNull(SdkProfileMapping.profilesFromJson("""{"total_count":0}"""))
        assertNull(SdkProfileMapping.profilesFromJson("""{"documents":{"a":1}}"""))
    }

    @Test
    fun profileJson_anAvatarDigestThatIsNotBase64_isUnknown_notAProfileWithoutOne() {
        // Stored as "no digest", the unreadable one would drop a digest the profile has.
        for (field in listOf("avatarHash", "avatarFingerprint")) {
            val json = """[${profileJson(ownerId = otherIdentityId)},
                {"${'$'}ownerId":"$identityId","displayName":"Alice","$field":"###not base64###"}]"""

            assertNull("an unreadable $field", SdkProfileMapping.profilesFromJson(json))
        }
    }

    @Test
    fun profileJson_aFieldThatIsSetButNotOfItsType_isUnknown_notUnset() {
        // Read as unset, it would store a profile poorer than the one the identity has.
        val wrongTypes = listOf(
            """"displayName":42""",
            """"publicMessage":["hi"]""",
            """"avatarUrl":{"u":"x"}""",
            """"avatarHash":[7,7,7]""",
            """"avatarHash":7""",
            """"avatarFingerprint":true""",
            """"avatarFingerprint":{"b":"x"}""",
            """"${'$'}createdAt":"yesterday"""",
            """"${'$'}updatedAt":[1700000001000]""",
            """"data":{"avatarHash":[7]}"""
        )
        for (field in wrongTypes) {
            assertNull(field, SdkProfileMapping.profilesFromJson("""[{"${'$'}ownerId":"$identityId",$field}]"""))
        }
    }

    @Test
    fun profileJson_aFieldThatIsJsonNull_isUnset() {
        val json = """[{"${'$'}ownerId":"$identityId","displayName":null,"avatarHash":null,
            "avatarFingerprint":null,"${'$'}createdAt":null,"${'$'}updatedAt":null}]"""

        val profile = SdkProfileMapping.profilesFromJson(json)!![0]

        assertEquals("", profile.displayName)
        assertNull(profile.avatarHash)
        assertNull(profile.avatarFingerprint)
        assertEquals(0L, profile.createdAt)
        assertEquals(0L, profile.updatedAt)
    }

    @Test
    fun profileJson_anAvatarDigestWithoutPadding_isRead() {
        val unpadded = fingerprintBase64.trimEnd('=')
        assertFalse("the fixture needs padding to drop", unpadded == fingerprintBase64)
        val json = """[{"${'$'}ownerId":"$identityId","avatarFingerprint":"$unpadded"}]"""

        assertArrayEquals(ByteArray(8) { 9 }, SdkProfileMapping.profilesFromJson(json)!![0].avatarFingerprint)
    }

    @Test
    fun profileJson_emptyArray_isNoProfiles() {
        assertTrue(SdkProfileMapping.profilesFromJson("[]")!!.isEmpty())
        assertTrue(SdkProfileMapping.profilesFromJson("""{"documents":[],"total_count":0}""")!!.isEmpty())
    }

    @Test
    fun profilesAreEqual_byContent_digestsIncluded() {
        val one = SdkProfileMapping.profilesFromJson("[${profileJson()}]")!![0]
        val same = SdkProfileMapping.profilesFromJson("[${profileJson()}]")!![0]
        val noDigests = SdkProfileMapping.profilesFromJson("[${profileJson(withAvatarBytes = false)}]")!![0]

        assertEquals(one, same)
        assertEquals(one.hashCode(), same.hashCode())
        assertFalse(one == noDigests)
    }

    // ── The reads ────────────────────────────────────────────────────────

    private class FakeSource(
        var result: (whereJson: String) -> String? = { null }
    ) : SdkProfileSource {
        var calls = 0
        val whereJsons = mutableListOf<String>()
        val orderByJsons = mutableListOf<String?>()
        val limits = mutableListOf<Int>()

        override suspend fun searchProfiles(whereJson: String, orderByJson: String?, limit: Int): String? {
            calls++
            whereJsons.add(whereJson)
            orderByJsons.add(orderByJson)
            limits.add(limit)
            return result(whereJson)
        }
    }

    private fun queries(source: FakeSource) = SdkProfileQueries(source)

    @Test
    fun oneProfile_found_isPresent_andAskedForByOwner() = runBlocking {
        val source = FakeSource(result = { "[${profileJson()}]" })

        val result = queries(source).profileOfIdentityOrNull(identityId)

        assertNotNull(result)
        assertTrue(result!!.isPresent)
        assertEquals(Identifier.from(identityId), result.get().ownerId)
        assertEquals(
            """[{"field":"${'$'}ownerId","operator":"=","value":"$identityId"}]""",
            source.whereJsons.single()
        )
        assertNull(source.orderByJsons.single())
        assertEquals(1, source.limits.single())
    }

    @Test
    fun oneProfile_none_isADefiniteEmpty() = runBlocking {
        for (noDocuments in listOf("[]", """{"documents":[],"total_count":0}""")) {
            val result = queries(FakeSource(result = { noDocuments })).profileOfIdentityOrNull(identityId)
            assertNotNull(result)
            assertFalse(result!!.isPresent)
        }
    }

    @Test
    fun oneProfile_noPayloadAtAll_isUnknown_notNoProfile() = runBlocking {
        // The SDK reports "no profile" as a payload with no documents.
        assertNull(queries(FakeSource(result = { null })).profileOfIdentityOrNull(identityId))
    }

    @Test
    fun oneProfile_anAnswerWithAnotherIdentitysProfile_isUnknown_notNoProfile() = runBlocking {
        // The answer broke the query's owner condition: it says nothing about this identity.
        val onlyAnother = FakeSource(result = { "[${profileJson(ownerId = otherIdentityId)}]" })
        assertNull(queries(onlyAnother).profileOfIdentityOrNull(identityId))

        val ownAndAnother = FakeSource(result = { "[${profileJson()},${profileJson(ownerId = otherIdentityId)}]" })
        assertNull(queries(ownAndAnother).profileOfIdentityOrNull(identityId))
    }

    @Test
    fun oneProfile_aFailedOrUnreadableAnswer_isUnknown() = runBlocking {
        val failing = FakeSource(result = { throw DashSdkError.NetworkError("no quorum") })
        assertNull(queries(failing).profileOfIdentityOrNull(identityId))

        val malformed = FakeSource(result = { "garbage{" })
        assertNull(queries(malformed).profileOfIdentityOrNull(identityId))

        // an id that is no identifier: nothing can be asked
        val source = FakeSource(result = { "[]" })
        assertNull(queries(source).profileOfIdentityOrNull("###bad###"))
        assertEquals(0, source.calls)
    }

    @Test
    fun aBatch_mapsTheProfiles_askedForByOwnerList() = runBlocking {
        val source = FakeSource(result = { "[${profileJson()}]" })
        val ids = listOf(Identifier.from(identityId), Identifier.from(otherIdentityId))

        val profiles = queries(source).profilesOfIdentitiesOrNull(ids)

        assertNotNull(profiles)
        assertEquals(listOf(Identifier.from(identityId)), profiles!!.map { it.ownerId })
        assertEquals(SdkProfileMapping.whereOwnerIdIn(ids), source.whereJsons.single())
        assertEquals(SdkProfileMapping.ORDER_BY_OWNER_ID, source.orderByJsons.single())
        assertEquals(2, source.limits.single())
    }

    @Test
    fun aBatch_withAProfileOfAnIdentityNotAskedAbout_isUnknownAsAWhole() = runBlocking {
        val stranger = Identifier.from(ByteArray(32) { 5 }).toString()
        val source = FakeSource(result = { "[${profileJson()},${profileJson(ownerId = stranger)}]" })

        assertNull(queries(source).profilesOfIdentitiesOrNull(listOf(Identifier.from(identityId))))
    }

    @Test
    fun aBatch_ofNoIdentities_isEmpty_withoutQuerying() = runBlocking {
        val source = FakeSource()

        val profiles = queries(source).profilesOfIdentitiesOrNull(emptyList())

        assertNotNull(profiles)
        assertTrue(profiles!!.isEmpty())
        assertEquals(0, source.calls)
    }

    @Test
    fun aBatch_isAskedInChunksOf100() = runBlocking {
        val ids = (0 until 150).map { i ->
            Identifier.from(ByteArray(32) { (i + 1).toByte() })
        }
        val source = FakeSource(result = { "[]" })

        val profiles = queries(source).profilesOfIdentitiesOrNull(ids)

        assertNotNull(profiles)
        assertEquals(2, source.calls)
        assertEquals(listOf(100, 50), source.limits)
        assertTrue(source.whereJsons[0].contains("\"${ids[0]}\""))
        assertTrue(source.whereJsons[1].contains("\"${ids[149]}\""))
        assertFalse(source.whereJsons[1].contains("\"${ids[0]}\""))
    }

    @Test
    fun aBatch_aChunkWithNoPayload_isUnknownAsAWhole() = runBlocking {
        // No payload is no answer for that chunk's identities, in either position.
        val ids = (0 until 150).map { i -> Identifier.from(ByteArray(32) { (i + 1).toByte() }) }
        for (silentCall in 0..1) {
            var call = 0
            val source = FakeSource(result = { if (call++ == silentCall) null else "[]" })

            assertNull("chunk $silentCall", queries(source).profilesOfIdentitiesOrNull(ids))
        }
    }

    @Test
    fun aBatch_aChunkWithNoDocuments_hasNoProfiles_andTheRestIsStillRead() = runBlocking {
        val ids = (0 until 150).map { i -> Identifier.from(ByteArray(32) { (i + 1).toByte() }) }
        var call = 0
        val source = FakeSource(result = { if (call++ == 0) "[]" else "[${profileJson(ownerId = ids[149].toString())}]" })

        val profiles = queries(source).profilesOfIdentitiesOrNull(ids)

        assertEquals(listOf(ids[149]), profiles!!.map { it.ownerId })
    }

    @Test
    fun theReads_takeTheSdkOnlyBudget_notTheSixSecondsOfAReadWithAFallback() = runBlocking {
        assertEquals(SDK_IDENTITY_READ_TIMEOUT_MS, SDK_PROFILE_READ_TIMEOUT_MS)
        assertTrue(SDK_PROFILE_READ_TIMEOUT_MS > SDK_PLATFORM_QUERY_TIMEOUT_MS)

        // An answer slower than the budget is unknown; one inside it is read.
        val slow = object : SdkProfileSource {
            override suspend fun searchProfiles(whereJson: String, orderByJson: String?, limit: Int): String? {
                delay(200)
                return "[${profileJson()}]"
            }
        }
        assertNull(SdkProfileQueries(slow, timeoutMs = 20).profileOfIdentityOrNull(identityId))
        assertNull(SdkProfileQueries(slow, timeoutMs = 20).profilesOfIdentitiesOrNull(listOf(Identifier.from(identityId))))
        assertTrue(SdkProfileQueries(slow, timeoutMs = 5_000).profileOfIdentityOrNull(identityId)!!.isPresent)
    }

    @Test
    fun aBatch_withOneChunkUnanswered_isUnknownAsAWhole() = runBlocking {
        // A partial list would read as "no profile" for the identities of the failed chunk.
        val ids = (0 until 150).map { i -> Identifier.from(ByteArray(32) { (i + 1).toByte() }) }
        var call = 0
        val secondFails = FakeSource(result = {
            if (call++ == 0) "[${profileJson(ownerId = ids[0].toString())}]" else throw DashSdkError.Timeout("dapi timeout")
        })
        assertNull(queries(secondFails).profilesOfIdentitiesOrNull(ids))

        val malformed = FakeSource(result = { """{"not":"documents"}""" })
        assertNull(queries(malformed).profilesOfIdentitiesOrNull(listOf(Identifier.from(identityId))))
    }

    @Test
    fun cancellation_isRethrown_notReadAsUnknown() {
        val cancelled = FakeSource(result = { throw CancellationException("cancelled") })

        assertThrows(CancellationException::class.java) {
            runBlocking { queries(cancelled).profileOfIdentityOrNull(identityId) }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { queries(cancelled).profilesOfIdentitiesOrNull(listOf(Identifier.from(identityId))) }
        }
    }
}
