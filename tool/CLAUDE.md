# CLAUDE.md — Light Ledger

A personal-finance tool for the Light Phone 3, built on the Light SDK (light-sdk, July 2026). Manual entry, CSV import, and SimpleFIN bank sync feed a single reconciliation-based ledger. Everything in this document is verified against the SDK source as of the 2026-07-06 snapshot (commit e081fa2c); where the SDK README and source disagree, trust this document and the source.

Working title: **Ledger**. Tool id placeholder: `dev.tyler.lightledger` (rename before submission). Target: sideload-ready now, Tool Library submission in the August–September vetting window.

**Status — reconciled 2026-07-23** against the `light-tools` fork's `ledger` branch @ `fad0f8e`: Milestones M0–M3 are implemented and review-hardened (see §8), Room schema is **v2**, and the suite stands at **209** unit tests green. This is the canonical spec, now co-located with the code at `tool/CLAUDE.md`. Where this spec and the current code disagree, the **code is source of truth**; such points are flagged inline (and rolled up in §8). Review-finding ids (C1, H1, I2, …) below refer to `docs/reviews/2026-07-15-full-app-code-review.md`.

---

## 1. What this tool is

One ledger. Three ways transactions get into it:

1. **Manual** — fast on-device entry: amount → payee → category, under ten seconds.
2. **CSV** — bank statement exports, transferred over local Wi-Fi from the user's computer via a session-scoped embedded HTTP server (no cloud, no cable, no companion app).
3. **SimpleFIN** — optional daily bank sync. The phone talks *directly* to SimpleFIN Bridge (user-paid, ~$15/yr, US/Canada). No developer server exists anywhere in the data path.

Every imported transaction lands in a **review inbox** with status `NEEDS_REVIEW`. The user's core loop is a short daily/weekly ritual: open tool → "3 to review" → categorize each with two taps → done. Manual entries skip the inbox (the act of entering is the review).

The output surfaces are deliberately plain: a month view (spent per category, in text), a searchable history, and a CSV export (over the same LAN server). No charts-as-dopamine, no budgets-with-red-warnings in v1, no net-worth graphs.

### What this tool is NOT (binding)

- It never initiates contact. **There is no user-visible notification API in the SDK today** (verified: push delivers bytes to a background handler only; `NotificationCompat` is not on the dependency allow-list; `getSystemService` is a banned pattern). Do not fake one. Sync results surface when the user opens the tool. If LightOS later exposes a notification API, a single optional daily digest may be added behind a default-off setting — design for that seam, don't build it.
- No real-time transaction pings, ever, even when possible. SimpleFIN data is ~daily anyway.
- No receipt photography in v1. Tool camera access is QR-scan-only via `LightQrCodeScanner`; general capture and media-store access don't exist yet. Leave an `attachmentRef` nullable column in the schema for the future; build nothing else.
- No Plaid, no aggregator requiring developer credentials, no developer-operated backend of any kind.
- No gamification: no streaks, no confetti, no shame language. Copy says "3 to review," never "You overspent!"
- No email/SMS parsing, no browser, no feeds (banned LightOS categories).

### Philosophy constraints (from Light's published ethos + our house rules)

- **Calm defaults**: every optional behavior defaults OFF. Background sync: off (sync happens on tool open + manual refresh). LAN import server: only runs while its screen is visible. SimpleFIN: entirely opt-in.
- **Finite sessions**: every screen should have an obvious "done" state. The inbox empties. The month view is one screen.
- **Monochrome, Light UI kit only**: use `sdk:ui` components exclusively (`LightText`, `LightTextField`, `LightScrollView`, `LightTopBar`, `LightBottomBar`, `LightBarButton`, `LightFullscreenModal`, `LightIcons`, grid units). No Material components in UI. Aesthetic review is part of Tool Library approval.
- **Privacy is the product**: financial data lives in Room on-device. The only network calls are (a) user-initiated/user-scheduled GETs to SimpleFIN's Access URL and (b) LAN transfers on the user's own Wi-Fi. The SimpleFIN Access URL (a credential) is encrypted at rest via Android Keystore.

---

## 2. SDK ground truth (verified against source — read before writing any code)

### 2.1 Environment and toolchain

