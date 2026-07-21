# LightLedger — full-app code review (M0-M2 → M3a → M3b-core → M3b-features)

**Date:** 2026-07-15 · **Branch:** `ledger` · **Scope:** the whole app (`tool/src/main/kotlin/dev/tyler/lightledger/**` + tests), reviewed at commit `56debb2`.

**Method:** four independent reviewers run in parallel over disjoint slices — data layer, domain + SimpleFIN sync, UI + ViewModels, and cross-cutting/integration + test gaps — then deduped and severity-ranked. Cross-confirmation counts are noted; a finding flagged by 3 independent slices is high-confidence. A separate quality (`/simplify`) pass and its correctness review preceded this and are already landed in `56debb2`.

**Headline:** the pure engines (`SyncEngine`, `PendingSettle`, `LedgerMath`, `CurrencyExponent`, parsers) are sound and well-tested. **Every real defect lives at a seam** — account-scoped vs account-agnostic lookups, normalization applied on one side of a boundary only, watermark persistence vs partial results, and WorkManager slot topology — which is exactly where test coverage is thinnest.

---

## 🔴 Critical

### C1 — Cross-source dedup silently loses *or* duplicates bank transactions *(3/4 reviewers)*
Three compounding defects in one flow:

| # | Defect | Location |
|---|---|---|
| a | `SyncEngine.plan` has **no in-batch consumed-candidate pool** (unlike `PendingSettle`), so two incoming txns can both select the same existing row | `simplefin/SyncEngine.kt:82-100` |
| b | The candidate query **never excludes already-linked rows** (`externalId IS NOT NULL`), so a linked row stays a candidate forever | `data/TransactionDao.kt:116-124` |
| c | `externalLookup` is **account-scoped** to the SimpleFIN account, but a linked MANUAL row lives on the Cash account → never re-found | `data/TransactionDao.kt:49-50`, `data/RoomLedgerRepository.kt:203-206`, `simplefin/SimpleFinSyncRunner.kt:73-75` |

**Failure A (silent loss):** user manually logs one "Netflix" charge; the feed has two same-amount charges within ±1 day with the same normalized payee. Both emit `LinkCrossSource` onto the same manual row; `adoptExternalId` runs twice (last write wins) and **the second bank transaction is never inserted**. Every later sync repeats the identical plan — permanent understatement of spend.

**Failure B (silent duplication):** a manual row links to pending TX9; TX9 settles with the posted date shifted +2 days (or an enriched payee, or a tip added). Neither lookup matches → `SyncOp.Insert` → **a second row for the same purchase, permanently double-counted**. The pending-settle pass can't repair it (the adopted row has `pendingExternal=false` and lives on the wrong account).

**Fix direction:** consume candidates in-batch; add `externalId IS NULL` to the candidate query; make the external-id lookup account-agnostic; carry `pending` through `LinkCrossSource`.

- [x] **C1 fixed** — (a) in-batch candidate pool `0decee3`; (b) candidate query excludes already-linked rows + (c) account-agnostic external lookup, with a two-sync re-presentation test. Both failure modes covered.

---

## 🟠 High

### H1 — Concurrent syncs duplicate the SIMPLEFIN account → full double-count *(3/4)*
`data/AccountEntity.kt:6-15` (no index on `externalId`) + `data/RoomLedgerRepository.kt:141-155` (query-then-insert upsert) + `ui/settings/SettingsScreen.kt:126,136-141` and `ui/home/HomeScreen.kt:75-82`.
The one-shot (`simplefin-sync`) and periodic (`simplefin-sync-periodic`) jobs are **distinct WorkManager unique-work slots invoking the same handler with no mutual exclusion**; Home's due-guard checks only the one-shot slot. Two concurrent passes both see `findByExternalId == null` → two account rows → each inserts the full txn set under its own `accountId` (the `(accountId, externalId)` index doesn't cross-fire) → **every transaction permanently double-counted**, and Settings lists the bank twice.
**Fix:** unique index on `accounts.externalId` + transactional/insert-or-ignore upsert; make the due-check consult both slots (or serialize the runner).
- [x] **H1 fixed** (A)+(B) — transactional @Transaction upsert (SQLite serializes writers) + unique index on accounts.externalId (schema v2, destructiveMigration opt-in in buildDatabase). Build/codegen-verified.

