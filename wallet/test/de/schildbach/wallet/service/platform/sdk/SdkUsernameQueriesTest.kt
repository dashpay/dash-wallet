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

import de.schildbach.wallet.livedata.Status
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Host-JVM tests for the DPNS read facade: the SDK-JSON → [DpnsName]
 * mapping and the facade's known / absent / unknown answers. The facade has
 * no flag and no legacy route.
 * No native calls — the native query surface is faked via [SdkDpnsSource].
 *
 * Fixture JSON mirrors the shapes produced by the SDK's FFI layer
 * (`rs-sdk-ffi/src/dpns/queries/{resolve,search,availability}.rs`):
 * - resolve:  `{"identityId": "<base58>"}`; an unregistered name = error
 *   `InternalError("Name '<x>' not found")`, a failure = `InternalError(
 *   "Failed to resolve DPNS name: …")`
 * - usernames: an identity without names = `[]`, never an error
 * - search:   `[{"label","normalizedLabel","fullName","ownerId",
 *   "recordsIdentityId"?}, …]`
 */
class SdkUsernameQueriesTest {

    // Known testnet ids (also used by the SDK's own instrumented tests).
    private val identityId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val otherIdentityId = Identifier.from(ByteArray(32) { 2 }).toString()

    // SDK failures whose message says "not found" without the name being proven absent.
    private val notFoundFailures = listOf(
        DashSdkError.InternalError("Failed to resolve DPNS name: DPNS contract not found"),
        DashSdkError.InternalError("Failed to resolve DPNS name: HTTP 404 Not Found"),
        DashSdkError.NotFound("quorum public key not found"),
        DashSdkError.NotFound("Name 'b0b' not found")
    )

    // ── SdkDpnsMapping: resolve ───────────────────────────────────────────

    @Test
    fun resolveJson_mapsToName() {
        val name = SdkDpnsMapping.nameFromResolveJson(
            """{"identityId":"$identityId"}""",
            label = "Alice",
            normalizedLabel = "al1ce"
        )

        assertEquals(DpnsName("Alice", "al1ce", Identifier.from(identityId)), name)
    }

    @Test
    fun resolveJson_malformed_returnsNull() {
        // missing identityId
        assertNull(SdkDpnsMapping.nameFromResolveJson("""{"foo":"bar"}""", "a", "a"))
        // identityId not a string
        assertNull(SdkDpnsMapping.nameFromResolveJson("""{"identityId":7}""", "a", "a"))
        // not an object
        assertNull(SdkDpnsMapping.nameFromResolveJson("""["x"]""", "a", "a"))
        // not JSON at all
        assertNull(SdkDpnsMapping.nameFromResolveJson("garbage{", "a", "a"))
    }

    // ── SdkDpnsMapping: search ────────────────────────────────────────────

    @Test
    fun searchJson_mapsEntries() {
        val json = """
            [
              {"label":"bob","normalizedLabel":"b0b","fullName":"bob.dash",
               "ownerId":"$identityId","recordsIdentityId":"$otherIdentityId"},
              {"label":"bobby","normalizedLabel":"b0bby","fullName":"bobby.dash",
               "ownerId":"$identityId"}
            ]
        """.trimIndent()

        val names = SdkDpnsMapping.namesFromSearchJson(json)

        assertEquals(
            listOf(
                // The identity a name stands for is the one it records, never merely its owner…
                DpnsName("bob", "b0b", Identifier.from(otherIdentityId)),
                // …and the owner only when it records none.
                DpnsName("bobby", "b0bby", Identifier.from(identityId))
            ),
            names
        )
    }

