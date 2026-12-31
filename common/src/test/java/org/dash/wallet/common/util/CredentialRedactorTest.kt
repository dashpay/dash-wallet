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

package org.dash.wallet.common.util

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.dash.wallet.common.util.CredentialRedactor.MASK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CredentialRedactorTest {
    private val txId = "3f".repeat(32)

    /** As a support report and a mainnet log are redacted. */
    private fun redact(text: String) = CredentialRedactor.redact(text)

    /** As a live log on a test network is redacted. */
    private fun live(text: String) = CredentialRedactor.redact(text, credentialsOnly = true)

    @Test
    fun jsonTokens_areMasked_forEveryServicesSpelling() {
        // CTX refresh, Coinbase OAuth, PiggyCards login.
        assertEquals(
            "{\"accessToken\":\"$MASK\",\"refreshToken\":\"$MASK\"}",
            redact("{\"accessToken\":\"eyJhbGciOi.abc\",\"refreshToken\":\"r-123\"}")
        )
        assertEquals(
            "{\"access_token\":\"$MASK\", \"token_type\":\"Bearer\", \"refresh_token\":\"$MASK\"}",
            redact("{\"access_token\":\"a1\", \"token_type\":\"Bearer\", \"refresh_token\" : \"r1\"}")
        )
        assertEquals(
            "{\"email\":\"a@b.c\",\"password\":\"$MASK\"}",
            redact("{\"email\":\"a@b.c\",\"password\":\"hunter2\"}")
        )
    }

    @Test
    fun jsonValue_withEscapedQuotes_isMaskedWhole() {
        assertEquals("{\"password\":\"$MASK\",\"x\":1}", redact("{\"password\":\"a\\\"b\",\"x\":1}"))
    }

    @Test
    fun oneTimeCodes_andClientSecrets_areMasked() {
        assertEquals("{\"otp\":\"$MASK\"}", redact("{\"otp\":\"123456\"}"))
        assertEquals("{\"generatedPassword\":\"$MASK\"}", redact("{\"generatedPassword\":\"gp\"}"))
        assertEquals(
            "grant_type=refresh_token&refresh_token=$MASK&client_secret=$MASK",
            redact("grant_type=refresh_token&refresh_token=r1&client_secret=s1")
        )
    }

    @Test
    fun loginCodes_areMasked_inFormQueryAndJson_butANumericStatusIsNot() {
        assertEquals("code=$MASK&grant_type=authorization_code", redact("code=c1&grant_type=authorization_code"))
        assertEquals("--> GET https://x.test", redact("--> GET https://x.test/cb?code=c1&state=9"))
        assertEquals("--> GET https://x.test/cb?code=$MASK&state=9", live("--> GET https://x.test/cb?code=c1&state=9"))
        // CTX's email verification.
        assertEquals(
            "{\"email\":\"a@b.c\",\"code\":\"$MASK\"}",
            redact("{\"email\":\"a@b.c\",\"code\":\"123456\"}")
        )
        // PiggyCards' order status: a number, not a credential.
        val status = "{\"code\":200,\"message\":\"ok\"}"
        assertEquals(status, redact(status))
    }

    @Test
    fun imgurDeleteHash_isMasked_asJsonAndInADataClassString() {
        assertEquals("{\"deletehash\":\"$MASK\"}", redact("{\"deletehash\":\"dh1\"}"))
        assertEquals(
            "imgur: response: ImgurImg(id=i1, deletehash=$MASK link=https://i.imgur.com/i1.png)",
            live("imgur: response: ImgurImg(id=i1, deletehash=dh1, link=https://i.imgur.com/i1.png)")
        )
    }

    @Test
    fun imgurDeleteUrl_isMasked() {
        assertEquals(
            "imgur: delete failed (https://api.imgur.com/3/image/$MASK): timeout",
            live("imgur: delete failed (https://api.imgur.com/3/image/dh1AbC): timeout")
        )
    }

    @Test
    fun formValue_isMaskedWhole_whateverItsCharacters() {
        assertEquals("password=$MASK&state=9", redact("password=alpha;omega,x&state=9"))
    }

    @Test
    fun inviteKeys_areMasked_plainAndInsideAnAppsFlyerLink() {
        assertEquals(
            "received direct invite link: dashpay://invite?du=bob&osk=$MASK&bh=12",
            redact("received direct invite link: dashpay://invite?du=bob&osk=00aa11bb&bh=12")
        )
        assertEquals(
            "dashpay://invite?du=alice&assetlocktx=abc&pk=$MASK&islock=dead",
            redact("dashpay://invite?du=alice&assetlocktx=abc&pk=cP5WIf9Key&islock=dead")
        )
        assertEquals(
            "https://x.onelink.me/a?af_dp=dashpay%3A%2F%2Finvite%3Fdu%3Dbob%26osk%3D$MASK%26bh%3D12",
            live("https://x.onelink.me/a?af_dp=dashpay%3A%2F%2Finvite%3Fdu%3Dbob%26osk%3D00aa11bb%26bh%3D12")
        )
    }

    @Test
    fun inviteKey_pk_isMasked_encodedAndAsJson() {
        assertEquals(
            "af_dp=dashpay%3A%2F%2Finvite%3Fdu%3Dalice%26pk%3D$MASK%26islock%3Ddead",
            redact("af_dp=dashpay%3A%2F%2Finvite%3Fdu%3Dalice%26pk%3DcP5WIf9Key%26islock%3Ddead")
        )
        assertEquals("{\"pk\":\"$MASK\"}", redact("{\"pk\":\"cP5WIf9Key\"}"))
    }

    @Test
    fun zenLedgerSignupLink_isMasked() {
        assertEquals(
            "{\"signup_url\":\"$MASK\",\"aggcode\":\"$MASK\"}",
            redact("{\"signup_url\":\"https://app.zenledger.io/signup?agg=a1\",\"aggcode\":\"a1\"}")
        )
    }

    @Test
    fun giftCardValues_areMaskedByDefault_andKeptOnlyWhenAskedTo() {
        val ctx = "{\"id\":\"g1\",\"number\":\"6006-1234\",\"pin\":\"4321\",\"redeemUrl\":\"https://r.example/x\"}"
        assertEquals(
            "{\"id\":\"g1\",\"number\":\"$MASK\",\"pin\":\"$MASK\",\"redeemUrl\":\"$MASK\"}",
            redact(ctx)
        )
        val piggy = "{\"claimCode\":\"C1\",\"claimPin\":\"P1\",\"claimLink\":\"https://c.example\",\"barcodelink\":\"b\"}"
        assertEquals(
            "{\"claimCode\":\"$MASK\",\"claimPin\":\"$MASK\",\"claimLink\":\"$MASK\",\"barcodelink\":\"$MASK\"}",
            redact(piggy)
        )
        // A test network's live log keeps them, but never a credential.
        assertEquals(
            "{\"number\":\"6006-1234\",\"accessToken\":\"$MASK\"}",
            live("{\"number\":\"6006-1234\",\"accessToken\":\"a1\"}")
        )
    }

    @Test
    fun lineRedactor_masksASplitGiftCardValue() {
        val redactor = CredentialRedactor.LineRedactor()
        redactor.redact("  \"pin\":\n")

        assertEquals("    \"$MASK\"\n", redactor.redact("    \"4321\"\n"))
    }

    @Test
    fun credentialHeaders_areMasked() {
        assertEquals("Authorization: $MASK", redact("Authorization: Bearer abc.def"))
        assertEquals("OTP-Token: $MASK", redact("OTP-Token: 123456"))
        assertEquals("x-api-key: $MASK", redact("x-api-key: k-1"))
        assertEquals("CB-2FA-TOKEN: $MASK", redact("CB-2FA-TOKEN: 123456"))
        assertEquals(
            "12-03 10:00:00.000 I/UpholdClient( 123): Cookie: $MASK",
            redact("12-03 10:00:00.000 I/UpholdClient( 123): Cookie: session=s1")
        )
    }

    @Test
    fun bearerValue_isMasked_anywhere() {
        assertEquals("retrying with Bearer $MASK now", redact("retrying with Bearer abc-123_x now"))
    }

    @Test
    fun textWithoutCredentials_isUnchanged() {
        val lines = listOf(
            "--> POST https://spend.ctx.com (120-byte body)",
            "{\"tokens\":[{\"symbol\":\"DASH\"}],\"token_type\":\"Bearer\"}",
            "SDK balance 12345 duffs, source=sdk",
            ""
        )
        lines.forEach { assertEquals(it, redact(it)) }
    }

    @Test
    fun httpLoggingInterceptor_masksBodiesAndHeaders_beforeTheSinkSeesThem() {
        val logged = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                CredentialRedactor.httpLoggingInterceptor(true, debugBuild = true, developerOverride = false) {
                    logged += it
                }
            )
            .addInterceptor { chain ->
                // Stands in for the server: answers a refresh with new tokens.
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Set-Cookie", "sid=s1")
                    .body(
                        "{\"accessToken\":\"new-a\",\"refreshToken\":\"new-r\"}"
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()

        client.newCall(
            Request.Builder()
                .url("https://api.example.test/refresh-token")
                .header("Authorization", "Bearer old-a")
                .header("x-api-key", "k-1")
                .post("{\"refreshToken\":\"old-r\"}".toRequestBody("application/json".toMediaType()))
                .build()
        ).execute().use { it.body?.string() }

        val text = logged.joinToString("\n")
        listOf("old-a", "old-r", "new-a", "new-r", "k-1", "sid=s1").forEach {
            assertFalse("$it reached the log:\n$text", text.contains(it))
        }
        assertTrue(text, text.contains("/refresh-token"))
    }

    @Test
    fun httpLoggingInterceptor_onATestNetwork_keepsGiftCardValues_butNotCredentials() {
        val logged = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(
                CredentialRedactor.httpLoggingInterceptor(true, debugBuild = true, developerOverride = false) {
                    logged += it
                }
            )
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        "{\"number\":\"6006-1234\",\"pin\":\"4321\",\"accessToken\":\"a1\"}"
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()

        client.newCall(Request.Builder().url("https://staging.example.test/gift-cards/g1").build())
            .execute().use { it.body?.string() }

        val text = logged.joinToString("\n")
        assertTrue(text, text.contains("6006-1234") && text.contains("4321"))
        assertFalse(text, text.contains("\"a1\""))
    }

    @Test
    fun lineRedactor_masksAJsonValue_onTheLineAfterItsKey() {
        val redactor = CredentialRedactor.LineRedactor()
        val lines = listOf("{\n", "  \"refreshToken\":\n", "\n", "    \"live-refresh-token\",\n", "  \"name\": \"x\"\n", "}\n")

        val out = lines.joinToString("") { redactor.redact(it) }

        assertEquals("{\n  \"refreshToken\":\n\n    \"$MASK\",\n  \"name\": \"x\"\n}\n", out)
    }

    @Test
    fun lineRedactor_masksTheValue_afterALogPrefix() {
        val redactor = CredentialRedactor.LineRedactor()

        redactor.redact("12-03 10:00:00.000 I/okhttp( 1): {\"refreshToken\":\n")

        assertEquals(
            "12-03 10:00:00.000 I/okhttp( 1): \"$MASK\"}\n",
            redactor.redact("12-03 10:00:00.000 I/okhttp( 1): \"live-refresh-token\"}\n")
        )
    }

    @Test
    fun lineRedactor_masksANumber_onTheLineAfterItsKey() {
        listOf("", "12-03 10:00:00.000 I/okhttp( 1): ", "10:00:00 [OkHttp 1] UpholdClient - ").forEach { prefix ->
            listOf("1.2345", "7", "-1.5E-8").forEach { number ->
                val redactor = CredentialRedactor.LineRedactor()
                redactor.redact("$prefix\"amount\":\n")
                assertEquals("$prefix\n", redactor.redact("$prefix\n"))

                val out = redactor.redact("$prefix  $number, \"pin\": \"9876\", \"currency\": \"DASH\"\n")

                assertTrue(out, out.endsWith("  \"$MASK\", \"pin\":\"$MASK\", \"currency\": \"DASH\"\n"))
                assertFalse(out, out.contains(number) && number != "7" || out.contains("9876"))
            }
        }
    }

    @Test
    fun lineRedactor_masksInsideAnObject_onTheLineAfterItsKey() {
        val redactor = CredentialRedactor.LineRedactor()
        redactor.redact("\"amount\":\n")

        assertEquals(
            "{\"value\":\"$MASK\", \"currency\": \"DASH\"}\n",
            redactor.redact("{\"value\": \"1.2\", \"currency\": \"DASH\"}\n")
        )
    }

    @Test
    fun lineRedactor_leavesTheNextLine_whenTheKeyHadItsValue() {
        val redactor = CredentialRedactor.LineRedactor()

        assertEquals("{\"otp\":\"$MASK\"}\n", redactor.redact("{\"otp\":\"1\"}\n"))
        assertEquals("\"not a secret\"\n", redactor.redact("\"not a secret\"\n"))
    }

    /** Calls a stand-in server that answers with a gift card and a token, through [interceptor]. */
    private fun logOneCall(interceptor: okhttp3.Interceptor) {
        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        "{\"number\":\"6006-1234\",\"accessToken\":\"a1\"}"
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()
        client.newCall(Request.Builder().url("https://api.example.test/gift-cards/g1").build())
            .execute().use { it.body?.string() }
    }

    /** The text [logOneCall] leaves in the log under one combination of the policy's inputs. */
    private fun loggedText(fullDetail: Boolean, debugBuild: Boolean, developerOverride: Boolean): String {
        val logged = mutableListOf<String>()
        logOneCall(
            CredentialRedactor.httpLoggingInterceptor(fullDetail, debugBuild, developerOverride) { logged += it }
        )
        return logged.joinToString("\n")
    }

    @Test
    fun httpLoggingInterceptor_logsOnlyTheServerAndTheResult_byDefault() {
        // Mainnet in any build, and a test network in a release build.
        listOf(
            loggedText(fullDetail = false, debugBuild = true, developerOverride = false),
            loggedText(fullDetail = false, debugBuild = false, developerOverride = false),
            loggedText(fullDetail = true, debugBuild = false, developerOverride = false)
        ).forEach { text ->
            val lines = text.lines()
            assertEquals(text, 2, lines.size)
            assertEquals("--> GET https://api.example.test", lines[0])
            assertTrue(text, lines[1].matches(Regex("<-- 200 GET https://api\\.example\\.test \\(\\d+ms\\)")))
        }
    }

    @Test
    fun httpLoggingInterceptor_logsAFailuresTypeOnly_andRethrowsIt() {
        val logged = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(CredentialRedactor.httpLoggingInterceptor(false, false, false) { logged += it })
            .addInterceptor { throw IOException("no route to /invoice/private") }
            .build()

        val thrown = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url("https://u:p@pay.example.test/invoice/private").build()).execute()
        }

        assertEquals("no route to /invoice/private", thrown.message)
        val text = logged.joinToString("\n")
        assertTrue(text, text.contains("<-- FAILED GET https://pay.example.test"))
        assertTrue(text, text.contains("IOException"))
        assertFalse(text, text.contains("private") || text.contains("u:p"))
    }

    @Test
    fun httpLoggingInterceptor_developerOverrideOnMainnet_logsBodies_withPrivateValuesMasked() {
        val text = loggedText(fullDetail = false, debugBuild = true, developerOverride = true)

        assertTrue(text, text.contains("\"number\":\"$MASK\""))
        assertFalse(text, text.contains("6006-1234") || text.contains("\"a1\""))
        assertFalse("URLs stay host-only: $text", text.contains("/gift-cards"))
    }

    @Test
    fun exchangeRateApiKey_isMaskedInAUrl() {
        assertEquals(
            "--> GET https://v6.exchangerate-api.com/v6/$MASK/latest/USD",
            live("--> GET https://v6.exchangerate-api.com/v6/cb83a189f4780ccfde2883d6/latest/USD")
        )
    }

    @Test
    fun orderNumbers_andTransactionIds_surviveRedaction_whileTheCardNextToThemIsMasked() {
        // The app's own lines, for both providers.
        listOf(
            "CTXSpendRepository - CTX order 8f1c2d3e-1111-4a5b-9c8d-1234567890ab created: unpaid",
            "PiggyCardsRepository - PiggyCards order 104233 created",
            "GiftCardDetailsViewModel - CTXSpend order 8f1c2d3e-1111-4a5b-9c8d-1234567890ab for tx $txId: PAID",
            "PiggyCards returned no gift card for order 104233, tx $txId",
            "saving 2 gift cards for tx $txId, order [104233]"
        ).forEach { assertEquals(it, redact(it)) }

        assertEquals(
            "{\"id\":\"104233\",\"number\":\"$MASK\",\"pin\":\"$MASK\"}",
            redact("{\"id\":\"104233\",\"number\":\"6006491234567890\",\"pin\":\"4321\"}")
        )
        // 12.1.1's request lines named the order in the path.
        assertEquals(
            "--> GET https://spend.ctx.com/gift-cards/8f1c2d3e-1111",
            redact("--> GET https://spend.ctx.com/gift-cards/8f1c2d3e-1111?x=1")
        )
        assertEquals(
            "<-- 200 https://api.piggy.cards/dash/v1/orders/104233 (90ms)",
            redact("<-- 200 https://api.piggy.cards/dash/v1/orders/104233 (90ms)")
        )
    }

    @Test
    fun aUrlUnderAnOrder_isNotAnOrderNumber() {
        assertEquals("https://spend.ctx.com", redact("https://spend.ctx.com/gift-cards/8f1c2d3e/barcode"))
        assertEquals("https://evil.example", redact("https://evil.example/gift-cards/8f1c2d3e"))
    }

    @Test
    fun giftCardValues_ofOlderLogs_areMasked() {
        assertEquals("{\"barcodeContent\":\"$MASK\"}", redact("{\"barcodeContent\":\"6006491234567890\"}"))
        assertEquals("cardNumber: $MASK", redact("cardNumber: 6006491234567890"))
        assertEquals("cardPin: N/A", redact("cardPin: N/A"))
        listOf(
            "CTXSpend: saving barcode for: https://b.example/6006491234567890.png",
            "PiggyCards: saving barcode for: https://b.example/6006491234567890.png",
            "ScanBarcode returned null: https://b.example/6006491234567890.png",
            "Failed to resize and decode barcode: https://b.example/6006491234567890.png",
            "Failed to save barcode for 6006491234567890"
        ).forEach { assertFalse(redact(it), redact(it).contains("600649")) }
        assertEquals("Failed to save barcode for card 0", redact("Failed to save barcode for card 0"))
    }

    @Test
    fun urls_areCutToTheirHost_andNeverKeepAUserAndPassword() {
        assertEquals("send tx to https://pay.example", redact("send tx to https://u:p@pay.example/i/ab12"))
        assertEquals("host https://1.2.3.4:1443 up", redact("host https://1.2.3.4:1443 up"))
        assertEquals("(submitted to https://pay.example", redact("(submitted to https://pay.example/i/ab12)"))
        assertEquals("a https:\\/\\/pay.example", redact("a https:\\/\\/pay.example\\/i\\/ab12"))
        assertEquals("zenledger: https://app.zenledger.io", redact("zenledger: https://app.zenledger.io/import/ab12"))
        assertEquals("invite = https://dashpay.onelink.me", redact("invite = https://dashpay.onelink.me/Xy12/ab"))
        assertEquals("trying to send tx to bt:$MASK", redact("trying to send tx to bt:AABBCCDDEEFF/invoice/1234"))
        // CryptoId's balance request carried an API key.
        assertEquals("GET https://cryptoid.info", redact("GET https://cryptoid.info/dash/api.dws?q=x&key=k1"))
        // A payment link percent-encodes its invoice.
        assertEquals(
            "r=https%3A%2F%2Fpay.example&x=1",
            redact("r=https%3A%2F%2Fu%3Ap%40pay.example%2Fi%2Fab12&x=1")
        )
        // On a test network the URL stays, without its user and password.
        assertEquals("GET https://pay.example/i/ab12", live("GET https://u:p@pay.example/i/ab12"))
        assertEquals("r=https%3A%2F%2Fpay.example%2Fi", live("r=https%3A%2F%2Fu%3Ap%40pay.example%2Fi"))
    }

    @Test
    fun rawScannedInput_andLinks_ofOlderLogs_areMasked() {
        listOf(
            "problem processing private-input",
            "got invalid bitcoin uri: 'private-input'",
            "got invalid uri: 'private-input'",
            "got invalid address: 'private-input'",
            "cannot base64url-decode: private-input",
            "Processing deep link: private-input",
            "Found deep link in key 'af_dp': private-input"
        ).forEach { line ->
            val out = redact(line)
            assertFalse(out, out.contains("private-input"))
            assertTrue(out, out.endsWith(MASK))
        }
        assertEquals("got invalid address", redact("got invalid address"))
    }

    @Test
    fun coinbaseTokens_ofOlderLogs_areMasked() {
        assertEquals(" --- lastCoinbaseAccessToken --- $MASK", redact(" --- lastCoinbaseAccessToken --- abc.def"))
        assertEquals(" === lastCoinbaseRefreshToken === $MASK", redact(" === lastCoinbaseRefreshToken === r-1"))
    }

    @Test
    fun swapAmounts_andDestinations_ofOlderLogs_areMasked() {
        val address = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"
        listOf(
            "commitSwapTransaction(t-1, SwapTradeUIModel(amount=1.2345, destinationAddress=$address)",
            "quote = SwapQuote(expectedAmountOut=1.2345, memo==:BTC.BTC:$address)",
            "quote: SwapQuote(expectedAmountOut=1.2345, destination=$address)",
            "quote.amount 1.2345 vs 1.2345 $address",
            "setting amount: 1.2345 DASH: $address",
            "MayaBlockchainApiImpl - memo: =:BTC.BTC:$address:1.2345",
            "maya swap memo too long: 91 bytes (max 80): =:BTC.BTC:$address:1.2345",
            "maya max sell: re-quoting at the measured max deposit 1.2345 (was 1.2345)",
            "maya max sell aborted: quoted 1.2345 duffs exceeds the 1.2345 duffs now depositable",
            "swapkit deposit: 1.2345 DASH to $address",
            "swapkit max sell: quoting the measured max deposit 1.2345 (balance 1.2345) $address",
            "swapkit max sell aborted: 1.2345 now depositable < quoted 1.2345 $address",
            "onContinueClicked: amount 1.2345 BTC.BTC rejected: $address",
            "DEX buy: receive screen for asset=BTC.BTC sellAmount=1.2345 deposit=$address",
            "DEX buy: continue for asset=BTC.BTC sellAmount=1.2345 $address",
            "deposit address changed on route refresh: $address -> $address 1.2345",
            "createBuyOrder failed: cannot send 1.2345 to $address",
            "found an error: 1.2345 is too low for $address",
            "swapkit track($address) HTTP 500: {\"message\":\"1.2345\"}",
            "swapkit track($address): java.io.IOException: 1.2345",
            "swapkit postSwap(r-1): java.lang.IllegalStateException: 1.2345 $address",
            "swapkit fee skipped: type=network amount=1.2345 asset=$address",
            "non-Maya deposit route returned a memo; not encoding it: 1.2345 $address",
            "maya swap deposit $txId failed shape verification: VOUT0 pays $address 1.2345",
            "maya swap deposit $txId: broadcasting (1.2345 $address)",
            "--> GET https://mayanode.mayachain.info/mayachain/quote/swap?amount=1.2345&destination=$address",
            "maya: response: Response{code=200, url=https://mayanode.example/q?amount=1.2345&destination=$address}",
            "{\"sellAmount\":\"1.2345\",\"destinationAddress\":\"$address\"}",
            "{\"expected_amount_out\":1.2345,\"memo\":\"=:BTC.BTC:$address\"}"
        ).forEach { line ->
            val out = redact(line)
            assertFalse(out, out.contains(address) || out.contains("1.2345"))
            assertTrue(out, !line.contains(txId) || out.contains(txId))
        }
        assertEquals("swapkit track($txId $MASK", redact("swapkit track($txId) HTTP 500: {}"))
    }

    @Test
    fun swapLines_ofThisVersion_stayReadable() {
        listOf(
            "commitSwapTransaction t-1: DASH -> BTC.BTC",
            "maya: quote received, error: null",
            "maya swap memo of 71 bytes",
            "maya swap memo too long: 91 bytes (max 80)",
            "maya max sell: re-quoting at the measured max deposit",
            "maya max sell aborted: less is depositable now than was quoted",
            "maya: response: HTTP 200",
            "maya swap deposit $txId: broadcasting",
            "maya swap deposit $txId has the wrong shape: VOUT0 pays $MASK",
            "swapkit deposit started: DASH for BTC.BTC",
            "swapkit max sell: quoting the measured max deposit",
            "swapkit max sell aborted: less is depositable now than was quoted",
            "swapkit track $txId HTTP 500, error: internalServerError",
            "swapkit postSwap(r-1) failed: java.net.SocketTimeoutException: timeout",
            "onContinueClicked: amount of BTC.BTC rejected: noRoutesFound",
            "createBuyOrder failed, provider error: noRoutesFound",
            "DEX buy: continue for asset=BTC.BTC"
        ).forEach { assertEquals(it, redact(it)) }
    }

    @Test
    fun paymentLinks_areMasked_andOtherColonsAreNot() {
        val address = "yjSvwyLB5X4dqQqVMPMu6UdrFpYZ3u9v5U"
        assertEquals("{\"payTo\":\"dash:$MASK\"}", redact("{\"payTo\":\"dash:$address?amount=1.2345\"}"))
        assertEquals("{\"DASH.DASH\":\"dash:$MASK\"}", redact("{\"DASH.DASH\":\"dash:?r=https://p.example/i\"}"))
        assertEquals("opened bitcoin:$MASK", redact("opened bitcoin:$address?amount=1.2345"))
        listOf("dash::sml::quorum synced", "dash: ready", "tx:$txId", "dash-spv:peer").forEach {
            assertEquals(it, redact(it))
        }
    }

    @Test
    fun coinbaseTransferAmounts_ofOlderLogs_areMasked() {
        assertEquals("Amount received - DASH: $MASK", redact("Amount received - DASH: '1.23', Fiat: '45', x: true"))
        assertEquals("Raw values - dashInStr: $MASK", redact("Raw values - dashInStr: '1.23', amountFiat: '45'"))
    }

    @Test
    fun rawInput_inAParsersLineAndTrace_isMasked() {
        val key = "cVt4o7BGAig1UXywgGSmARhxMdzP5qvQsxKkSsc1XEkw3tDTQFpy"
        val log = """
            12:00:00 [main] BitcoinPaymentIntentParser - cannot classify as BTC address: '$key'
            12:00:00 [main] MayaAddressInputFragment - problem processing $key
            org.dash.wallet.PaymentIntentParserException: java.lang.IllegalArgumentException: $key
            	at org.dash.wallet.X.parse(X.kt:59)
            Caused by: java.lang.IllegalArgumentException: $key
            	... 12 common frames omitted
            12:00:01 [main] X - java.lang.IllegalArgumentException: Unknown network id: n1
            org.dash.wallet.common.payments.parsers.AddressFormatException: not a valid BTC address: $key
            org.dash.wallet.common.payments.parsers.PaymentURI${'$'}ParseException: bad token $key
        """.trimIndent()

        val out = CredentialRedactor.redactLines(log)

        assertFalse(out, out.contains(key))
        assertTrue(out, out.contains("at org.dash.wallet.X.parse(X.kt:59)"))
        assertTrue("an unrelated exception keeps its message", out.contains("Unknown network id: n1"))
        // This version's exception and log line carry no input.
        listOf(
            "org.dash.wallet.common.payments.parsers.PaymentIntentParserException: InvalidPaymentURL",
            "cannot classify as BTC address: input of 52 chars"
        ).forEach { assertEquals(it, redact(it)) }
    }

    @Test
    fun rawInputWithLineBreaks_isMaskedUpToTheNextEntry() {
        val words = listOf("legal winner thank", "year wave sausage", "worth useful")
        val log = """
            12:00:00 [main] DashPaymentIntentParser - cannot classify: '${words[0]}
            ${words[1]}

            ${words[2]}'
            12:00:00 [main] WalletFragment - got invalid address
            org.dash.wallet.PaymentIntentParserException: java.lang.IllegalArgumentException: ${words[0]}
            ${words[1]}
            	at org.dash.wallet.X.parse(X.kt:59)
            Caused by: java.lang.IllegalArgumentException: ${words[0]}
            ${words[1]}
            	... 12 common frames omitted
            12:00:01 [main] X - next entry
            and its second line
        """.trimIndent()

        val out = CredentialRedactor.redactLines(log)

        words.forEach { assertFalse(out, out.contains(it)) }
        listOf(
            "at org.dash.wallet.X.parse(X.kt:59)",
            "Caused by: java.lang.IllegalArgumentException: $MASK",
            "X - next entry\nand its second line"
        ).forEach { assertTrue(out, out.contains(it)) }
    }

    @Test
    fun rawInputWithLineBreaks_inLogcat_isMasked() {
        // logcat repeats the prefix on every line of an entry.
        val tag = "12-30 12:00:00.123 I/DashPaymentIntentParser( 4321): "
        val next = "12-30 12:00:00.124 I/WalletFragment( 4321): [main] next entry"
        val out = CredentialRedactor.redactLines("$tag[main] cannot classify: 'legal winner\n${tag}thank year'\n$next")

        assertFalse(out, out.contains("legal winner") || out.contains("thank year"))
        assertTrue(out, out.endsWith(next))
    }

    @Test
    fun upholdAndCoinbaseTransfers_ofOlderLogs_areMasked() {
        val address = "XnzhQwVfaKQmNLfDwLBJWKhAwjZaDQEYFf"
        listOf(
            "{\"denomination\":{\"amount\":\"1.23\",\"currency\":\"DASH\"},\"destination\":\"$address\"}",
            "{\"id\":\"tx-1\",\"origin\":{\"base\":\"1.23\",\"amount\":1.23,\"fee\":1.23,\"username\":\"sam\"}}",
            "{\"id\":\"card-1\",\"address\":{\"dash\":\"$address\"},\"available\":\"1.23\",\"balance\":\"1.23\"}",
            "{\"id\":\"$address\",\"network\":\"dash\"}",
            "{\"amount\":\"1.23\",\"currency\":\"DASH\",\"to\":\"$address\",\"type\":\"send\"}"
        ).forEach { body ->
            val out = redact(body)
            listOf("1.23", address, "sam").forEach { assertFalse(out, out.contains(it)) }
        }
        val kept = "{\"id\":\"tx-1\",\"status\":\"pending\",\"type\":\"withdrawal\",\"currency\":\"DASH\"}"
        assertEquals(kept, redact(kept))
    }
}
