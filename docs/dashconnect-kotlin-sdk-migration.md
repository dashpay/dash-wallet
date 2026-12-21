# DashConnect: moving from kotlin-platform to the Kotlin SDK

Status: plan, 2026-10-28. Branch: `docs/dashconnect-sdk-migration` (first based on `feat/kotlin-sdk-phase-1`; now on
[#1716](https://github.com/dashpay/dash-wallet/pull/1716)'s branch; from 2026-12-15 on
[#1834](https://github.com/dashpay/dash-wallet/pull/1834); since 2026-12-16 on `feat/kotlin-sdk-phase-2`, which
contains #1834 (squash-merged as `d6b983ecc`, SDK 5.2.0-int05) and #1716 (`77f5aed4a`); since 2026-12-18 it also
contains [#1847](https://github.com/dashpay/dash-wallet/pull/1847), and since 2026-12-21
[#1751](https://github.com/dashpay/dash-wallet/pull/1751), both merged in via master).

Updated 2026-12-13 for SDK 5.2.0-int05 (see [Phase 0 results, int05](#phase-0-results-int05-2026-12-13)). The five
bindings are written and all are in int05 (`5.2.0-int05-20261214.014846-1`, on
[#1834](https://github.com/dashpay/dash-wallet/pull/1834), which int05 also needs for its new-identity key port):
PR-2 is dashpay/platform#6902 (merged), PR-3 #6904 (merged), PR-6 #6906 (draft), PR-7 #6905 (open) and PR-8 #6910
(draft). A testnet probe passed all of them, including phase 0 check 3 (the delegating signer) and the response-document
round trip. Still open in phase 0: a key registered on the legacy path. New findings are in the results and in
[Open questions](#open-questions). Phases 2–5 were then built and run against a real DashConnect client on testnet
(see [Port test results](#port-test-results-2026-12-13)); they are in this PR (#1707), on `feat/kotlin-sdk-phase-2`
(which contains #1834, squash-merged as `d6b983ecc`, since 2026-12-18 #1847 and since 2026-12-21 #1751, both merged
in via master).

Updated 2026-12-09 with the phase 0 results (see [Phase 0 results](#phase-0-results-2026-12-09)). PR-4 and PR-5 are
not needed; PR-6 is confirmed. The SDK derives the same app keys as the wallet, and `KeystoreSigner` signs with the
keys of a dashj-created identity. Two port requirements came out of it: check `disabled_at` on a returned contract
key, and allow for the SDK's 31-minute proof-time tolerance. The response-document round trip and the lookup of a
key registered on the legacy path are still open.

Updated 2026-12-08: Android follows iOS ADR-0080 ([decision 5](#decisions-2026-11-17)). After the cutover DashConnect
answers only `dashpay://connect`; `dash-key:` and `dash-st:` are refused on every network, and token purchase is
dropped. With it go PR-1, the `dash-st:` parser checks, the purchase-signing key setup and DashConnect's only call into
`addMissingKeys`. Items dropped for this are marked "dropped 2026-12-08 (ADR-0080)" below.

Refreshed for 5.2.0-int04 on 2026-12-08. The base now pins `dashSdkVersion = '5.2.0-int04-20261207.013613-1'`:
v5.2-dev at `075a0647cd` plus carries (recipe `HashEngineering/dash-wallet-qa` `recipes/platform/5.2.0-int04.yaml`).
The Kotlin claims below were checked against the int04 sources jar, and the Rust claims against a `dashpay/platform`
checkout at `075a0647cd`. What changed for DashConnect since int36:

- `DocumentTransactions.delete` lost its `signingKeyId` parameter: Rust now picks the key for document delete and
  delete-by-values (#6228). So PR-6's binding needs no key parameter, and the wallet no longer chooses the delete key.
- `ParsedBatchedTransition.Token.amount` is a `DirectPurchase`'s total agreed price, and `tokenCount` its count. int36
  had this too (the parser sources are identical); the plan had missed it. Moot since PR-1 was dropped 2026-12-08
  (ADR-0080).
- #5683 (refetch the identity before an identity update) and #5823 are in int04. Kotlin binds #5823's unproven
  `getRecentStateTransitionStatus`, and a proved `getStateTransitionStatusByHash`, through the new `PlatformBlocks`;
  it does not bind `state_transition_outcome`.
- PR-2 (#5421), PR-3 (#5715) and PR-6 (#5419) still have no Kotlin binding in int04 (bound in int05, 2026-12-13).
- #5588 merged on 2026-12-07, after `075a0647cd`, so it is not in int04.
- Found while checking, true of int36 too: `SignerNative` is `internal`, so wallet Kotlin cannot register its own
  `NativeSignerBridge` (see [Signing](#signing)). The delegating signer needs a small SDK change after all: **PR-7**,
  added 2026-12-08, which HashEngineering writes (now dashpay/platform#6905, in int05).
- The iOS section was rechecked on 2026-12-08 against iOS `develop` @ `2540c0d8e` (see
  [How dashwallet-ios does it](#how-dashwallet-ios-does-it-rechecked-2026-12-08)). iOS no longer answers `dash-key:` or
  `dash-st:` and has no token purchase (ADR-0080, Proposed), judges request age by the device clock (ADR-0079,
  Proposed), and no longer picks the delete key. Android follows ADR-0080 (decision 5). New, proposed: **PR-8**, a
  protocol-version read that reports failure.

Updated 2026-11-12 for SDK 5.1.0-int36. `feat/kotlin-sdk-phase-1`, and so this branch, pins
`dashSdkVersion = '5.1.0-int36-20261106.165805-1'`. The `dash-st:` decoder (PR-1,
`StateTransitionParser` from v5.1-dev `97f51a2bb`, Rust #4273/#4584) is in the int36 AAR, so the int32 backport is
no longer needed. PR-1 is available but unverified: nobody has run it on a real `dash-st:` link or on the test
vectors, and it closes only once phase 0 shows it exposes the agreed price as a typed field and parses the vectors
correctly (PR-1 dropped 2026-12-08, ADR-0080). PR-2 and PR-3 still block. Key registration through
`BlockchainIdentity.addMissingKeys` and the identity-key backfill are now covered too.

Updated 2026-11-17 for recent `dashpay/platform` PRs (see
[Upstream status](#upstream-status-2026-11-17)). int36 is built from `v5.1-dev @ 9766bab24a` and already has
#5491 (`fetchContractKeys` returns the proved keys; PR-4 not needed, phase 0, 2026-12-09) and #5649 (the SDK derives
DashConnect app keys). PR-2 shrinks to a JNI binding of #5421 plus the member query. PR-3 still has no PR.

Updated 2026-11-17 again from how dashwallet-ios does DashConnect (`develop` @ `b2f006996`, SwiftDashSDK pinned
to platform `dabbec09c9`; see [How dashwallet-ios does it](#how-dashwallet-ios-does-it-rechecked-2026-12-08)). The Rust for
PR-3 already exists (#5715, which returns `blockTimeMs`), so PR-3 becomes a Kotlin/JNI binding. New **PR-6**: the
response document is index-only, so it is deleted by its values (#5419), which Kotlin has no binding for. PR-2 can
shrink to the #5421 binding alone if Android adopts iOS's consent model (an open question). PR-5 is probably not
needed for the calls it named (confirmed by phase 0, 2026-12-09).

Updated 2026-11-17 with the maintainer's answers to the three open questions (see [Decisions](#decisions-2026-11-17)).
HashEngineering writes the Kotlin/JNI bindings for PR-2 (#5421), PR-3 (#5715) and PR-6 (#5419), and since 2026-12-08
PR-7 (a public signer handle for a wallet `NativeSignerBridge`). Android adopts
iOS's contract-group consent model, so PR-2 is the #5421 binding alone and there is no member query. DashConnect does
not run before the cutover: one SDK implementation, no legacy path, and the kotlin-platform calls go in the same
change.

DashConnect v2 (merged from #1604) sends every Platform read and write through the legacy
kotlin-platform SDK (`org.dashj.platform.*`, `libsdklib.so`, dpp `5.0.1`). The new Kotlin SDK
(`org.dashfoundation.dashsdk`, `dash-sdk-android` 5.2.0-int04) is not called by any
DashConnect code. This plan moves DashConnect onto the new SDK and marks the points where
`dashpay/platform` needs a PR first.

## Decisions (2026-11-17)

The maintainer answered the plan's three open questions, and settled how DashConnect looks before the cutover:

1. **Bindings.** HashEngineering writes the Kotlin/JNI bindings: PR-2 (#5421), PR-3 (#5715), PR-6 (#5419) and
   PR-7 (a public signer handle for a wallet `NativeSignerBridge`; added 2026-12-08, see [Signing](#signing)).
   PR-4 and PR-5 depended on the phase 0 checks, which found neither needed (2026-12-09). (PR-1 was dropped with
   decision 5.)
2. **Contract-group consent: the iOS model.** The wallet reads the group's owner and `adminIds` only (#5421). A
   group with admins, or whose admins can't be read, is treated as administered, and the approve sheet warns that
   others can add contracts the key will act in, as iOS does. There is no member query. Android's consent code and
   approve sheet move from listing members to owner/admins plus that warning (see
   [Phase 4](#phase-4-move-reads-then-writes)).
3. **DashConnect does not run before the cutover.** There is one SDK implementation and no legacy path, and the kotlin-platform calls in
   `ui/more/connections` go away in the same change that ships it. The cutover itself will eventually be removed or
   greatly simplified, so this gate is temporary: it is a single check that is easy to delete (see
   [Phase 2](#phase-2-one-sdk-implementation-and-the-cutover-gate)).
4. **Before the cutover DashConnect is hidden** (decided 2026-11-17). Its entry points are hidden entirely: no
   disabled row and no explanatory copy. So a pre-cutover state needs no design and no new strings, with one
   exception (decided 2026-11-17): a DashConnect link opened from a browser or another app shows a short toast that
   the link isn't supported yet ([Phase 2](#phase-2-one-sdk-implementation-and-the-cutover-gate)). No existing
   string fits: `send_coins_error_not_supported` (`wallet/res/values/strings.xml:79`) is about payments and funds,
   `dash_connect_unavailable_message` (`wallet/res/values/strings_app_connect.xml:4`) gives the wrong reason, and
   `invalid_link` (`wallet/res/values/strings-dashpay.xml:430`) says the link is invalid. So the toast needs one new
   string in every locale, with its wording taken from the designer's Figma copy, not written by us.
5. **Only `dashpay://connect`: Android follows iOS ADR-0080** (decided 2026-12-08). iOS #1554 (`118ad8d3d`,
   2026-12-07; ADR-0080, DIP dashpay/dips#181) refuses `dash-key:` and `dash-st:` on every network and removed token
   purchase. ADR-0080 is still "Proposed" on iOS; Android's decision stands either way. After the cutover the SDK
   DashConnect answers only `dashpay://connect`. Every `dash-key:` and `dash-st:` code is refused by its scheme alone,
   before its version, network or body is read, and there is no token purchase.

   What iOS shows: both schemes stay registered (`DashWallet/Info.plist:90-91`), "so a link of an older app gets the
   message" (ADR-0080). The Home scanner and an opened link both hand the code to the Connections screen
   (`DWQRScanModel.m:198`, `DWURLParser.m:41`, `DashConnectDeepLink.swift:66`), which answers both the same way
   (`ConnectionsViewModel.swift:866-869`, `refuseLegacyCode` :986): one error, `AppConnect.legacyCodeRefusal`
   (`AppConnectLogin.swift:55-57`), saying the app uses an older kind of code and asking for a DashPay connect link
   or code. Scan and link do not differ. Only scanners that read no DashConnect code (Send, the lock screen) answer
   "Not a Dash QR code" (`DWQRScanModel.m:333`).

   Android does the same: the scan paths that route DashConnect today and `MainActivity.handleIntent` send
   `dash-key:`/`dash-st:` to the Connections screen, which shows one refusal for a scan and a link alike. The
   unrecognised-QR error (`input_parser_cannot_classify`, `common/src/main/res/values/strings.xml:160`) does not
   match iOS: it does not say why or what to ask the app for. `DashConnectUri.LEGACY_KEY_REQUEST_ERROR`
   (`DashConnectUri.kt:111`) is a hard-coded English constant for v1 `dash-key:` that says to generate a new QR code,
   which is wrong advice here. So the refusal needs one new string in every locale, worded from Figma copy.

   With decision 4: before the cutover nothing changes. Every DashConnect link (`dash-key:`, `dash-st:`,
   `dashpay://connect`) gets the "not supported yet" toast, and every DashConnect scan gets the unrecognised-QR error.
   After the cutover `dashpay://connect` is answered and `dash-key:`/`dash-st:` get the refusal. The toast and the
   refusal are two different strings (not yet, and never).

## Relation to #1540

[#1540](https://github.com/dashpay/dash-wallet/issues/1540) ("SDK cutover — Platform SDK A: retire the legacy
platform client (stop loading libsdklib)") retires kotlin-platform for the whole wallet in five steps. This plan is
the DashConnect part of it:

| #1540 step | DashConnect (this plan) |
|---|---|
| 1. Resolve hard SDK gaps | This doc is the DashConnect half of step 1. The four bindings (PR-2, PR-3, PR-6, PR-7) are in SDK 5.2.0-int05 (2026-12-13); PR-2 and PR-3 are merged upstream. What still blocks is PR-6 and PR-7 merging and the one phase 0 check still open; the SDK bump (#1834) is squash-merged into `feat/kotlin-sdk-phase-2` (`d6b983ecc`). Encrypted txMetadata is out of scope here. |
| 2. Remove hidden `Platform` dependencies | Step 2 is [#1716](https://github.com/dashpay/dash-wallet/pull/1716) ("remove the hidden dependencies on the legacy Platform client"), squash-merged into `feat/kotlin-sdk-phase-2` (`77f5aed4a`), which this PR (#1707) is on; that branch also contains #1834 (squash-merged as `d6b983ecc`, SDK 5.2.0-int05) and, since 2026-12-18, #1847 and, since 2026-12-21, #1751 (both merged in via master). It adds a wallet-owned contract-ID registry, `service/platform/SystemContractIds.kt`, for `dpns`, `dashpay`, `wallet-utils` and `identity-verify`. For an app name it does not know, it returns null and the caller asks the legacy client. DashConnect's app, `app-connect-system` (`AppConnectSession.kt:64`), is not in the registry: `register()` (:504) adds it to the legacy client's `apps` at runtime, so DashConnect still uses the legacy client, as the [call map](#call-map) shows. #1716 changes no DashConnect code; it only updates two DashConnect tests for its new constructor arguments and moves one balance stub to `sdkIdentityQueries.creditBalance`. DashConnect adds nothing to step 2; its `Platform` uses go in the DashConnect change itself. #1716 also builds the legacy client on first use, so on a wallet that has not used it yet, opening DashConnect can be what builds it and loads `libsdklib`. That is expected until DashConnect moves. It is untested on a device. |
| 3. Port reads, removing each fallback after a parity check | DashConnect does not follow the read-then-write order. It has no legacy path before the cutover ([Decisions](#decisions-2026-11-17)), so its reads and writes move in one change. There is no parity period and no fallback to remove. |
| 4. Port writes and recovery; a write with an uncertain outcome is never retried as a new write | Same single change. The no-retry rule is met by the iOS-style outcome handling in [Phase 4](#phase-4-move-reads-then-writes): record an intent, no retry, read again on a non-consensus failure. |
| 5. Remove the legacy client and `libsdklib.so`, then verify | [Phase 5](#phase-5-remove-the-legacy-path) takes DashConnect off #1540's list but does not finish step 5. `libsdklib.so` stays while DashPay (`PlatformRepo`, `PlatformSyncService`) and `addMissingKeys` still use it. |

[kotlin-platform#43](https://github.com/dashpay/kotlin-platform/issues/43) (the `addMissingKeys` duplicate-key race)
goes away only when DashPay's key registration moves to `IdentityUpdates` under #1540 step 4. DashConnect reached
`addMissingKeys` only to register the purchase-signing CRITICAL key (`ensureCriticalAuthenticationKey`). With token
purchase dropped (decision 5), DashConnect does not call `addMissingKeys` at all and registers no wallet keys, so #43
is a DashPay-only issue and not a DashConnect blocker. DashPay's port must still issue the identity's existing
wallet-controlled keys before it decides what is missing, or the same multi-device race comes back on the new SDK
(see [Key registration](#key-registration)).

What users see: DashConnect is on today in prod, testnet and devnet (`Constants.SUPPORTS_CONNECT = true` on master
and in v11.9.2, `wallet/src/de/schildbach/wallet/Constants.java`). Because it is hidden before the cutover
([Decisions](#decisions-2026-11-17), item 4), any release from this line that ships before the cutover removes
DashConnect for existing users until the cutover ships. Today's Android (master, v11.9.2) also answers `dash-key:`
logins and `dash-st:` token purchases in prod (`AndroidManifest.xml` keeps both schemes). After the cutover those
flows stop working by design (decision 5): an app must ask with `dashpay://connect`, and an app that still shows a
`dash-key:` or `dash-st:` code gets the refusal.

## Scope

All Platform calls live in `wallet/src/de/schildbach/wallet/ui/more/connections/`:

| File | Lines | kotlin-platform use |
|---|---|---|
| `AppConnectSession.kt` | 857 | Almost all of it: reads, writes, signer callbacks |
| `PlatformDashConnectRepository.kt` | 212 | `platform.names.getByOwnerId` for the display name |
| `AppConnectKeyState.kt`, `AppConnectGroupConsent.kt`, `AppConnectPlan.kt`, `IdentityUpdateBatches.kt` | 429 | Types only: `IdentityPublicKey`, `Identifier`, `Purpose`, `SecurityLevel`, contract bounds |

Outside that folder, DashConnect also reaches two wallet services that sign through the old
SDK and dashj: `IdentityRepository.ensureCriticalAuthenticationKey` (purchase-signing key
registration, token purchase only, dropped 2026-12-08 (ADR-0080); see
[Key registration](#key-registration)) and `PlatformRepo.requireIdentityChainKeys` (the
identity-key backfill, used by login, revoke and shared-profile revoke too; see [Signing](#signing)).

The protocol code (`protocol/`, about 840 lines: QR parsing, ECDH and AES-GCM, DIP-13
derivation) uses dashj and BouncyCastle, not an SDK. The UI, ViewModel and grant store
(`DashConnectConfig`) use neither SDK. None of this changes.

## Call map

The "new SDK" column was first read from the int36 AAR's class signatures (javap). It was
checked again on 2026-12-08 against the int04 sources jar, diffed with int36's; file:line
references are to int04's `org/dashfoundation/dashsdk/` sources. Rust references are to
`dashpay/platform` at `075a0647cd` (int04's base) unless marked. Behaviour is inferred from
the sources and KDoc and has not been run. Notes marked int05 (2026-12-13) are from the int05 sources jar and were
run on testnet (see [Phase 0 results, int05](#phase-0-results-int05-2026-12-13)).

### Writes

| Today (`AppConnectSession.kt`) | New SDK | Gap |
|---|---|---|
| `dashsdk.platformMobilePutPutIdentityUpdateSdk`: add app keys at login (:426), disable them at revoke and shared-profile revoke (`submitIdentityUpdate`, :651) | `identity.IdentityUpdates.update(walletHandle, identityId, addPublicKeys, disablePublicKeyIds, signerHandle)` (`IdentityUpdates.kt:283`; also `addKey` :261, `disableKeys` :271, `updateKeyLimits` :322, unchanged from int36). New in int04: `refreshIdentity` (:448), `previewKeyLimitsUpdate` (:378), `updateKeyLimitsAsReviewed` (:420) | Today the MASTER key is chosen by the caller (:418, :647); the SDK call has no key parameter. Rust picks the MASTER key itself (`rs-platform-wallet .../network/update.rs:178`, through `update_signing_key` :68, the rs-sdk rule since #6545), as on iOS, so **PR-5** is not needed here (phase 0, 2026-12-09: the update signed with key 0, MASTER). Since #5683 Rust also refetches the identity before it builds the update (`update.rs:145`). The new app keys must also sign: a delegating signer (phase 3). Phase 0 saw an added SECP256K1 key sign first, then MASTER; an added HASH160 key does not sign. `IdentityPubkey` already carries `ContractBounds.ContractGroup` / `SingleContract` / `SingleContractDocumentType`, `totalBudget` and `expiresAt`. int05 (PR-7, #6905): wrap the update in `PlatformWalletManager.withAdditionalSigningKeys` (`wallet/PlatformWalletManager.kt:744`); phase 0 check 3 passed with it (2026-12-13). Keys added this way end up in the SDK's `pendingIdentityKeys` (see [Open questions](#open-questions)). |
| `dashsdk.platformMobilePutPutDocumentSdk`: login response (:553) | `documents.DocumentTransactions.create(walletHandle, ownerId, contractId, documentType, propertiesJson, signerHandle, maxContestFund)` (`DocumentTransactions.kt:119`) | Still no `signingKeyId` in int04 (unchanged from int36); today the HIGH key is chosen (:529). Rust `select_document_create_signing_key` (`document.rs:332`) picks the first AUTH key the document type's security level admits whose contract bounds cover the type: keys without limits first, ECDSA first, then by key ID; a group-bound key is skipped. iOS relies on the same Rust choice, so **PR-5** is not needed here (phase 0, 2026-12-09: key 1, AUTH HIGH SECP256K1, the level today's code picks). |
| `platform.apps[APP] = ClientAppDefinition(RESPONSE_CONTRACT)` (`register()`, :504; called at :511 and :542) | Nothing. `DocumentTransactions.create` takes `contractId` directly | The old client needs the app name to resolve `LOCATOR` to a contract ID (`Documents.create` fails without it). Rust `create_document_with_signer` fetches the contract itself on every create (`DataContract::fetch`, `rs-platform-wallet .../network/document.rs:211`) and registers it for the proof check (:225), so the wallet does not fetch or cache it first. The read at :512 goes the same way (see [Reads](#reads)). |
| `platform.documents.create(LOCATOR, identity.id, fields)` then `doc.revision = 1`: builds the response document locally (:548-549) | Folded into `DocumentTransactions.create`: the wallet passes only `propertiesJson` | The old build (kotlin-platform `DocumentFactory.create`) generates entropy, derives `$id` from it and sets `$revision` = 1; it sets no timestamps. Rust builds the document from the JSON (`document.rs:249`) with a placeholder id, and the SDK generates the entropy and the real id at broadcast (`None` entropy, :241, :284). rs-dpp sets the revision and any required timestamps such as `$createdAt` (`versioned_methods.rs:67`, :136). The three response fields are byte arrays and must go in as hex strings, not the `ByteArray` map used today; Rust's `document_properties_from_json` (`document.rs:1107`, new since int36) sanitizes the JSON against the schema and turns hex (or base64) byte arrays into native bytes. Phase 0 check, passed 2026-12-13 (int05): the response built from hex JSON is accepted and reads back with the same bytes. The JSON `create` returns carries the pre-broadcast placeholder `$id` (`717VHm4…`), not the stored document's (`41QBFoL8…`), so DashConnect must not rely on create's returned id (see [Open questions](#open-questions)). |
| `platform.rustSdk` and `CoreBlockHeight(platform.coreBlockHeight)`, with `BlockHeight(10000)`, passed to the put (:553-554) | `walletHandle` replaces the SDK handle; no core height | The wallet handle owns the Rust SDK (`self.sdk`, `document.rs:211`). `create` takes no block height or core height: Rust passes 0 for both to the document build, commented "set by Platform" (:252-253), so the wallet no longer needs `platform.coreBlockHeight` here. |
| `dashsdk.deleteDocumentSdk`: response cleanup (:572), which passes the whole document (`doc.toNative()`) | `DocumentTransactions.delete(walletHandle, ownerId, contractId, documentType, documentId, signerHandle)` (`DocumentTransactions.kt:194`): delete by ID only. int36's `signingKeyId` parameter is gone: Rust picks the key (#6228). int04 adds `eraseAndObserve` (:218), also by ID | **PR-6**. `loginKeyResponse` is index-only; iOS deletes it by its values (#5419, `platform_wallet_document_delete_by_values`), which has no Kotlin binding in int04. At `075a0647cd` that FFI no longer takes a `signing_key_id` (#6228): Rust picks the key as for delete by ID. Confirmed by phase 0 (2026-12-09): the SDK refuses delete by ID for `loginKeyResponse` ("deleting an indexOnly document requires the full document"). int05 binds it as `DocumentTransactions.deleteByValues` (`DocumentTransactions.kt:241`, #6906, draft); on testnet it deleted the document (2026-12-13). Its refusals are still untyped (`DashSdkError` "may have been sent", as its KDoc says), so DashConnect reads state before any retry. |
| `dashsdk.submitTokenPurchaseSdk` (:186) | — | Dropped 2026-12-08 (ADR-0080): no token purchase. Removed in phase 5. |
| `IdentityRepository.ensureCriticalAuthenticationKey` (:206), which ends in `BlockchainIdentity.addMissingKeys` | — | Dropped 2026-12-08 (ADR-0080): purchase only. Removed in phase 5; see [Key registration](#key-registration). |

### Reads

| Today | New SDK | Gap |
|---|---|---|
| `client.getIdentity` (:84) | `queries.Identities.fetch` / `fetchPublicKeys` (`queries/PlatformQueries.kt:32`, :43) | None. |
| `client.getIdentityKeyRemainingBudget` (:797, :833) | `Identities.fetchKeysRemainingBudgets(identityId, keyIds)` (`PlatformQueries.kt:62`, same file in int36) | None. |
| `client.getCurrentContractKeyId` (:344, :539) | `Identities.fetchContractKeys(identityIds, contractId, purposes, documentTypeName)` (`PlatformQueries.kt:136`) | Returns the proved contract keys since #5491 (in int36 and int04; before it always returned `{}`). Phase 0 (2026-12-09) found it matches for ENCRYPTION and DECRYPTION, so **PR-4** is not needed. The port must check `disabled_at`: the SDK can return a disabled key (it did for a contract-group AUTHENTICATION query, which the legacy call refuses). The SDK also takes a `documentTypeName`, which the legacy call has no counterpart for; not tested. |
| `client.getDataContract` (:261, :271, :705, :722) | `queries.Contracts.fetch` / `fetchWithSerialization` (`PlatformQueries.kt:761`, :747) | None. |
| `client.getProtocolVersion` (`requireProtocolVersion`, :104; called at :120, :219, :315) | `queries.SystemQueries.refreshProtocolVersion` (`PlatformQueries.kt:513`), or the wallet's `DashSdkService.currentProtocolVersion` | **PR-8** (proposed 2026-12-08), but likely not needed. On a failed proved refresh Rust keeps its old version without an error (`rs-sdk/src/sdk.rs:885-913`), and the JNI returns that number, so `refreshProtocolVersion` alone cannot tell "the network says 13" from "nobody answered". iOS gates on a proved current-epoch read instead (`sdk.getCurrentEpoch()`, #4453, PDS:1095-1103), which Kotlin does not bind; `SystemQueries.epochsInfo` with no start reads from epoch 0, not the current one. The wallet already works around this: `DashSdkService.currentProtocolVersion` (`DashSdkServiceImpl.kt:781`) runs a proved genesis-epoch probe that throws on failure, then the refresh, then `ProtocolVersionLatch`. If DashConnect's gate uses that, PR-8 is not needed; see [Platform PRs](#platform-prs-needed-dashpayplatform). int05 binds the proved current epoch anyway as `SystemQueries.currentEpoch` (`PlatformQueries.kt:569`, #6910, draft); on testnet its protocol version, 15, matched `currentProtocolVersion()` and `refreshProtocolVersion()` (2026-12-13). |
| `platform.documents.get` (:512) | `queries.Documents.search` / `fetch` (`PlatformQueries.kt:1007`, :992) | None. int04 adds `history` and `lifecycle` (:1032, :1061). |
| `platform.names.getByOwnerId` (repository :188) | `queries.Dpns.usernames(identityId, limit)` (`PlatformQueries.kt:604`) | None. |
| `client.getContractGroup` (:266) | The owner and `adminIds` read in the next row | **PR-2**. With the iOS consent model ([Decisions](#decisions-2026-11-17)) the wallet no longer reads the group's members; consent uses the owner and `adminIds` from #5421. |
| `client.getContractGroupOwner` (:709) | int05: `queries.Groups.contractGroupInfo(contractGroupId)` (`PlatformQueries.kt:629`, #6902) | **PR-2** (binding only; merged 2026-12-12 as #6902, in int05, where it matched the legacy calls on testnet, 2026-12-13). #5421's proved `dash_sdk_contract_group_get_info` returns `{ownerId, adminIds, name?, description?}` in rs-sdk-ffi and Swift; it has no Kotlin/JNI binding in int04. int04's `queries.Groups.info` (`PlatformQueries.kt:540`) is a token group's info at a position (required power and members), not this; `ContractBounds.ContractGroup` (`IdentityUpdates.kt:159`) is a key's bounds. |
| `client.getPlatformTime` (13 calls) | int05: `Identities.fetchPublicKeysWithBlockTime(identityId)` (`PlatformQueries.kt:72`, #6904), its `blockTimeMs` | **PR-3** (binding only; merged 2026-12-13 as #6904, in int05). On testnet its `blockTimeMs` equalled legacy `getPlatformTime` (Δ 0 ms), with the device clock 2.3 min ahead (2026-12-13). Its typed `IdentityPublicKeyInfo` has no contract bounds (its KDoc says so), so DashConnect still needs the `fetchPublicKeys` JSON for bounds (see [Open questions](#open-questions)). What follows was written for int04. int04's `SystemQueries` has `epochsInfo` and `refreshProtocolVersion` but no block time, and no keys read returns `blockTimeMs`. #5715's `platform_wallet_fetch_identity_public_keys` returns `blockTimeMs`, which is what iOS uses; it has no Kotlin binding. int04's new `queries.PlatformBlocks` (`sdk.blocks`, protocol version 15 and up, so not mainnet at 14 yet) has proved block times, but neither read is a current Platform time: `getBlocks(startHeight, count)` gives `PlatformBlock.timeMs` (`PlatformBlocks.kt:136`) only for a height the caller already knows, and `TransitionStatusByHash.blockTimeMs` (:216) only for the block of a given transition. Options to check, not a replacement for PR-3. int04 testnet builds the SDK through `SdkBuilder::new`, which sets `metadata_time_tolerance_ms` to 31 min (`rs-sdk/src/sdk.rs:195`, :1509), and nothing turns it off. That is looser than ADR-0079's 10-min stale bound, so the block time PR-3 returns may be up to 31 min old; the wallet's own stale check must allow for that. |
| `dashsdk.prepareTokenPurchaseSdk` (:121, :152) | — | Dropped 2026-12-08 (ADR-0080): no `dash-st:` decoding, so `StateTransitionParser` and PR-1 are not needed. Removed in phase 5. |

### Signing

Today every write passes a kotlin-platform `Signer`. Login (:392), revoke (:618) and
shared-profile revoke (:687) wrap dashj's `WalletSignerCallback`; the token purchase (:162,
dropped 2026-12-08 (ADR-0080)) signs directly with the key it finds on dashj's identity chain. Between them they sign with
the identity keys on dashj's BLOCKCHAIN_IDENTITY chain and with the per-app keys DashConnect
derives (DIP-13 sub-features 6 and 7). Since #5649 (in int36 and int04) the SDK can derive those app
keys too: `PlatformWalletManager.deriveConnectKey` (`ConnectSubFeature`, over
`IdentityNative.deriveConnectKeyV2WithResolver`), plus `deriveLegacyAppEncryptionKey` for the
pre-rotation path (`wallet/PlatformWalletManager.kt:857-986` in int04, unchanged from int36's :651-780).

Because those signers only find keys issued on dashj's identity chain, approve (:313),
revoke (:604), purchase (:150, dropped) and `revokeSharedProfileKeys` (:683) run the identity-key
backfill before signing, through `AppConnectSession.readSigningIdentity` (:90). It calls
`PlatformRepo.requireIdentityChainKeys` (`PlatformRepo.kt:605`, which runs
`issueIdentityChainKeys`, serialized by `identityChainBackfillLock`, :135). So the backfill is
shared with `dashpay://connect`, not purchase-only. `setupPurchaseSigningKey` (:193, dropped)
reads the identity through `readIdentity` instead; its backfill runs inside `addMissingKeys`
only when keys look missing (see [Key registration](#key-registration)). The backfill came from dash-wallet #1693, now merged into `feat/kotlin-sdk-phase-1`. An identity
the Kotlin SDK created reaches dashj without its keys issued on that chain.

The new SDK takes a `signerHandle`. `ffi.NativeSignerBridge` is public and abstract
(`signAsync(pubkeyBytes, keyType, data, completionToken)` and `canSignWith(pubkeyBytes, keyType)`,
`ffi/SignerNative.kt:111`, unchanged from int36). A host-side signer is registered with
`SignerNative.createSigner(bridge)` and answers with `completeSign`. But `SignerNative` is
`internal` (`ffi/SignerNative.kt:7`, in int36, int04 and int05), so wallet Kotlin cannot call
`createSigner` or `completeSign`; only Java can reach them, through the object's instance,
which is not a supported API. **PR-7** (dashpay/platform#6905, open, in int05) took option (b), as on iOS: a public
`PlatformWalletManager.withAdditionalSigningKeys` (`wallet/PlatformWalletManager.kt:744`) over an internal
`KeystoreSigner.withAdditionalSigningKeys` (`security/KeystoreSigner.kt:216`). The wallet passes the app keys for one
scope; the SDK keeps the completion protocol, and `SignerNative` stays internal. Phase 0 check 3 passed with it
(2026-12-13). int04 replaced int36's
`SignerNative.signWithPrivateKey(privateKey, network, data)` with
`signWithIdentityPrivateKey(keyType, publicKey, privateKey, network, data)`, which checks in
Rust that the private key is the key's before it signs; a custom signer that signs inside
Rust uses that. The SDK's own `KeystoreSigner` already holds the identity keys the SDK
created, so DashConnect on the SDK path does not need the backfill. It does not know
DashConnect's per-app keys. An identity update that adds a key also needs a signature from
the new key, so a custom signer must still hold the app key's private key while a login
runs.

DashConnect stops signing through dashj in the change that ships it on the SDK, because the
kotlin-platform calls in `ui/more/connections` go away with it ([Decisions](#decisions-2026-11-17)).
From then on DashConnect does not need the backfill. The backfill itself can be removed only
once nothing else signs identity keys through dashj: DashPay still reaches it through
`addMissingKeys` (see [Key registration](#key-registration)) until that path moves too.

### Key registration

`IdentityRepository.addMissingKeys` (`IdentityRepository.kt:700`) registers the missing
DashPay keys (transfer, encryption) and, for a purchase, the CRITICAL authentication key.
It reaches the old SDK's `BlockchainIdentity.addMissingKeys` (:749), an old-SDK identity
update signed through `WalletSignerCallback`. Two paths reach it:

- DashPay's `upgradeIdentity` (:676).
- DashConnect purchase setup: `AppConnectSession.setupPurchaseSigningKey` (:193) calls
  `ensureCriticalAuthenticationKey` (:206, `IdentityRepository.kt:689`). Dropped 2026-12-08
  (ADR-0080). It is DashConnect's only path into `addMissingKeys`, and the only caller of
  `includeCriticalAuthenticationKey = true`. `dashpay://connect` adds app keys through the
  identity update in the call map, not through `addMissingKeys`, so after the move
  DashConnect registers no wallet keys.

What follows is for DashPay's port under #1540, no longer for DashConnect. On the SDK path
this becomes `IdentityUpdates.addKey` (or `update` for several keys at once). The wallet
decides which keys are missing itself, against the identity it has just refetched, and
builds the `IdentityPubkey`s from its own derivation.

That also removes the race in
[kotlin-platform#43](https://github.com/dashpay/kotlin-platform/issues/43): the old SDK
refetches the identity and decides from keys not yet issued on the dashj chain, so it can
register a duplicate paid key. Today's guard is the strict backfill before the check:
`addMissingKeys` calls `requireIdentityChainKeys` only when keys look missing
(`IdentityRepository.kt:714`), then checks again. The SDK path does not need it.

Upstream, #5683 (merged 2026-11-18 into v5.2-dev, in int04) makes the SDK refetch the
identity before it builds an identity update (`update.rs:145`). It is the same multi-device
class of problem as kotlin-platform#43, on the SDK side: another device may have added or
disabled keys since the wallet last read the identity. The wallet's own refetch-then-check
above still applies; #5683 covers the SDK's half. int04 also exposes the refetch as
`IdentityUpdates.refreshIdentity` (`IdentityUpdates.kt:448`), so the wallet can bring the
SDK's copy up to date before its own check.

## How dashwallet-ios does it (rechecked 2026-12-08)

dashpay/dashwallet-ios `develop` @ `2540c0d8e` (2026-12-09), on SwiftDashSDK pinned through `.platform-ref` to platform
`d80535c322` (v5.2-dev, 2026-12-08). int04's base `075a0647cd` is an ancestor of it, so iOS has everything int04's
Rust has, plus later PRs such as #5588 and #6572. First written against iOS `b2f006996` (2026-11-17, platform
`dabbec09c9`); rechecked 2026-12-08. Almost all of it is in
`DashWallet/Sources/Models/DashConnect/PlatformDashConnectDataSource.swift` (PDS below) and `AppConnectV2Login.swift`
(V2L); line numbers are at `2540c0d8e`. Most rows come from reading the Swift and Rust code; the exceptions are marked.
The Platform PR facts (#5715 and #5419 merged and in int36's base `v5.1-dev @ 9766bab24a`, neither bound in Kotlin)
were checked against the int36 sources, and on 2026-12-08 against int04 (both are in `075a0647cd`, still neither
bound).

| Operation | iOS | Kotlin int04 |
|---|---|---|
| Identity update (login, disconnect) | `ManagedPlatformWallet.updateIdentity(..., signer:)` → `platform_wallet_update_identity_with_signer` (PDS:2427 login, PDS:3504 disconnect). Rust picks the MASTER key, by the same rs-sdk rule as Kotlin. Wrapped in `signer.withAdditionalSigningKeys(derivedKeys)` (platform#4273) so the new app keys can sign; they are never stored. Since platform #6545/#6550 (2026-12-06) those extra keys sign through `dash_sdk_sign_with_identity_private_key`, which checks the private key is the key's (`KeychainSigner.swift:384-417` at `d80535c322`). | `IdentityUpdates.update` reaches the same Rust, so MASTER is chosen the same way (at `075a0647cd` through the rs-sdk rule, `update.rs:178`, after a refetch, #5683). `KeystoreSigner` has no `withAdditionalSigningKeys`, but `NativeSignerBridge` is public, so the wallet can write a delegating signer. Registering it needs `SignerNative.createSigner`, which is `internal` in int36 and int04, so it waits on **PR-7** (a public signer-handle factory, or `withAdditionalSigningKeys` like iOS; see [Signing](#signing)). int05: PR-7 (#6905) adds `PlatformWalletManager.withAdditionalSigningKeys`, the iOS shape. |
| Response document create | No key ID passed; Rust picks the key. At `d80535c322` (which has #5588) that is `select_document_signing_key`, over #5588's public `document_signing_key` rule. | `DocumentTransactions.create` is the same FFI. At `075a0647cd` (no #5588) the Rust choice is `select_document_create_signing_key`, which checks contract bounds and prefers keys without limits. |
| Response document delete | Delete by values (`platform_wallet_document_delete_by_values`, #5419), because `loginKeyResponse` is `indexOnly` (PDS:2713-2719). No key ID: iOS #1527 (`e4437ae80`, 2026-11-27) dropped `signingKeyId` and removed `selectDocumentSigningKeyId` after platform #6228, so Rust picks the key. | Delete by ID only, and since #6228 with no key parameter. Android passes the whole document to kotlin-platform `deleteDocumentSdk` today (`AppConnectSession.kt` ~:572). **New gap, PR-6.** At `075a0647cd` Rust's delete by values also picks the key itself (#6228), so iOS and Kotlin now match: neither app picks the delete key. int05: `DocumentTransactions.deleteByValues` (#6906). |
| Platform time | No time endpoint. The proof-metadata block time of the keys read, `FetchedIdentityPublicKeys.blockTimeMs` (`platform_wallet_fetch_identity_public_keys`, #5715), becomes `snapshot.platformTime` (PDS:1241). It is also read on request intake, behind a forward-only floor (PDS:1159-1168). Since iOS #1495 (ADR-0079, status Proposed) a request's age is judged by the device clock: refused as future if more than 2 min ahead of it, stale if more than 10 min behind the later of the clock and the block time (`Protocol/AppConnectRequest.swift:101-107`). Key and connection expiry still use the block time (V2L:299-313), and with no block time the request is refused (`requestAgeUncheckable`, V2L:309). ADR-0050 (Accepted) bounds an unresolved publish by 48 h of block time. | No keys read with `blockTimeMs`; #5715 is not bound. `PlatformBlocks` (PV15+) has block times but no current Platform time (see [Reads](#reads)). ADR-0079 narrows what PR-3 is for: key and connection expiry and the stale bound, not the "future" check. int05: `Identities.fetchPublicKeysWithBlockTime` (#6904). |
| Contract group | Owner and `adminIds` only, through the Swift API `sdk.getContractGroupInfo` (over `dash_sdk_contract_group_get_info`, #5421; PDS:700, 712, 807, 1303). No member list. A group with admins, or whose admins can't be shown, is treated as administered (PDS:841, 951; sentinel owner, V2L:52), and the sheet warns that others can add contracts the key will act in (`DashConnectPermissionText.swift:88` and :123). | #5421 not bound (PR-2; int05: `Groups.contractGroupInfo`, #6902). Android's approve sheet lists members today (`VerifiedContractGroup` / `AppConnectGroupConsent`); it moves to iOS's model ([Decisions](#decisions-2026-11-17)). |
| Current contract key | `sdk.identityGetContractKeys` (PDS:2324-2334; `nonisolated` since platform #6365), over the same `dash_sdk_identities_fetch_contract_keys`, tried up to 3 times for a lagging node (PDS:2263-2265). No raw FFI Platform calls remain in iOS DashConnect; the one raw FFI call left is `platform_wallet_hash160` (`Protocol/KeyExchangeCrypto.swift:70`). | `fetchContractKeys` wraps the same call. |
| Protocol version gate | A proved current-epoch read, `sdk.getCurrentEpoch()` (`dash_sdk_system_get_current_epoch`, platform #4453; PDS:1095-1103), which throws when it fails. iOS does not use the SDK's refreshed version, because a failed proved refresh keeps the old value without an error (`rs-sdk/src/sdk.rs:885-913` at `075a0647cd`). | No current-epoch binding; `SystemQueries.epochsInfo` with no start reads from epoch 0. The wallet's `DashSdkService.currentProtocolVersion` already probes before it refreshes; see the call map and **PR-8** (proposed). int05: `SystemQueries.currentEpoch` (#6910, draft). |
| App keys | SDK `deriveConnectKey` (sub-features 6 and 7) and `deriveLegacyAppEncryptionKey`. The rotation search is app code (V2L:498-536): rotation 0, 1, 2… until a key is not on the identity, capped at that purpose's key count, then the legacy path on testnet/devnet only. | Same SDK calls (#5649). The rotation search is wallet work. |
| Contract bounds | Not in the proved keys read. Read from iOS's persisted key rows (PDS:3761-3782). | Not in the proved keys read either; read them from the SDK's persisted rows. int05's typed `IdentityPublicKeyInfo` (#6904) has none either; the `fetchPublicKeys` JSON does. |
| Token purchase (`dash-st:`) | None. iOS #1554 (`118ad8d3d`, 2026-12-07; ADR-0080, status Proposed; DIP dashpay/dips#181) refuses both `dash-key:` and `dash-st:` on every network (`Protocol/DashConnectUri.swift:6`, :16-25) and removed both parsers and the token purchase. Only `dashpay://connect` is answered; both codes get one refusal, `AppConnect.legacyCodeRefusal` (`AppConnectLogin.swift:55-57`), for a scan and a link alike. | Android follows (decision 5, 2026-12-08): nothing to port; the purchase code is removed in phase 5. |
| Outcome handling | Does not use #5823. Records an intent before submit; writes have a 60 s timeout and never retry (`AppConnectWriteExecutor`). A consensus error means Refused; any other failure leads to reading again (the identity, or the response document by `appEphemeralPubKeyHash`). | `DashSdkError.consensusError` exists (`errors/DashSdkError.kt:68`), so the same design ports. int04 also has `PlatformBlocks.getStateTransitionStatusByHash` (proved only for `IN_BLOCK`, PV15+), an option for the read-again step; see [Phase 4](#phase-4-move-reads-then-writes). |

Takeaways:

- The remaining Platform work is mostly Kotlin/JNI bindings of Rust that already exists: #5421 (PR-2), #5715
  (PR-3) and #5419 (PR-6), plus PR-7 so the wallet can register its own signer, and possibly PR-8. All five are in
  int05 (2026-12-13; see [Upstream status](#upstream-status-2026-11-17)).
- For identity update, document create and document delete, the SDK chooses the key, on iOS and Kotlin alike. What
  DashConnect needs is a delegating signer that adds the app keys (wallet code, phase 3, on PR-7). PR-5 is not needed
  for those calls (phase 0, 2026-12-09).
- #5715 also gives a typed keys read with limits and `expired_at_proof_time`. The Swift KDoc notes that freshness
  needs the SDK built with a proof-time tolerance; the Android int04 build has one, 31 min (phase 0, from code).
- iOS's contract-keys read supports PR-4 being unnecessary, and phase 0 confirmed it on testnet.
- Android adopts iOS's consent model, so PR-2 needs no member query ([Decisions](#decisions-2026-11-17)).
- The rotation search is app code on iOS and will be wallet code on Android.
- Neither app has token purchase or answers `dash-key:`/`dash-st:` (ADR-0080; Android's decision 5).
- iOS judges request age by the device clock (ADR-0079, Proposed) and keeps block time for expiry. If Android does
  the same, PR-3's block time is needed for expiry and the stale bound only.
- iOS-style outcome handling (no #5823, no retry, read again on a non-consensus failure) ports with what int04 has.

## Platform PRs needed (`dashpay/platform`)

The wallet's base branch builds against `dash-sdk-android` 5.2.0-int04 (v5.2-dev at `075a0647cd` plus carries;
recipe `HashEngineering/dash-wallet-qa` `recipes/platform/5.2.0-int04.yaml`). Each open PR below
needs to land on the line the next int build is cut from. Since 2026-12-13 all five bindings are in 5.2.0-int05, which
[#1834](https://github.com/dashpay/dash-wallet/pull/1834) moved the wallet to (int05 also needs #1834's new-identity
key port); #1834 is squash-merged into `feat/kotlin-sdk-phase-2` as `d6b983ecc`. States below are from `gh pr view`
on 2026-12-13.

| PR | What | Owner | Where to start | Status upstream |
|---|---|---|---|---|
| ~~PR-1~~ | The `dash-st:` decoder (typed price). | — | — | Dropped 2026-12-08 (ADR-0080): Android refuses `dash-st:` (decision 5). |
| **PR-2** | Contract-group owner and admins for Kotlin: bind #5421. | HashEngineering | Bind #5421 (`rs-sdk-ffi/src/group/queries/contract_group_info.rs`, `dash_sdk_contract_group_get_info`, merged 2026-10-15, Swift-only today) in `rs-unified-sdk-jni` and `queries.*`. No new Rust. | **dashpay/platform#6902, merged 2026-12-12; in int05** (`Groups.contractGroupInfo`). Matched the legacy calls on testnet (2026-12-13). Before: Rust merged (#5421, in int04's base), no Kotlin binding in int04. The binding alone, since Android adopts iOS's consent model (owner and admins plus a warning, no member list; see [Decisions](#decisions-2026-11-17)). |
| **PR-3** | Platform block time: bind #5715 in Kotlin/JNI. | HashEngineering | #5715's `platform_wallet_fetch_identity_public_keys` returns `blockTimeMs` from the proof metadata; iOS uses it as `snapshot.platformTime` (PDS:1241). No new Rust. Under iOS's ADR-0079 (Proposed) the block time judges key and connection expiry and the stale bound, not whether a request is from the future. It also gives a typed keys read with limits and `expired_at_proof_time`. Freshness needs the SDK built with a proof-time tolerance (Swift KDoc); int04 has 31 min (phase 0), looser than ADR-0079's 10-min stale bound. | **dashpay/platform#6904, merged 2026-12-13; in int05** (`Identities.fetchPublicKeysWithBlockTime`). Block time matched legacy `getPlatformTime` on testnet (2026-12-13). Its typed keys carry no contract bounds, so the `fetchPublicKeys` JSON stays for bounds; adding bounds is a possible follow-up, not filed. Before: Rust merged (#5715), no Kotlin binding in int04. |
| ~~PR-4~~ | The current proved contract-key ID for an identity, contract and purpose. | — | kotlin-platform `app_connect.rs` `fetch_current_contract_key_id_with_sdk`. | Not needed (phase 0, 2026-12-09): `fetchContractKeys` matched the legacy call. #5491 (in int36 and int04) makes `fetchContractKeys` return the proved keys, and iOS reads the current key through the same FFI (`sdk.identityGetContractKeys`, PDS:2324-2334, up to 3 tries, PDS:2263-2265). |
| ~~PR-5~~ | Let the caller choose the signing key on `IdentityUpdates.update` and `DocumentTransactions.create`. | — | If ever needed, it builds on #5588 (public, protocol-14-aware signing-key selection; merged 2026-12-07, after int04's base) and #5961 (open). | Not needed (phase 0, 2026-12-09): the update signed with MASTER and the create with key 1 (AUTH HIGH). Rust picks MASTER for the identity update and, for create, an AUTH key the document type's security level admits and whose contract bounds cover it, on iOS and Kotlin alike. The real need is a delegating signer (wallet code, phase 3). Since #6228 Rust also picks the key for delete, by ID and by values, so PR-6 needs no app-chosen key. |
| **PR-6** | Delete an index-only document by its values, for Kotlin: bind #5419. | HashEngineering | #5419's `platform_wallet_document_delete_by_values` (merged, in int36's and int04's bases). iOS passes the document's properties and no key ID (PDS:2713-2719; iOS #1527 dropped `signingKeyId` after #6228). At `075a0647cd` the FFI takes the properties and no key ID (#6228, `rs-platform-wallet-ffi/src/document.rs:337`); Rust picks the key, as on iOS. | **dashpay/platform#6906, draft; in int05** (`DocumentTransactions.deleteByValues`). Passed on testnet (2026-12-13). Refusals are still untyped ("may have been sent"). Its KDoc tells callers to pass "the id the create returned" and calls the return value a confirmation, but create returns a pre-broadcast id; raised as a review comment on #6906 (2026-12-13). Confirmed needed (phase 0, 2026-12-09): the SDK refuses delete by ID for `loginKeyResponse`. Delete by values uses the same key selector as delete by ID (`select_document_signing_key`, `rs-platform-wallet .../network/document.rs` at `075a0647cd`), which picked key 1. |
| **PR-7** | A supported way for wallet code to get a signer handle from its own `NativeSignerBridge`, so `ConnectSigner` (phase 3) can add the app keys to `KeystoreSigner`. Added 2026-12-08. | HashEngineering | `SignerNative` is `internal object` (`ffi/SignerNative.kt:7`) with `createSigner(bridge)` (:26) and `completeSign` (:37); `NativeSignerBridge` is public and abstract (:111). Only `KeystoreSigner` calls them (`security/KeystoreSigner.kt:74`, :154). Two ways, to be chosen when it is written: (a) a public signer-handle factory (public `createSigner`/`completeSign`, or a wrapper over them): the wallet owns signing and the completion protocol for the extra keys; (b) `KeystoreSigner.withAdditionalSigningKeys`, like iOS (platform#4273): the SDK keeps the completion protocol, and the wallet passes only the keys. Note for (b): since #6545/#6550 iOS's `withAdditionalSigningKeys` signs the extra keys through `dash_sdk_sign_with_identity_private_key` (`KeychainSigner.swift:384-417` at `d80535c322`), and int04's `KeystoreSigner` already signs through `SignerNative.signWithIdentityPrivateKey` (`KeystoreSigner.kt:301`; `SignerNative.kt:71`, internal), so (b) maps closely: a map of extra keys checked in `dispatchSign` (`KeystoreSigner.kt:189`). #6905 chose (b): public `PlatformWalletManager.withAdditionalSigningKeys`, `SignerNative` stays internal. Phase 0 (2026-12-09): an added SECP256K1 key signs the update itself, before MASTER, so the signer must hold the private keys of the app encryption keys being added; HASH160 session keys do not sign. | **dashpay/platform#6905, open; in int05.** Phase 0 check 3 passed with it (2026-12-13). Keys it adds end up in `pendingIdentityKeys` (dashpay/platform#5501, #6912; see [Open questions](#open-questions)). **Blocks phase 3** until it merges. |
| **PR-8** (proposed, not decided) | A protocol-version read that fails when it fails. | TBD (proposed 2026-12-08) | Either bind `dash_sdk_system_get_current_epoch` (#4453, what iOS uses, PDS:1095-1103) in `SystemQueries`, or make Kotlin `refreshProtocolVersion` report a failed refresh: today Rust `refresh_protocol_version` returns `Ok` with the old version (`rs-sdk/src/sdk.rs:885-913`; `refresh_protocol_version_or_failure` keeps the error but is `pub(crate)`). | **dashpay/platform#6910, draft; in int05** (`SystemQueries.currentEpoch`, the first option). Matched `currentProtocolVersion()` and the refresh on testnet (2026-12-13). Still likely not needed: the wallet's `DashSdkService.currentProtocolVersion` already runs a proved genesis-epoch probe before the refresh (`DashSdkServiceImpl.kt:781-792`, `verifiedProtocolVersion` :1948), and DashConnect's gate can use it ([Open questions](#open-questions)). |

The remaining Platform work is now mostly Kotlin/JNI bindings of Rust that already exists:
#5421 (PR-2), #5715 (PR-3) and #5419 (PR-6), all three written by HashEngineering. All three
block the migration; none is bound in int04, all three are in int05, and PR-2 (#6902) and PR-3 (#6904) are merged.
HashEngineering also wrote PR-7 (#6905), the signing API the delegating signer needs; it blocks phase 3 until it
merges. PR-1 was dropped with `dash-st:` (decision 5). Phase 0 found PR-4 and PR-5 not needed (2026-12-09).
PR-8 (#6910, draft) is in int05 and probably not needed.

### Swift PRs that need Kotlin counterparts

| Swift capability | Swift PR | Kotlin PR | Status |
|---|---|---|---|
| Contract group owner and admins (`getContractGroupInfo`) | #5421 | PR-2 | #6902, merged 2026-12-12; in int05 |
| Keys read with `blockTimeMs` (`fetchIdentityPublicKeys`) | #5715 | PR-3 | #6904, merged 2026-12-13; in int05 |
| Delete by values, Rust picks the key | #5419 + #6228 | PR-6 | #6906, draft; in int05 |
| `withAdditionalSigningKeys` (identity-key sign path) | #4273 (+ #6545/#6550) | PR-7 | #6905, open; in int05 |
| Current epoch (`getCurrentEpoch`) | #4453 | PR-8 | #6910, draft; in int05; probably not needed |

The other Swift calls iOS DashConnect makes already have Kotlin equivalents in int04 (and int05): `updateIdentity`,
`createDocument`, `identityGetContractKeys`, `fetchKeysRemainingBudgets`, document list, data contract fetch, DPNS
usernames, `deriveConnectKey` / `deriveLegacyAppEncryptionKey`, and `loadIdentity` (about `refreshIdentity`).

### Upstream status (2026-11-17)

Refreshed 2026-12-08 for int04: states from `gh pr view`, and "in int04" from `git merge-base --is-ancestor` of each
merge commit against `075a0647cd` (int04's base) and `9766bab24a` (int36's). Refreshed 2026-12-13 for the five
bindings, all in int05: states from `gh pr view` that day.

| PR | State | What it means here |
|---|---|---|
| #5491 (romchornyi) | Merged 2026-10-23 (v5.1-dev), in int36 and int04 | `fetchContractKeys` returns the proved contract keys (before: always `{}`). PR-4 not needed (phase 0, 2026-12-09). |
| #5649 (PastaPastaPasta) | Merged 2026-10-29 (v5.1-dev), in int36 and int04 | `PlatformWalletManager.deriveConnectKey` / `ConnectSubFeature` (`wallet/PlatformWalletManager.kt` :857–:923 in int04, :651–:717 in int36) derives app keys at `m/9'/coin'/5'/<subFeature>'/0'/identityId'/leaf'[/purpose'/rotation']`: 6 is session authentication, 7 is app encryption with a hardened `rotation'`. `deriveLegacyAppEncryptionKey` covers the old 8-level path. Answers phase 0's derivation question; see phase 0 and phase 3. |
| #5421 (PastaPastaPasta) | Merged 2026-10-15 (v5.1-dev), in int36 and int04; rs-sdk-ffi and Swift only | Proved `dash_sdk_contract_group_get_info` returns `{ownerId, adminIds, name?, description?}`. PR-2 is its Kotlin/JNI binding. |
| #5715 | Merged 2026-11-03 (v5.1-dev), in int36 and int04; no Kotlin binding | `platform_wallet_fetch_identity_public_keys` returns the keys and `blockTimeMs`. iOS's Platform time. PR-3 is its Kotlin binding. |
| #5419 | Merged 2026-10-15 (v5.1-dev), in int36 and int04; no Kotlin binding | `platform_wallet_document_delete_by_values`: delete an index-only document by its values. iOS deletes `loginKeyResponse` with it. PR-6 is its Kotlin binding. |
| #6228 | Merged 2026-11-24 (v5.1-dev), in int04, not in int36 | Rust chooses the signing key for document replace, delete (by ID and by values), transfer, set price and purchase. Kotlin's `DocumentTransactions.delete` lost `signingKeyId`; PR-6's binding needs no key. |
| #5823 (QuantumExplorer) | Merged 2026-11-10 (v5.1-dev), **after** int36; in int04 | Proven `Sdk::state_transition_outcome` and unproven DAPI `getRecentStateTransitionStatus`. Not one of the PRs above, and iOS does not use it (see phase 4). An option only. In int04, Kotlin binds `getRecentStateTransitionStatus` and the proved `getStateTransitionStatusByHash` through `queries.PlatformBlocks` (#6121, PV15+); `state_transition_outcome` has no Kotlin binding. |
| #5588 | Merged 2026-12-07 21:28 UTC (v5.2-dev), **after** `075a0647cd`; not in int04 | Public, protocol-14-aware signing-key selection. Would have been the basis for PR-5, which phase 0 found not needed. In the next int build cut from v5.2-dev. |
| #5961 | Open, stacked on #5588 (base `feat/platform-wallet-signing-requirement`); not in int04 | Don't pick a budgeted or expiring key for data contract create or update. |
| #5683 | Merged 2026-11-18 (v5.2-dev), in int04, not in int36 | Refetch the identity before building an identity update; see [Key registration](#key-registration). |
| #6902 (PR-2) | Merged 2026-12-12 (v5.2-dev), in int05 | `Groups.contractGroupInfo`: the Kotlin binding of #5421 (owner and `adminIds`). |
| #6904 (PR-3) | Merged 2026-12-13 (v5.2-dev), in int05 | `Identities.fetchPublicKeysWithBlockTime`: the Kotlin binding of #5715. Its typed `IdentityPublicKeyInfo` has no contract bounds. |
| #6906 (PR-6) | Draft, in int05 | `DocumentTransactions.deleteByValues`: the Kotlin binding of #5419. Review comment raised 2026-12-13 on create's returned id (see [Open questions](#open-questions)). |
| #6905 (PR-7) | Open, in int05 | Option (b): public `PlatformWalletManager.withAdditionalSigningKeys`; `SignerNative` stays internal. |
| #6910 (PR-8) | Draft, in int05 | `SystemQueries.currentEpoch`, the Kotlin binding of #4453. |
| #5501, #6912 (issues) | Open | An identity update gives every added key a wallet derivation breadcrumb, external keys included, so keys added through #6905 end up in `pendingIdentityKeys` (see [Open questions](#open-questions)). |
| PR-2, PR-3, PR-6 | Rust merged, in int04's base; bound in int05 | #5421, #5715 and #5419 are merged; int04 has no Kotlin binding for any of them. The bindings are #6902, #6904 and #6906 (2026-12-13). |
| PR-7 | #6905, in int05 | `SignerNative` is `internal`. HashEngineering wrote it (added 2026-12-08). |
| #4273 | Merged 2026-08-26 (v4.2-dev), in int36 and int04 | Swift `KeychainSigner.withAdditionalSigningKeys`, which iOS wraps its identity updates in. No Kotlin counterpart in int04; PR-7 (#6905) in int05. |
| #4453 | Merged 2026-08-22 (v4.2-dev), in int36 and int04 | `dash_sdk_system_get_current_epoch` and Swift `getCurrentEpoch`, iOS's protocol-version gate. No Kotlin binding in int04; PR-8 (#6910) in int05. |
| #6365 | Merged 2026-11-28 (v5.2-dev), in int04, not in int36 | Swift `getCurrentEpoch`, `identityGetContractKeys` and the key-budget read run off the main actor (`nonisolated`). Swift only. |
| #6545, #6550 | Merged 2026-12-06 (v5.2-dev), in int04, not in int36 | Identity keys sign through `dash_sdk_sign_with_identity_private_key`, which checks the private key is the key's; on Kotlin, `SignerNative.signWithIdentityPrivateKey`, which `KeystoreSigner` uses. See PR-7. |
| #6572 | Merged 2026-12-07 21:06 UTC (v5.2-dev), **after** `075a0647cd`; not in int04 | Derives and signs post-quantum identity keys by key type. Deletes Kotlin `security.Hash160` on v5.2-dev. No effect here: it is `internal` in int04, and DashConnect's protocol code hashes with dashj/BouncyCastle. Keep using those for hash160 in the port. |

## Phases

### Phase 0: confirm the gaps (wallet, no Platform PR)

- Done 2026-12-09: check 1 (`fetchContractKeys` vs `getCurrentContractKeyId`, decides PR-4), check 2 (which key
  update, create and delete sign with, decides PR-5), check 4 (`KeystoreSigner` holds a dashj-created identity's
  keys), check 5 (proof-time tolerance) and check 6 (app-key derivation). See the results below.
- Done 2026-12-13 (int05): check 3, a delegating signer adds the app keys for one identity update, the way iOS's
  `withAdditionalSigningKeys` does, through PR-7's `PlatformWalletManager.withAdditionalSigningKeys` (#6905). See the
  int05 results below.
- Done 2026-12-13 (int05): the response document built from hex JSON is accepted and reads back with the same bytes
  (see the call map).
- Still open, needs a wallet with a legacy DashConnect connection: a key registered on the legacy (pre-rotation) path
  is found through `deriveLegacyAppEncryptionKey`.
- ~~Run `StateTransitionParser` on a `dash-st:` link and the vectors (decided PR-1).~~ Dropped 2026-12-08 (ADR-0080). (`wallet/test/app-connect-vectors.json` has no `dash-st:` vector anyway; its request and response vectors are shared with `dashpay://connect` and stay.)

#### Phase 0 results (2026-12-09)

Run on testnet, on an emulator, with SDK 5.2.0-int04, on #1716 @ `a974802d3`. The probe is a throwaway on the local
branch `test/dashconnect-sdk-phase0-checks` (not pushed). Nothing was broadcast: the identity's revision and balance
were the same before and after.

| Check | Method | Result | Verdict |
|---|---|---|---|
| 1. Contract keys | `Identities.fetchContractKeys` vs legacy `getCurrentContractKeyId`: 8 identities × the DashPay, response and DPNS contracts × ENCRYPTION/DECRYPTION, plus the contracts their bound keys name. 51 comparisons. | 49 match. The 2 mismatches are AUTHENTICATION queries, which the legacy call refuses and DashConnect never makes. One non-null point: identity `HVc6o…`, contract `D8benQ…`, ENCRYPTION, legacy 8, SDK 8. For a contract-group AUTHENTICATION query the SDK returned key 11, which is disabled (`disabled_at` set). | PR-4 not needed. The port must check `disabled_at`. Caveats: one non-null ENCRYPTION point and none for DECRYPTION; keys bound to a document type not covered (the SDK takes `documentTypeName`, the legacy call does not). |
| 2. Signing keys | A recording signer that refuses to sign (debug-only Java shim to SDK internals), so nothing is broadcast. | `IdentityUpdates.update`: disable a key → key 0 (MASTER); add a SECP256K1 key → the new key signs first, then MASTER; add a HASH160 key with bounds, budget and expiry (as at login) → MASTER only. `DocumentTransactions.create` `loginKeyResponse` → key 1 (AUTH, HIGH, SECP256K1). Delete by ID → refused for index-only `loginKeyResponse` ("deleting an indexOnly document requires the full document"), no sign request. Delete by values uses the same selector (`select_document_signing_key`), so it would pick key 1. | PR-5 not needed. PR-6 confirmed needed. For PR-7: the signer must hold the app encryption keys being added; HASH160 session keys don't sign. |
| 3. Delegating signer | — | Skipped. | Waits on PR-7. Done 2026-12-13 (int05, row D below). |
| 4. `KeystoreSigner` and dashj keys | For each of the 5 keys of a dashj-derived (DIP-13) identity after the cutover: `canSignWith`, `sign`, recover the signature; each key also checked on dashj's identity chain. | All 5 held and signed; all on dashj's chain. | `ConnectSigner` needs no dashj fallback. Caveat: that wallet was restored from seed and cut over a minute later (2026-11-20), not an identity that lived long in dashj before an upgrade. |
| 5. Proof-time tolerance | From code: int04 testnet builds the SDK through `SdkBuilder::new`, which sets `metadata_time_tolerance_ms` to 31 min (`rs-sdk/src/sdk.rs:195`, :1509); nothing turns it off. | Present, 31 min. | OK. It is looser than ADR-0079's 10-min stale bound, so PR-3's block time may be up to 31 min old; the wallet's stale check must allow for that. Not checked on device. |
| 6. App-key derivation | `deriveConnectKey` / `deriveLegacyAppEncryptionKey` vs the wallet's `ApplicationKeyDerivation`, same seed: sub-feature 6 ×3; sub-feature 7, two contracts × ENCRYPTION/DECRYPTION × rotation 0–2; legacy path, both contracts × both purposes. 19 comparisons. | 0 mismatches, private and public keys. | Phase 3 can take app keys from the SDK. Caveat: not tested against a key actually registered on the legacy path (no DashConnect connection on the wallet). |

#### Phase 0 results, int05 (2026-12-13)

Run on testnet, on a Pixel_9 emulator, with SDK 5.2.0-int05 (`5.2.0-int05-20261214.014846-1`) on #1834. The probe is a
throwaway on the local branch `test/dashconnect-int05-bindings` (not pushed) and calls only the SDK's public API: no
`SdkInternals` shim. Testnet was at protocol version 15. D, E and F were broadcast on a disposable identity
(`68VHegj…`): they cost 90,319,330 credits (about 0.0009 DASH) and took its revision from 0 to 2.

| Check | Method | Result | Verdict |
|---|---|---|---|
| A. Contract group info (PR-2) | `Groups.contractGroupInfo` (#6902) vs legacy `getContractGroup` / `getContractGroupOwner` for 2 group ids (one real testnet group, `4MjVAxDY…`); a random id; 3 malformed ids. | 0 mismatches. Random id → null; each malformed id → `InvalidParameter`. | PR-2 does what phase 4 needs. |
| B. Keys with block time (PR-3) | `Identities.fetchPublicKeysWithBlockTime` (#6904) vs `fetchPublicKeys` and legacy `getPlatformTime`; a random id; a short id. | Keys match `fetchPublicKeys`. `blockTimeMs` = legacy `getPlatformTime` (Δ 0 ms); the device clock was 2.3 min ahead. Random id → keys null; short id → `InvalidParameter`. | PR-3 replaces `getPlatformTime`. The typed `IdentityPublicKeyInfo` has no contract bounds (its KDoc says so), so DashConnect still needs the `fetchPublicKeys` JSON for bounds. |
| C. Current epoch (PR-8) | `SystemQueries.currentEpoch` (#6910) vs `currentProtocolVersion()` and `refreshProtocolVersion()`. | `protocol_version` 15 from all three. | Works; PR-8 is still probably not needed ([Open questions](#open-questions)). |
| D. Additional signing keys (PR-7; phase 0 check 3) | One `IdentityUpdates.update` inside `PlatformWalletManager.withAdditionalSigningKeys` (#6905), adding key 6 (session, HASH160, HIGH, budget 1e8, expiry +2 days) and key 7 (ENCRYPTION, SECP256K1, MEDIUM, rotation 0), both bound to `D8benQ…`. | Accepted. The new SECP256K1 key signed inside the scope. Both keys were then in the SDK's `pendingIdentityKeys` (0 before, 2 after, still 2 after F). | Phase 3 can use `withAdditionalSigningKeys`. The response contract `H8F9…` does not opt in to identity encryption keys (Drive `DataContractBoundsNotPresentError`), so the probe bound to `D8benQ…`; real logins bind to the requesting app's contract or group, so this is test setup only. The `pendingIdentityKeys` entries: see [Open questions](#open-questions). |
| E. Hex-JSON create and delete by values (PR-6) | `DocumentTransactions.create` of a `loginKeyResponse` from hex JSON, read back; delete by ID; `DocumentTransactions.deleteByValues` (#6906). | Created and read back with identical bytes. Delete by ID refused for the index-only type, as expected. `deleteByValues` succeeded and the document is gone. Create returned `$id` `717VHm4…`; the stored document's is `41QBFoL8…`. | Closes the phase 0 round-trip item; PR-6 works. Do not rely on create's returned id: it is the pre-broadcast placeholder (`deleteByValues` was given it and still deleted the document, since an index-only delete goes by its values). No refusal was hit; #6906's refusals are still untyped. |
| F. Revoke | `IdentityUpdates.update` disabling keys 6 and 7, signed by the manager's signer. | Both keys' `disabledAt` = the proof's block time. | Revoke works on the SDK. |

Not covered: a real DashConnect request end to end (QR or deep link, consent UI; the probe calls the SDK directly);
group-bound (`ContractBounds.ContractGroup`) app keys (D used single-contract bounds); a `deleteByValues` that needs
`$createdAt` (`loginKeyResponse` does not).

### Phase 1: Platform PRs and SDK bump

Open PR-2, PR-3, PR-6 and PR-7 (HashEngineering's bindings; PR-8 if its open question calls for it; phase 0 found PR-4 and PR-5 not needed) in `dashpay/platform` and
publish a new `dash-sdk-android` build from the 5.2 line (int04 is cut from v5.2-dev), then bump `dashSdkVersion` and
`gradle/verification-metadata.xml`.

Status 2026-12-13: all five have PRs (#6902 and #6904 merged, #6905 open, #6906 and #6910 draft) and in
5.2.0-int05; #1834 (squash-merged as `d6b983ecc`) bumped the wallet to it. Left: PR-6 and PR-7 merging, and an int
build with them from v5.2-dev. The port test did not use PR-8 (see [Port test results](#port-test-results-2026-12-13)).

### Phase 2: one SDK implementation and the cutover gate

Status 2026-12-15: implemented in this PR (#1707), commit `bab5ee4dd`. See
[Port test results](#port-test-results-2026-12-13).

DashConnect does not run before the cutover ([Decisions](#decisions-2026-11-17)), so there is
no two-implementation seam and no `LegacyConnectPlatform`. `AppConnectSession` calls the SDK
through a `ConnectPlatform` covering the roughly dozen operations left in the call map, with one
implementation, `SdkConnectPlatform`, or calls the SDK directly. If `ConnectPlatform` stays an
interface, its only reason is testing: unit tests run `AppConnectSession` against a fake.

Every new-SDK write needs the SDK `walletHandle`, and the SDK wallet exists only after the
cutover. Before the cutover DashConnect is hidden. The cutover itself will eventually be removed
or greatly simplified, so this gate is temporary. Make it a single check in one place
(`ConnectAvailability`, which already gates DashConnect on the build and the Platform protocol
version, is the natural home) that is easy to delete with the cutover.

The gate hides every entry point, not just the screen:

- The Connections row in Tools (`ToolsScreen.kt:332`). It already shows only when
  `ConnectAvailability.availability` is true (`ToolsViewModel.kt:189`), so the gate goes into
  that value.
- Scanned DashConnect QR codes (`dash-key:`, `dash-st:`, `dashpay://connect`), all found by
  `DashConnectUri.isConnectUri` (`DashConnectUri.kt:213`). Four scan paths send them to the
  Connections screen: home (`WalletFragment.kt:337` in Advanced mode, :361 otherwise), the
  address input (`DashAddressInputFragment.kt:45`), Payments' Pay (`PaymentsPayFragment.kt:164`)
  and Advanced Send (`AdvancedSendFragment.kt:146-150`). Each checks `Constants.SUPPORTS_CONNECT`
  today; each should check the gate instead.
- Links opened from a browser or another app. The manifest routes `dash-key:`, `dash-st:` and
  `dashpay://connect` to `MainActivity` (`AndroidManifest.xml:131-152`), and `handleIntent`
  sends them to the Connections screen (`MainActivity.kt:548-557`). The intent filters stay,
  since the manifest can't follow a runtime gate, so `handleIntent` checks it.

Before the cutover a scanned or opened DashConnect URI is treated as unsupported, not routed
to a screen that says DashConnect is off. A scanned QR falls through to the normal
unrecognised-QR error, as it already does where the build has DashConnect off. An opened link
opens the wallet as usual and shows a short toast that the link isn't supported yet (the one
new string, see [Decisions](#decisions-2026-11-17)); it is not routed anywhere.

After the cutover (decision 5) only `dashpay://connect` is answered. The `dash-key:`/`dash-st:`
intent filter stays, only so an opened link gets the refusal: iOS keeps both schemes registered
for the same reason (`Info.plist:90-91`, ADR-0080). Without the filter an older app's link would
open nothing, or another app, and the user would not learn why. `isConnectUri` keeps
recognising both schemes so the four scan paths and `handleIntent` still route them to the
Connections screen, which refuses them before any parse, username or busy check, with one
message for a scan and a link (decision 5). The check is on the scheme alone; iOS compares it
case-insensitively (`isLegacyUri`, `DashConnectUri.swift:16-25`), while today's `isKeyUri`/`isStUri` are
case-sensitive (`DashConnectUri.kt:200-202`).

### Phase 3: signer

Status 2026-12-15: implemented in this PR (#1707), commit `2b5a42309`. See
[Port test results](#port-test-results-2026-12-13).

As implemented there is no `ConnectSigner` and no wallet-side signer. Identity keys are signed by the SDK's own
signer (`PlatformWalletManager.signerHandle`, a `KeystoreSigner`). The app keys a login adds, and a revocation's fence
key, sign their own addition through `PlatformWalletManager.withAdditionalSigningKeys` (PR-7, #6905, in int05), which
holds them for that one identity update and zeroes its copies afterwards; the SDK keeps the completion protocol. The
app keys come from the SDK (`PlatformWalletManager.deriveConnectKey`, #5649), never from dashj, and there is no
fallback to the dashj identity chain and no `requireIdentityChainKeys` call: DashConnect runs only after the cutover,
on the SDK alone (phase 0 check 4 found `KeystoreSigner` signs with a dashj-created identity's keys). Phase 0 showed an
added SECP256K1 key signs the identity update itself, before MASTER; HASH160 session keys do not sign.

**The legacy per-sign `authorize()` and `checkScope()` hooks are not kept.** Each write (`ConnectPlatform`'s
`updateIdentity`, `createResponse`, `deleteResponse`) takes a `beforeSubmit` that runs `authorize()` and `checkScope()`
once, immediately before the SDK call; nothing runs per signature inside it. The SDK calls its Kotlin signer once per
signature, but int05 offers no public hook there: `KeystoreSigner` is final with a private full constructor, the
manager's signer is private, `withAdditionalSigningKeys` takes only the keys and the block, and `SignerNative`
(`createSigner`/`completeSign`) is still `internal`. The wallet builds its `WalletStorage` `DEVICE_BOUND` with no
`BiometricGate`, so no Keystore authentication window gates a signature either. A per-signature check needs an SDK
API: a sign-approval callback on `PlatformWalletManager` (or on `withAdditionalSigningKeys`) called in `dispatchSign`
before any key is read, or a public signer-handle factory so the wallet can wrap `KeystoreSigner` in a refusing
`NativeSignerBridge`. Every other SDK write in the wallet (External Send, DashPay, usernames, invites) passes
`signerHandle` the same way, with any authorization checked once before the flow.

The rotation search is wallet code, as on iOS (V2L:498-536): derive rotation 0, 1, 2… until a
key is not on the identity, capped at that purpose's key count, then try the legacy path
(`deriveLegacyAppEncryptionKey`) on testnet and devnet only.

### Phase 4: move reads, then writes

Status 2026-12-15: implemented in this PR (#1707), commit `2b5a42309`. See
[Port test results](#port-test-results-2026-12-13).

1. Reads: identity, contracts, protocol version, documents, DPNS name, key budget, contract key ID. (The `dash-st:` decoder: dropped 2026-12-08, ADR-0080.)
2. PR-2 and PR-3 reads: contract-group owner and `adminIds` (#5421), Platform time (the `blockTimeMs` of the keys read, as iOS does). Contract bounds come from the SDK's persisted key rows, not the proved keys read.
3. Contract-group consent (wallet work from the consent decision): `AppConnectGroupConsent`, the `VerifiedContractGroup` usage in `AppConnectSession` and `AppConnectPlan` (including `requireGroupScopes` and the approve sheet's `consentText`), and the stored group scopes move from listing members to the owner and admins plus a warning. A group with admins, or whose admins can't be read, is treated as administered, and the sheet warns that others can add contracts the key will act in, as iOS does. The sheet change needs a design or copy decision against the Figma first (iOS's wording is `DashConnectPermissionText.swift:88` and :123); see [Open questions](#open-questions).
4. Writes, smallest blast radius first: delete the response document (needs PR-6: by values; Rust picks the key, #6228, on iOS and Kotlin alike), create it, identity update (login, then revoke). (Key registration and token purchase: dropped 2026-12-08, ADR-0080.)

The steps are an order of work, not separate releases. There is no legacy path to keep, so
DashConnect ships on the SDK only once every call has moved, and the kotlin-platform calls
are removed in the same change (phase 5). Map the new SDK's errors (`DashSdkError` and others) onto the same
"submitted / unknown / failed" outcomes. iOS shows a design that ports with int04 as it is:
record an intent before submit, a 60 s timeout per write and no retry
(`AppConnectWriteExecutor`); a consensus error (`DashSdkError.consensusError` in Kotlin)
means Refused, any other failure means read again (the identity, or the response document
by `appEphemeralPubKeyHash`). #5823's proven `state_transition_outcome` (or the unproven
`getRecentStateTransitionStatus`) is not needed for that; iOS does not use it. #5823 is in
int04's base, but Kotlin binds only `getRecentStateTransitionStatus` (unproved), through
`queries.PlatformBlocks`; `state_transition_outcome` has no Kotlin binding. int04's
`PlatformBlocks.getStateTransitionStatusByHash` (`PlatformBlocks.kt:81`) is proved when it
answers `IN_BLOCK`, and could back the read-again step for a write whose transition hash the
wallet knows. It needs protocol version 15 (testnet, not mainnet at 14 yet). An option to
check; the plan stays the iOS design.

### Phase 5: remove the legacy path

Status 2026-12-15: implemented in this PR (#1707), commit `2b5a42309`. See
[Port test results](#port-test-results-2026-12-13).

This ships with phase 4, not later: DashConnect does not run before the cutover, so there is
nothing to keep. The change that moves DashConnect onto the SDK also removes the
kotlin-platform calls and the `org.dashj.platform` imports from `ui/more/connections`,
including DashConnect's call into `IdentityRepository.ensureCriticalAuthenticationKey`.
`libsdklib.so` stays in the APK while DashPay (`PlatformRepo`, `PlatformSyncService` and
others) still uses kotlin-platform.

DashConnect then no longer needs the identity-key backfill (`requireIdentityChainKeys`). The
backfill may still be needed for DashPay, which reaches it through `addMissingKeys`
(`upgradeIdentity`), until that path moves to the SDK too.

The same change removes everything that exists only for `dash-key:`, `dash-st:` and token
purchase (decision 5):

- Parsers: `DashConnectUri.parseKeyRequest` (`DashConnectUri.kt:120`), `parseStRequest` (:259),
  `DashStRequest` (:44), the `dash-key:` branch of `parseRequest` (:193) and
  `LEGACY_KEY_REQUEST_ERROR` (:111). `isKeyUri`/`isStUri` become one scheme-only check used to
  refuse (phase 2). `dashpay://connect` keeps `parseConnectRequest` (:154) and the request
  types it fills (`DashKeyRequest`, `AppConnectRequest`).
- Token purchase: `AppConnectSession.prepareTokenPurchase`, `submitTokenPurchase` and
  `setupPurchaseSigningKey` (:116-212), and the CRITICAL/`ECDSA_HASH160` branch of `signingKey`
  (:524; MASTER and HIGH stay for login, revoke and the response document);
  `TokenPurchaseApproval.kt`, `TokenPurchaseSubmission.kt`, `ApproveTokenPurchaseDialog.kt`; the
  purchase calls in `DashConnectRepository` (:139-146) and `PlatformDashConnectRepository`
  (:129-142); the purchase state and actions in `ConnectionsViewModel` (:87-89, :318-322,
  :380-435) and the dialog in `ConnectionsFragment` (:172); the purchase receipts in
  `DashConnectConfig` (`dash_st_purchases`, :99, :150-180; decide whether to clear the stored
  key or leave it).
- Purchase-signing setup: `IdentityRepository.ensureCriticalAuthenticationKey` (:170, :689) and
  the `includeCriticalAuthenticationKey` parameter of `addMissingKeys` (:700-727), which only it
  sets. `addMissingKeys` itself stays for DashPay's `upgradeIdentity`.
- Strings: `dash_st_*` in `wallet/res/values*/strings_app_connect.xml` (`dash_st_purchase_*`,
  `dash_st_key_setup*`, including `dash_st_key_setup_warning`), in every locale.
- Tests for the above: `TokenPurchaseTest`, `TokenPurchaseSubmissionTest`, `DashStUriTest`, the
  purchase-migration tests in `IdentityRepositoryConnectKeyTest` (:205-245) and the `dash-key:`
  parser cases.

Not purchase-only, so it stays: the identity-key backfill (login and revoke use it until they
move), CRITICAL-level app grants in a `dashpay://connect` login (`AppConnectSession.kt:330`,
`AppConnectPlan.kt:155`, :216; strings `dash_connect_capability_act_tokens*`), with which the
app buys tokens with its own key, and the request and response vectors.

For kotlin-platform#43 this means DashConnect is no longer involved: it has no path into
`addMissingKeys` once purchase setup is gone, so #43 and the backfill guard in
`addMissingKeys` are DashPay's alone (see [Relation to #1540](#relation-to-1540)).

The cutover gate from phase 2 is deleted when the cutover itself is removed or simplified,
and the pre-cutover toast and its string go with it. The refusal and the `dash-key:`/`dash-st:`
intent filter stay.

### Port test results (2026-12-13)

On 2026-12-13 phases 2–5 were implemented and tested on a local branch based on #1834 (SDK 5.2.0-int05) with #1716
merged in. On 2026-12-15 the commits were rebased onto #1834 (then on `feat/kotlin-sdk-phase-2` with #1716
squash-merged) without conflicts and pushed as part of this PR (#1707). On 2026-12-16, after #1834 was squash-merged
into `feat/kotlin-sdk-phase-2` as `d6b983ecc`, they were rebased onto that branch with no code change. The code is
unchanged by the rebases; the device test below ran on the pre-rebase commits.

On 2026-12-18 [#1847](https://github.com/dashpay/dash-wallet/pull/1847) (App Connect: send the identity's current
encryption key at any path the wallet derives, plus retry and publish checks, written against kotlin-platform) merged
into master, and master was merged into `feat/kotlin-sdk-phase-2` (`5326043cb`). The port was rebased onto that, so
every hash changed. Conflicts kept both sides: master's #1828/#1830/#1839 scan routing plus this PR's cutover gate,
which now also covers master's quick-scan (`SendCoinsQrActivity`) and External Send paths; for the App Connect files
the SDK version was kept, since it already had #1847's key derivation. `bb2bcc497` ports #1847's remaining checks: a
retry fills only the encryption slots its saved record has, publish re-reads the identity and refuses if a recorded
encryption key is gone, changed or disabled, or if the identity changed, and a link whose cutover wait was overtaken
by a newer intent is dropped.

On 2026-12-21 [#1751](https://github.com/dashpay/dash-wallet/pull/1751) (explain an identity mismatch in a dialog
instead of a toast) merged into master and from there into `feat/kotlin-sdk-phase-2` (`cdccdc274`), and the port was
rebased onto it. Both sides were kept: the SDK `prepare` now throws #1751's `AppConnectIdentityMismatch` with the
Base58 ids (the QR's hint and `ConnectIdentity.idString`), the same strings `Identifier.toString()` gave on the legacy
path; `ScanOutcome.IdentityMismatch` sits beside this PR's `LegacyCodeRefused`; and #1751's username lookup (the local
profile's display form, then the stored username) is unchanged, since the port keeps the identity id from
`IdentityRepository` and only moves `resolveWalletUsername` onto the SDK. Hashes below are the current ones:

| Commit | What |
|---|---|
| `bab5ee4dd` | Phase 2: cutover gate, `dash-key:`/`dash-st:` refusal |
| `2b5a42309` | Phases 3–5: SDK port, legacy removal |
| `a21083fc8` | Revoke logging, shorter refusal toast |
| `5bd096b96` | Unreadable contract group warns instead of refusing, like iOS |
| `bb2bcc497` | #1847's retry and publish checks on the SDK port |

63 files changed in the port. Unit tests on the 2026-12-16 rebased head: 5,842, 0 failures, 1 skipped. On the
2026-12-18 head (with #1847 and `bb2bcc497`): 6,071, 1 failure (`DashPayConfigShieldedBalanceCacheTest`, unrelated,
passes alone), 1 skipped; connection tests 385, 0 failures. No `org.dashj.platform`
imports are left in the connections package. The copy for the three new strings (pre-cutover link toast, legacy-code
refusal, group-administered warning) is temporary English marked `TODO(figma)`.

Run on testnet (protocol version 15), on a Pixel_9 emulator, with the wallet past the cutover, identity
int05-resume-4 (`68VHegj…`), and a real DashConnect client (Yappr, app/contract id `8mjmcXmf…`) sending a
`dashpay://connect` request.

| Step | Result | Verdict |
|---|---|---|
| Login (approve sheet, then identity update) | The approve sheet showed Yappr, the username and identity, the "never connected" warning, funding limit 0.51 DASH and expiry Mar 13, 2027. No group warning: Yappr's request did not need one. The identity update added keys 8 and 9 (ECDSA_HASH160) and 10 (ECDSA_SECP256K1) inside `PlatformWalletManager.withAdditionalSigningKeys` (#6905). Yappr signed in. | Pass |
| Response document | Created and read back: "exact response confirmed" on attempt 1 (#6906 create path, read back by `appEphemeralPubKeyHash`). | Pass |
| Revoke (Connections, Disconnect) | Yappr moved to the Disconnected tab with Reconnect. The wallet settles a grant only after it reads the identity back with the app keys disabled and the response deletion (`deleteByValues`, #6906) has not failed: a deletion the SDK reports done is taken as done, and one whose outcome is unknown (a timeout or other non-consensus error) counts only once a read-back by `appEphemeralPubKeyHash` finds no exact response left; until then the grant record is kept and revocation reports it unconfirmed. This test saw a deletion reported done, not the unknown path. A first attempt left Yappr Active with no log. Whether the dialog's confirm was actually tapped could not be established, because the revoke path logged nothing. So `a21083fc8` added revoke logging: start, keys to disable, each identity update, each response delete, settlement, failure and cancellation (ids and counts only). That logging is unit-tested but not yet seen on device. | Pass |
| `dash-key:` and `dash-st:` links | Both refused with the refusal toast before any parse, even while the Connections list was loading. The first toast text was cut at two lines (the Android 12+ toast limit); `a21083fc8` shortened it to "Old DashConnect code. Ask the app for a new connect link.", checked on device. An upper-case `DASH-ST:` link never reaches the wallet: Android matches intent-filter schemes case-sensitively, so the case-insensitive check matters only for scanned codes. | Pass |
| App keys in the SDK's store | Keys 8–10 were stored watch-only (the persister breadcrumb mismatch, the same as dashpay/platform#5501 / #6912). It did not block login or revoke: the wallet does not sign with app session keys, and revoke signs with MASTER. | No impact here |

Platform PRs after the port test:

| PR | Exercised by | Verdict |
|---|---|---|
| #6902 PR-2 `Groups.contractGroupInfo` | Probe row A. The port calls it only for a group-bound request; the Yappr request was not shown to be one. | Proven by the probe; not exercised end to end. |
| #6904 PR-3 `Identities.fetchPublicKeysWithBlockTime` | Probe row B and the port (identity keys and block time at login and revoke). | Works. |
| #6905 PR-7 `withAdditionalSigningKeys` | Probe row D and the port login. | Works. |
| #6906 PR-6 `DocumentTransactions.deleteByValues` | Probe row E and the port revoke. | Works. The KDoc point about the create-returned id stays (review comment on #6906). |
| #6910 PR-8 `SystemQueries.currentEpoch` | Probe row C. The port reads `DashSdkService.currentProtocolVersion()` instead. | Works, but not needed. |

A failed `Groups.contractGroupInfo` lookup now matches iOS (`5bd096b96`). Before, approval refused the login when the
lookup failed (not found, timed out, network or proof failure), which was stricter than iOS. Now:

- Approval treats the group as administered with an unknown owner (a sentinel owner no identity has; iOS also uses one,
  V2L:52) and shows the group-administered warning. The user may approve. The consent text says the group's owner and
  admins could not be read.
- Still refused: a group that is read but whose owner is not the app contract's owner.
- Still fail-closed: revocation's check of app keys the wallet has no record of (`unrecordedAppKeys`). An unreadable
  group there means "complete revocation is not confirmed".
- A plan approved with an unreadable group accepts a later app-owned read of it before each write. A group shown as
  readable that later becomes unreadable is a scope change and is refused.
- A malformed group id can't occur: the request parser takes a fixed 32-byte slice, so any odd id reaches the lookup
  and gets the warning.

349 connections unit tests pass. Not tested on device: it needs a group-bound request from the test client.

No PR-side issue was found. The only defect seen is the Rust breadcrumb issue (#5501/#6912).

### Device test, 2026-12-18 (rebased head with #1847)

The results above stay as they were; they ran on the pre-rebase commits. This run used a build of `080d259ea` (the
port rebased onto `feat/kotlin-sdk-phase-2` with #1847, plus `bb2bcc497`) on a Pixel 5 emulator (`Pixel_5_API_34_2`,
API 34), testnet. The wallet was upgraded from a 12.0.3 build and was already past the cutover. Identity `9Hdp9vd…7QDZj`
(username Fd3f3). The client was Yappr, sending `dashpay://connect` links. Every button was tapped by hand.

| Step | Result | Verdict |
|---|---|---|
| Login | Approve added app keys 5 and 6 (login, ECDSA_HASH160) and 7 (Yappr's encryption key, ECDSA_SECP256K1, new because the identity had none). Publish re-read the identity (the #1847 check, success case): key 7 was live and the response was published, confirmed on attempt 1. The return-to-yap.pr dialog showed, Yappr signed in, and the private feed worked (encryption key 7 in use). | Pass |
| Revoke (Disconnect) | The revoke logging from `a21083fc8` was seen on device for the first time: started (1 grant record), keys to disable [5, 6], identity update landed, response deleted, 1 grant settled, 0 unresolved. About 10 s. Encryption key 7 stays on the identity by design. | Pass |
| Reconnect (#1847 case: the current encryption key is reused) | Approve added only keys 8 and 9 (login). Key 7 was sent again; no encryption key was registered. The publish re-read passed; the response was confirmed on attempt 2 (attempt 1 read too early). Yappr signed in, the private feed worked, no errors. | Pass |
| App keys in the SDK's store | `DashPersistence` logged `IdentityKeyDerivationMismatchException` ("persisted WATCH-ONLY") for each added app key: the known SDK limit (dashpay/platform#5501 / #6912). | No impact on login |

Covered by unit tests only, not on device: #1847's legacy-path key (no identity with one was available) and
later-rotation key, a retry from a saved record, and the publish refusal on a disabled key or a changed identity.

## Testing

- Unit: the existing DashConnect suites against a fake `ConnectPlatform`, including that each write runs its
  `beforeSubmit` authorization and scope check once before the SDK call (there is no `ConnectSigner` and no
  per-signature check; see [Phase 3](#phase-3-signer)); consent tests
  that a group with admins, and a group whose admins can't be read, are both treated as
  administered and carry the warning; a gate test that DashConnect is unavailable before the
  cutover; refusal tests that every `dash-key:` and `dash-st:` code, on every network and in
  any case, is refused before any parse, from a scan and from a link, with the one message.
  (The `dash-st:` decoder and key-registration tests: dropped 2026-12-08, ADR-0080.)
- Device (testnet, PV14): login, the Connections list, revoke, reconnect, Reset Wallet and
  same-seed restore. These passed on the legacy path on 2026-10-28 (Pixel 9 emulator,
  identity created by the Kotlin SDK) and must pass again on the new one, after the cutover.
  Before the cutover, check that the Connections row is hidden, that a scanned DashConnect QR
  gets the unrecognised-QR error, and that an opened DashConnect link lands on the home screen and shows the not-supported toast.
  After the cutover, check that a scanned and an opened `dash-key:` and `dash-st:` code each
  show the refusal and change nothing.
- Device, new path, 2026-12-13 (pre-rebase commits of this PR, testnet PV15; see
  [Port test results](#port-test-results-2026-12-13)). Passed after the cutover: login, the Connections list, revoke,
  and the refusal of an opened `dash-key:` and `dash-st:` link.
- Device, new path, 2026-12-18 (rebased head `080d259ea` with #1847, Pixel 5 emulator, API 34; see
  [Device test, 2026-12-18](#device-test-2026-12-18-rebased-head-with-1847)). Passed: login with a new encryption
  key, revoke with the new revoke logging seen, and reconnect reusing the current encryption key. Still to do on
  device: Reset Wallet and same-seed restore; the pre-cutover checks (hidden row, unrecognised-QR error, not-supported
  toast); a scanned (QR) `dash-key:`/`dash-st:` code; a group-bound request; and #1847's retry from a saved record and
  publish refusal (disabled key, changed identity), which are unit-tested only. Still open from phase 0: a key
  registered on the legacy path (no identity with one is available).
- Token purchase on a live network: dropped 2026-12-08 (ADR-0080).

## Open questions

The three questions of 2026-10-28 are answered (see [Decisions](#decisions-2026-11-17)). What
is left (the PR-8 question added after the iOS recheck of 2026-12-08; whether Android follows ADR-0080 was
answered the same day, decision 5):

- The approve sheet under the iOS consent model: its layout and copy for the owner, the admins
  and the "others can add contracts the key will act in" warning need a decision against the
  Figma. iOS's wording is `DashConnectPermissionText.swift:88` and :123; do not port it without
  that decision.
- The `dash-key:`/`dash-st:` refusal (decision 5) needs its copy from Figma, as the pre-cutover toast does. iOS's
  wording is `AppConnectLogin.swift:55-57`; do not port it without that copy. This PR has temporary
  English, marked `TODO(figma)`, for the refusal, the pre-cutover toast and the group-administered warning; all three
  still need Figma copy.
- Add PR-8, or accept the SDK's refresh behaviour? DashConnect's gate today (`AppConnectSession.requireProtocolVersion`
  :104, `ConnectAvailability`) reads the legacy client's version after a proved query and keeps the highest in memory.
  On the SDK it can use `DashSdkService.currentProtocolVersion`, which probes before it refreshes, so a failed read is
  null, not a stale 13. That read goes through `ProtocolVersionLatch` (`ProtocolVersionLatch.kt:206`), which returns
  the remembered version when the live read fails and the network was once seen at 14 or later; 14 is also
  DashConnect's minimum. Protocol activation is one-way, so that is safe for DashConnect's gate, and PR-8 is not
  needed if the gate uses it. It differs from iOS, which refuses when the read fails; the write that follows fails
  on its own if Platform can't be reached. (int05 has #6910's `SystemQueries.currentEpoch`; on testnet it agreed with
  `currentProtocolVersion()` and the refresh, 2026-12-13.) The port test took this route: its gate reads
  `DashSdkService.currentProtocolVersion()`, so PR-8 is not needed for it
  ([Port test results](#port-test-results-2026-12-13)).

From the int05 probe (2026-12-13; see [Phase 0 results, int05](#phase-0-results-int05-2026-12-13)):

- Contract bounds in the typed keys read? #6904's `IdentityPublicKeyInfo` has none (its KDoc says so). DashConnect
  needs bounds to confirm a registration and to find app keys it has no record of, so it reads the `fetchPublicKeys`
  JSON next to `fetchPublicKeysWithBlockTime`. Adding bounds to `IdentityPublicKeyInfo` is a possible follow-up, not
  filed.
- `DocumentTransactions.create` returns the pre-broadcast placeholder `$id` (`717VHm4…`), not the stored document's
  (`41QBFoL8…`): the SDK makes the entropy and the real id at broadcast. DashConnect must not rely on create's
  returned id; read the response back by `appEphemeralPubKeyHash`, as iOS does. #6906's KDoc says to pass "the id the
  create returned" and calls the return value a confirmation; raised as a review comment on dashpay/platform#6906
  (2026-12-13).
- Keys added through `withAdditionalSigningKeys` end up in the SDK's `pendingIdentityKeys`. Rust `apply_landed_update`
  stamps every added key with the wallet slot breadcrumb; the Kotlin persister derives that slot, gets a different key
  and records a pending repair. Tracked upstream as dashpay/platform#5501 and #6912. No signing or funds impact, and
  the wallet does not read `pendingIdentityKeys` today. Wallet side: after the keys were disabled, the wallet's heal
  reported them watch-only and `SdkWalletBinder` logged a stale "fall back to dashj" warning; the heal settled and
  writes were not blocked. The port test saw the same for keys 8–10, without blocking login or revoke.
- #6906's refusals are still untyped (`DashSdkError`, "may have been sent"), so DashConnect reads state before any
  retry, as the iOS outcome handling in [Phase 4](#phase-4-move-reads-then-writes) already does.
