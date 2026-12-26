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

import com.google.common.net.InetAddresses
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.params.DevNetParams
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.config.SdkConfig
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import java.net.URI

/** A missing or unusable devnet endpoint leaves Platform's answer unknown. */
internal class SdkDevnetConfigurationException(message: String) : IllegalStateException(message)

internal data class SdkDevnetSettings(
    val name: String,
    val peers: List<String>,
    val llmqSize: Int,
    val llmqThreshold: Int
)

internal data class SdkNetworkSettings(val config: SdkConfig, val devnet: SdkDevnetSettings?) {
    /**
     * Sdk.create does bounded DAPI discovery and refuses a devnet without addresses.
     * Before publishing the SDK or attaching a wallet, disable AUTO's trusted-key fallback.
     * A healthy endpoint on a different devnet must not be able to prove absence using its
     * own keys. Until the selected Core chain supplies the quorum, proof reads fail closed.
     */
    suspend fun createSdk(create: suspend (SdkConfig) -> Sdk = { Sdk.create(it) }): Sdk {
        val sdk = create(config)
        try {
            if (devnet != null) sdk.setQuorumMode(Sdk.QuorumMode.SPV)
            return sdk
        } catch (failure: Throwable) {
            runCatching { sdk.close() }
            throw failure
        }
    }

    suspend fun startSpv(manager: PlatformWalletManager, dataDir: String) {
        manager.startSpv(
            dataDir = dataDir,
            peers = devnet?.peers.orEmpty(),
            restrictToConfiguredPeers = devnet != null,
            devnetName = devnet?.name,
            llmqDevnetSize = devnet?.llmqSize ?: 0,
            llmqDevnetThreshold = devnet?.llmqThreshold ?: 0
        )
    }
}

/** Never reuse a different named devnet's persisted headers or quorum state. */
internal fun sdkSpvDirectory(parameters: NetworkParameters): String =
    if (parameters is DevNetParams) "devnet-${parameters.devNetGenesisBlock.hash}"
    else toSdkNetwork(parameters).networkName

/** Core must be reachable independently of the service supplying Platform addresses. */
private fun corePeers(parameters: DevNetParams): List<String> {
    val hosts = parameters.defaultMasternodeList.orEmpty().asList() +
        parameters.defaultHPMasternodeList.orEmpty() + parameters.dnsSeeds.orEmpty()
    val peers = hosts.distinct().filter { InetAddresses.isInetAddress(it) }.map {
        "${InetAddresses.toUriString(InetAddresses.forString(it))}:${parameters.port}"
    }
    if (peers.isEmpty() || parameters.port !in 1..65535) {
        throw SdkDevnetConfigurationException("Configure numeric Core peers and a valid port for ${parameters.devNetName}")
    }
    return peers
}

/** Resolve every devnet value from the wallet's selected parameters and build configuration. */
internal fun sdkNetworkSettings(
    parameters: NetworkParameters,
    quorumUrl: String?,
    llmqSizeOverride: Int = 0,
    llmqThresholdOverride: Int = 0,
    txMetadataBroadcastTest: Boolean = false
): SdkNetworkSettings {
    val network = toSdkNetwork(parameters)
    if (txMetadataBroadcastTest && network == Network.TESTNET) {
        return SdkNetworkSettings(
            SdkConfig(network, dapiAddresses = "http://127.0.0.1:18443", useDockerSetup = true), null
        )
    }
    if (parameters !is DevNetParams) return SdkNetworkSettings(SdkConfig(network = network), null)

    val name = parameters.devNetName?.removePrefix("devnet-")
        ?.takeIf { it.isNotBlank() && !it.contains('/') && it.none(Char::isWhitespace) }
        ?: throw SdkDevnetConfigurationException("Selected devnet has no valid name")
    val endpoint = quorumUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ?: throw SdkDevnetConfigurationException("Set devnetQuorumUrl for devnet $name")
    val uri = try { URI(endpoint) } catch (_: Exception) { null }
    if (uri == null || !uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
        uri.userInfo != null || uri.query != null || uri.fragment != null ||
        uri.rawAuthority.endsWith(':') || (uri.port != -1 && uri.port !in 1..65535)
    ) {
        throw SdkDevnetConfigurationException("Set a valid HTTPS devnetQuorumUrl for devnet $name")
    }
    if (!(llmqSizeOverride == 0 && llmqThresholdOverride == 0) &&
        !(llmqSizeOverride in 1..65535 && llmqThresholdOverride in 1..llmqSizeOverride)
    ) {
        throw SdkDevnetConfigurationException("Invalid devnet LLMQ size and threshold for devnet $name")
    }
    return SdkNetworkSettings(
        SdkConfig(network = network, quorumUrl = endpoint),
        SdkDevnetSettings(name, corePeers(parameters), llmqSizeOverride, llmqThresholdOverride)
    )
}
