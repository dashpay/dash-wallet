# Run 71 txMetadata retest for Android PR #1859

**Decision** — Can QA close the eight wallet defects below on the Phase 2 candidate?
Copy the [result sheet](#result-sheet) into a new run. All eight start **Not run**.
The [engineering results](tx-metadata-sdk-migration-plan.md#verification-summary) are reference evidence.

## Before starting

- Build [wallet `3d91a570a`](https://github.com/dashpay/dash-wallet/commit/3d91a570ad48f4c354e70080c7f98f0a9e1da3fb)
  from `fix/tx-metadata-sdk-migration`, testnet debug 12.1.1 (12010100),
  `hashengineering.darkcoin.wallet_test`, SDK `5.2.0-int05-20261214.014846-1`.
  Record the actual SHA if using a later build. [Run 71](https://github.com/HashEngineering/dash-wallet-qa-report/blob/master/runs/run-71.html)
  used a combined qa02 build with int06. Keep results for different builds separate.
- Use disposable testnet copies A and B with the same recoverable seed and registered owner,
  enough identity credits for writes, and one writer at a time. Reserve a clean reader and a
  separate relay copy. Start each independent scenario with Future off, no queued changes
  and no pending confirmation. Keep the same data between phases of a scenario.
- Use invented values. Before and after each save, compare the owner's document ID set,
  decrypted changes by transaction alias and field, queue rows, pending journal and last
  successful save time. Verify on a fresh read. Counts alone cannot detect a duplicated edit
  replacing a missing one. Keep IDs, logs, recovery material and plaintext out of the report.
- **Stop** on a lost, duplicated, resurrected or unexpectedly published edit, or false success.
  Preserve the devices and journal. Do not retry a possibly sent create by hand. Mark a missing
  fixture, skipped test or missed interruption **Blocked** and explain why.

## 1. Clear a memo and reset the reader

**D-71S5-01 · TM-11** — On A publish a unique memo on T1 using **More → Settings →
Transaction metadata → Past**. Confirm B shows it. Clear it on A and publish again.
Refresh both devices, force-stop and reopen B. The second document must contain an
explicit empty memo. Both the transaction list and details must stay blank on both
devices. B must have no queued change from the import. Stop before reset if this fails.

**D-71S5-02 · TM-11 · S2** — On B make one unrelated control edit. Cancel reset once
and verify the edit survives. On the disposable reader use **More → Security → Reset
Wallet → Save data and reset wallet**. Confirm the save and wipe, refresh A, then
restore the same seed on B. Both devices must retain the blank memo and exactly one
control edit. No new document may restore the old text. Confirm no queued upload on B.

Exercise the manual scenario on transactions with no unrelated unsaved history.
The [memo fixture](tx-metadata-sdk-migration-plan.md#run-71-memo-clear-and-reset-2026-12-18)
checks the sequence up to the successful dialog handoff. It does **not** perform the wipe.
Use a separate manual run for the full reset and restore.

## 2. Check Future privacy and failed saves

**D-71S5-03 · TM-06** — Enable Future after every transaction with payment category
enabled and memo and tax disabled. Use new transactions with a service, a memo and tax
on one ID and a tax-only edit on a second. After the service publishes, restart and
repeat the filtered pass. Only the service should be remote. All three disabled edits
must remain queued with their original row IDs. Enable memo and tax. A second document
must deliver the held fields once without repeating the service. Repeat with no new edits
and expect no upload. Keep Past off throughout.

**D-71S5-04 · TM-06/07** — Queue an edit with Future off. Enable Future, create a
transaction, disable Future and edit it. Re-enable Future, edit a transaction from before
opt-in and add a new transaction with a memo. Only the last transaction may publish.
After a second eligible tick, expect one matching document and three local edits.
For manual timing allow the three-to-six-minute testnet holdback and two three-minute ticks.

**D-71S5-05 · TM-12** — During the D-71S5-04 case disconnect before the scheduled save,
then reconnect. Both Settings and Transaction metadata must show **Metadata save failed.
Will retry.** until recovery. Use the fixture's oversized memo to force a terminal Past failure.
Both screens must show **Couldn’t save transaction metadata** after restart. Check the
previous save time, all four queued rows and no new document or journal. Correct the
memo and retry once. Expect one additional document covering the three older transactions,
an empty queue, no error and no duplicate of the Future save.

## 3. Check stored rates and pending confirmation

**D-71S1-01 · TM-02** — On a clean reader use the memo-only document from step 2
and a single-item legacy document with a known rate and currency for this owner.
Check the merged Room row with `rate IS NULL`. The four-character string `'null'`
fails. Simulate the old literal after a completed merge with the rates fixture below.
Repair twice and restart. The missing rate must remain SQL NULL, the control rate
and currency must be unchanged, and neither row may queue an edit.

**D-71S6-02 · TM-20** — Keep the same journal across a force-stop. Compare Settings
and Transaction metadata while a retry is queued and while waiting without queued work.
Both must show **Metadata upload awaiting confirmation** with the same explanation on
the detail screen. Only an active lookup may show **Checking upload confirmation…**.
The fixture uses a simulated lost response for a real document. A positive match must
clear the banner and journal without a new upload.

## 4. Interrupt a create before broadcast

**D-71S6-01 · TM-18/19 · S2** — Use the [relay driver](../scripts/test-tx-metadata-broadcast.py)
on its own copy. Run `history` and `preflight` separately. The first cuts the owner query.
The second must reach the SDK contract fetch inside create and exhaust the only address.
Capture the failure stage, native code and retry decision. An owner-query timeout alone
does not cover the original contract-fetch defect.

- Before reconnect, require zero broadcasts, all four edits retained, no stuck receipt and
  `retryUnsent=true`. For the int05 contract failure expect code 99 at the verified
  contract-fetch stage, even if delivery reads `MAYBE_SENT`.
- After reconnect, let the original work retry. For each run verify exactly two successful
  broadcasts, two additional IDs, both decoded batches once, an empty queue and no journal
  after restart. Do not classify address exhaustion alone as proof of non-delivery.
- A signed request with unknown delivery is a separate case. If checking the real TM-20
  hold, run `--cut missing` **last** on a spare copy. After a completed lookup and restart,
  require zero added documents, four retained rows, the same journal and no replacement.
  This cannot establish TM-21 automatic replay on int05.

## Fixture commands

Build from the wallet root. Use the [focused instrumentation setup](tx-metadata-sdk-migration-plan.md#running-the-read-checks)
to create `build/txmetadata-tests.init.gradle` before building. Install the matching wallet and
test APKs on each disposable device. For the relay pair only, add `-PtxMetadataBroadcastTest`
to the build and keep its artifacts separate. Record both APK hashes for each build.

```sh
./gradlew -I build/txmetadata-tests.init.gradle :wallet:assemble_testNet3Debug :wallet:assemble_testNet3DebugAndroidTest
```

Set `OWNER` to the testnet identity and `A`, `B` and `CLEAN` to the device serials.
Start each independent fixture with Future disabled and an empty queue. Each phase starts in a new
process. Run one scenario at a time and require `OK (1 test)` with no skip and
the expected state before proceeding. Keep all command output private. Stop on any nonzero return.

For `run71_future future`, watch `adb -s "$A" logcat -s TxFutureTest:I` in a second terminal.
Disconnect at **Ready to disconnect** and reconnect at **Ready to reconnect**, each within
60 seconds. This fixture advances the scheduler clock. It temporarily restricts Past to fixture edits.
Before `rates`, use a reader with neither control imported locally, bound to the same owner.
If either document is missing, see the [rate fixture](tx-metadata-sdk-migration-plan.md#run-71-missing-rates-and-pending-confirmation-2026-12-18)
and [legacy setup](tx-metadata-sdk-migration-plan.md#legacy-testnet-write-and-fresh-int05-seed-restore-2026-12-16).
The relay requires Python 3, Node.js, adb and a free reverse port 18443.

```sh
run71_phase() {
  device=$1
  fixture=$2
  shift 2
  pkg=hashengineering.darkcoin.wallet_test
  adb -s "${device:?Set a disposable serial}" shell am force-stop "$pkg" || return 1
  result=$(adb -s "$device" shell am instrument -w \
    -e class "de.schildbach.wallet.service.platform.TxMetadata${fixture}Test" \
    "$@" "$pkg.test/androidx.test.runner.AndroidJUnitRunner") || return 1
  printf '%s\n' "$result"
  printf '%s\n' "$result" | grep -Eq '^OK \(1 test\)' || return 1
  if printf '%s\n' "$result" | grep -Eiq 'assumption|ignored|skipped|^I$'; then return 1; fi
  return 0
}

# Step 1. CLEAN must have no rows for this new fixture.
memo=$(uuidgen)
run71_memo() {
  run71_phase "$1" MemoClear -e memoOwner "${OWNER:?}" -e memoRun "$memo" -e memoPhase "$2"
}
run71_memo "$A" seed
run71_memo "$B" receive
run71_memo "$A" clear
run71_memo "$B" verify
run71_memo "$A" verify
run71_memo "$B" save
run71_memo "$A" replay
run71_memo "$CLEAN" fresh

# Step 2. Preserve each UUID across the phases of its fixture.
filter_id=$(uuidgen)
run71_filter() {
  run71_phase "$A" Filter -e filterOwner "${OWNER:?}" -e filterRun "$filter_id" -e filterPhase "$1"
}
run71_filter filter && run71_filter release && run71_filter verify
future=$(uuidgen)
run71_future() {
  run71_phase "$A" FuturePublish -e futureOwner "${OWNER:?}" -e futureRun "$future" -e futurePhase "$1" -e futureOffline true
}
run71_future future
run71_future fail
run71_future retry
run71_future verify

# Step 3. Reuse the Future UUID. LEGACY_DOCUMENT is the owner's single-item rate control.
run71_rates() {
  run71_phase "$CLEAN" Run71 -e run71Owner "${OWNER:?}" -e run71Phase "$1" \
    -e futureRun "${future:?}" -e legacyDocument "${LEGACY_DOCUMENT:?}"
}
run71_rates rates && run71_rates queue && run71_rates resume

# Step 4. Set RELAY to the relay device and DAPI to a testnet HTTPS endpoint.
python3 scripts/test-tx-metadata-broadcast.py --serial "${RELAY:?}" --owner "${OWNER:?}" --upstream "${DAPI:?}" --cut history
python3 scripts/test-tx-metadata-broadcast.py --serial "$RELAY" --owner "$OWNER" --upstream "$DAPI" --cut preflight
```

## Result sheet

- Run, date and tester — …
- Wallet SHA, version, SDK and APK hashes for both builds — …
- Device aliases, Android versions, ABIs and owner alias — …
- Restricted evidence reference — …

Record **Pass**, **Fail** or **Blocked** per defect. Include the failed step or blocker and
a redacted evidence reference. Record manual reset and fixture results separately. Use
one row per attempt if they differ. Close a defect only after its own criteria pass.

| Defect | Check | Result | Remote ID delta / queue / journal | Evidence or blocker |
| --- | --- | --- | --- | --- |
| [D-71S5-01](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-01.md) | Clear on both devices | Not run | | |
| [D-71S5-02](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-02.md) | Save, wipe and restore | Not run | | |
| [D-71S5-03](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-03.md) | Held fields and later release | Not run | | |
| [D-71S5-04](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-04.md) | Future cutoff | Not run | | |
| [D-71S5-05](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S5-05.md) | Failure, restart and recovery | Not run | | |
| [D-71S1-01](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S1-01.md) | Missing and real rates | Not run | | |
| [D-71S6-02](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S6-02.md) | Pending wording across restart | Not run | | |
| [D-71S6-01](https://github.com/HashEngineering/dash-wallet-qa/blob/master/docs/defects/D-71S6-01.md) | History and native contract cuts | Not run | | |