    @Test
    fun searchJson_oneEntryThatCannotBeRead_makesThePayloadUnknown() {
        val good = """{"label":"bob","normalizedLabel":"b0b","ownerId":"$identityId"}"""
        val unreadable = listOf(
            "\"not-an-object\"",
            """{"normalizedLabel":"missing-label","ownerId":"$identityId"}""",
            """{"label":"","normalizedLabel":"b0b","ownerId":"$identityId"}""",
            """{"label":"bob","normalizedLabel":"b0b"}""",
            """{"label":"bob","normalizedLabel":"b0b","ownerId":"not-an-identity-id"}""",
            """{"label":"bob","normalizedLabel":"b0b","ownerId":"$identityId","recordsIdentityId":"x"}""",
            """{"label":"bob","normalizedLabel":"b0b","ownerId":"$identityId","recordsIdentityId":7}"""
        )

        // Leaving the entry out would return a shorter list, and that entry may be the name the
        // caller asked about: a registered name would then read as "no match".
        for (entry in unreadable) {
            assertNull(entry, SdkDpnsMapping.namesFromSearchJson("[$entry]"))
            assertNull(entry, SdkDpnsMapping.namesFromSearchJson("[$good,$entry]"))
        }
        // A records identity that is absent or null falls back to the owner; it is not malformed.
        val nullRecord = """{"label":"bob","normalizedLabel":"b0b","ownerId":"$identityId","recordsIdentityId":null}"""
        assertEquals(
            listOf(DpnsName("bob", "b0b", Identifier.from(identityId))),
            SdkDpnsMapping.namesFromSearchJson("[$nullRecord]")
        )
    }

    @Test
    fun aReadWithAnUnreadableEntry_isUnknownAtEveryCaller_neverAShorterList() = runBlocking {
        val good = """{"label":"bob","normalizedLabel":"b0b","ownerId":"$identityId"}"""
        val answer = """[$good,{"normalizedLabel":"missing-label","ownerId":"$identityId"}]"""

        assertNull(queries(FakeSource(searchResult = { answer })).searchNamesOrNull("bob", false, 100))
        assertNull(queries(FakeSource(usernamesResult = { answer })).namesOfIdentityOrNull(identityId))
        assertNull(
            queries(FakeSource(usernamesResult = { answer }))
                .namesOfIdentitiesOrNull(listOf(Identifier.from(identityId)))
        )
        // A resolve answer whose identity is not an identity id is unknown too.
        assertNull(queries(FakeSource(resolveResult = { """{"identityId":"x"}""" })).getUsernameOrNull("bob"))
    }

    @Test
    fun searchJson_nonArray_returnsNull() {
        assertNull(SdkDpnsMapping.namesFromSearchJson("""{"label":"x"}"""))
        assertNull(SdkDpnsMapping.namesFromSearchJson("garbage{"))
    }

    @Test
    fun searchJson_emptyArray_returnsEmptyList() {
        val names = SdkDpnsMapping.namesFromSearchJson("[]")
        assertNotNull(names)
        assertTrue(names!!.isEmpty())
    }

    // ── SdkDpnsMapping: not-found classification ──────────────────────────

    @Test
    fun isUnregisteredName_onlyTheFfisProvenAbsenceOfTheQueriedName() {
        // rs-sdk-ffi resolve.rs for Ok(None): the name is proven unregistered.
        assertTrue(
            SdkDpnsMapping.isUnregisteredName(DashSdkError.InternalError("Name 'a11ce' not found"), "a11ce")
        )
        // Failures whose words say "not found" are failures, not an absent name.
        assertFalse(
            SdkDpnsMapping.isUnregisteredName(
                DashSdkError.InternalError("Failed to resolve DPNS name: DPNS contract not found"),
                "a11ce"
            )
        )
        assertFalse(
            SdkDpnsMapping.isUnregisteredName(
                DashSdkError.InternalError("Failed to resolve DPNS name: HTTP 404 Not Found"),
                "a11ce"
            )
        )
        // The SDK's NotFound code is assigned by substring and to missing dependencies.
        assertFalse(SdkDpnsMapping.isUnregisteredName(DashSdkError.NotFound("Name 'a11ce' not found"), "a11ce"))
        // Another name's absence is not this one's.
        assertFalse(
            SdkDpnsMapping.isUnregisteredName(DashSdkError.InternalError("Name 'b0b' not found"), "a11ce")
        )
        assertFalse(SdkDpnsMapping.isUnregisteredName(DashSdkError.NetworkError("connection reset"), "a11ce"))
        assertFalse(SdkDpnsMapping.isUnregisteredName(IllegalStateException("Name 'a11ce' not found"), "a11ce"))
    }