- Develop **inside a fork of `lightphone/light-sdk`** (the app ships in the **`light-tools`** fork). The tool lives in the repo's standard **`:tool`** module — own `build.gradle.kts`, own `lighttool.toml`, `src/main/kotlin`, `src/test/kotlin` — mirroring the `examples/authenticator` layout. (The build-out began in a dedicated `:ledger` module and was moved to `:tool` early on — commit `779819c` — to match the fork's single-tool template; older `:ledger:` task references map to `:tool:`.) Building in-repo against `project(":sdk:client")` avoids the GitHub Packages PAT entirely.
- Toolchain pinned by the repo: Gradle 9.0.0 (wrapper), AGP 8.12.3, Kotlin 2.3.20, KSP 2.3.6, Compose BOM 2026.03.01, Room 2.7.0, WorkManager 2.10.0, Ktor 3.4.2, kotlinx-serialization 1.8.1. `compileSdk`/`minSdk`/`targetSdk`/`jvmTarget` come from `rootProject.ext` — inherit them, never restate.
- Debug/release signing uses the in-repo dev keystore `sdk/keys/lightsdk-dev.jks` (password `android`) — copy the `signingConfigs` block from `tool/build.gradle.kts` verbatim.
- Module dependencies (copy the authenticator's shape):
  ```kotlin
  dependencies {
      implementation(project(":sdk:client"))
      ksp(libs.androidx.room.compiler)
      testImplementation(libs.kotlin.test)
      // Ktor: client artifacts are in the version catalog already
      // (ktor-client-core / ktor-client-okhttp / ktor-client-content-negotiation /
      //  ktor-serialization-json). Server artifacts ktor-server-core and
      //  ktor-server-content-negotiation are also cataloged; add
      //  io.ktor:ktor-server-cio:3.4.2 explicitly for the embedded LAN server
      //  (the "io.ktor" allow-list prefix covers it; CIO is lighter than the
      //  cataloged Netty engine on-device) — needed when Milestone M4 (CSV) is built.
  }
  ```
- `lighttool.toml` (this replaces AndroidManifest.xml — writing a manifest is a build error):
  ```toml
  [tool]
  id          = "dev.tyler.lightledger"
  label       = "Ledger"
  versionCode = 1
  versionName = "0.1.0"
  permissions = [
      "android.permission.INTERNET",
      "android.permission.ACCESS_NETWORK_STATE",
      "android.permission.CAMERA",           # QR: SimpleFIN token scan
  ]
  # Flip per target — easy to misconfigure:
  # serverPackage = "com.thelightphone.sdk.emulator"   # AVD w/ LightOS emulator system app
  serverPackage = "com.lightos"                        # physical LP3
  ```
  (`id` is still the placeholder — renaming it off `dev.tyler.lightledger` is Milestone M6. `versionCode` is still 1.)

### 2.2 The rules the build plugin and lint enforce (violations fail the build)

- **Blocked imports/patterns** (from `LightSdkPlugin.BLOCKED_IMPORTS` / `BLOCKED_CODE_PATTERNS`): anything `android.app.*`, `android.content.Context`, `Intent`, `BroadcastReceiver`, `ContentProvider`, `ServiceConnection`, `LocalContext.current`, `LocalView.current`, `ComponentActivity`, `setContent`, `appcompat`, all reflection (`.javaClass`, `Class.forName`, `::class.java` is fine only where the SDK requires it — see `viewModelClass`), `startActivity`, `startService`, `bindService`, `registerReceiver`, `getSystemService`, `contentResolver`. The scanner is regex-based over your source — don't even put these tokens in string literals.
- **Dependency allow-list**: kotlin-stdlib/test, Compose, activity-compose, annotation, coroutines, lifecycle, datastore, okhttp, io.ktor (any artifact), kotlinx-serialization, kotlinx-io, unifiedpush connector, core-splashscreen, lp3keyboard, room, work, startup, anki backend. Nothing else — no CSV libs, no crypto libs (use JDK/Android Keystore), no logging frameworks. **Test-only exception:** `*UnitTest*` dependency configurations are exempt from this guard (`LightSdkPlugin.isUnitTestConfig`), since unit-test deps never ship — this is what lets the Robolectric DAO tier exist (§7); `testFixtures*`/`androidTest*` stay guarded.
- No hand-written `AndroidManifest.xml`, no `applicationId`/`versionCode`/`versionName`/`namespace` in the build script — all from `lighttool.toml`.

### 2.3 The app framework (source-verified — README has drift)

- Screens are **classes**, not composable destinations. Subclass `LightScreen<ResultType, VM>` (with a view model) or `SimpleLightScreen<ResultType>` (without). The VM base class is **`LightViewModel<T>`** — the README calls it "LightScreenViewModel"; that class does not exist.
- Exactly one screen carries `@InitialScreen` (build fails with zero or two).
- Screen contract: `override val viewModelClass = MyVm::class.java`, `override fun createViewModel() = MyVm(deps)`, `@Composable override fun Content()`. Lifecycle hooks: `willShow`/`willHide`/`onAppPause`/`onScreenDestroy` on the screen; `onScreenShow`/`onScreenHide`/`onAppPause`/`onBackPressed` on the VM.
- Navigation: `navigateTo(::DetailScreen) { result -> ... }`; child returns via `goBack(result)`. The SDK renders the back bar; consume back presses by returning `true` from `LightViewModel.onBackPressed()`. **Hardware/system back is routed through the current screen's `goBack()`** so it consults `onBackPressed()` identically to the on-screen back button (review finding M6 — before that fix system back popped the screen outright, dropping in-progress input on multi-step screens).
- Every screen has `lightContext: SealedLightContext` exposing `dataStore: DataStore<Preferences>`, `filesDir: File`, `fileShare: LightFileShare`.
- Room: build the DB with the SDK extension `lightContext.buildDatabase(LedgerDatabase::class.java, DB_NAME)`. Canonical wiring (copy from `AuthenticatorHomeScreen`): repository singleton constructed in the screen via `Repository.getInstance { lightContext.buildDatabase(...) }`, injected through `createViewModel()`. (Ledger's `buildDatabase(...)` calls also pass `destructiveMigration = true` — see §3.)
- Theme scaffold on every screen (copy from authenticator):
  ```kotlin
  val themeColors by LightThemeController.colors.collectAsState()
  LightTheme(colors = themeColors) { /* LightTopBar / content / LightBottomBar */ }
  ```
- Background work: `@LightJob("key") val handler: LightJobHandler = { ctx, input -> ... LightJobResult.Success() }` as a **top-level val**; schedule with `LightWork.enqueue(lightContext, "key")` / `enqueuePeriodic(lightContext, "key", 12.hours)` (15-min floor); observe via `LightWork.observe(...)`. Input/output maps are String→String only. `Retry` for transient network failures, `Error` for permanent ones.
- Push: not used in v1. Do not implement `@EntryPoint`/`enablePushNotifications`.
- QR scanning: `LightQrCodeScanner` composable from `sdk:ui` (CameraX+MLKit internally; you cannot and must not import camera libs yourself). CAMERA permission in the toml + LightOS runtime permission flow are handled through the SDK's `GetPermission`/`RequestPermissionComponent` path — follow `AuthenticatorQrScannerScreen` exactly.
- Keystore crypto: copy the authenticator's `TotpKeystore` + `TotpSecretCipher` pattern (AndroidKeyStore, AES-256-GCM) for encrypting the SimpleFIN Access URL. These files pass the plugin's checks — proven safe pattern.

---

## 3. Data model

All money is **minor units in a `Long`** (`amountMinor`), signed (spend negative), with an ISO-4217 `currency` string per account. Never `Double` anywhere near money. Parse decimal strings with `java.math.BigDecimal` scaled to the currency's exponent (assume 2 unless told otherwise; keep a small exponent table for JPY etc.).

Room entities (`LedgerDatabase`, name `ledger.db`, schema **`version = 2`**):

```
AccountEntity
  id: Long (PK autogen)
  name: String
  kind: String            // MANUAL | CSV | SIMPLEFIN
  currency: String        // "USD"
  externalId: String?     // SimpleFIN account id; null otherwise
  csvProfileId: Long?     // FK → CsvProfileEntity for CSV accounts (dormant — CSV unwired)
  archived: Boolean = false
  (unique index on [externalId])   // v2 / H1: one row per bank account; NULLs distinct

TransactionEntity
  id: Long (PK autogen)
  accountId: Long (FK, indexed)
  postedEpochDay: Long    // LocalDate.toEpochDay(); local-date semantics
  amountMinor: Long
  payee: String
  memo: String = ""
  categoryId: Long?       // null while NEEDS_REVIEW is fine
  status: String          // NEEDS_REVIEW | CONFIRMED
  source: String          // MANUAL | CSV | SIMPLEFIN
  externalId: String?     // SimpleFIN txn id (globally unique; looked up account-agnostic — see §6.2)
  pendingExternal: Boolean = false   // SimpleFIN 'pending' flag
  dedupHash: String       // see §5.3 / §6.2
  attachmentRef: String? = null      // reserved for future receipt media API
  createdAtEpochMs: Long
  (unique index on [accountId, externalId] where externalId not null)
  (index on dedupHash)

CategoryEntity
  id, name, sortOrder, archived
  // Seed on first run: Groceries, Dining, Transport, Home, Health,
  // Fun, Income, Other. User-editable.

RuleEntity            // v1 schema, v1.5 UI — auto-categorization
  id, payeeContains: String (lowercased), categoryId: Long, enabled: Boolean

CsvProfileEntity      // remembered column mappings per bank export format (dormant — no DAO yet)
  id, name, headerHash: String, dateCol: Int, dateFormat: String,
  amountCol: Int?, debitCol: Int?, creditCol: Int?,
  payeeCol: Int, memoCol: Int?, negateAmounts: Boolean
```

DataStore (preferences) keys: `simplefin_access_blob` (Base64 iv+ciphertext of the Access URL), `simplefin_last_sync_epoch_ms`, `simplefin_sync_start_epoch_s` (watermark), `background_sync_enabled` (default false), `background_sync_hours` (default 12), `lan_port` (default 8686), `first_run_done`.

**Schema version & migration policy.** `LedgerDatabase` is at `version = 2` (v2 added the unique index on `accounts.externalId` — H1). Both `buildDatabase(...)` call sites opt into `fallbackToDestructiveMigration(dropAllTables = true)`: any schema bump **wipes local data and rebuilds** rather than migrating (SIMPLEFIN rows re-sync; manual data is lost). This is a deliberate pre-release shortcut — a real versioned migration is owed before any user has data to lose (see §8 Backlog / N5). `CsvProfileEntity`/`csvProfileId` stay in the schema but are **dormant** — CSV is unwired and there is no `CsvProfileDao` (see §5, §8).

Derived (not stored): the History/Review UI reads a `synced` flag on the domain `Transaction` (projected `externalId IS NOT NULL`) that gates deletion — a user cannot delete a bank-linked row, so it can't resurrect on the next sync (review finding I2).

---

## 4. Screens

Seven planned screens, all `LightScreen` subclasses under `dev.tyler.lightledger` (plus SimpleFIN connect + QR-scanner sub-screens). **Built: 1–4 and 7 (Home, Review, AddEntry, History, Settings) + a Categories editor with an archive-confirm step. Unbuilt: 5–6 (Import, Mapping) — CSV is not yet wired (§8 Backlog).**

1. **HomeScreen** (`@InitialScreen`) — current month header ("JULY — 1,284.50 spent"), inbox affordance ("3 to review →" only when nonzero), then per-category month totals as a plain `LightScrollView` list. Bottom bar: `+` (AddEntry), `⌕` (History), `⚙` (Settings). On `onScreenShow`: if SimpleFIN configured and last sync > 6h ago, kick a one-shot `LightWork.enqueue(ctx, JOB_SYNC)` silently; UI shows a small "syncing…" text state via `LightWork.observe`, never a blocking spinner. (The displayed month is recomputed each reload so a resident VM follows a month rollover — review finding M3.)
2. **ReviewScreen** — one transaction per screen: date, payee, amount large, account small; a `LightGrid` of category buttons; tapping a category confirms and advances. "Skip" leaves it in the inbox. Rules learned here: after confirming, if the same lowercased payee has been given the same category 3 times, insert a `RuleEntity` silently. Empty state: "Nothing to review." → auto `goBack()` affordance.
3. **AddEntryScreen** — amount keypad first (custom monochrome keypad composable; digits + `.` + backspace), then payee (`LightTextField` — the LP3 keyboard comes via the SDK), then category grid, save → `goBack`. Entire flow ≤ 10 s. Saved as `CONFIRMED`/`MANUAL` against a "Cash" manual account (auto-created on first run). A synchronous `saving` guard makes a double-tap on a category a no-op (review finding H3); multi-step system-back preserves the entered amount/payee (review finding M6).
4. **HistoryScreen** — month pager (prev/next in top bar), `LightLazyScrollView` of confirmed transactions, tap → detail modal (`LightFullscreenModal`) with edit category / edit memo / delete. The delete affordance is hidden for bank-linked (`synced`) rows and the delete path gates on `externalId IS NULL` (review finding I2).
5. **ImportScreen** (CSV over LAN) — **unbuilt (Milestone M4, §8).** Design: see §5. Server lifecycle bound to this screen: start in `willShow`, stop in `willHide` and `onScreenDestroy`. Shows: `http://<ip>:8686/<4-digit-code>`, live "waiting / received filename.csv (214 rows)" state, then hands off to MappingScreen.
6. **MappingScreen** — **unbuilt (Milestone M4, §8).** Design: header row preview, pickers assigning date/amount(or debit+credit)/payee/memo columns, date-format confirmation (auto-detect first: try `yyyy-MM-dd`, `MM/dd/yyyy`, `dd/MM/yyyy`, `M/d/yy`), sign check ("Is −4.50 a purchase?" toggle), destination account picker (create-new inline). If `headerHash` matches a saved `CsvProfileEntity`, skip straight to a one-screen confirm. Import result screen: "182 imported, 32 duplicates skipped → Review".
7. **SettingsScreen** — SimpleFIN section (Connect via QR scan / paste token; Connected state shows account names + Sync now + Disconnect-and-forget), Background refresh toggle (+ interval 6/12/24 h) that calls `LightWork.enqueuePeriodic`/`cancel`, Categories editor entry, Export ("Start export server" → same LAN mechanism serving `GET /export.csv` — **unbuilt, Milestone M5**), and an About/privacy paragraph stating the data-flow guarantees in plain language. (Sync-now is guarded while a run is active — review finding M2; the toggle/interval are VM-owned and applied synchronously so a rapid double-tap can't read stale state — review finding M1; tapping a category in the editor opens an explicit archive-confirm rather than archiving silently — review finding N4.)

UI rules: `LightText` variants only for type; spacing via `gridUnitsAsDp()`; icons from `LightIcons` (use `ic_add`, `ic_list`, `ic_settings`, `ic_refresh`, `ic_accept`, `ic_close`, `ic_search`, `ic_download_arrow`); no color beyond the theme's black/white tokens; respect `LightThemeController` (the OS flips black↔white themes).

---

## 5. CSV source

**Status: unbuilt (Milestone M4).** The parser, amount parser, and column mapper (§5.2) exist as tested pure-Kotlin engines, but the transport (§5.1), the Import/Mapping screens (§4 items 5–6), the `CsvProfileDao`, and the import/export wiring are **not built** — CSV is currently dead code. Three latent bugs are known in the existing engines (see §8 Backlog / review finding N6). Read §5 as the design for Milestone M4, not as current behavior.

### 5.1 Transport: session-scoped LAN server

Embedded Ktor server (CIO engine), bound to `0.0.0.0:8686`, **running only while ImportScreen (or Export) is visible**. Endpoints:

- `GET /{code}` → minimal monochrome HTML page (inline CSS, no JS dependencies beyond a plain `<form>`): file input + textarea paste fallback + submit. `{code}` is a per-session random 4-digit path segment shown on the phone; any other path → 404. This is the only auth — acceptable for a LAN session measured in seconds, but say so in the About text.
- `POST /{code}/upload` → accepts `multipart/form-data` file or `text/plain` body; server reads fully into memory (cap 2 MB, reject larger with a friendly page), hands the string to the ViewModel via a `MutableStateFlow`, responds with a "Sent — return to your phone" page, and the screen navigates to Mapping.
- `GET /{code}/export.csv` (Export mode) → streams all confirmed transactions as RFC-4180 CSV (`date,account,payee,memo,category,amount,currency`).

Device IP discovery: enumerate `java.net.NetworkInterface.getNetworkInterfaces()`, pick the first site-local IPv4 on an interface whose name starts with `wlan`; if none, show "Join Wi-Fi to import." (Pure `java.net` — no Context, passes the plugin.)

### 5.2 Parser (pure Kotlin, zero dependencies, fully unit-tested)

Hand-rolled RFC-4180-lite: comma-separated, `"` quoting, `""` escape, tolerate `\r\n` and `\n`, tolerate trailing empty fields, tolerate a UTF-8 BOM, skip fully-empty lines. Also auto-detect `;` and `\t` delimiters (count candidates on the header line). API: `parseCsv(text: String): CsvTable` where `CsvTable(headers: List<String>, rows: List<List<String>>)`. This must live in a plain-Kotlin, Android-free file so JVM tests run it directly. (Known bug, fix on wiring — N6: the current implementation splits lines *before* quote parsing, so an embedded newline inside a quoted field corrupts the row.)

Amount parsing: accept `-4.50`, `(4.50)` (negate), `4,50` (comma decimal when exactly one comma and no dot), `1,234.56` (strip thousands), currency symbols and spaces stripped. Route through BigDecimal → minor units. Every branch has a test. (Known bug, fix on wiring — N6: throws on European `1.234,56`; decide supported locales as a product call.)

### 5.3 Dedup for CSV rows

`dedupHash = sha256(accountId | postedEpochDay | amountMinor | normalizedPayee)` where `normalizedPayee` is lowercased, whitespace-collapsed, digits-stripped-at-tail (kills "POS 1234" suffixes; this is `DedupHash.normalizePayee`). On import: exact `dedupHash` match against existing rows in a ±0-day window → skip and count as duplicate. Imported rows enter as `NEEDS_REVIEW` unless a `RuleEntity` matches (then `CONFIRMED` with the rule's category — rules are trusted). Rule matching normalizes the *incoming* payee the same way (review finding I1) so a fixed-width feed payee like `UBER   EATS 8422` still matches a learned `uber eats` rule. (Known bug, fix on wiring — N6: a blank debit+credit row currently maps to a 0-amount transaction instead of being skipped.)

---

## 6. SimpleFIN source

### 6.1 Protocol (implement exactly; verify live against the demo token in M3)

1. **Setup token** (user obtains at bridge.simplefin.org on their computer; one-time use): a Base64-encoded *claim URL*. Input paths on-device: scan as QR (`LightQrCodeScanner` — the site shows the token as text; the user can QR-ify it with any generator, and our Settings copy explains this) or paste into a `LightTextField`. (Both paths are built; QR is implemented but its end-to-end scan→claim flow is verified only on the emulator — real-hardware verification is pending, §8.)
2. **Claim**: `POST <base64-decoded claim URL>` with empty body → response body is the **Access URL** (`https://user:pass@bridge.simplefin.org/simplefin`). This is a bearer-equivalent credential: encrypt with the Keystore cipher immediately, store the blob in DataStore, hold plaintext only in memory during use. Never log it. (The claim→encrypt→persist core runs inside `withContext(NonCancellable)` so a screen-pop/process-death can't burn the single-use token without persisting the URL — review finding H2.)
3. **Fetch**: `GET <accessUrl>/accounts?start-date=<unixSeconds>&pending=1`. Basic-auth credentials are embedded in the URL — extract user/pass and set the `Authorization` header explicitly with OkHttp/Ktor rather than relying on URL-auth (OkHttp strips it).
4. Response (Account Set) — decode with `Json { ignoreUnknownKeys = true }`; treat this sketch as a fixture guide, not gospel:
   ```json
   {
     "errors": ["..."],
     "accounts": [{
       "id": "ACT-…", "name": "Checking", "currency": "USD",
       "balance": "1234.56", "available-balance": "1200.00",
       "balance-date": 1751846400,
       "org": {"name": "…", "domain": "…"},
       "transactions": [{
         "id": "TRN-…", "posted": 1751846400, "amount": "-4.50",
         "description": "COFFEE SHOP", "pending": false,
         "payee": "…", "memo": "…"
       }]
     }]
   }
   ```
   `amount` is a decimal **string** → BigDecimal → minor units. `posted` is unix seconds → device-local `LocalDate` → `epochDay`. `payee`/`memo` may be absent; fall back to `description` for payee. Surface `errors[]` non-fatally in Settings ("Bridge says: …"). Decode is defensive (review finding I4): `posted` defaults to `0` so an absent value doesn't brick the whole payload, `transacted_at` is modeled, and the mapper dates from `posted` when > 0, else `transacted_at`, else **skips** the dateless row rather than dating it to 1970.
5. **Demo token for development** (reusable, from the protocol docs): `aHR0cHM6Ly9icmlkZ2Uuc2ltcGxlZmluLm9yZy9zaW1wbGVmaW4vY2xhaW0vZGVtbw==` — claim it in an ignored integration test / manual dev flow to record real fixture JSON into `src/test/resources/`. Unit tests run on the recorded fixtures, never the network.

### 6.2 Sync algorithm (`JOB_SYNC`, a `@LightJob` handler — must be self-contained: build its own DB/repo from the `SealedLightContext` it receives)

1. Decrypt Access URL; absent → `Success` (not configured is not an error).
2. `start-date` = watermark minus 7-day overlap (first sync: now minus 60 days). Two refinements: the **data watermark advances only on a clean sync** (review finding H4 — `shouldAdvanceWatermark(outcome) = outcome.errors.isEmpty()`), so a 200-with-`errors[]` outage window isn't permanently skipped; and before an incremental fetch the **real** `start-date` is widened to cover the oldest aged pending row (`MIN(postedEpochDay)` across accounts) so a hold older than the 7-day overlap can still reconcile instead of being stranded as a phantom (review finding I3).
3. GET; on IOException/5xx → `Retry`; on 4xx → `Error(mapOf("reason" to code))` surfaced in Settings (403 ⇒ token revoked → prompt reconnect; SimpleFIN uses `errors[]` for subscription lapses). This classification is extracted as pure, unit-tested functions (review finding T1): `classifySyncFailure(error) → {Rethrow (cancellation) | Fail (4xx: 403 → reconnect, else generic) | Retry (IO/5xx)}` and `computeSyncStartEpochS(storedWatermark, nowS)`.
4. Upsert accounts by `externalId` (create as kind SIMPLEFIN, currency from payload). This is a transactional find-then-insert/update (`@Transaction`) and the `accounts.externalId` unique index means two concurrent syncs can't create duplicate account rows (review finding H1).
5. For each transaction: look it up by its **globally-unique bank `externalId`, account-agnostic** (review finding C1 — the lookup dropped `accountId`, so a cross-source-linked row living on a *different* account is re-found and updated rather than re-inserted) — exists ⇒ update mutable fields (`pending` flag, amount/date if the bank revised them) but **never** touch `categoryId`/`status`; new ⇒ insert as `NEEDS_REVIEW` (or rule-confirmed), `pendingExternal` per payload, plus computed `dedupHash`. (The transaction table still carries a `(accountId, externalId)` unique index; the *lookup* is by externalId alone.)
6. **Pending-settle churn** (known SimpleFIN sharp edge): banks sometimes issue a *new id* when a pending transaction posts. After upserts, for each still-`pendingExternal` row older than 5 days whose externalId vanished from a fetch window covering its date: look for a non-pending row, same account, same `amountMinor`, `postedEpochDay` within ±4 days. If found and the old row was already categorized, migrate `categoryId`/`status` to the new row and delete the stale pending row; if not categorized, just delete the stale row. This logic is pure-Kotlin and heavily unit-tested — it's the most bug-prone code in the tool. Refinements: settled re-posts are assigned to pending rows **distance-first** (date proximity, then id) so a re-post migrates onto the pending it actually replaced, not merely the lowest-id one (review finding M4); the migrate-and-delete is **atomic** in one DB transaction (review finding N1); and a migrate never overwrites a category the user already set on the target (guard I-1). The whole "disconnect & forget" purge is likewise atomic (review finding I7).
7. Advance watermark to fetch time (only when the sync was clean — see step 2); write `simplefin_last_sync_epoch_ms`; `Success(mapOf("new" to n.toString()))`.

Cross-source dedup: a SimpleFIN transaction whose **amount + normalized payee** match an existing **unlinked** CSV/MANUAL row of the **same currency** within a ±1-day window ⇒ link instead of duplicate (adopt `externalId` onto the existing row, keep its category/status). (Note: this can't key on `dedupHash` — the hash includes `accountId`, which differs across sources — so the match is amount + currency + day-window + normalized payee.) Three invariants make it loss/duplication-proof (review findings C1 + M5): (a) an **in-batch consumed-candidate pool** — a candidate linked earlier in the same sync pass is skipped, so two same-amount charges don't both claim one manual row (the second Inserts); (b) the candidate query filters **`externalId IS NULL`**, so an already-linked row can never be re-claimed on a later sync; (c) candidates are **currency-matched** (the query JOINs `accounts` on `a.currency = :currency`), since minor units are only comparable within a currency.

### 6.3 Scheduling

Default: no periodic job. On-open opportunistic sync (Home, §4 item 1) + explicit "Sync now". If the user enables Background refresh: `LightWork.enqueuePeriodic(ctx, JOB_SYNC, hours)` — and note in Settings copy that LightOS batches background work (may run late on battery/Doze; that's fine, the data is daily). "Sync now" is guarded against re-enqueue while a run is active (review finding M2 — `LightWork.enqueue` is REPLACE, so repeated taps would cancel/restart and starve the worker); the background-refresh toggle + interval are owned by the Settings VM and applied synchronously so a rapid double-tap can't act on stale UI state (review finding M1).

---

## 7. Testing (green-bar JVM suite before any UI work — same doctrine as Sudoku)

Pure-JVM, Android-free test targets in `src/test/kotlin` (keep the code under test free of Android imports; this is an architecture requirement, not just a test convenience):

- `CsvParserTest` — quoting, escapes, BOM, delimiters, CRLF, ragged rows.
- `AmountParserTest` — every format branch in §5.2; property: parse→format→parse round-trips.
- `ColumnMapperTest` — mapping application incl. debit/credit-pair merge and negation.
- `DedupHashTest` — payee normalization table; hash stability.
- `SimpleFinDecodeTest` — fixture JSON (recorded from demo token) → typed models; unknown-key tolerance; string-amount → minor units; missing payee fallback; and the `posted:0`/absent-date decode (review finding I4).
- `PendingSettleTest` — the §6.2 step-6 migration matrix: settled-with-new-id, settled-same-id, amount-revised, never-settled-expiry, categorized vs not, and distance-first assignment (review finding M4).
- `LedgerMathTest` — month bucketing (epochDay boundaries incl. year wrap), per-category sums, multi-currency accounts kept separate (v1: never sum across currencies; display per-currency lines).
- `RuleEngineTest` — match/no-match, disabled rules, 3-strike auto-rule creation, and normalized-payee matching (review finding I1).

Beyond the pure-JVM list above, the SimpleFIN engine grew its own coverage — `SyncEngineTest`, `SimpleFinSyncRunnerTest`, `LedgerJobsTest` (the extracted `@LightJob` decisions — review finding T1), plus ViewModel tests — and the suite stands at **209** green.

**Real-DB tier (a deliberate, scoped exception to the Android-free doctrine):** `LedgerDaoRoomTest` runs the actual Room/SQLite DAOs under **Robolectric** (in-memory DB) to pin semantics a hand-mirrored fake can't catch — the `accounts.externalId` unique-index rejection, the currency JOIN, the `synced` projection, `MIN`/`deleteLocal`, and NOCASE folding (review finding T2). It uses `@Config(application = android.app.Application::class)` (the real `LightSdkApplication.onCreate` does KeyStore-backed push registration Robolectric can't provide). This tier was unblocked by exempting `*UnitTest*` configs from the `light.sdk` dependency guard (§2.2). **Behavior it documented:** SQLite `COLLATE NOCASE` folds **ASCII only** — `Café`/`café` dedupe (differ only in `C/c`) but `École`/`école` don't (accented `É/é`), whereas the fake's Kotlin `ignoreCase` over-folds Unicode; a benign over-approximation, now pinned by the Room test.

Acceptance gate: `./gradlew :tool:testDebugUnitTest` green before UI work. Emulator loop: AVD API 34, no Play, 1080×1240, LightOS emulator as system app, `serverPackage` flipped to `com.thelightphone.sdk.emulator`. Device loop: LP3 over ADB, `serverPackage = "com.lightos"`, `./gradlew :tool:installDebug`, launch with `adb shell am start -n dev.tyler.lightledger/com.thelightphone.sdk.LightActivity`.

---

## 8. Status & roadmap

**Reconciled 2026-07-23** against the `light-tools` fork's `ledger` branch @ `fad0f8e` (95 commits, base `f97b18b` 2026-07-10). Milestones use the M0–M6 numbering below; **review findings** (C1/H/I/M/N/T, from `docs/reviews/2026-07-15-full-app-code-review.md`) are cited by their ids throughout this document and are **distinct** from milestones that share a letter+number (e.g. review finding M4 ≠ Milestone M4).

### Done

- **M0 — Scaffold** — `:tool` module builds and installs on emulator with a LightTheme home. *(2026-07-10)*
- **M1 — Core domain (JVM)** — entities/DAOs/repository; CSV parser, amount parser, dedup, rules, ledger math as pure Kotlin; JVM suite green. *(2026-07-10)*
- **M2 — Manual path** — AddEntry, Home month summary, History (edit/delete), Categories. The tool is already useful here. *(2026-07-10/11)*
- **M3 — SimpleFIN** — done, delivered as three sub-phases:
  - **M3a** *(07-11→07-13)* — SimpleFIN JSON models + pure mapper, data layer (RuleDao / upsert / inbox / dedup ops), pure `SyncEngine`, Keystore Access-URL cipher, ktor claim/fetch client, `JOB_SYNC` runner + `@LightJob`, Review inbox + screen, connect flow, Settings SimpleFIN section.
  - **M3b-core** *(07-14)* — per-account currency (exponent table + never-sum guard), `PendingSettle` churn engine (§6.2 step 6, pure), cross-source dedup runner integration, bridge-error/reconnect banner.
  - **M3b-features** *(07-16)* — shared `LedgerFormat`, currency on History/Review, background-sync prefs + toggle, QR-scan connect (CAMERA + scanner screen).
- **Code-review remediation** *(07-20→07-23)* — the M3 surface was hardened against a full-app 4-reviewer review; the durable outcomes are folded into §3/§6/§7 above and summarized here: cross-source dedup made loss/duplication-proof (C1); concurrent-sync account duplication closed by the `accounts.externalId` unique index + transactional upsert (H1); single-use token claim shielded (H2); AddEntry double-tap guarded (H3); watermark holds on a 200-with-errors sync (H4); learned rules fire on padded payees (I1); bank-linked rows can't be deleted-then-resurrected (I2); aged pendings reconcile via a widened fetch (I3); defensive SimpleFIN decode (I4); cancellable-persist shielding (I5); History/Home stale-snapshot fixes (I6/N2); atomic disconnect + atomic pending-settle (I7/N1); distance-first pending-settle (M4); currency-matched dedup (M5); Home month-rollover (M3); Settings toggle/enqueue correctness (M1/M2); system-back through `onBackPressed` (M6); case-insensitive category dedupe (N3); category archive-confirm (N4); `@LightJob` decisions extracted + unit-tested (T1); real-DB DAO tests via Robolectric + the `*UnitTest*` guard exemption (T2). **209** unit tests green; debug + release (R8) builds clean.
- **On-device verification** (Light Phone AVD) — the category archive-confirm flow (N4) and system-back-preserves-input across the AddEntry multi-step flow (M6) confirmed; Home shows the correct current month (review finding M3).

### Next / Backlog

1. **Milestone M4 — CSV import (unbuilt).** The pure engines exist and are tested; wire them into a real pipeline: the session-scoped LAN server (§5.1), the Import + Mapping screens (§4 items 5–6), a `CsvProfileDao`, and NEEDS_REVIEW insertion with duplicate reporting. **Fix the three latent engine bugs when wiring (review finding N6):** the RFC-4180 splitter breaks embedded newlines in quoted fields (§5.2); the amount parser throws on European `1.234,56` (§5.2); a blank debit+credit row maps to a 0-amount transaction instead of being skipped (§5.3). Decide the supported locales/formats at wire time (product decision).
2. **QR connect — hardware verification.** The scan→claim→persist flow is coded (M3b-features) but exercised only on the emulator; verify end-to-end on real LP3 hardware with a live single-use setup token (camera + one-time token can't be validated on the AVD).
3. **N5 — real migration story.** Replace `fallbackToDestructiveMigration(dropAllTables)` (§3) with a versioned Room migration before any public/Tool-Library user has data to lose; the dormant `csvProfileId`/`CsvProfileEntity` are frozen into the current schema with no DAO and will need one when M4 lands.
4. **Milestone M5 remainder — export + polish.** The Export LAN endpoint/server (§4 item 7, §5.1 `GET /export.csv`) is unbuilt; also the first-run intro screen ("Your money stays on this phone.") and a battery/lifecycle audit (server truly dies on `willHide`; no wake locks held). Currency handling, calm copy, and empty states already landed with M3.
5. **Milestone M6 — submission prep.** Rename the tool id off the `dev.tyler.lightledger` placeholder; add the README with the privacy/data-flow statement and vetting defense (§9); screenshots; tag a commit for Light's build service. `versionCode` is still 1.
6. **SDK-guard governance (standing decision).** Exempting `*UnitTest*` configs from the `light.sdk` dependency guard (`LightSdkPlugin.isUnitTestConfig`) is the accepted policy that unblocked the Robolectric tier (T2); shipped/published/instrumented configs (`testFixtures*`, `androidTest*`) remain guarded.

Definition of done per milestone (unchanged): tests green, `installDebug` runs on both emulator and device, no plugin/lint violations, and each screen reachable and exit-able with the hardware back gesture.

---

## 9. Vetting defense (include verbatim-ish in the repo README)

Ledger is a finite-session, on-device personal finance tool. It contains no feed, no browser surface, no notifications, and never initiates contact with the user. Financial data is stored only on the device. Optional bank sync connects the user's own SimpleFIN Bridge subscription directly from the phone to the bridge — the developer operates no server and can see no data; this mirrors how the stock Calendar tool connects a user's own Google or iCloud account. CSV import/export happens only over the user's local Wi-Fi network while the relevant screen is open. The tool is fully functional with sync disabled. All settings default to the least-active behavior.

---

## 10. Known sharp edges (learned the hard way — don't rediscover)

- `LightViewModel<T>` is real; "LightScreenViewModel" (README) is not.
- `serverPackage` flip (emulator ↔ `com.lightos`) is the #1 "why won't it bind" failure.
- The plugin's source scan is regex over raw lines — a string literal containing `getSystemService(` fails the build. Keep such tokens out of code and comments in string form.
- Room requires `ksp(libs.androidx.room.compiler)` in the module (tool template already shows it).
- `@LightJob` handlers receive a fresh `SealedLightContext` — never capture screen/VM state in them; rebuild the repo inside the handler.
- OkHttp drops URL-embedded credentials — set the Basic `Authorization` header yourself for the Access URL.
- Amounts are strings in SimpleFIN and traps in CSV — BigDecimal at the boundary, `Long` minor units everywhere else, no exceptions.
- Emulator images must be `test-keys` builds for the system-app setup (`docs/system_app`).
- If a needed Ktor artifact isn't in `gradle/libs.versions.toml`, add it to the catalog in your fork rather than hardcoding versions in the module.
- SQLite `COLLATE NOCASE` folds ASCII only — an in-memory hand-mirrored fake using Kotlin `ignoreCase` over-folds Unicode (`École`/`école` diverge). Pin real DAO SQL with a Robolectric in-memory-Room test; don't trust the fake alone.
- Robolectric boots the real `Application.onCreate` (UnifiedPush → Android KeyStore, unsupported) — set `@Config(application = android.app.Application::class)` for DAO tests.
- System back bypassed `LightViewModel.onBackPressed()` until the Activity's back callback was routed through `currentScreen.screen.goBack()` — multi-step screens dropped in-progress input on hardware back until then.
- A ViewModel that persists asynchronously must update its `StateFlow` **synchronously** (optimistically), or a rapid double-tap reads stale state and re-applies the same toggle.
