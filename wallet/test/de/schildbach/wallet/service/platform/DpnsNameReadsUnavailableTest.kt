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

package de.schildbach.wallet.service.platform

import android.app.Application
import de.schildbach.wallet.livedata.Resource
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.service.platform.sdk.SdkDpnsMapping
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.dashpay.testPlatformRepo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.document.Document
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The DPNS name reads have no legacy route, so a read the Kotlin SDK could not answer has to stay
 * "unknown" at every call site. Taking it for "no such name" would let a registered name look
 * free, or an identity look nameless.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class DpnsNameReadsUnavailableTest {
    private val ownerId = Identifier.from(ByteArray(32) { 7 })
    private val queries = mockk<SdkUsernameQueries>()

    private fun nameDocument(label: String): Document = checkNotNull(
        SdkDpnsMapping.documentFromResolveJson(
            """{"identityId":"$ownerId"}""",
            label,
            DpnsNames.normalizeLabel(label),
            SdkDpnsMapping.minimalDpnsContract(Identifier.from(ByteArray(32) { 1 }))
        )
    )

    @Test
    fun `resolving a name the SDK could not read is an error, not an unregistered name`() {
        every { queries.getUsernameOrNull("alice") } returns null

        val result = testPlatformRepo(sdkUsernameQueries = queries).getUsername("alice")

        assertEquals(Status.ERROR, result.status)
        assertNull(result.data)
    }

    @Test
    fun `resolving passes the SDK's answer through, a proved absence included`() {
        val registered = Resource.success(nameDocument("alice"))
        val unregistered = Resource.success<Document>(null)
        every { queries.getUsernameOrNull("alice") } returns registered
        every { queries.getUsernameOrNull("nobody") } returns unregistered
        val repo = testPlatformRepo(sdkUsernameQueries = queries)

        assertSame(registered, repo.getUsername("alice"))
        assertSame(unregistered, repo.getUsername("nobody"))
    }

    @Test
    fun `an identity's names that could not be read throw instead of reading as none`() {
        coEvery { queries.getDomainDocumentsByOwnerOrNull(ownerId.toString()) } returns null
        val repo = testPlatformRepo(sdkUsernameQueries = queries)

        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo.getOwnedUsernamesOrThrow(ownerId.toString()) }
        }
    }

    @Test
    fun `an identity's names are the labels the SDK returned, and none is an empty list`() = runBlocking {
        coEvery { queries.getDomainDocumentsByOwnerOrNull(ownerId.toString()) } returnsMany listOf(
            listOf(nameDocument("Alice"), nameDocument("alice2")),
            emptyList()
        )
        val repo = testPlatformRepo(sdkUsernameQueries = queries)

        assertEquals(listOf("Alice", "alice2"), repo.getOwnedUsernamesOrThrow(ownerId.toString()))
        assertEquals(emptyList<String>(), repo.getOwnedUsernamesOrThrow(ownerId.toString()))
    }

    @Test
    fun `a search the SDK could not answer throws instead of returning no match`() {
        coEvery { queries.searchDomainDocumentsOrNull(any(), any(), any()) } returns null
        val repository = identityRepository()

        for (exact in listOf(true, false)) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { repository.searchUsernames("alice", exact, 100) }
            }
        }
    }

    /** An identity repository with an initialized identity, as `searchUsernames` requires. */
    private fun identityRepository(): IdentityRepositoryImpl {
        val identity = mockk<BlockchainIdentity>(relaxed = true)
        every { identity.uniqueIdentifier } returns ownerId
        every { identity.uniqueIdString } returns ownerId.toString()
        return IdentityRepositoryImpl(
            walletApplication = mockk(relaxed = true),
            appDatabase = mockk(relaxed = true),
            blockchainIdentityDataStorage = mockk(relaxed = true),
            walletDataProvider = mockk(relaxed = true),
            platformRepo = mockk(relaxed = true),
            dashPayConfig = mockk(relaxed = true),
            dashSystemService = mockk(relaxed = true),
            sdkUsernameQueries = queries,
            sdkProfileQueries = mockk(relaxed = true),
            sdkIdentityQueries = mockk(relaxed = true)
        ).also { repository ->
            val field = IdentityRepositoryImpl::class.java.getDeclaredField("_blockchainIdentityFlow")
                .also { it.isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(repository) as MutableStateFlow<BlockchainIdentity?>).value = identity
        }
    }
}