    // ── Facade orchestration ──────────────────────────────────────────────

    private class FakeSource(
        var resolveResult: () -> String? = { null },
        var searchResult: () -> String? = { null },
        var usernamesResult: (String) -> String? = { null }
    ) : SdkDpnsSource {
        var resolvedName: String? = null
        var searchedPrefix: String? = null
        var searchedLimit: Int? = null
        var usernamesIds = mutableListOf<String>()
        var usernamesLimit: Int? = null
        var calls = 0

        override suspend fun resolve(name: String): String? {
            calls++
            resolvedName = name
            return resolveResult()
        }

        override suspend fun search(prefix: String, limit: Int): String? {
            calls++
            searchedPrefix = prefix
            searchedLimit = limit
            return searchResult()
        }

        override suspend fun usernames(identityId: String, limit: Int): String? {
            calls++
            usernamesIds.add(identityId)
            usernamesLimit = limit
            return usernamesResult(identityId)
        }
    }

    @Test
    fun recoveryRequiresACompleteAnswer() {
        val id = Identifier.from(identityId)
        val row = """{"normalizedLabel":"a11ce","recordsIdentityId":"$identityId","ownerId":"$otherIdentityId"}"""
        fun recover(json: String?) = runBlocking {
            queries(FakeSource(usernamesResult = { json })).recoveryLabels(id)
        }
        assertEquals(listOf("a11ce"), recover("[$row]"))
        assertTrue(recover("[]").isEmpty())
        for (answer in listOf(null, "[{}]", "[$row,{}]", "[${row.replace(identityId, otherIdentityId)}]",
            List(100) { row }.joinToString(",", "[", "]"))) {
            assertThrows(IllegalStateException::class.java) { recover(answer) }
        }
    }

    private fun queries(
        source: SdkDpnsSource,
        timeoutMs: Long = SDK_DPNS_READ_TIMEOUT_MS
    ) = SdkUsernameQueries(source, timeoutMs)

    /** A node that never answers: every call suspends until the bound abandons it. */
    private class HangingSource : SdkDpnsSource {
        override suspend fun resolve(name: String): String? = awaitCancellation()
        override suspend fun search(prefix: String, limit: Int): String? = awaitCancellation()
        override suspend fun usernames(identityId: String, limit: Int): String? = awaitCancellation()
    }

    @Test
    fun everyRead_thatRunsPastItsBound_isUnknown_notAbsent() {
        val queries = queries(HangingSource(), timeoutMs = 50)
        val id = Identifier.from(identityId)

        // Null, never Resource.success(null) (unregistered) or an empty list (no names).
        assertNull(queries.getUsernameOrNull("alice"))
        assertNull(runBlocking { queries.searchNamesOrNull("ali", false, 100) })
        assertNull(runBlocking { queries.searchNamesOrNull("alice", true, 100) })
        assertNull(runBlocking { queries.namesOfIdentityOrNull(identityId) })
        assertNull(runBlocking { queries.namesOfIdentitiesOrNull(listOf(id)) })
        assertThrows(IllegalStateException::class.java) { runBlocking { queries.recoveryLabels(id) } }
    }

    @Test
    fun theDefaultBound_isTheNoFallbackOne() {
        // With no legacy read behind these, the routing bound would cut the SDK's own failover short.
        assertEquals(SDK_IDENTITY_READ_TIMEOUT_MS, SDK_DPNS_READ_TIMEOUT_MS)
        assertTrue(SDK_DPNS_READ_TIMEOUT_MS > SDK_PLATFORM_QUERY_TIMEOUT_MS)
    }

