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
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialRedactorTest {
    private fun redact(text: String) = CredentialRedactor.redact(text)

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
        assertEquals("--> GET https://x.test/cb?code=$MASK&state=9", redact("--> GET https://x.test/cb?code=c1&state=9"))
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
            redact("imgur: response: ImgurImg(id=i1, deletehash=dh1, link=https://i.imgur.com/i1.png)")
        )
    }

    @Test
    fun imgurDeleteUrl_isMasked() {
        assertEquals(
            "imgur: delete failed (https://api.imgur.com/3/image/$MASK): timeout",
            redact("imgur: delete failed (https://api.imgur.com/3/image/dh1AbC): timeout")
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
            redact("https://x.onelink.me/a?af_dp=dashpay%3A%2F%2Finvite%3Fdu%3Dbob%26osk%3D00aa11bb%26bh%3D12")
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
            CredentialRedactor.redact("{\"number\":\"6006-1234\",\"accessToken\":\"a1\"}", maskRedemptionValues = false)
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
            "--> POST https://api.ctx.com/api/gift-cards (120-byte body)",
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
            .addInterceptor(CredentialRedactor.httpLoggingInterceptor(fullDetail = true, developerOverride = false) { logged += it })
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
                CredentialRedactor.httpLoggingInterceptor(fullDetail = true, developerOverride = false) {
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

    @Test
    fun httpLoggingInterceptor_onMainnet_logsTheRequestLine_andNoBody() {
        val logged = mutableListOf<String>()

        logOneCall(CredentialRedactor.httpLoggingInterceptor(fullDetail = false, developerOverride = false) { logged += it })

        val text = logged.joinToString("\n")
        assertTrue(text, text.contains("--> GET https://api.example.test/gift-cards/g1"))
        assertTrue(text, text.contains("<-- 200"))
        assertFalse(text, text.contains("6006-1234"))
        assertFalse(text, text.contains("accessToken"))
    }

    @Test
    fun httpLoggingInterceptor_developerOverride_logsBodies_butStillMasksCredentials() {
        val logged = mutableListOf<String>()

        logOneCall(CredentialRedactor.httpLoggingInterceptor(fullDetail = false, developerOverride = true) { logged += it })

        val text = logged.joinToString("\n")
        assertTrue(text, text.contains("6006-1234"))
        assertFalse(text, text.contains("\"a1\""))
    }

    @Test
    fun exchangeRateApiKey_isMaskedInAUrl() {
        assertEquals(
            "--> GET https://v6.exchangerate-api.com/v6/$MASK/latest/USD",
            redact("--> GET https://v6.exchangerate-api.com/v6/cb83a189f4780ccfde2883d6/latest/USD")
        )
    }

    @Test
    fun httpLoggingInterceptor_hostOnlyUrls_dropsThePathAndQuery() {
        val logged = mutableListOf<String>()

        logOneCall(
            CredentialRedactor.httpLoggingInterceptor(fullDetail = false, hostOnlyUrls = true, developerOverride = false) {
                logged += it
            }
        )

        val text = logged.joinToString("\n")
        assertTrue(text, text.contains("--> GET https://api.example.test"))
        assertFalse(text, text.contains("gift-cards"))
    }
}