### H2 — Single-use SimpleFIN token claim runs in a cancellable scope
`ui/settings/SimpleFinConnectViewModel.kt:61-66`. `submit()` runs claim → encrypt → `dataStore.edit` in `viewModelScope`; `goBack()` → `destroy()` → `viewModelStore.clear()` cancels it. A pop (incl. system back) or process death mid-claim **burns the single-use setup token** with nothing persisted and no error surfaced — the user must fetch a brand-new token.
**Fix:** `withContext(NonCancellable)` around claim→persist (or a scope that outlives the screen).
- [x] **H2 fixed** — claim→persist wrapped in NonCancellable (inspection-verified; cancellation timing not deterministically unit-testable).

### H3 — Double-tap on the AddEntry category grid inserts duplicate transactions
`ui/addentry/AddEntryViewModel.kt:66-76`. No in-flight/`saved` guard (contrast `SimpleFinConnectViewModel.submit`'s `Connecting` guard); `lightClickable` has no debounce or press feedback; `dedupHash` is a non-unique index. Two taps inside the insert latency → two identical rows (or two rows with *different* categories if the second tap hits another tile).
**Fix:** synchronous `inFlight`/`saved` guard before launching.
- [x] **H3 fixed** — synchronous `saving` guard before the launch; `selectCategoryTwiceInsertsOnlyOneTransaction` (RED→GREEN).

### H4 — Watermark advances on a `200`-with-`errors` response → permanent transaction gap *(2/4)*
`simplefin/LedgerJobs.kt:76-88`. `SYNC_START_EPOCH_S = nowS` is persisted on **any** `Result.success`, including when the bridge returned 200 + "needs reauthentication" and **no data** for that connection. A 10-day outage advances the watermark daily; after reconnect only the 7-day overlap is re-fetched, so the earlier outage days are **never fetched again**. Error text is surfaced; the data loss is silent.
**Fix:** don't advance (or keep a per-account watermark) while `errors` is non-empty.
- [x] **H4 fixed** — extracted shouldAdvanceWatermark(outcome); watermark holds on a 200-with-errors sync (RED→GREEN). Addresses test-gap T1 for this decision.

---

## 🟡 Important

- [x] **I1 (FIXED) — Payee-normalization mismatch breaks auto-categorize** *(2/4)*. `domain/RuleEngine.kt:14-15` matches with bare `payee.lowercase()`, but rules are stored via `DedupHash.normalizePayee` (lowercase + trim + **collapse whitespace** + strip trailing digits) at `data/RoomLedgerRepository.kt:224`. Bank payee `"UBER   EATS 8422"` → rule `"uber eats"` → `contains` fails forever, and `alreadyCovered` (`ui/review/ReviewViewModel.kt:85-87`) blocks re-learning, so the rule is **permanently dead** for that merchant. *One-line fix:* normalize the incoming payee in `matchCategory`.
- [x] **I2 — Deleting a synced transaction resurrects it next sync.** `ui/history/HistoryViewModel.kt:64-71` hard-deletes any row incl. SIMPLEFIN with no tombstone; the 7-day overlap (`simplefin/LedgerJobs.kt:21`) re-inserts it as NEEDS_REVIEW. *Fix:* gate delete for SIMPLEFIN rows, or record deleted externalIds.
- [x] **I3 — Pending rows older than ~7 days can never be settle-reconciled.** `simplefin/PendingSettle.kt:68-71`'s `fetchCovered` gate vs the 7-day overlap and `AGE_DAYS=5` leaves only a ~2-day reconciliation band. A hotel/gas hold that stays pending 10 days then re-posts settled leaves a **permanent phantom pending row + a double-counted settled row**.
- [x] **I4 (FIXED) — `posted: 0` / absent `posted`** *(3/4)*. `simplefin/SimpleFinModels.kt:28` (`val posted: Long`, no default) + `SimpleFinMapper.kt:23-26`; the client requests `pending=1` (`SimpleFinClient.kt:97`) and the protocol permits `posted: 0` (real time in the unmodeled `transacted_at`). Absent → decode throws → `Result.failure` → **`Retry` forever** (a permanent-input error misclassified as transient). `0` → epoch-day ≈ −1 → a 1970 phantom row that shows in Review, appears in no month, and can never be reconciled.
- [x] **I5 — Cancellable-persist class: UI state and reality diverge durably.** `viewModelScope` writes die on a prompt screen pop — `ui/settings/SettingsViewModel.kt:80-88` (`setBackgroundSync`: job scheduled but pref unsaved → UI shows *Off* while syncs run every 12h), `:92-112` (`disconnect`: blob cleared but `deleteSimpleFinData` cancelled → orphaned rows), plus smaller windows in `ReviewViewModel.confirm` (`:60-67`), `HistoryViewModel.updateCategory/deleteSelected`, `CategoriesViewModel.addCategory/archiveCategory`. *Fix:* shield persist writes with `NonCancellable`.
- [x] **I6 (FIXED) — `HistoryViewModel.reload()` writes a stale pre-suspend snapshot.** `ui/history/HistoryViewModel.kt:29-36` evaluates `_uiState.value` before the suspend queries, so a completing reload restores every other field. Two quick month taps → out-of-order completion → wrong header/list; a row tap during a reload resets `selectedTransactionId` so the detail never opens. *Fix:* capture the target month, use `_uiState.update { }`, drop stale results.
- [x] **I7 — `deleteSimpleFinData` non-atomic + no FKs → stuck review badge.** `data/RoomLedgerRepository.kt:232-238` (two sequential deletes, no `@Transaction`, no `@ForeignKey`). A racing sync (cancellation is cooperative) inserts between them → rows with dangling `accountId`. `countNeedsReview` (`data/TransactionDao.kt:46-47`, no join) counts them but the inbox INNER JOIN (`:52-59`) hides them → **"N to review" over a permanently empty Review screen**.

---

## 🟢 Moderate

- [x] **M1** Settings toggle/interval callbacks read stale `state` (`ui/settings/SettingsScreen.kt:132-134,146-152`) — double-tap re-enables instead of disabling; tapping Interval then the toggle silently reverts the interval.
- [x] **M2** "Sync now" has no Enqueued/Running guard (`ui/settings/SettingsScreen.kt:126`); `LightWork.enqueue` is REPLACE, so repeated taps cancel and restart the running worker — a sync can be starved indefinitely.
- [x] **M3** Home's month is frozen at VM construction (`ui/home/HomeViewModel.kt:23,53-63`); on a resident device Home still shows last month after a rollover.
- [x] **M4** `PendingSettle` greedy id-order assignment can migrate the **wrong category** when two same-amount stale pendings compete for one settled row (`simplefin/PendingSettle.kt:67-85`).
- [x] **M5** Cross-source dedup is **currency-blind** (`data/TransactionDao.kt:116-124`) — a EUR −450 can link onto a USD −450 manual row.
- [x] **M6** System back bypasses `viewModel.onBackPressed()` entirely (`ui/addentry/AddEntryViewModel.kt:78-91`, `ui/history/HistoryViewModel.kt:73-79`) — multi-step back works only for on-screen buttons; system back drops typed amount/payee. *SDK-level; may need a Screen/SDK fix.*

## ⚪ Minor

- [x] **N1** `MigrateThenDelete` is two writes (`simplefin/SimpleFinSyncRunner.kt:152-155`) — a crash/REPLACE-cancel between them double-counts until the next sync (self-healing).
- [x] **N2** `HomeViewModel.reload()` stale-receiver clobbers `onShowTick` (`ui/home/HomeViewModel.kt:56-61`).
- [x] **N3** Category add can double-fire (keyboard return + bottom-bar button) → duplicate categories (`ui/categories/CategoriesScreen.kt:59-63`); no name dedupe in `addCategory`.
- [x] **N4** Tapping a category row **silently archives it** — unlabeled, unconfirmed, no unarchive path (`ui/categories/CategoriesScreen.kt:82-85`).
- [x] **N5** No migration story: `version = 1, exportSchema = false`, no migrations and no destructive fallback (`data/LedgerDatabase.kt:14-15`). The first schema bump crashes existing installs; `csv_profiles` is frozen into v1 with no DAO.
- [ ] **N6** Latent CSV-import bugs (all currently unwired): `domain/CsvParser.kt:28-29` splits lines before quote parsing (RFC-4180 embedded newlines corrupt rows); `domain/AmountParser.kt:39` throws on `"1.234,56"`; `domain/ColumnMapper.kt:44-48` turns blank debit+credit rows into 0-amount transactions. — **Deferred (dead code):** CSV is entirely unwired (only `CsvProfileEntity` exists in the schema — no importer, DAO, or UI path). A proper RFC-4180 quote-aware record splitter and European-format (`1.234,56`) support are non-trivial behavior/product decisions best defined when CSV is actually wired; fixing dormant code now would encode guesses. Revisit when CSV import is built.

---

## 🧪 Test gaps (ranked — the bugs live where coverage doesn't)

- [x] **T1** The `@LightJob` handler has **zero coverage** — `simplefin/LedgerJobs.kt` (first-sync 60-day lookback vs 7-day overlap arithmetic `:64-66`, 4xx-vs-transient classification `:91-110`, LAST_ERROR set/clear, persist-watermark ordering) lives in an untestable inline closure. H4 and I4 sit exactly here. *Extract the body into a testable function.*
- [ ] **T2** All Room DAO SQL is **untested** — `LedgerRepositoryContractTest.kt:14` exercises only `FakeLedgerRepository`, and there is no `androidTest` source set. The fake *reproduces* C1 rather than catching it. Every JOIN, `BETWEEN` bound, the unique-index behavior, and the `countNeedsReview`-vs-inbox-join divergence (I7) are unverified. — **Deferred (blocked on governance):** a scoped Robolectric in-memory-Room suite for this session's new/changed queries (H1 unique index, I2 `deleteLocal` + `synced` projection, C1 account-agnostic lookup, I3 `MIN`, M5 currency JOIN, N3 `NOCASE`) was written and works in principle, but the `light.sdk` plugin's hardcoded `ALLOWED_DEPENDENCIES` guard (`plugin/…/LightSdkPlugin.kt`, a substitution-attack control) rejects Robolectric + androidx.test transitives on the `*UnitTest*` classpaths. Enabling T2 needs a **maintainer decision**: allowlist test-only frameworks, or exempt `*UnitTest*` configs from the guard (test deps don't ship in the APK). **Concrete latent bug this would catch:** `CategoryDao.findActiveByName` uses SQLite `COLLATE NOCASE` (ASCII-only case folding) while `FakeLedgerRepository` mirrors it with Kotlin `equals(ignoreCase = true)` (Unicode) — so `"Café"`/`"café"` dedupes in the fake but inserts a duplicate in the real DB, and the green fake-backed test cannot see the divergence. Every DAO change this session is currently **fake-mirror + Room-KSP validated only** (KSP proves codegen, not semantics).
- [x] **T3** No learn→sync round-trip with a raw padded payee (would have caught I1); no two-sync re-presentation test for a linked row (would have caught C1 failure B). `SyncEngineTest` asserts `plan.ops.single()` everywhere — no test feeds two incoming txns against one candidate (C1 failure A).
- [x] **T4** No `posted: 0` / missing-`posted` decode+mapping test (`SimpleFinDecodeTest` fixtures all carry real timestamps); the runner's documented "persist failure → Retry not Error" contract (`SimpleFinSyncRunner.kt:47-57`) has no test forcing a mid-apply repo throw.

---

## ✅ Verified clean

`CurrencyExponent` (JPY=0/USD=2/BHD=3, unknown→2) · `LedgerMath` (inclusive `epochDayRange` matching the DAO's `BETWEEN`; `categoryTotals` groups by (category, currency); `primaryCurrencyTotal` never sums across currencies) · `DedupHash` · `PendingSettle` boundaries, the I-1 uncategorized-target guard, and its pool consumption · `SimpleFinSyncRunner` fetch-failure passthrough, persist-failure→`Result.failure`, `CancellationException` re-throw · `SimpleFinClient` status handling and `parseAccessUrl` · `AndroidAccessUrlCipher`/`AccessUrlKeystore` (fresh IV, IV-prefixed GCM, 128-bit tag) · the QR flow's once-only `onScanned` + pop-before-push contract · the Review 3-strike learning path (blank guard, duplicate-rule guard) · `LedgerFormat` thread-safety and exponent correctness · AddEntry amount parsing (overflow → `null`, no crash) · `collectSyncJobState`'s stale-terminal guard · `ensureSeeded`'s `@Volatile` double-checked fast path · externalId-match correctly taking precedence over cross-source linking.
