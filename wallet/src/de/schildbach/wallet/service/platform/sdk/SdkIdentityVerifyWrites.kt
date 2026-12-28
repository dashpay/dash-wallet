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

import com.google.gson.JsonObject
import de.schildbach.wallet.service.platform.DpnsNames
import de.schildbach.wallet.service.platform.SystemContractIds
import kotlinx.coroutines.CancellationException
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Seam over the Kotlin SDK's GENERIC document-create surface
 * ([org.dashfoundation.dashsdk.documents.DocumentTransactions.create] via
 * [org.dashfoundation.dashsdk.wallet.PlatformWalletManager]), so the
 * preflight/single-attempt orchestration in
 * [SdkIdentityVerifyWrites] is host-JVM unit-testable — the real call needs
 * `libdash_sdk`.
 */
interface SdkIdentityVerifyWriteSource {
    /** Same contract as [SdkDashPayWriteSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    /** Same contract as [SdkDashPayWriteSource.isIdentityManaged]. */
    suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray): Boolean

    /**
     * Create + broadcast one document of [documentType] on [contractId]
     * (32 bytes) owned by [ownerId] (32 bytes), carrying [propertiesJson],
     * signed Rust-side (the FFI selects an AUTHENTICATION + ECDSA key
     * satisfying the document type's security level from the wallet's
     * IdentityManager). Returns only on confirmed broadcast; throws
     * otherwise.
     */
    suspend fun createDocument(
        walletIdHex: String,
        ownerId: ByteArray,
        contractId: ByteArray,
        documentType: String,
        propertiesJson: String
    )
}

/** Production [SdkIdentityVerifyWriteSource]: boots the SDK on demand. */
internal class DashSdkIdentityVerifyWriteSource(
    private val service: DashSdkService
) : SdkIdentityVerifyWriteSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray): Boolean {
        val manager = manager()
        val wallet = checkNotNull(manager.wallets.value[walletIdHex]) { "SDK wallet not loaded" }
        return wallet.dashpay.syncState(identityId) != null
    }

    override suspend fun createDocument(
        walletIdHex: String,
        ownerId: ByteArray,
        contractId: ByteArray,
        documentType: String,
        propertiesJson: String
    ) {
        val manager = manager()
        val wallet = checkNotNull(manager.wallets.value[walletIdHex]) { "SDK wallet not loaded" }
        // The returned confirmed-document JSON is not needed: every field the caller
        // reports (the normalized label and the link) is decided by its own inputs.
        manager.documentTransactions.create(
            walletHandle = wallet.handle,
            ownerId = ownerId,
            contractId = contractId,
            documentType = documentType,
            propertiesJson = propertiesJson,
            signerHandle = manager.signerHandle
        )
    }
}

/**
 * Pure mapping for the `identity-verify.identityVerify` document — the
 * document the wallet publishes to attach a verification link (kept for
 * contested usernames) to its identity, and reads back to show other
 * contenders' links in the voting UI.
 *
 * Shape recovered from the legacy writer (dash-sdk-kotlin 4.0.0-RC2
 * `org.dashj.platform.wallet.IdentityVerify`, verified from bytecode):
 * - contract: the `identity-verify` app (testnet
 *   `Bhptm3yBDhLkRNt7ofjpwaBHhMUKjDrQoPufKzQaxmpK`, mainnet
 *   `EVKMFboB3QBUa9Jo7PP5bsLyohzUz8zvw5c2gJs1SfcX` — resolved per network
 *   from the wallet-owned
 *   [de.schildbach.wallet.service.platform.SystemContractIds] registry,
 *   never hardcoded here);
 * - document type: `identityVerify`;
 * - data (PLAINTEXT, no encryption/derivation): `normalizedLabel`
 *   (= `DpnsNames.normalizeLabel(username)`), `normalizedParentDomainName`
 *   (= `"dash"`), `url`; revision 1.
 *
 * Everything here is pure JVM (Gson): no native calls, no Android — covered
 * by host unit tests.
 */
object SdkIdentityVerifyMapping {

    /** App name of the identity-verify contract (the legacy `Platform.apps` key). */
    const val APP_NAME = SystemContractIds.IDENTITY_VERIFY

    const val DOCUMENT_TYPE = "identityVerify"

    /** Legacy `IdentityVerify.createForDashDomain` fixes the parent domain. */
    const val PARENT_DOMAIN = "dash"

    /**
     * The exact normalization the legacy writer applies to the username
     * (`DpnsNames.normalizeLabel`: lowercase, `o`→`0`, `i`→`1`, `l`→`1`).
     * Delegated — not reimplemented — so it can never drift from what the
     * legacy path broadcast.
     */
    fun normalizedLabel(username: String): String = DpnsNames.normalizeLabel(username)

    /**
     * The rs-sdk-ffi `propertiesJson` for the create call — field-for-field
     * the data map the legacy `IdentityVerify.createDocument` passed to
     * `Documents.create`. Built with Gson so the caller-supplied [url] is
     * JSON-escaped.
     */
    fun propertiesJson(username: String, url: String): String {
        val properties = JsonObject()
        properties.addProperty("normalizedLabel", normalizedLabel(username))
        properties.addProperty("normalizedParentDomainName", PARENT_DOMAIN)
        properties.addProperty("url", url)
        return properties.toString()
    }
}

