/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.features.exploredash.data.explore

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.data.explore.model.MerchantInfo

@Dao
interface MerchantDao : BaseDao<Merchant> {
    // :provider is the set of gift card providers the user selected, comma separated (for example
    // "CTX,CardsRelay"), or empty for every provider. A set keeps Dash merchants (their payment
    // option is filtered by :paymentMethod) and the merchants that have an active entry from one of
    // those providers; with a denomination type too, that entry must be of that type. Inactive entries
    // are skipped, so a merchant whose only CardsRelay offer is disabled is not shown under the
    // CardsRelay filter. Every CTX and PiggyCards entry in the explore data is active. With every
    // provider, a denomination type matches the merchant's own type or any active entry's, so
    // selecting more providers never hides a merchant.
    // A merchant's discount (shown in the list and used to sort by discount) is its best active
    // offer, so an inactive offer, which can't be bought, doesn't raise it. A merchant with no active
    // offer keeps its best offer, as before. Every CTX and PiggyCards entry is active. Sorting by
    // discount uses the same value, so a Dash merchant (no offers) ranks by its own discount, or 0.
    // The list queries leave :excludeProvider (a provider that isn't available in the user's country, or
    // empty) out of that discount, as the details do. The map and locations queries show no discount.
    // Sorting by distance is approximate - it's done using "flat-earth" Pythagorean formula.
    // It's good enough for our purposes, but if there is a need to display the distance
    // in UI it should be done using map APIs.
    // A merchant without a known location (a store card whose stores nobody lists) has NULL coordinates.
    // Its distance is NULL, so the grouped lists compare it with IS (NULL = NULL isn't true and would drop
    // it), and it sorts after every merchant with a distance (SQLite puts NULL first). It is never within
    // bounds, so searching by coordinates leaves it out.
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type
        FROM merchant
        WHERE (:merchantId = '' OR merchantId = :merchantId)
            AND (:source = '' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE source = :source COLLATE NOCASE))
            AND (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        ORDER BY
            CASE WHEN :sortOption = 0 THEN merchant.name END COLLATE NOCASE ASC,
            CASE WHEN :sortOption = 1 THEN latitude IS NULL OR longitude IS NULL END ASC,
            CASE WHEN :sortOption = 1 THEN (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) END ASC,
            CASE WHEN :sortOption = 2 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
        LIMIT :limit
    """
    )
    suspend fun getByTerritory(
        merchantId: String,
        source: String,
        territoryFilter: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        sortOption: Int,
        anchorLat: Double,
        anchorLng: Double,
        limit: Int,
        excludeProvider: String = ""
    ): List<Merchant>

    @Transaction
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type, COUNT(*) AS physical_amount
        FROM merchant 
        WHERE type IN (:types)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND latitude < :northLat
            AND latitude > :southLat
            AND longitude < :eastLng
            AND longitude > :westLng
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        GROUP BY merchantId
        HAVING (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) = MIN((latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng))
        ORDER BY
            CASE WHEN :sortOption = 0 THEN merchant.name END COLLATE NOCASE ASC,
            CASE WHEN :sortOption = 1 THEN (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) END ASC,
            CASE WHEN :sortOption = 2 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
    """
    )
    fun pagingGetByCoordinates(
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        northLat: Double,
        eastLng: Double,
        southLat: Double,
        westLng: Double,
        sortOption: Int,
        anchorLat: Double,
        anchorLng: Double,
        excludeProvider: String = ""
    ): PagingSource<Int, MerchantInfo>

    @Query(
        """
        SELECT COUNT(DISTINCT merchantId)
        FROM merchant
        WHERE type IN (:types)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND latitude < :northLat
            AND latitude > :southLat
            AND longitude < :eastLng
            AND longitude > :westLng
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    suspend fun getByCoordinatesResultCount(
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        northLat: Double,
        eastLng: Double,
        southLat: Double,
        westLng: Double
    ): Int

    @Transaction
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type, COUNT(*) AS physical_amount
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND latitude < :northLat
            AND latitude > :southLat
            AND longitude < :eastLng
            AND longitude > :westLng
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        GROUP BY merchantId
        HAVING (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) = MIN((latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng))
        ORDER BY
            CASE WHEN :sortOption = 0 THEN merchant.name END COLLATE NOCASE ASC,
            CASE WHEN :sortOption = 1 THEN (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) END ASC,
            CASE WHEN :sortOption = 2 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
    """
    )
    fun pagingSearchByCoordinates(
        query: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        northLat: Double,
        eastLng: Double,
        southLat: Double,
        westLng: Double,
        sortOption: Int,
        anchorLat: Double,
        anchorLng: Double,
        excludeProvider: String = ""
    ): PagingSource<Int, MerchantInfo>

    @Query(
        """
        SELECT COUNT(DISTINCT merchantId)
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND latitude < :northLat
            AND latitude > :southLat
            AND longitude < :eastLng
            AND longitude > :westLng
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    suspend fun searchByCoordinatesResultCount(
        query: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        northLat: Double,
        eastLng: Double,
        southLat: Double,
        westLng: Double
    ): Int

    @Transaction
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type, COUNT(*) AS physical_amount
        FROM merchant 
        WHERE (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        GROUP BY merchantId
        HAVING (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) IS MIN((latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng))
        ORDER BY 
            CASE type
                WHEN "online"   THEN :onlineOrder
                WHEN "both"     THEN 1
                WHEN "physical" THEN :physicalOrder
            END,
            CASE WHEN :sortOption = 0 THEN merchant.name END COLLATE NOCASE ASC,
            CASE WHEN :sortOption = 1 THEN latitude IS NULL OR longitude IS NULL END ASC,
            CASE WHEN :sortOption = 1 THEN (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) END ASC,
            CASE WHEN :sortOption = 2 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
    """
    )
    fun pagingGetByTerritory(
        territoryFilter: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        sortOption: Int,
        anchorLat: Double,
        anchorLng: Double,
        onlineOrder: Int,
        physicalOrder: Int,
        excludeProvider: String = ""
    ): PagingSource<Int, MerchantInfo>

    @Query(
        """
        SELECT COUNT(DISTINCT merchantId)
        FROM merchant 
        WHERE (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    suspend fun getByTerritoryResultCount(
        territoryFilter: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String
    ): Int

    @Transaction
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type, COUNT(*) AS physical_amount
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        GROUP BY merchantId
        HAVING (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) IS MIN((latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng))
        ORDER BY
            CASE type
                WHEN "online"   THEN :onlineOrder
                WHEN "both"     THEN 1
                WHEN "physical" THEN :physicalOrder
            END,
            CASE WHEN :sortOption = 0 THEN merchant.name END COLLATE NOCASE ASC,
            CASE WHEN :sortOption = 1 THEN latitude IS NULL OR longitude IS NULL END ASC,
            CASE WHEN :sortOption = 1 THEN (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) END ASC,
            CASE WHEN :sortOption = 2 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
    """
    )
    fun pagingSearchByTerritory(
        query: String,
        territoryFilter: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        sortOption: Int,
        anchorLat: Double,
        anchorLng: Double,
        onlineOrder: Int,
        physicalOrder: Int,
        excludeProvider: String = ""
    ): PagingSource<Int, MerchantInfo>

    @Query(
        """
        SELECT COUNT(DISTINCT merchantId)
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    suspend fun searchByTerritoryResultCount(
        query: String,
        territoryFilter: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String
    ): Int

    @Transaction
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type, COUNT(*) AS physical_amount
        FROM merchant
        WHERE (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        GROUP BY merchantId
        HAVING (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) IS MIN((latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng))
        ORDER BY
            CASE WHEN :sortByDiscount = 0 THEN name END COLLATE NOCASE ASC,
            CASE WHEN :sortByDiscount = 1 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
    """
    )
    fun pagingGetGrouped(
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        sortByDiscount: Boolean,
        anchorLat: Double,
        anchorLng: Double,
        excludeProvider: String = ""
    ): PagingSource<Int, MerchantInfo>

    @Query(
        """
        SELECT COUNT(DISTINCT merchantId)
        FROM merchant
        WHERE (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    suspend fun getGroupedResultCount(
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String
    ): Int

    @Transaction
    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type, COUNT(*) AS physical_amount
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        GROUP BY merchantId
        HAVING (latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng) IS MIN((latitude - :anchorLat)*(latitude - :anchorLat) + (longitude - :anchorLng)*(longitude - :anchorLng))
        ORDER BY
            CASE WHEN :sortByDiscount = 0 THEN merchant.name END COLLATE NOCASE ASC,
            CASE WHEN :sortByDiscount = 1 THEN COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1 AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.provider != :excludeProvider COLLATE NOCASE), merchant.savingsPercentage, 0) END DESC
    """
    )
    fun pagingSearchGrouped(
        query: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String,
        sortByDiscount: Boolean,
        anchorLat: Double,
        anchorLng: Double,
        excludeProvider: String = ""
    ): PagingSource<Int, MerchantInfo>

    @Query(
        """
        SELECT COUNT(DISTINCT merchantId)
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND type IN (:types)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    suspend fun searchGroupedResultCount(
        query: String,
        types: List<String>,
        paymentMethod: String,
        denomType: String,
        provider: String
    ): Int

    @Query(
        """
        SELECT * 
        FROM merchant
        WHERE (:merchantId = '' OR merchantId = :merchantId)
            AND (:source = '' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE source = :source COLLATE NOCASE))
            AND (:excludeType = '' OR type != :excludeType)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND latitude < :northLat
            AND latitude > :southLat
            AND longitude < :eastLng
            AND longitude > :westLng
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        LIMIT :limit
    """
    )
    fun observe(
        merchantId: String,
        source: String,
        excludeType: String,
        paymentMethod: String,
        denomType: String,
        provider: String,
        northLat: Double,
        eastLng: Double,
        southLat: Double,
        westLng: Double,
        limit: Int
    ): Flow<List<Merchant>>

    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:excludeType = '' OR type != :excludeType)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND latitude < :northLat
            AND latitude > :southLat
            AND longitude < :eastLng
            AND longitude > :westLng
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    fun observeSearchResults(
        query: String,
        excludeType: String,
        paymentMethod: String,
        denomType: String,
        provider: String,
        northLat: Double,
        eastLng: Double,
        southLat: Double,
        westLng: Double
    ): Flow<List<Merchant>>

    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type 
        FROM merchant 
        WHERE (:merchantId = '' OR merchantId = :merchantId)
            AND (:source = '' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE source = :source COLLATE NOCASE))
            AND (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND (:excludeType = '' OR type != :excludeType)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
        LIMIT :limit
    """
    )
    fun observeByTerritory(
        merchantId: String,
        source: String,
        territoryFilter: String,
        excludeType: String,
        paymentMethod: String,
        denomType: String,
        provider: String,
        limit: Int
    ): Flow<List<Merchant>>

    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type
        FROM merchant
        JOIN merchant_fts ON merchant.id = merchant_fts.docid
        WHERE merchant_fts MATCH :query
            AND (:territoryFilter = '' OR territory = :territoryFilter)
            AND (:paymentMethod = '' OR paymentMethod = :paymentMethod)
            AND (:denomType = '' OR paymentMethod = 'dash' OR (:provider != '' AND merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1 AND denominationsType = :denomType)) OR (:provider = '' AND (denominationsType = :denomType OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE gift_card_providers.active = 1 AND gift_card_providers.denominationsType = :denomType))))
            AND (:excludeType = '' OR type != :excludeType)
            AND (:provider = '' OR paymentMethod = 'dash' OR merchantId IN (SELECT DISTINCT merchantId FROM gift_card_providers WHERE instr(',' || :provider || ',', ',' || provider || ',') > 0 AND gift_card_providers.active = 1))
    """
    )
    fun searchByTerritory(
        query: String,
        territoryFilter: String,
        excludeType: String,
        paymentMethod: String,
        denomType: String,
        provider: String
    ): Flow<List<Merchant>>

    @Query("SELECT DISTINCT territory FROM merchant WHERE territory IS NOT NULL")
    suspend fun getTerritories(): List<String>

    @Query("DELETE FROM merchant")
    override suspend fun deleteAll(): Int

    @Query("DELETE FROM merchant WHERE merchantId IN (:merchantIds)")
    suspend fun deleteByMerchantIds(merchantIds: List<String>): Int

    @Query("SELECT count(*) FROM merchant")
    suspend fun getCount(): Int

    @Query(
        """
        SELECT merchant.id, merchant.deeplink, merchant.plusCode, merchant.addDate, merchant.updateDate, merchant.paymentMethod, merchant.merchantId, merchant.redeemType, COALESCE((SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId AND gift_card_providers.active = 1), (SELECT MAX(savingsPercentage) FROM gift_card_providers WHERE merchantId = merchant.merchantId), merchant.savingsPercentage, 0) as savingsPercentage, merchant.denominationsType, merchant.name, merchant.active, merchant.address1, merchant.address2, merchant.address3, merchant.address4, merchant.latitude, merchant.longitude, merchant.website, merchant.phone, merchant.territory, merchant.city, merchant.source, merchant.sourceId, merchant.logoLocation, merchant.googleMaps, merchant.coverImage, merchant.type FROM merchant where merchantId = :merchantId
        """
    )
    suspend fun getMerchantById(merchantId: String): Merchant?
}
