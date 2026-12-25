# App Connect v2

This implementation follows the [Yappr App Connect profile](https://github.com/PastaPastaPasta/yappr/blob/staging/docs/APP_CONNECT_PROFILE.md)
and the iOS implementation in dashpay/dashwallet-ios PRs 1202, 1204 and 1210.
`wallet/test/app-connect-vectors.json` is the published interoperability fixture,
not a real user's keys or a pinned production app ID.

## Requirements

- The published `org.dashj.platform` Android SDK `5.0.1`, including V1 key
  limits, DIP-13 application derivation, complete proof-verified contract-group
  scope and remaining-budget queries,
  identity updates and index-only document deletion.
- A network running Platform protocol version 14 or later; mainnet, testnet and devnets
  must match the scanned request's network selector (`m`, `t`, `d`). Below version 14 the
  Tools entry is hidden and the Connections screen and every operation report DashConnect
  as unavailable (`ConnectAvailability`). The SDK must be configured
  for the actual devnet, not merely for testnet coin derivation.
- Wallet-owned unbound master and HIGH document-signing keys. New identities also
  include an unbound CRITICAL authentication key. Existing identities without it get it
  in the background, with any missing transfer or messaging key
  (`SdkDashPayKeyProvisioning`, `MissingKeys`): it is paid from the identity's credits, only
  when it has enough, and tried again on the next sync. A token purchase that comes before that
  still offers its own signing-key setup, which discloses the fee; purchase terms are refreshed
  and require a second, separate approval afterward.
  Bound, disabled, expiring or foreign CRITICAL keys do not suppress explicit
  provisioning; the pinned SDK checks wallet ownership and these key properties.

The wallet consumes the released `dash-sdk-java`, `dash-sdk-kotlin` (the `dpp`
publication), and `dash-sdk-android` artifacts from Maven Central. Wallet CI does
not clone or build Kotlin Platform or Platform, run native SDK tests, or publish
SDK artifacts. SDK builds, native tests, and publication belong to the SDK project.

The wallet and Kotlin SDK use DashJ `24.0.0` for networks running Core 24; its
checksums are enforced as described under the DashJ release below.

## Lifecycle

Only v2 login requests are supported, carried by `dashpay://connect` or `dash-key:`. Legacy v1 links are rejected
at parsing and again before session preparation or approval, including retries.
There is no synthesized legacy grant or legacy response-encryption fallback.
This does not affect the separate `dash-st:` v1 token-purchase format or
record-based revocation of previously registered application keys.

Preparation proves app/target ownership, encryption opt-in, identity hint and
request age. The approval sheet shows each exact grant, optional binding toggles,
budget and lifetime presets, app ID and callback host. Unknown app labels are
unverified; no label-based branding or silent approval is used.

Connection records have explicit loading, ready and unavailable states. A failed
audit read hides stale rows, blocks scanning and connection/purchase actions, and
shows Retry without implying that any on-chain access has been revoked. Only a
successful new observation restores the ready state.

Contract-group approvals require a complete proof-verified snapshot: owner,
admins, whole-contract members, document-type members and token positions. The
group owner must match the proved app-contract owner. An administrator-managed
group is supported; the approval sheet identifies who can expand it and lists
every current member. Consent explicitly covers future members and, for whole
contracts, future document types and tokens. Token purchase payments credit the
purchased token's contract owner, which can differ from the app owner.

The SDK verifies every page at one block, retries a mixed-block read up to three
times and rejects incomplete or oversized scope instead of truncating it. The
wallet compares the selected groups against the displayed snapshot before seed
access, immediately before identity-update submission, and before publishing the
response. Changed scope stops approval and refreshes the sheet for another
explicit approval. Proof failures remain failures. Pending/confirmed records and
revocation controls survive refresh errors; existing keys are not claimed to have
been rolled back. The approved owner/admin/member sets are persisted with the
exact grant keys. A newer block without a semantic change does not invalidate
consent. Revocation of recorded keys still uses the existing audit path.

Recovery also decodes the persisted approved group scope instead of treating a
newly fetched scope as the old approval. Changed or missing prior metadata shows
a scope-change warning and requires a new, initially unchecked acknowledgement
before Approve is enabled. The session enforces that acknowledgement before seed
access, independently of the UI, and checks that the stored approval still matches
the snapshot captured during preparation. A refreshed sheet resets acknowledgement.
Only an explicit approval can persist the new scope; opening or refreshing the
sheet does not overwrite the previous approval. Malformed stored metadata fails
closed, while recorded-key revocation does not depend on decoding this metadata.

### Reason For Restoring Group Approvals

The temporary group rejection added in `75cca51d7` addressed the valid concern
that owner-only validation could authorize a broader scope than the sheet showed
([review](https://github.com/dashpay/dash-wallet/pull/1604#pullrequestreview-5636671846)).
However, it also broke the actual Yappr v2 login: its primary CRITICAL key uses
contract-group bounds. Asking the app to substitute a single-contract binding is
not functionally equivalent for that CRITICAL profile.

Platform already had proof-verifying membership/admin queries; our Android bridge
discarded everything except the owner. The fix exposes that information and adds
informed dynamic-group consent and final scope checks. It does not bypass proof
verification, weaken the requested security level or change Yappr's QR protocol.
The SDK's `docs/contract-group-scope.md` documents pagination and JNI build-order
guarantees. The latter was added after verification caught a stale ARM64 JNI
wrapper being packaged before SWIG generation completed.

### Grant Lifecycle

A connection has one funding limit and one expiry, set by the user before approving
(MO-1117). The limit starts at the total the app requests across its keys, capped
at 5 DASH (5 DASH when a key has no budget); the user may pick 0.1, 0.5, 2 or 5 DASH
or a custom amount above 0 and up to 5 DASH, above or below the request. It is split
between the selected keys: a DashPay profile key gets 0.002 DASH (half the limit
under 0.004 DASH) and the app's own keys share the rest. The expiry starts at the
app's request capped at one year, 90 days when none is requested, and may be 30, 90
or 365 days or a custom date up to a year away; it must remain over an hour beyond
proved block time. Consent checks only these wallet maximums, not the request's own
budget or expiry. A recovering approval keeps the limits it was prepared with. The
primary binding cannot be unchecked.

For each selected auth binding the derivation leaf is
`hash256(appEphPub || u8(originalBindingIndex))`. V1 uses `hash256(appEphPub)`.
The on-chain response lookup is always `hash160(appEphPub)`. Shared encryption
keys use DIP-13 sub-feature 7. A login registers rotation 0 only when the identity
has no key for the binding, and never silently rotates one. To find an existing
key, the wallet derives rotation 0, then each later rotation while the one before
is on the identity, then, on testnet and devnet, the pre-rotation path that wallets
used before the DIP added the rotation level. It sends whichever of them is the
identity's current key. Selection uses the proved current contract-key index, not
numeric key order. Disabled, unavailable, or foreign indexed keys are omitted; the
index is checked again before the encrypted response is published. Retrying a saved
approval fills only the encryption slots its saved response has.

Before broadcasting, the wallet stores a scoped pending grant with exact public
keys, approved limits, selected binding indices, and encrypted response triple.
Before allocating key IDs or saving that record, approval checks every other
grant in the same wallet/identity/network scope, regardless of app or connection
ID. An unresolved submitted registration blocks approval until it is settled or
permanently fenced; only the request currently being recovered is excluded.
No seed or derived private key is persisted. A master-signed update adds keys
and disables previous auth keys for the same identity/app/connection ID. Without
a connection ID, older keys are not disabled. All exact keys must be confirmed
before publishing the triple to system contract
`H8F9mP1BM55TE1ShsxPZHzhyinaMdY9bMmP85mkDhcJJ` / `loginKeyResponse`.
Previous responses are deleted using their complete original values, not replaced.

An uncertain registration retains its record. A retry re-derives the same keys,
preserves approved limits and settles from fresh identity/response reads. If an
unknown registration is still absent, revocation reserves a missing authentication
key ID with a wallet-only key. Once confirmed, non-reusable IDs fence the entire
old atomic update. A race or failed fence retains the record for another attempt.
The explicit close action leaves that audit record intact and never emits a
declined callback or claims access was revoked. A fresh QR may be needed after expiration or a key-ID
collision. This implementation does not silently recover an expired QR by
publishing its response in the background.

After approval starts (or a persisted grant is recovered), Deny becomes Revoke
access. Website callbacks are offered only for requests that opened the app via
an ACTION_VIEW URL, never for requests from the wallet scanners. URL-opened
requests still require confirmation before opening the callback website.
A declined callback is offered only after this request's revocation
finishes; failures retain the request and error for retry. Approved terms stay
frozen. The approval fragment restores from saved state without treating view
disposal as denial, including when an in-flight operation subsequently fails.

Revocation permanently disables recorded auth keys, including expired-but-enabled
keys, and deletes recorded responses. Expiry alone is not revocation: authorized
limit updates can extend it. Shared
encryption keys remain. Records are retained as a revocation audit trail. Legacy
connections without key IDs offer an explicitly local-only removal with a warning
that Platform authorization is unchanged; real grant records cannot be removed this way.
Updates use at most ten disables and six additions per transaction, refreshing and
confirming each batch before the next. A partial failure retains the audit for retry.
Unresolved registrations do not block disabling other confirmed keys. An occupied
key ID with different immutable fields proves that atomic registration cannot
land; truly unresolved records remain pending rather than claiming revocation.
Disable/fence confirmation is polled three times with 2s/4s backoff. Complete
disconnect also checks for live app-scoped keys missing from local history.
Those keys are not automatically disabled: ambiguous recovered keys (including
shared profile bounds) require identity review. The connection remains partial,
with the surviving key IDs reported, rather than claiming all access was revoked.
Failed or absent target-ownership lookups never count as proof of unrelated ownership.
In the details UI, failed supplementary ownership or budget reads show an explicit
unavailable-check warning rather than hiding Revoke. Cancellation and wallet-scope
changes still propagate. The revocation audit itself remains strict: failed
ownership checks cannot confirm complete revocation. Earlier disconnect records
without app-wide revocation confirmation require one re-confirmation before the UI
reports them disconnected.
Request-specific revocation and superseding a session confirm only those request
keys. Neither operation confirms an app-wide disconnect or clears previous
partial-revocation evidence. Only a successful whole-app audit can clear that
evidence and mark every settled grant as app-wide revoked. The UI requires both
per-request permanent revocation and app-wide confirmation to show Disconnected.
Expiry also does not settle an unconfirmed registration: its recovery record and
wallet-only fence requirement remain until the old update is permanently blocked.
Tap a connection to query its current key budgets and expiry. Callback websites
open only after a separate, explicit host confirmation.

## Wallet Operation Links

The same v2 request body is also accepted as
`dashpay://connect?v=2&n=<m|t|d>&r=<base64url body>[&cb=<https URL>]` (App Connect DIP,
dashpay/dips#181), from the scanners and as an Android browsable link. `dashpay://invite` is
unchanged and still goes to the invitation handler; `dashpay://sign` has its own screen (below);
any other `dashpay://` verb is refused with a dialog that asks the user to update the app. `r` must be canonical
base64url (no padding, no `+` or `/`, no non-zero trailing bits). It is at most 1,366 characters
and decodes to at most 1,024 bytes, and the whole URI is at most 4,096 bytes.

`dash-key:<payload>?n=d&v=2` and `dash-st:<payload>?n=d&v=1` are registered as
Android browsable links and are also accepted by the wallet scanners. `n=t`
selects testnet and `n=m` mainnet; the network must match the running wallet. These are custom URI schemes, not verified HTTPS App Links, and do
not authenticate the calling app.

`dash-st:` currently accepts only a single unsigned token direct purchase.
The native decoder rejects trailing bytes, extra operations, grouped actions,
fee increases, signed payloads, and mismatched token IDs. Other operations,
including legacy login key registration, are rejected; login remains one QR.
The wallet displays the payer identity, token and contract IDs, quantity using
proof-verified token decimals, and maximum cost in Platform credits. Approval
rechecks the wallet/identity and denomination, then rebuilds the operation with
the original operation nonce and the wallet's unbound CRITICAL key. Incoming bytes are never
signed. Network fees are additional to the purchase-price ceiling.

Before submission the wallet persists a scoped receipt. Neither an SDK error
after submission starts nor an affected-state proof justifies retrying a credit
debit. The UI reports submitted or outcome unknown, not proof of execution,
and the same request is blocked across restarts. Denial before approval never
signs or broadcasts anything. Tips, key revocation and limit raises via
`dash-st:` need their own parsers and consent flows; they are not yet supported.

### `dashpay://sign`

`dashpay://sign?v=2&n=<m|t|d>&exp=<unix seconds>&st=<base64url>[&app=<id>][&cb=<https URL>]` carries
one unsigned state transition an app built and cannot sign (App Connect DIP). It opens the sign
request screen (`ui/more/connections/sign`) from every scanner, capped at 8 KiB, and as an Android
browsable link, capped at 28 KiB. Like `connect`, it is available only after the cutover.

- The app owns the link, the clock, storage and the UI. The Dash Platform Kotlin SDK owns every check
  that needs Platform knowledge, the choice of key, the signature and the broadcast
  (`AppTransitionSigner`). The legacy client is not involved.
- The link, its network and its expiry are checked, in that order, before anything is read from the
  network. The expiry is judged by the device clock and may be at most 62 minutes ahead. It is
  checked again right before the signature, together with the wallet lock, the network and the
  active identity, and once more before the signed bytes are stored. It never blocks bytes that are
  already stored. The signature is bound to the SDK's hash of the review the user saw.
- A request must be for the active identity. For another identity of this wallet the sheet offers
  "Switch to <name>", which changes the identity that signs requests, for this wallet and network, until the
  user switches again (`ActiveSignerStore`). Payments and the DashPay profile keep using the wallet's own
  identity: the app has no other notion of an active one. A request for an identity the wallet does not hold
  shows "This request is for another identity", or, in a wallet without one, just the id it is for.
- The sheet lists everything the transition does, and what the summary does not cover as decoded
  fields. Approve is enabled once all of it has been on the screen. A transition that cannot be
  shown in full is refused. A key it disables or changes is named only by id, so its details come from the
  SDK's store, refreshed once if needed; an unknown key is refused. Text from the request has its control
  and direction characters escaped. The SDK only names withdrawals, transfers to Platform addresses, shields
  and key-limit updates, so `TransitionFields` reads their amounts and recipients from the bytes the SDK
  checked; if it cannot, only the decoded fields are shown.
- `SignRisk` classifies what the request does. A High or Critical one shows its own warning and always needs
  the PIN, and anything that touches a MASTER key shows a red one. Approving a request, and connecting an app,
  asks for the PIN or biometrics as a payment does (`ConnectAuthenticator`). What the request spends and any
  top-up count as the amount.
- When the identity cannot pay what the request spends and the estimated fee (`signCost`), the sheet says how
  much is missing and offers the balances that can pay it (`SignTopUp`). One approval covers the top-up and
  the request; the request is signed only once the credits have arrived.
- One DashConnect request is open at a time (`ConnectRequestGate`). Another one is not taken, and the open
  sheet says so, or a toast when no sheet is on the screen.
- "Signed by" shows the name as it was registered, which the SDK reads from Platform, and the identity
  id. Without that answer it shows just the id: the wallet's own copy can be the normalized form
  (`dwmc0mpare`) or a contested name the identity does not hold yet.
- `DashPaySignConfig` keeps one record per wallet, network and SHA-256 of the unsigned transition: `SIGNED`
  before anything is sent, `SENT` before the bytes reach the network, `CONFIRMED` once proved. A
  request with a record is never signed again. Opening the link again resubmits a `SENT` record's
  exact bytes, asks for a tap for a `SIGNED` one (which counts as never sent only in the run of the app
  that wrote it), and reports a `CONFIRMED` one as done. A refusal for
  the balance keeps the bytes (`LOW_BALANCE`), which can be sent again after a top-up. A definite
  refusal (stale, rejected) removes the record. It is remembered until the app process ends, so a refusal
  that comes after the sheet was closed is what the link shows next. A wallet reset removes the records and
  refusals.
- Confirmed money gets Home rows (`SignHistory`), unless the wallet that signed was reset meanwhile. Withdrawals to the wallet's own Core address, and top-ups,
  are internal transfers. After a confirmed key change the identity is read again and connected apps whose
  key is gone show as disconnected.
- `cb` is offered only for a request opened as a link, after the result, with
  `ac=ok|pending|declined|stale|unsupported|invalid|failed` as its last query parameter. A scanned
  request never offers it.

The scoped Connect authorization and purchase-replay audit survives the app's
wallet reset/wipe, while unscoped legacy rows and ordinary wallet settings are cleared.
Restoring the same network, wallet watching key and identity restores its audit;
another wallet cannot see or use it. This preserves existing authorizations and
unknown purchase outcomes rather than treating reset as revocation. Uninstalling
the app or clearing app storage still removes this local audit; this is not a
cross-device recovery mechanism, and cannot reconstruct history lost before this fix.

## Verification

Sensitive Connect jobs are cancelled on wallet lock, independently of the screen's
resumed lifecycle. Native submissions and signer callbacks recheck cancellation,
the initiating unlock generation and wallet/identity scope. Unlocking again cannot
reactivate captured authorization. Already-started network operations cannot be
unsent: grant recovery records and uncertain purchase receipts remain durable,
and interrupted operations never automatically resume or offer a success callback.

The focused test suite covers published parser/encryption vectors, malformed
TLVs and labels, u64 budgets, freshness, digest separation, consent limits,
ownership, the exact DashPay profile exception, encryption opt-in and PV14 gating.
It also covers uncertain approval/revocation, frozen retry terms, conflicting key
IDs, partial revocation policy, and approval fragment saved-state restoration.
On 2026-10-25, the focused regression run passed 499 wallet tests across devnet,
testnet and production (68 conditionally skipped), plus 17 SDK and three Rust
tests. Devnet and testnet APKs built, and their two native libraries matched the
verified Android SDK package byte-for-byte.

The user then completed a Yappr testnet login on the Pixel 9 API 36 AOSP emulator
using 11.9.2-connect. Logs showed IdentityUpdate submission at 21:38:05, a
successful identity-update response at 21:38:07, and system-contract response
submission followed by lookup through 21:38:09. No Connect approval, proof, enum
or crash errors appeared in that run. Missing Google Play services/Firebase and
AppsFlyer HTTP 403 errors were unrelated emulator/service issues.

This validates the tested login happy path, not all live renewal, revocation,
response cleanup, large-group or configuration-change race cases. Those paths
still need their own target-network testing before claiming exhaustive coverage.

The subsequent persisted-recovery scope fix passed 525 wallet tests across the
same three flavors, with 72 conditionally skipped and no failures. Its added
cases exercise new-session preparation from prepared/pending/confirmed/active
records, each authorization-scope field, missing and malformed saved metadata,
pre-seed acknowledgement enforcement, stale saved approval, refresh reset and
revocation while acknowledgement is unchecked. Both APKs and formatting checks
passed. The new recovery acknowledgement has not been exercised in a live funded
scope-change scenario; the earlier Pixel 9 login evidence remains a happy-path test.

### Foreground authorization boundary

Connect authorization now also requires a resumed Connections view, an interactive
device and an unlocked device keyguard. Pausing/stopping/destroying that view or
receiving screen-off synchronously invalidates its authorization generation and
cancels approval, purchase-key setup, purchase and revocation jobs. Returning to
the view permits another explicit action, never continuation with a captured old
signer. This does not change wallet-wide auto-logout settings or force a PIN on
every activity transition. System-only screen-off registration follows Android's
documented receiver exception and the wallet's existing AutoLogout pattern.

Already-submitted native transitions cannot be rolled back by cancellation.
Persisted grant and purchase receipts remain available for recovery; interruption
must not report successful revocation or offer a success callback. Lifecycle and
device tests complement the prior lock-flow tests, which did not exercise the
real foreground-to-background event boundary. Live interrupted/funded operations
still require emulator/device testing.

Connection list names explicitly mark QR branding as unverified and include the
app contract identity, including for older saved grants. Grant status transitions
refresh updatedAt without changing it on an ordinary refresh or identical state
write.

The wallet uses the DashJ 24.0.0 release, keeping Core 24 support. Wallet
resolution forces that version across transitive dependencies as well. The force
pins the coordinates, not the bytes, and Gradle searches Maven Local before Maven
Central, so gradle/verification-metadata.xml enforces the Maven Central release's
JAR, POM, module metadata, sources and javadoc hashes for dashj-core. A local
build of 24.0.0 differs in packaging and fails verification; remove it from Maven
Local rather than regenerating the hashes. Other dependencies retain their existing
policy; this is not a whole-project dependency audit.

Yappr's profile and callback consumer already support `ac=failed`:
https://github.com/PastaPastaPasta/yappr/blob/staging/docs/APP_CONNECT_PROFILE.md#callback
https://github.com/PastaPastaPasta/yappr/blob/staging/app/connect/page.tsx

After an approved request fails or is interrupted, the wallet retains the failure
status with the pending request. Only after the user ends recovery and revocation
is confirmed does a URL-origin request offer `ac=failed`. A successful retry offers
`ac=ok`; denying an untouched request offers `ac=declined`. Uncertain approval or
revocation never offers a terminal callback, and closing unresolved recovery does
not offer one. Scanner requests never launch a website callback. Failure status is
retained by the pending ViewModel across view recreation, not inferred from an old
grant after process death; durable grants still require confirmed revocation.

The idle expiry projection derives its displayed status timestamp from the last
authentication-key expiry across active grants when none remain live, ignoring
encryption-key expiry and preserving later persisted status changes. This is
derived on every projection, so it survives process restart without saving a
fabricated revocation or rewriting grant records.

The foreground/suggestion regression run passed 559 tests across devnet, testnet
and production, with 77 conditional skips and no failures. Lifecycle observer
tests run on Android API 28 and 34. Both debug APK builds and ktlintCheck passed.
This includes the review follow-up where app-wide revocation confirmation changes
the displayed status while the stored state remains disabled. Confirmation changes
refresh the timestamp; repeating identical settlement preserves it.

The three follow-ups passed 568 wallet tests across the same flavors, with 80
conditional skips and no failures, plus all 17 targeted SDK tests. Both APK builds
and ktlintCheck passed using the publicly resolved timestamped DashJ publication,
without the earlier Maven Local DashJ override. Runtime dependencyInsight confirmed
that the wallet and transitive SDK requests select the same timestamped build.
Live terminal failure callbacks and funded interruption/recovery still need
device testing; the earlier Pixel 9 success is not evidence for those new paths.

### Connection Scope Availability

An unavailable wallet or identity scope is not a valid scope with zero grants.
Scope lookup errors now propagate to the existing retryable unavailable state.
While identity initialization is pending, connection records remain loading;
initialization failure reports unavailable rather than ready/empty. Initialization
and identity state changes restart observation automatically, clearing stale rows
before a new scope is projected. Automatic refresh only re-reads state and records.
Explicit Retry asks the existing identity loader to re-read local metadata if a
completed load failed or produced no identity. This is not on-chain identity
registration and does not submit transitions. An already-running startup load or
a healthy initialized identity is not restarted. Reload uses the application's
existing coroutine scope so closing the screen cannot strand the shared loader
in a pending state; repeated taps are coalesced while that reload is running.
Only successful scope and record reads can report a ready empty connection list.
Persisted grants and revocation evidence are unchanged by these UI transitions.
The scope-availability regression run passed 584 tests across devnet, testnet and
production, with 85 conditional skips and no failures. Both debug APK builds and
ktlintCheck passed, including a real repository/ViewModel integration test.

Pre-review found an additional ordering issue: flatMapLatest could buffer an old
list while a separate state write marked the scope unavailable, then restore
READY from that stale list. A regression reproduced the failure. Connection rows
and availability are now updated inside the same collectLatest observation,
checking the actual collecting coroutine's cancellation before state writes.
Replaced observers cannot overwrite newer state with late rows or errors. The
expanded run passed 590 tests, with 88 conditional skips and no failures, plus
both APK builds and ktlintCheck. Added cases cover emit-then-fail, immediate
initialization restart/failure, and a late error after manual observer replacement.

The second review identified the explicit-retry gap: re-observing a cached
successful-but-empty identity load cannot recover when local identity storage
becomes readable. Retry now invokes the loading owner as described above. Tests
cover that owner actually reading storage again, successful-null and failed load
recovery, duplicate taps, startup/healthy guards and completion after the initiating
ViewModel is cleared. The loader's existing result/identity flows drive the UI;
there is no automatic registration, native submission or key migration on Retry.
The explicit-retry run passed 603 tests across the three flavors, with 93
conditional skips and no failures. Both APK builds and ktlintCheck passed.

### Cancelled Identity Loads

Shared identity initialization now publishes a retryable interrupted-load failure
when its owning coroutine is cancelled, then rethrows the original cancellation.
The published failure is not itself a CancellationException, so UI observation
reports unavailable and exposes Retry rather than silently cancelling collection.
Metadata initialization attempts are serialized: cancelling a queued attempt does
not change the active owner's state, and an older cancelled owner settles before
a newer attempt can publish its result. A cancellation check after the storage read
also prevents an interrupted load from installing its result.

Tests cover cancellation propagation, terminal failure publication, reload after
cancellation, queued-owner ordering, and queued cancellation. An integration test
uses the real identity owner with the Connections ViewModel to verify that loading
becomes unavailable after cancellation and explicit Retry restores connection rows
after storage is readable, without registering keys.
The cancellation-fix run passed 614 tests across devnet, testnet and production,
with 94 conditional skips and no failures. Both APK builds and ktlintCheck passed.

### Approval Selection Follow-Ups

Approval validates expiry for the selected authentication grants only. An omitted
optional grant nearing expiry must not prevent a still-valid selected grant from
being approved; selecting that expired grant still fails before key derivation.
After a contract-group scope refresh, fresh consent remains editable. Recovery of
a persisted grant keeps selections and limits frozen so retry cannot change an
already prepared or submitted key set. A failed refresh retains recovery controls.

Regression tests cover the real session's selected/omitted expiry paths and both
fresh and persisted-recovery consent controls. The combined run passed 618 tests
across devnet, testnet and production, with 96 conditional skips and no failures.
Both debug APK builds and ktlintCheck passed. These paths still need device testing.

### Group Metadata and Trusted Payment Launches

Fresh approval and recovery use the same authorization-scope normalization: group
name and description changes do not invalidate consent. Missing scopes or changes
to group identity, owner, administrators or membership still invalidate approval.

In-app payment helpers launch the non-exported InAppSendCoinsActivity, preserving
explicit quick-send keep-unlocked requests. Exported payment links still use
SendCoinsActivity and cannot request that shortcut through intent extras. Ordinary
sends, credit purchases and the externally reachable shared-image handler retain
normal locking. Neither send entry point invents a keep-unlocked request when the
extra is absent. Both activities share the existing send implementation.

Regression verification passed 639 tests across devnet, testnet and production,
with 96 conditional skips and no failures, plus both debug APK builds and
ktlintCheck. No on-device quick-send or payment-link testing is claimed.

The Tools menu keeps Connections reachable on supported builds even when username
metadata is unavailable. The Connections screen owns identity loading, errors and
Retry; the menu must not hide that recovery path behind a successful metadata read.
Credits retain their existing username gate. This navigation correction was found
by the full-PR pre-review of the group/payment-entry fixes.

Restart preparation restores the persisted authentication selection before testing
request expiry. An omitted optional grant approaching expiry cannot prevent
recovery of a valid selected grant. Fresh requests and selected grants retain the
expiry guard, and saved limits remain unchanged. Restart regressions cover all
four persisted registration states without accessing wallet secrets or writing keys.

Explicit Retry also recognizes a non-null registration-in-progress identity whose
unique ID has not been initialized. The identity repository's scope-readiness
check distinguishes that partial object from a usable identity, allowing the
existing serialized loader to reread local metadata. Pending startup loads and
healthy identities are not restarted. A reload that still produces a partial
identity remains unavailable and permits another explicit Retry; no automatic
loop, registration or native submission is introduced.

The partial-identity run passed 649 tests with 98 conditional skips and no failures
across devnet, testnet and production, plus both debug APK builds and ktlintCheck.
The real-loader integration test covers repeated partial results, coalesced taps,
later storage recovery, restored rows and the healthy-identity reload guard. It
does not perform on-device or funded network testing.

The loader also avoids reading the previous identity's uniqueIdString while
constructing its replacement: that diagnostic read throws for a partial identity
and would otherwise make every reload fail. A regression invokes the real SDK
constructor and real initBlockchainIdentity implementation, first loading
IDENTITY_REGISTERING metadata and then replacing it with IDENTITY_REGISTERED
metadata. This complements the ViewModel integration test's stubbed construction.

ConnectionsFragment supplies its own uiState and Retry handler directly to the
screen, matching the owner used by scanning, dialogs, wallet-lock binding and
connection actions. The screen no longer has an implicit Hilt ViewModel lookup.
The rendered Fragment regression clicks the actual Retry button, observes restored
rows and invokes the same model's connection-details handler. It supplies test
context/model fixtures without replacing the Fragment's content or screen wiring.

Verification passed 654 tests with 99 conditional skips and no failures across
devnet, testnet and production, plus both debug APK builds, production-release
Kotlin compilation and ktlintCheck. The actual wallet build rejected an intentionally
wrong DashJ JAR checksum in the common module's compile classpath before compilation;
the approved checksum was restored and the positive builds passed. An isolated
Gradle probe also accepted the authentic publication and rejected a wrong checksum.
No live-device, funded-network or signed-release test is claimed.

### Confirmed No Identity

Tools and Connections now share a strict local availability check. Only successful
identity initialization, no in-memory identity, readable empty identity preferences
(or just creation state NONE), and readable empty grant/legacy/purchase stores can
establish NO_IDENTITY. Any remaining identity metadata or retained audit keeps the
management path available. I/O errors, malformed data, pending initialization and
missing wallets never establish absence. Ordinary BaseConfig empty-on-I/O fallback
is not used for these checks.

Tools hides Connections only for confirmed absence and rechecks on resume. A direct
link or already-open screen instead shows "Create a username to connect apps."
without Scan or Retry. Saved audits with a missing identity still receive the
existing unavailable/recovery state, and explicit Retry can reload that identity.
No identity registration, native request, signing or grant deletion is introduced.

Real DataStore regressions cover empty files, I/O failures, malformed JSON/state,
incomplete registration, and each audit type. Tools tests cover visibility and
resume refresh; a rendered Fragment test verifies the no-identity prompt has no
Scan or Retry. The run passed 688 tests with 104 conditional skips and no failures
across devnet, testnet and production; both debug APK builds and ktlintCheck passed.
After disk exhaustion interrupted a subsequent build, only regenerable compilation
caches were cleared; the final run used a fresh in-process compiler and passed.
The separate reported token-purchase replay-fence issue is not changed by this fix.

### Purchase Handoff and Review Follow-Ups

Purchase approval now distinguishes preflight from native handoff. Final scope and
authorization checks run before the receipt write and are checked again after
the write. If cancellation or a scope change interrupts that write, the
unsubmitted receipt is removed durably before returning. After native handoff,
the receipt remains even on errors or cancellation; the UI reports an unknown
outcome rather than allowing another debit. A process death between receipt
persistence and native entry still conservatively retains the unknown receipt.

Tools renders the same Fragment-owned ViewModel state that its resume callback
refreshes. Denying a request after failed group-scope approval reports `failed`,
not `declined`, even when the refreshed plan requires no revocation.

The SDK now supplies a versioned canonical purchase ID from the decoded payer,
contract, token position/ID, quantity, maximum price and operation nonce. Ignored
envelope fields, such as the incoming signing-key ID, do not change this ID. The
native signing path preserves that same nonce using DPP's transition builder;
it no longer replaces a replay with a fresh debit. Platform applies its normal
nonce validation, so stale requests require a new QR. Identical terms with a new
valid nonce remain supported as a separate purchase. The SDK invalidates its
nonce cache after broadcast, including uncertain broadcast results.

Receipts from the old SDK did not record the submitted nonce. For those records
only, the wallet conservatively blocks matching payer/token/price/quantity in
the same wallet scope; it cannot invent a safe migration from an unknown debit
to a fresh operation. New canonical receipts do not impose an identical-terms
ban. The budget and expiry presets are unchanged by these fixes.
