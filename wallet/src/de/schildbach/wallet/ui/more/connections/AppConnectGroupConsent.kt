/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections

import org.bitcoinj.core.Base58
import org.json.JSONArray
import org.json.JSONObject

private fun JSONArray.uniqueIds(): Set<String> {
    val entries = (0 until length()).map { index ->
        getString(index).also { check(Base58.decode(it).size == 32) { "Invalid stored group identifier" } }
    }
    return entries.toSet().also { check(it.size == entries.size) { "Duplicate stored group admins" } }
}

/**
 * The scopes of the contract groups a grant was approved for. Missing legacy metadata requires new
 * consent; malformed metadata is never treated as missing.
 *
 * Under the iOS consent model only the owner and the admins are read and compared. A record written
 * before it also lists the group's members (`contracts`, `documentTypes`, `tokens`); those are no
 * longer part of the approved scope and are ignored.
 */
internal fun readApprovedGroupScopes(record: JSONObject?): Map<String, ConnectGroup>? {
    if (record == null || !record.has("groupScopes")) return null
    val scopes = record.getJSONObject("groupScopes")
    return scopes.keys().asSequence().associateWith { id ->
        val group = scopes.getJSONObject(id)
        val owner = group.getString("ownerId")
        ConnectGroup(Base58.decode(id), Base58.decode(owner), group.getJSONArray("adminIds").uniqueIds().map { Base58.decode(it) })
            .also { check(it.id.size == 32 && it.ownerId.size == 32) { "Invalid stored group identifier" } }
    }
}

/** What a group grant was approved for: the owner and the admins (sorted), not the members. */
internal data class GroupAuthorizationScope(val ownerId: String, val adminIds: List<String>)

internal fun ConnectGroup?.authorizationScope(): GroupAuthorizationScope? =
    this?.let { group -> GroupAuthorizationScope(Base58.encode(group.ownerId), group.adminIds.map { Base58.encode(it) }.sorted()) }

private fun AppConnectPlan.selectedGroups() = selectedAuth.map { grants[it] }.filter { it.kind == 2 }
    .map { Base58.encode(it.id) }.toSet()

/** A selected key is bound to a group whose admins can add contracts without asking (the sheet warns). */
internal val AppConnectPlan.administeredGroupSelected: Boolean
    get() = selectedGroups().any { groupScopes[it]?.administered != false }

internal val AppConnectPlan.requiresGroupReapproval: Boolean
    get() = recovering && selectedGroups().any {
        previousGroupScopes?.get(it) == null ||
            previousGroupScopes?.get(it).authorizationScope() != groupScopes[it].authorizationScope()
    }

/** Bind the displayed recovery terms to the saved approval, not just another fresh network read. */
internal fun AppConnectPlan.requireStoredGroupConsent(record: JSONObject?) {
    val ids = selectedGroups()
    if (ids.isEmpty()) return
    val stored = readApprovedGroupScopes(record)
    if (recovering != (record != null) || ids.any {
        previousGroupScopes?.get(it).authorizationScope() != stored?.get(it).authorizationScope()
    }) throw GroupScopeChangedException()
    check(!requiresGroupReapproval || groupScopeChangeApproved) {
        "Acknowledge the updated group scope before approving this recovered request."
    }
}
