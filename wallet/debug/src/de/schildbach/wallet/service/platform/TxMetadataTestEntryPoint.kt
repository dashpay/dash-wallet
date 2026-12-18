package de.schildbach.wallet.service.platform

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.service.DashjDiagnosticSyncState
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import org.dash.wallet.common.Configuration
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import org.dash.wallet.common.services.TransactionMetadataProvider

/** Access to the installed debug wallet for device integration tests. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface TxMetadataTestEntryPoint {
    fun configuration(): Configuration
    fun packageInfoProvider(): PackageInfoProvider
    fun diagnosticSyncState(): DashjDiagnosticSyncState
    fun shadowSync(): L1ShadowSyncService
    fun database(): AppDatabase
    fun platformSync(): PlatformSyncService
    fun metadataProvider(): TransactionMetadataProvider
    fun config(): DashPayConfig
    fun sdkService(): DashSdkService
    fun metadataSource(): SdkTxMetadataSource
    fun identityConfig(): BlockchainIdentityConfig
    fun identityRepository(): IdentityRepository
    fun platformRepo(): PlatformRepo
}