    @Test
    fun getUsername_resolved_returnsSuccessWithName() {
        val source = FakeSource(resolveResult = { """{"identityId":"$identityId"}""" })
        val queries = queries(source)

        val resource = queries.getUsernameOrNull("Alice")

        assertNotNull(resource)
        assertEquals(Status.SUCCESS, resource!!.status)
        assertEquals(DpnsName("Alice", "a11ce", Identifier.from(identityId)), resource.data)
        // The SDK is queried with the normalized label (dashj parity):
        // DpnsNames.normalizeLabel maps o→0 and i/l→1 after lowercasing.
        assertEquals("a11ce", source.resolvedName)
    }

    @Test
    fun getUsername_notFound_returnsSuccessNull_likeDashj() {
        val source = FakeSource(
            // The SDK is queried with the normalized name, and answers with it.
            resolveResult = { throw DashSdkError.InternalError("Name 'a11ce' not found") }
        )
        val queries = queries(source)

        val resource = queries.getUsernameOrNull("alice")

        assertNotNull(resource)
        assertEquals(Status.SUCCESS, resource!!.status)
        assertNull(resource.data)
    }

    @Test
    fun getUsername_sdkFailure_returnsNull_asUnknown() {
        val source = FakeSource(resolveResult = { throw DashSdkError.NetworkError("no quorum") })
        assertNull(queries(source).getUsernameOrNull("alice"))

        val malformed = FakeSource(resolveResult = { "garbage{" })
        assertNull(queries(malformed).getUsernameOrNull("alice"))
    }

    @Test
    fun getUsername_failureSayingNotFound_returnsNull_asUnknown() {
        notFoundFailures.forEach { failure ->
            val source = FakeSource(resolveResult = { throw failure })
            assertNull(failure.message, queries(source).getUsernameOrNull("alice"))
        }
    }

    @Test
    fun search_prefix_mapsResults_andNormalizesInputs() = runBlocking {
        val source = FakeSource(
            searchResult = {
                """[{"label":"bob","normalizedLabel":"b0b","fullName":"bob.dash",
                     "ownerId":"$identityId","recordsIdentityId":"$identityId"}]"""
            }
        )
        val queries = queries(source)

        val names = queries.searchNamesOrNull("B0b", onlyExactUsername = false, limit = -1)

        assertNotNull(names)
        assertEquals(1, names!!.size)
        assertEquals("b0b", names[0].normalizedLabel)
        assertEquals("b0b", source.searchedPrefix)
        // dashj's "-1 = default" becomes the SDK's "0 = default".
        assertEquals(0, source.searchedLimit)
    }

    @Test
    fun search_prefix_positiveLimitPassedThrough() = runBlocking {
        val source = FakeSource(searchResult = { "[]" })
        val queries = queries(source)

        val names = queries.searchNamesOrNull("bob", onlyExactUsername = false, limit = 3)

        assertNotNull(names)
        assertTrue(names!!.isEmpty())
        assertEquals(3, source.searchedLimit)
    }

    @Test
    fun search_exact_usesResolve_withDashjSemantics() = runBlocking {
        val source = FakeSource(resolveResult = { """{"identityId":"$identityId"}""" })
        val queries = queries(source)

        val names = queries.searchNamesOrNull("b0b", onlyExactUsername = true, limit = -1)

        assertNotNull(names)
        assertEquals(1, names!!.size)
        // Exact mode mirrors names.get: label = query text, normalized derived.
        assertEquals("b0b", names[0].label)
        assertEquals("b0b", names[0].normalizedLabel)
        assertEquals("b0b", source.resolvedName)
    }

    @Test
    fun search_exact_notFound_returnsEmptyList_likeDashj() = runBlocking {
        val source = FakeSource(
            resolveResult = { throw DashSdkError.InternalError("Name 'b0b' not found") }
        )

        val names = queries(source).searchNamesOrNull("b0b", onlyExactUsername = true, limit = -1)

        assertNotNull(names)
        assertTrue(names!!.isEmpty())
    }

