package de.schildbach.wallet.service.platform

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.ui.dashpay.PlatformRepo

/** Allows device tests to use the installed debug wallet's own signer and legacy decryptor. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface TxMetadataTestEntryPoint {
    fun database(): AppDatabase
    fun config(): DashPayConfig
    fun sdkService(): DashSdkService
    fun identityRepository(): IdentityRepository
    fun platformRepo(): PlatformRepo
}
