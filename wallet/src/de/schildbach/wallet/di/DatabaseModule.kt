/*
 * Copyright 2021 Dash Core Group.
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

package de.schildbach.wallet.di

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.AppDatabaseMigrations
import de.schildbach.wallet.database.dao.*
import de.schildbach.wallet.database.dao.TransactionRecordsDao
import de.schildbach.wallet.database.dao.TxGroupCacheDao
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.integrations.maya.data.SwapOrderDao
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Singleton
    @Provides
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase {
        return Room.databaseBuilder(context, AppDatabase::class.java, "dash-wallet-database")
            .addMigrations(
                AppDatabaseMigrations.migration11To12,
                AppDatabaseMigrations.migration12To13,
                AppDatabaseMigrations.migration13to14,
                AppDatabaseMigrations.migration14to15,
                AppDatabaseMigrations.migration15to16,
                AppDatabaseMigrations.migration16to17,
                AppDatabaseMigrations.migration17to18,
                AppDatabaseMigrations.migration18to19,
                AppDatabaseMigrations.migration19to20,
                AppDatabaseMigrations.migration20to21,
                AppDatabaseMigrations.migration21to22,
                AppDatabaseMigrations.migration22to23,
                AppDatabaseMigrations.migration23to24,
                AppDatabaseMigrations.migration24to25,
                AppDatabaseMigrations.migration25to26
            )
            .addCallback(AppDatabaseMigrations.removeCrowdNodeCacheRows)
            // destructive migrations are used from versions 1 to 11
            .fallbackToDestructiveMigration()
            .build()
    }

    @Provides
    fun provideBlockchainStateDao(appDatabase: AppDatabase): BlockchainStateDao {
        return appDatabase.blockchainStateDao()
    }

    @Provides
    fun provideExchangeRatesDao(appDatabase: AppDatabase): ExchangeRatesDao {
        return appDatabase.exchangeRatesDao()
    }

    @Provides
    fun provideTransactionMetadata(appDatabase: AppDatabase): TransactionMetadataDao {
        return appDatabase.transactionMetadataDao()
    }

    @Provides
    fun provideAddressMetadata(appDatabase: AppDatabase): AddressMetadataDao {
        return appDatabase.addressMetadataDao()
    }

    @Provides
    fun provideIconBitmaps(appDatabase: AppDatabase): IconBitmapDao {
        return appDatabase.iconBitmapDao()
    }

    @Provides
    fun provideGiftCardDao(appDatabase: AppDatabase): GiftCardDao {
        return appDatabase.giftCardDao()
    }

    @Provides
    fun provideShieldedHistoryMetaDao(appDatabase: AppDatabase): ShieldedHistoryMetaDao {
        return appDatabase.shieldedHistoryMetaDao()
    }

    @Provides
    fun provideTransactionRecordsDao(appDatabase: AppDatabase): TransactionRecordsDao {
        return appDatabase.transactionRecordsDao()
    }

    // DashPay
    @Provides
    fun provideDashPayProfileDao(appDatabase: AppDatabase): DashPayProfileDao {
        return appDatabase.dashPayProfileDao()
    }

    @Provides
    fun provideUserAlertDao(appDatabase: AppDatabase): UserAlertDao {
        return appDatabase.userAlertDao()
    }

    @Provides
    fun provideInvitationsDao(appDatabase: AppDatabase): InvitationsDao {
        return appDatabase.invitationsDao()
    }

    @Provides
    fun provideTransactionMetadataChangeCache(appDatabase: AppDatabase): TransactionMetadataChangeCacheDao {
        return appDatabase.transactionMetadataCacheDao()
    }

    @Provides
    fun provideTransactionMetadataDocumentDao(appDatabase: AppDatabase): TransactionMetadataDocumentDao {
        return appDatabase.transactionMetadataDocumentDao()
    }

    @Provides
    fun provideDashPayContactRequestDao(appDatabase: AppDatabase): DashPayContactRequestDao {
        return appDatabase.dashPayContactRequestDao()
    }

    @Provides
    fun provideUsernameRequestDao(appDatabase: AppDatabase): UsernameRequestDao {
        return appDatabase.usernameRequestDao()
    }

    @Provides
    fun provideUsernameVotesDao(appDatabase: AppDatabase): UsernameVoteDao {
        return appDatabase.usernameVoteDao()
    }

    @Provides
    fun provideImportedMasternodeKeyDao(appDatabase: AppDatabase): ImportedMasternodeKeyDao {
        return appDatabase.importedMasternodeKeyDao()
    }

    @Provides
    fun provideTopUpsDao(appDatabase: AppDatabase): TopUpsDao {
        return appDatabase.topUpsDao()
    }

    @Provides
    fun provideTxDisplayCacheDao(appDatabase: AppDatabase): TxDisplayCacheDao {
        return appDatabase.txDisplayCacheDao()
    }

    @Provides
    fun provideTxGroupCacheDao(appDatabase: AppDatabase): TxGroupCacheDao {
        return appDatabase.txGroupCacheDao()
    }

    @Provides
    fun provideSwapOrderDao(appDatabase: AppDatabase): SwapOrderDao {
        return appDatabase.swapOrderDao()
    }

    @Provides
    fun provideInstantSendLockDao(appDatabase: AppDatabase): InstantSendLockDao {
        return appDatabase.instantSendLockDao()
    }
}
