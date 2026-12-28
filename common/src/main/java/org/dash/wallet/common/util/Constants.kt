/*
 * Copyright 2022 Dash Core Group.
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

package org.dash.wallet.common.util

import com.google.common.io.BaseEncoding
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.money.MonetaryFormat
import org.dash.wallet.common.BuildConfig
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.MoneyFormat
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

object Constants {
    const val EARLIEST_HD_SEED_CREATION_TIME = 1427610960L
    private val log: Logger = LoggerFactory.getLogger(Constants::class.java)

    const val CHAR_HAIR_SPACE = '\u200a'
    const val CHAR_THIN_SPACE = '\u2009'
    const val CHAR_ALMOST_EQUAL_TO = '\u2248'
    const val CURRENCY_PLUS_SIGN = '\uff0b'
    const val CURRENCY_MINUS_SIGN = '\uff0d'
    const val PREFIX_ALMOST_EQUAL_TO = CHAR_ALMOST_EQUAL_TO.toString() + CHAR_THIN_SPACE

    const val USER_BUY_SELL_DASH = 101

    var MAX_MONEY: Coin = Coin.valueOf(AddressNetwork.MAX_MONEY_DUFFS)
    val ECONOMIC_FEE: Coin = Coin.valueOf(1000)

    /** Neutral mirror of dashj's `Transaction.DEFAULT_TX_FEE`. */
    val DEFAULT_TX_FEE: Dash = Dash.valueOf(1000)

    /**
     * Fee headroom to take off the balance when quoting the most a payment can spend: the
     * wallet's flat SDK fee reserve, the fee of a 10,000-byte transaction at the 100 duffs/byte
     * the wallet pays (`SEND_ALL_FEE_RESERVE_DUFFS` in the wallet module, which a test there
     * holds equal to this).
     */
    val SEND_FEE_RESERVE: Dash = Dash.valueOf(1_000_000)
    val SEND_PAYMENT_LOCAL_FORMAT: MonetaryFormat =
        MonetaryFormat().withLocale(GenericUtils.getDeviceLocale()).minDecimals(2)
            .optionalDecimals()

    /** Neutral counterpart of [SEND_PAYMENT_LOCAL_FORMAT] for modules that don't depend on dashj. */
    val SEND_PAYMENT_LOCAL_MONEY_FORMAT: MoneyFormat
        get() = MoneyFormat(SEND_PAYMENT_LOCAL_FORMAT)

    const val ANDROID_KEY_STORE = "AndroidKeyStore"

    lateinit var EXPLORE_GC_FILE_PATH: String
    lateinit var FAUCET_URL: String
    lateinit var BUILD_FLAVOR: String
    var DEEP_LINK_PREFIX = "android-app://hashengineering.darkcoin.wallet"

    const val DASH_CURRENCY = "DASH"
    const val USD_CURRENCY = "USD"

    /** Default currency to use if all default mechanisms fail.  */
    const val DEFAULT_EXCHANGE_CURRENCY = USD_CURRENCY

    /** For requests containing private data, including transaction icon URLs. */
    val PRIVATE_HTTP_CLIENT: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    val HTTP_CLIENT: OkHttpClient = PRIVATE_HTTP_CLIENT.newBuilder()
        .addInterceptor(
            HttpLoggingInterceptor { log.info(it) }.setLevel(HttpLoggingInterceptor.Level.BASIC)
        )
        .build()
    @JvmField
    val HEX: BaseEncoding = BaseEncoding.base16().lowerCase()
    /** The network used for `dash:` URI parsing in this module (mirrors the previous MainNetParams default). */
    @JvmField
    val NETWORK: AddressNetwork = AddressNetwork.DASH_MAINNET
    @JvmField
    val ANYPAY_SCHEME = "pay"
    @JvmField
    val DASH_SCHEME = "dash"
}
