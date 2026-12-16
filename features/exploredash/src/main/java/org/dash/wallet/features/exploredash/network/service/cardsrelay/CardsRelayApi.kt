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

package org.dash.wallet.features.exploredash.network.service.cardsrelay

import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayMerchantResponse
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderRequest
import org.dash.wallet.features.exploredash.data.dashspend.cardsrelay.model.CardsRelayOrderResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.LoginRequest
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.RefreshTokenResponse
import org.dash.wallet.features.exploredash.data.dashspend.ctx.model.VerifyEmailRequest
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/** CardsRelay client API v1. Token refresh goes through CTXSpendTokenApi (same path and body). */
interface CardsRelayApi {
    @POST("login")
    suspend fun login(@Body loginRequest: LoginRequest): Response<Unit>

    @POST("verify-email")
    suspend fun verifyEmail(@Body verifyEmailRequest: VerifyEmailRequest): RefreshTokenResponse?

    @POST("gift-cards")
    suspend fun createOrder(
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body request: CardsRelayOrderRequest
    ): CardsRelayOrderResponse

    @GET("gift-cards/{id}")
    suspend fun getOrder(@Path("id") id: String): CardsRelayOrderResponse

    @GET("gift-cards")
    suspend fun getOrderByTxId(@Query("txid") txid: String): CardsRelayOrderResponse

    @GET("merchants/{id}")
    suspend fun getMerchant(@Path("id") id: String): CardsRelayMerchantResponse
}
