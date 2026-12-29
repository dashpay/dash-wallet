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

package de.schildbach.wallet.service.platform.sdk

import org.dashj.platform.dpp.identifier.Identifier

/**
 * The Kotlin SDK's document search (`sdk.documents.search`) against the DashPay contract. Boots
 * the SDK on demand and fetches the DashPay
 * [org.dashfoundation.dashsdk.queries.DataContractRef] once per SDK handle.
 *
 * Native calls only: the mapping of what it returns is in [SdkProfileMapping] and
 * [SdkContactRequestMapping], which host unit tests cover.
 */
internal class DashSdkDashPayDocumentSearch(
    private val service: DashSdkService,
    private val dashPayContractId: () -> Identifier?
) {
    private var cachedContract: org.dashfoundation.dashsdk.queries.DataContractRef? = null
    private var cachedForSdk: org.dashfoundation.dashsdk.Sdk? = null

    private suspend fun sdk(): org.dashfoundation.dashsdk.Sdk {
        service.ensureStarted()
        return checkNotNull(service.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
    }

    private suspend fun contract(sdk: org.dashfoundation.dashsdk.Sdk): org.dashfoundation.dashsdk.queries.DataContractRef {
        synchronized(this) {
            cachedContract?.takeIf { cachedForSdk === sdk }?.let { return it }
        }
        val id = checkNotNull(dashPayContractId()) { "DashPay contract id unavailable" }
        val fetched = sdk.contracts.fetch(id.toString())
        synchronized(this) {
            // A racing fetch may have won; keep the first and close ours.
            val existing = cachedContract?.takeIf { cachedForSdk === sdk }
            if (existing != null) {
                fetched.close()
                return existing
            }
            cachedContract = fetched
            cachedForSdk = sdk
            return fetched
        }
    }

    /**
     * Search [documentType] documents. [whereJson] and [orderByJson] are rs-sdk-ffi where/order
     * clause arrays (`[{field, operator, value}]` / `[{field, ascending}]`); limit 0 is the
     * server default. Returns the search payload JSON, or null if the SDK returned no payload.
     */
    suspend fun search(documentType: String, whereJson: String, orderByJson: String?, limit: Int): String? {
        val sdk = sdk()
        return sdk.documents.search(
            contract = contract(sdk),
            documentType = documentType,
            whereJson = whereJson,
            orderByJson = orderByJson,
            limit = limit
        )
    }
}