/**
 * A verification link as it was published: the name it is for, normalized, and the link. Both
 * are what the writer sent, so they equal what is on Platform.
 */
data class PublishedVerificationLink(val normalizedLabel: String, val url: String)

/**
 * Publishes the wallet's identityVerify document, the verification link of a (contested)
 * username, through the Dash Platform Kotlin SDK's generic document-create API. This is the only
 * writer behind [de.schildbach.wallet.service.platform.PlatformBroadcastService.broadcastIdentityVerify]:
 * there is no second client to fall back to.
 *
 * `DocumentTransactions.create(walletHandle, ownerId, contractId, documentType, propertiesJson,
 * signerHandle)` expresses this document completely (plaintext fields, nothing derived SDK-side),
 * so it needs no dedicated identityVerify surface (dashpay/platform#4088).
 *
 * ## Contract: one attempt, three outcomes
 *
 * - [SdkWriteResult.NotBroadcast]: nothing was submitted. The wallet is not bound to the SDK, the
 *   identity is not one the SDK wallet manages, the contract id is unavailable on this network,
 *   an input is malformed, or the SDK rejected the document before sending it. Publishing again
 *   later is safe.
 * - [SdkWriteResult.Broadcast]: the SDK confirmed the document, carrying the
 *   [PublishedVerificationLink].
 * - [SdkWriteResult.Ambiguous]: the attempt failed in a way that cannot be proven pre-broadcast
 *   ([classifyBroadcastFailure]), so the document may be on Platform. The caller must not publish
 *   again until a lookup proves it absent.
 *
 * There is no read before the write: publishing a link that already exists is rejected by
 * Platform and surfaces as an error. The caller
 * ([de.schildbach.wallet.service.platform.sdk.VerifyLinkReconciler]) looks the document up first.
 *
 * Not routed here: `CreateIdentityService`'s inline `IdentityVerify.createForDashDomain` of the
 * dashj identity-creation flow, which goes away with that flow.
 */
@Singleton
class SdkIdentityVerifyWrites internal constructor(
    private val source: SdkIdentityVerifyWriteSource,
    private val contractId: () -> Identifier?
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkIdentityVerifyWriteSource(sdkService),
        // Null on a network without an identity-verify contract → NotBroadcast.
        contractId = { systemContractIds.contractId(SdkIdentityVerifyMapping.APP_NAME) }
    )

    /**
     * Publishes [url] as the verification link of [username] under the `dash` domain, owned by
     * [ownUserId] (the base58 identity id). One attempt; see the class doc for the outcomes.
     */
    suspend fun createForDashDomain(
        ownUserId: String,
        username: String,
        url: String
    ): SdkWriteResult<PublishedVerificationLink> {
        val ownId = identityBytesOrNull(ownUserId)
            ?: return SdkWriteResult.NotBroadcast("malformed own identity id")
        val contract = contractIdOrNull()
            ?: return notBroadcast("identity-verify contract id unavailable", null)

        // Preflight — nothing has been submitted if any of this fails.
        val walletId = try {
            source.boundWalletIdOrNull()
                ?: return notBroadcast("app wallet not bound to the SDK", null)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast("SDK bootstrap/bind lookup failed", t)
        }
        try {
            if (!source.isIdentityManaged(walletId, ownId)) {
                return notBroadcast("identity not managed by the SDK wallet", null)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return notBroadcast("identity-managed preflight failed", t)
        }

        // The single broadcast attempt.
        return try {
            source.createDocument(
                walletIdHex = walletId,
                ownerId = ownId,
                contractId = contract.toBuffer(),
                documentType = SdkIdentityVerifyMapping.DOCUMENT_TYPE,
                propertiesJson = SdkIdentityVerifyMapping.propertiesJson(username, url)
            )
            SdkWriteResult.Broadcast(
                PublishedVerificationLink(
                    normalizedLabel = SdkIdentityVerifyMapping.normalizedLabel(username),
                    url = url
                )
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            when (val classified = classifyBroadcastFailure(t)) {
                is SdkWriteResult.NotBroadcast -> {
                    log.warn("SDK identityVerify create rejected before it was sent; nothing published", t)
                    classified
                }
                is SdkWriteResult.Ambiguous -> {
                    log.error(
                        "SDK identityVerify create failed with an outcome that may already be " +
                            "broadcast; reporting it as uncertain",
                        t
                    )
                    classified
                }
                is SdkWriteResult.Broadcast -> classified // unreachable
            }
        }
    }

    private fun notBroadcast(reason: String, cause: Throwable?): SdkWriteResult.NotBroadcast {
        log.info("SDK identityVerify create not attempted ({}); nothing published", reason, cause)
        return SdkWriteResult.NotBroadcast(reason, cause)
    }

    private fun contractIdOrNull(): Identifier? = try {
        contractId()
    } catch (e: Exception) {
        log.warn("identity-verify contract id lookup failed; nothing published", e)
        null
    }

    private fun identityBytesOrNull(base58: String): ByteArray? = try {
        Identifier.from(base58).toBuffer()
    } catch (e: Exception) {
        null
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkIdentityVerifyWrites::class.java)
    }
}
