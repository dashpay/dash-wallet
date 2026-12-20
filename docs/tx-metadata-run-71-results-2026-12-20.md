# Run 71 focused txMetadata retest · 2026-12-20

**Six passed. Two remain open.** The [retest](tx-metadata-run-71-retest.md) exercised all
eight defects on testnet. Six new documents appeared in owner history (52 → 58).
The confirmed edits matched once each. The corrected Past save did not confirm.
Neither relay case established successful publication after reconnect.

## Candidate and method

- Wallet [`a8e25d414`](https://github.com/dashpay/dash-wallet/commit/a8e25d414ba2934414e0664526b43cf0ed3c3cd4),
  `fix/tx-metadata-sdk-migration`, 12.1.1 (12010100), `hashengineering.darkcoin.wallet_test`.
  SDK `5.2.0-int05-20261214.014846-1`. The original combined QA build used int06.
- Disposable Pixel 9 copies on Android 16 arm64-v8a, same testnet owner. A wrote the
  fixtures, B received the memo and saved before reset, C independently checked recovery
  and rates, D and E ran separate relay cuts. A and B initially restored all 52 documents
  with zero skips and matched the 19 legacy fixture fields.
- The tests drove production services and dialogs with instrumentation and synthetic
  transactions. Temporary test-only checks exercised cancellation, the production wipe,
  in-memory same-seed restore and read-only receipt comparisons. This was an engineering
  retest. The complete manual settings navigation was outside this run.

## Per-defect results

| Defect | Result | Observations |
| --- | --- | --- |
| D-71S5-01 | Pass | A published the original memo and an explicit empty memo (52 → 54). Both devices stored the clear and showed a blank list value. B still matched after another restart. No outgoing edit or journal remained. |
| D-71S5-02 | Pass | Cancelling the reset dialog retained the control edit. Save and reset added only the service control (54 → 55). A and fresh C saw exactly one original, one clear and one control without a memo. Both real wipes cleared wallet and metadata state. C then restored the same owner and all 58 documents, zero skipped, blank memo, correct control and empty queue. See the separate attempts below. |
| D-71S5-03 | Pass | Only the service published first. A repeat filtered pass held the memo and two tax edits with stable row IDs across restart. Re-enabling the fields added one document without repeating the service. A further process verified two matching documents (55 → 57), empty queue and no receipt. |
| D-71S5-04 | Pass | After disconnect and reconnect, only the new transaction published (57 → 58). An edit queued while off, an edit to an old transaction and a previous opt-in transaction stayed local through the next eligible check. |
| D-71S5-05 | **Incomplete** | Both screens showed automatic retry while offline and a terminal error for the oversized Past edit. The error survived restart. After correction the worker returned `MAYBE_SENT`, code 99, `retryUnsent=false`. The 240-second success assertion timed out. The queue did not drain. |
| D-71S1-01 | Pass | The new memo-only document restored with SQL NULL. A real legacy rate and currency survived. Repair corrected the injected text value `'null'` and a second pass was unchanged. Subsequent processes still read SQL NULL. |
| D-71S6-02 | Pass | The same simulated lost-response receipt showed **Metadata upload awaiting confirmation** in both screens with a queued retry and after restart without one. Detail text matched. Positive testnet readback cleared the journal and banner without a create. |
| D-71S6-01 | **Incomplete** | Both owner-history and native contract-fetch cuts returned `retryUnsent=true`. The latter followed a completed owner query and produced `MAYBE_SENT` code 99. Each scheduled a retry with four unchanged row IDs and values, no receipt and zero forwarded broadcasts. The driver stopped before reconnect. |

## Attempts and outstanding work

- **Reset.** The first cancellation timed out and Android stopped a second process during
  startup. Waiting for the actual dialog before pressing Back succeeded. B's wipe completed
  after the production save dialog handed off. The test timed out opening another restore
  activity. C independently read the saved control, wiped and restored using the existing
  activity. The seed stayed on-device. No second save was submitted.
- **Corrected Past save.** A fresh process matched all five queued row IDs and timestamps
  to the receipt. The latest values of all three transactions remained intact, including
  the correction after the oversized edit. The previous Past cutoff was unchanged. No
  ciphertext matched the receipt among 58 documents. Only the single eligible Future
  edit was remote for this fixture. Retain that journal and require positive confirmation.
  An absent ciphertext does not prove that the create was never sent.
- **Funding and retest.** The identity had 68,623,830 credits, below the wallet's
  [100,000,000-credit operation threshold](../wallet/src/de/schildbach/wallet/data/CreditBalanceInfo.kt).
  The SDK verdict alone did not establish the cause of the failed put. No top-up was made.
  The relay checks used the branch relay with a temporary driver that stopped at the
  verified retry before enabling writes. With adequate testnet credits, use an independent
  clean fixture for the failed-save recovery and complete both relay cuts through reconnect.
  Check one additional Past document and two confirmed documents per relay run, each
  intended edit once, and empty queues and journals. Keep the existing uncertain
  submission separate. TM-21 remains a separate SDK dependency.

## APK fingerprints

| Testnet build | SHA-256 |
| --- | --- |
| Normal wallet | `d8a3234c914550202f3b05f00e0df268a7f941c7b902444f9fd4d03c5754e9c3` |
| Focused Android tests | `5e761fee0e2604e47a2e5baf1129e16c698214ffdfcdd2a03b7c58871cf4c5e1` |
| Relay wallet | `2b3188b51b106488aa6b59ed633f12921376e34009ad5f6e8daf116e2285a166` |
| Relay Android tests | `b686a4ed263d4026ae14b7fd15dde8d9309c3f6b47d1c60d248e5cc534053207` |
| Additional test APKs for the balance check, cancellation, restore and receipt audit, respectively | `84e64e0baae998b285ce4f528386689228363238bbb5672ebfea37b9645ccb48`, `9f49730c4bc026f37127a70b09dfc7be9ee857f8d3d901ea28b1112a276eae87`, `bc69229025d5e5dd44ae996e94151c7f84569068a2bfb7fc893195c96f9b01ed`, `faef1e92639caba4f97397798d2bca95e2e06762f114d0e73ca8ab0dde949191` |