    @Test
    fun search_exact_failureSayingNotFound_returnsNull_asUnknown() = runBlocking {
        // An empty list would read as "nobody holds the name": a contact's link would then pay
        // its address. The failure remains unknown and the caller must stop the payment.
        notFoundFailures.forEach { failure ->
            val source = FakeSource(resolveResult = { throw failure })
            assertNull(
                failure.message,
                queries(source).searchNamesOrNull("b0b", onlyExactUsername = true, limit = -1)
            )
        }
    }

    @Test
    fun search_sdkFailure_returnsNull_asUnknown() = runBlocking {
        val failing = FakeSource(searchResult = { throw DashSdkError.Timeout("dapi timeout") })
        assertNull(queries(failing).searchNamesOrNull("bob", false, 100))

        val malformed = FakeSource(searchResult = { """{"not":"an array"}""" })
        assertNull(queries(malformed).searchNamesOrNull("bob", false, 100))
    }

    // ── Phase 3e: names of an identity (names.getByOwnerId parity) ────────

    @Test
    fun byOwner_mapsUsernamesPayload_andPassesExplicitLimit() = runBlocking {
        val source = FakeSource(
            usernamesResult = {
                """[{"label":"bob","normalizedLabel":"b0b","fullName":"bob.dash",
                     "ownerId":"$identityId","recordsIdentityId":"$identityId"}]"""
            }
        )

        val names = queries(source).namesOfIdentityOrNull(identityId)

        assertNotNull(names)
        assertEquals(1, names!!.size)
        assertEquals("bob", names[0].label)
        assertEquals(Identifier.from(identityId), names[0].identityId)
        assertEquals(listOf(identityId), source.usernamesIds)
        // dashj queries run with the 100-document DAPI cap, not the FFI's
        // default of 10.
        assertEquals(100, source.usernamesLimit)
    }

    @Test
    fun byOwner_noNames_returnsEmptyList_likeDashj() = runBlocking {
        val noNames = FakeSource(usernamesResult = { "[]" })
        val names = queries(noNames).namesOfIdentityOrNull(identityId)
        assertNotNull(names)
        assertTrue(names!!.isEmpty())
    }

    @Test
    fun aCallThatCompletesWithNoPayload_isUnknown_neverAnAbsence() = runBlocking {
        // The SDK reports an unregistered name with a "not found" error and an identity without
        // names with []. Neither is ever "no payload", so that is not a proved absence.
        val noPayload = FakeSource(resolveResult = { null }, usernamesResult = { null })

        assertNull(queries(noPayload).getUsernameOrNull("alice"))
        assertNull(queries(noPayload).searchNamesOrNull("alice", onlyExactUsername = true, limit = -1))
        assertNull(queries(noPayload).namesOfIdentityOrNull(identityId))
        assertNull(queries(noPayload).namesOfIdentitiesOrNull(listOf(Identifier.from(identityId))))
    }

    @Test
    fun anIdentitysNames_areOnlyTheNamesThatRecordIt() = runBlocking {
        // "moved" is owned by the asked identity but records another one: it is that other
        // identity's name. "kept" records the asked identity, whoever owns the document.
        val answer = """
            [{"label":"mine","normalizedLabel":"m1ne","ownerId":"$identityId"},
             {"label":"kept","normalizedLabel":"kept","ownerId":"$otherIdentityId","recordsIdentityId":"$identityId"},
             {"label":"moved","normalizedLabel":"m0ved","ownerId":"$identityId","recordsIdentityId":"$otherIdentityId"}]
        """.trimIndent()
        val source = FakeSource(usernamesResult = { answer })

        val byOwner = queries(source).namesOfIdentityOrNull(identityId)!!
        assertEquals(listOf("mine", "kept"), byOwner.map { it.label })

        val batch = queries(source).namesOfIdentitiesOrNull(listOf(Identifier.from(identityId)))!!
        assertEquals(listOf("mine", "kept"), batch.map { it.label })
    }

