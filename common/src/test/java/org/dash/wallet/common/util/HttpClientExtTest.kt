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

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException

/** A failed call's exception is logged by callers, so it may not repeat the server's reason phrase. */
class HttpClientExtTest {
    private fun failed() = Response.Builder()
        .request(Request.Builder().url("https://pay.example/i/private-token").build())
        .protocol(Protocol.HTTP_1_1)
        .code(500)
        .message("failed for /i/private-token")
        .body("".toResponseBody())
        .build()

    @Test
    fun anOkHttpError_namesOnlyItsStatusCode() {
        val ex = assertThrows(IOException::class.java) { failed().ensureSuccessful() }

        assertEquals("HTTP error: 500", ex.message)
    }

    @Test
    fun aRetrofitError_keepsItsCodeAndErrorBody_withoutTheReasonPhrase() {
        val response = retrofit2.Response.error<Unit>("{\"code\":1}".toResponseBody(), failed())

        val ex = assertThrows(HttpException::class.java) { response.ensureSuccessful() }

        assertEquals(500, ex.code())
        assertEquals("{\"code\":1}", ex.response()?.errorBody()?.string())
        assertFalse(ex.toString(), ex.toString().contains("private-token"))
    }
}
