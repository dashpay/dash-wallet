package org.dash.wallet.features.exploredash.data.dashspend

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface GiftCardProviderDao {
    // In id order, so that GiftCardProviderOptions.forDetails breaks a tie between two entries of one
    // provider as getProviderByMerchantId does.
    @Query("SELECT * FROM gift_card_providers WHERE merchantId = :merchantId ORDER BY id")
    suspend fun getProvidersByMerchantId(merchantId: String): List<GiftCardProvider>

    @Query("SELECT * FROM gift_card_providers WHERE provider = :provider")
    suspend fun getProvidersByProviderName(provider: String): List<GiftCardProvider>

    @Query("SELECT * FROM gift_card_providers")
    suspend fun getAllProviders(): List<GiftCardProvider>

    // The entry the details screen shows for this provider (GiftCardProviderOptions.forDetails), should
    // the data hold more than one: an active entry, then the range entry, then the first by id. Checkout
    // looks the offer up here, so it buys the offer the details showed.
    @Query(
        """
        SELECT * FROM gift_card_providers WHERE merchantId = :merchantId AND provider = :provider
        ORDER BY active DESC, (denominationsType = 'min-max') DESC, id ASC
        LIMIT 1
    """
    )
    suspend fun getProviderByMerchantId(merchantId: String, provider: String): GiftCardProvider?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(provider: GiftCardProvider)

    @Query("DELETE FROM gift_card_providers WHERE merchantId IN (:merchantIds)")
    suspend fun deleteByMerchantIds(merchantIds: List<String>): Int
}