    @Test
    fun byOwner_sdkFailure_returnsNull_asUnknown() = runBlocking {
        val failing = FakeSource(usernamesResult = { throw DashSdkError.NetworkError("no quorum") })
        assertNull(queries(failing).namesOfIdentityOrNull(identityId))

        val malformed = FakeSource(usernamesResult = { """{"not":"an array"}""" })
        assertNull(queries(malformed).namesOfIdentityOrNull(identityId))
    }

    @Test
    fun byOwner_failureSayingNotFound_returnsNull_asUnknown() = runBlocking {
        // The FFI reports "no names" as [], never as an error.
        (notFoundFailures + DashSdkError.InternalError("Identity not found")).forEach { failure ->
            val source = FakeSource(usernamesResult = { throw failure })
            assertNull(failure.message, queries(source).namesOfIdentityOrNull(identityId))
        }
    }

    // ── Phase 3e: names for id list (names.getList parity) ──────────────────

    @Test
    fun forIdentities_queriesEachId_andAggregatesInOrder() = runBlocking {
        val source = FakeSource(
            usernamesResult = { id ->
                when (id) {
                    identityId ->
                        """[{"label":"alice","normalizedLabel":"a11ce","fullName":"alice.dash",
                             "ownerId":"$identityId"}]"""
                    otherIdentityId ->
                        """[{"label":"bob","normalizedLabel":"b0b","fullName":"bob.dash",
                             "ownerId":"$otherIdentityId"}]"""
                    else -> "[]"
                }
            }
        )

        val ids = listOf(Identifier.from(identityId), Identifier.from(otherIdentityId))
        val names = queries(source).namesOfIdentitiesOrNull(ids)

        assertNotNull(names)
        assertEquals(2, names!!.size)
        assertEquals("a11ce", names[0].normalizedLabel)
        assertEquals("b0b", names[1].normalizedLabel)
        assertEquals(listOf(identityId, otherIdentityId), source.usernamesIds)
    }

    @Test
    fun forIdentities_idWithoutNames_contributesNothing() = runBlocking {
        val source = FakeSource(
            usernamesResult = { id ->
                if (id == identityId) {
                    """[{"label":"alice","normalizedLabel":"a11ce","fullName":"alice.dash",
                         "ownerId":"$identityId"}]"""
                } else {
                    "[]"
                }
            }
        )

        val ids = listOf(Identifier.from(identityId), Identifier.from(otherIdentityId))
        val names = queries(source).namesOfIdentitiesOrNull(ids)

        assertNotNull(names)
        assertEquals(1, names!!.size)
        assertEquals("alice", names[0].label)
    }

    @Test
    fun forIdentities_anyIdFailing_failsWholeBatch_asUnknown() = runBlocking {
        // Partial results would read as deleted usernames downstream, so one
        // bad id must invalidate the whole SDK batch.
        val failing = FakeSource(
            usernamesResult = { id ->
                if (id == identityId) "[]" else throw DashSdkError.Timeout("dapi timeout")
            }
        )
        val ids = listOf(Identifier.from(identityId), Identifier.from(otherIdentityId))
        assertNull(queries(failing).namesOfIdentitiesOrNull(ids))

        val malformed = FakeSource(
            usernamesResult = { id -> if (id == identityId) "[]" else """{"not":"an array"}""" }
        )
        assertNull(queries(malformed).namesOfIdentitiesOrNull(ids))

        val saysNotFound = FakeSource(
            usernamesResult = { id ->
                if (id == identityId) "[]" else throw DashSdkError.InternalError("Identity not found")
            }
        )
        assertNull(queries(saysNotFound).namesOfIdentitiesOrNull(ids))
    }

    @Test
    fun forIdentities_emptyInput_returnsEmpty_withoutSdkCalls() = runBlocking {
        val source = FakeSource()
        val names = queries(source).namesOfIdentitiesOrNull(emptyList())
        assertNotNull(names)
        assertTrue(names!!.isEmpty())
        assertEquals(0, source.calls)
    }
}
