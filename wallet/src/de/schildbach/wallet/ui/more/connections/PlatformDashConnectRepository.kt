/*
 * Copyright 2026 Dash Core Group.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUriException
import de.schildbach.wallet.ui.more.connections.protocol.DashKeyRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Base58
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DashConnect on the Dash Platform Kotlin SDK ([SdkConnectPlatform]). There is no legacy path: it
 * runs only after the cutover ([ConnectAvailability]).
 */
@Singleton
class PlatformDashConnectRepository internal constructor(
    private val platform: ConnectPlatform,
    private val walletData: WalletData,
    private val identityRepository: IdentityRepository,
    private val config: DashConnectConfig
) : DashConnectRepository {
    @Inject
    constructor(
        sdkService: DashSdkService,
        walletData: WalletData,
        identityRepository: IdentityRepository,
        config: DashConnectConfig
    ) : this(SdkConnectPlatform(sdkService), walletData, identityRepository, config)

    companion object { const val KEY_EXCHANGE_CONTRACT_ID = AppConnectSession.RESPONSE_CONTRACT }
    private val session = AppConnectSession(platform, { walletData.wallet },
        { identityRepository.blockchainIdentity?.uniqueIdString }, config)

    override suspend fun isAvailable(): Boolean? =
        ConnectAvailability.isAvailable { platform.protocolVersion() }

    override fun observeConnections(): Flow<List<DAppConnection>> = observeConnections(System::currentTimeMillis)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun observeConnections(now: () -> Long): Flow<List<DAppConnection>> = combine(
        config.observeGrants(), config.observeConnections(), identityRepository.blockchainIdentityFlow,
        config.observeChangedIdentities()
    ) { records, legacy, _, changed ->
        Triple(records, legacy, changed)
    }.transformLatest { (records, legacy, changed) ->
        // A record/identity update cancels the previous expiry schedule.
        while (true) {
            val currentTime = now()
            val scope = session.scope()
            val byApp = records.filter { it.getString("scope") == scope }.groupBy { it.getString("app") }
            fun activeRecords(grants: List<JSONObject>) = grants.filter { it.optString("state") == "active" }
            fun savedExpiries(grants: List<JSONObject>) = activeRecords(grants).flatMap { record ->
                record.getJSONArray("keys").let { keys ->
                    (0 until keys.length()).map { keys.getJSONObject(it) }
                        .filter { it.getInt("purpose") == 0 }
                        .map { it.optLong("expiresAt", Long.MAX_VALUE) }
                }
            }
            // Expired keys stay enabled until revoked, so this is not a disconnection. A login still
            // registering, or a revocation not yet confirmed, may hold live access.
            fun isSettled(grants: List<JSONObject>) = grants.all { it.optString("state") == "active" ||
                (it.optString("state") == "disabled" &&
                    it.optBoolean("permanentRevocationConfirmed") && it.optBoolean("appRevocationConfirmed")) }
            fun expiredCandidate(grants: List<JSONObject>) = savedExpiries(grants).let { saved ->
                saved.isNotEmpty() && saved.none { it > currentTime }
            } && isSettled(grants)
            // Another device can extend a key's expiry or add a key on Platform, so the saved expiry is only a
            // hint: before calling a connection expired, read the identity once for every such connection and
            // judge its keys by Platform time, not the device clock.
            // A signed request can also disable a key or change its limits, which no grant records.
            val keysChanged = identityRepository.blockchainIdentity?.uniqueIdString in changed
            val candidates =
                byApp.filterValues { expiredCandidate(it) || (keysChanged && savedExpiries(it).isNotEmpty()) }
                .mapValues { (_, grants) -> activeRecords(grants) }
            val platform = if (candidates.isNotEmpty()) session.platformAuthorization(scope, candidates) else null
            val verifiedExpiries = candidates.mapValues { (app, _) -> platform?.expiries?.get(app) }
            val current = byApp.map { (app, grants) ->
                val latest = grants.maxBy { it.optLong("updatedAt") }
                val authenticationExpiries = savedExpiries(grants)
                val verified = verifiedExpiries[app]
                val isDisabled = keysChanged && verified != null && verified.isEmpty()
                // What Platform says of the keys counts for more than what was saved.
                val active = if (platform != null && verified != null) {
                    verified.any { it > platform.time }
                } else {
                    authenticationExpiries.any { it > currentTime }
                }
                val lastExpiry = authenticationExpiries.maxOrNull()
                val updatedAt = if (!active && lastExpiry != null && lastExpiry <= currentTime) {
                    maxOf(latest.optLong("updatedAt"), lastExpiry)
                } else latest.optLong("updatedAt")
                // Records saved before connectedAt existed became active when last updated.
                val connectedAt = grants.filter { it.has("connectedAt") || it.optString("state") == "active" }
                    .maxOfOrNull { it.optLong("connectedAt", it.optLong("updatedAt")) }?.takeIf { it > 0 }
                DAppConnection(app, connectionDisplayName(latest.optString("label")), "",
                    when {
                        active -> ConnectionStatus.ACTIVE
                        // Platform has none of the app's keys enabled, recorded or not.
                        isDisabled && isSettled(grants) -> ConnectionStatus.DISCONNECTED
                        verified != null && isSettled(grants) -> ConnectionStatus.EXPIRED
                        // Unverified (Platform unreadable): neither live nor expired is established.
                        // Revoked request keys do not prove that the app has no surviving access either.
                        grants.any { it.optString("state") != "disabled" || !it.optBoolean("permanentRevocationConfirmed") ||
                            !it.optBoolean("appRevocationConfirmed") } -> ConnectionStatus.APPROVED
                        else -> ConnectionStatus.DISCONNECTED
                    }, updatedAt, scope, connectedAt = connectedAt)
            }
            emit((current + legacy.filter { old -> current.none { it.id == old.contractId } }.map {
                DAppConnection(it.contractId, it.label, it.url, ConnectionStatus.APPROVED, it.updatedAt, scope, legacyOnly = true)
            }).sortedByDescending { it.updatedAt })
            val untilSaved = records.asSequence()
                .filter { it.getString("scope") == scope && it.optString("state") == "active" }
                .flatMap { record -> record.getJSONArray("keys").let { keys ->
                    (0 until keys.length()).asSequence().map { keys.getJSONObject(it) }
                } }
                .filter { it.getInt("purpose") == 0 }
                .map { it.optLong("expiresAt", Long.MAX_VALUE) }
                .filter { it > currentTime && it != Long.MAX_VALUE }
                .minOrNull()?.let { it - now() }
            // A verified expiry is due when Platform time reaches it.
            val untilVerified = platform?.let { p ->
                verifiedExpiries.values.flatMap { it.orEmpty() }.filter { it > p.time && it != Long.MAX_VALUE }
                    .minOrNull()?.let { it - p.time }
            }
            delay((listOfNotNull(untilSaved, untilVerified).minOrNull() ?: break).coerceAtLeast(1L))
        }
    }

    override suspend fun parseQr(qrContent: String): DashConnectQr {
        checkNetwork()
        // dashpay://connect only; dash-key: and dash-st: are refused before this (ADR-0080).
        val request = DashConnectUri.parseRequest(qrContent.trim())
        if (request.network != walletNetwork()) throw DashConnectUriException("QR network does not match wallet network")
        request.appConnect?.requireFresh(System.currentTimeMillis())
        return DashConnectQr(request)
    }

    override suspend fun prepareLogin(request: DashKeyRequest): AppConnectPlan {
        checkNetwork()
        return session.prepare(request)
    }

    override suspend fun approveLogin(request: DashKeyRequest): DAppConnection =
        error("Explicit approval of prepared grant terms is required")

    override suspend fun approvePreparedLogin(request: DashKeyRequest, plan: AppConnectPlan?): DAppConnection {
        checkNetwork()
        return session.approve(request, requireNotNull(plan) { "Scan QR again to prepare approval" })
    }

    override suspend fun disconnect(connectionId: String, scope: String?) {
        checkNetwork()
        session.disconnect(connectionId, requireNotNull(scope) { "Refresh connections before revoking access" })
    }
    override suspend fun revokePreparedLogin(request: DashKeyRequest, plan: AppConnectPlan?) {
        checkNetwork()
        session.revokePrepared(request, requireNotNull(plan) { "Approval terms unavailable" })
    }
    override suspend fun connectionDetails(connectionId: String, scope: String?): String =
        if (config.getGrants().none { it.getString("scope") == scope && it.getString("app") == connectionId }) {
            "This legacy connection has no recorded grant keys. Removing it from this list does not revoke any Platform authorization."
        } else session.details(connectionId, requireNotNull(scope) { "Refresh connections before viewing grants" })
    override suspend fun connectionTerms(connectionId: String, scope: String?): ConnectionTerms? =
        session.terms(connectionId, requireNotNull(scope) { "Refresh connections before viewing grants" })
    override suspend fun sharedProfileKeys(): SharedProfileKeys? {
        checkNetwork()
        val scope = session.scope()
        val dismissed = config.getDismissedProfileKeys()
        return session.sharedProfileKeys(scope).filter { "$scope:$it" !in dismissed }
            .takeIf { it.isNotEmpty() }?.let { SharedProfileKeys(scope, it) }
    }
    override suspend fun dismissSharedProfileKeys(keys: SharedProfileKeys) =
        config.dismissProfileKeys(keys.keyIds.map { "${keys.scope}:$it" })
    override suspend fun revokeSharedProfileKeys(keys: SharedProfileKeys) {
        checkNetwork()
        session.revokeSharedProfileKeys(keys.keyIds, keys.scope)
    }
    override suspend fun removeConnection(connectionId: String, scope: String?) {
        check(scope == runCatching { session.scope() }.getOrNull()) { "Wallet, identity or network changed" }
        config.removeLegacyConnection(connectionId, scope)
    }

    override suspend fun resolveWalletUsername(): String? = withContext(Dispatchers.IO) {
        try {
            identityRepository.blockchainIdentity?.uniqueIdString?.let { id -> platform.username(Base58.decode(id)) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    override suspend fun resolveAppDisplay(contractId: ByteArray, qrLabel: String): AppDisplay =
        // There are no pinned brand IDs yet. Neither a QR label nor an editable profile proves a brand.
        AppDisplay("\"${qrLabel.ifBlank { "Unknown app" }}\"", "")

    private suspend fun checkNetwork() {
        val available = isAvailable()
        checkNotNull(available) { ConnectAvailability.VERSION_UNKNOWN_ERROR }
        check(available) { ConnectAvailability.VERSION_TOO_OLD_ERROR }
    }

    /** The network selector a request for this wallet must carry. */
    private fun walletNetwork() = when (Constants.NETWORK_PARAMETERS.id) {
        NetworkParameters.ID_MAINNET -> DashConnectNetwork.MAINNET
        NetworkParameters.ID_TESTNET -> DashConnectNetwork.TESTNET
        else -> DashConnectNetwork.DEVNET
    }
}
