package dev.tyler.lightledger.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import dev.tyler.lightledger.data.LedgerRepository
import dev.tyler.lightledger.data.SIMPLEFIN_PERIODIC_JOB_KEY
import dev.tyler.lightledger.data.SIMPLEFIN_SYNC_JOB_KEY
import dev.tyler.lightledger.ui.categories.CategoriesScreen
import dev.tyler.lightledger.ui.shared.collectSyncJobState
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.delay

/** How long the "synced" status stays up before clearing, so it reads as a calm confirmation
 * rather than a state the user has to dismiss. */
private const val SYNCED_STATUS_DISPLAY_MS = 3000L

class SettingsScreen(
    sealedActivity: SealedLightActivity,
    private val repository: LedgerRepository,
) : LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel() = SettingsViewModel(repository, lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()
        var syncStatusText by remember { mutableStateOf<String?>(null) }

        // Watches the background sync job so "Sync now" can show calm, transient status
        // copy instead of a blocking spinner. Terminal states (Succeeded/Failed) are only
        // acted on once a sync has actually gone Enqueued/Running during this observation
        // session (tracked by `sawActiveSync`) — WorkManager retains the previous terminal
        // WorkInfo, so without that guard the very first emission on a fresh screen entry
        // can be a stale Succeeded/Failed left over from an earlier session, flashing
        // status text (and, for Succeeded, firing a redundant reload) for a sync the user
        // never asked for just now. A live Succeeded triggers a VM reload so newly-synced
        // account names show up without a manual re-visit. A live Failed (e.g. a decrypt
        // failure or revoked SimpleFIN credential — see LedgerJobs.kt) surfaces a calm
        // "reconnect" prompt that persists (no auto-clear) until the next sync attempt.
        LaunchedEffect(Unit) {
            collectSyncJobState(
                LightWork.observe(lightContext, SIMPLEFIN_SYNC_JOB_KEY),
                onActive = { syncStatusText = "syncing…" },
                onSucceeded = { viewModel.reload(); syncStatusText = "synced" },
                onFailed = { syncStatusText = "Sync failed — reconnect" },
                onIdle = { syncStatusText = null },
            )
        }

        LaunchedEffect(syncStatusText) {
            if (syncStatusText == "synced") {
                delay(SYNCED_STATUS_DISPLAY_MS)
                syncStatusText = null
            }
        }

        LightTheme(colors = themeColors) {
            Column(modifier = Modifier.fillMaxSize().background(LightThemeTokens.colors.background)) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text("Settings"),
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )

                LightScrollView(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LightText(
                        text = "Categories",
                        variant = LightTextVariant.Copy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable {
                                navigateTo(screenFactory = { CategoriesScreen(it, repository) })
                            }
                            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                    )

                    // Gate on `loading` so the tappable not-connected row never renders before
                    // `reload()` resolves — otherwise an already-connected account briefly
                    // shows the "connect" row, and a fast tap on slow hardware can open the
                    // paste-connect flow for an account that's already connected.
                    when {
                        state.loading -> LightText(
                            text = "SimpleFIN",
                            variant = LightTextVariant.Copy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                        )

                        state.connected -> ConnectedSimpleFinSection(
                            accountNames = state.accountNames,
                            statusText = syncStatusText,
                            bridgeError = state.bridgeError,
                            backgroundSyncEnabled = state.backgroundSyncEnabled,
                            backgroundSyncHours = state.backgroundSyncHours,
                            onSyncNow = {
                                // Guard against re-enqueue while a sync is already running:
                                // LightWork.enqueue is REPLACE, so a second tap would cancel and
                                // restart the in-flight worker — repeated taps could starve it (M2).
                                if (syncStatusText != "syncing…") {
                                    LightWork.enqueue(lightContext, SIMPLEFIN_SYNC_JOB_KEY)
                                }
                            },
                            onDisconnect = {
                                LightWork.cancel(lightContext, SIMPLEFIN_SYNC_JOB_KEY)
                                LightWork.cancel(lightContext, SIMPLEFIN_PERIODIC_JOB_KEY)
                                viewModel.disconnect()
                            },
                            // The VM flips/cycles from its own authoritative state and returns the
                            // new setting; the Screen schedules LightWork off THAT, never a stale
                            // composable snapshot (M1).
                            onToggleBackgroundSync = {
                                val setting = viewModel.toggleBackgroundSync()
                                if (setting.enabled) {
                                    LightWork.enqueuePeriodic(
                                        lightContext,
                                        SIMPLEFIN_SYNC_JOB_KEY,
                                        setting.hours.hours,
                                        tag = SIMPLEFIN_PERIODIC_JOB_KEY,
                                    )
                                } else {
                                    LightWork.cancel(lightContext, SIMPLEFIN_PERIODIC_JOB_KEY)
                                }
                            },
                            onCycleInterval = {
                                val setting = viewModel.cycleBackgroundSyncInterval()
                                if (setting.enabled) {
                                    LightWork.enqueuePeriodic(
                                        lightContext,
                                        SIMPLEFIN_SYNC_JOB_KEY,
                                        setting.hours.hours,
                                        tag = SIMPLEFIN_PERIODIC_JOB_KEY,
                                    )
                                }
                            },
                        )

                        else -> Column(modifier = Modifier.fillMaxWidth()) {
                            LightText(
                                text = "SimpleFIN",
                                variant = LightTextVariant.Copy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lightClickable {
                                        navigateTo(screenFactory = { SimpleFinConnectScreen(it) }) {
                                            // The connect screen already goes back on success, but
                                            // reload defensively so the section flips to "connected"
                                            // even if onScreenShow's own reload raced it.
                                            viewModel.reload()
                                        }
                                    }
                                    .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                            )

                            // M3b QR-scan connect: a second entry that hands the scanned
                            // token to a fresh SimpleFinConnectScreen via `initialToken`,
                            // which auto-submits it through the same claim path as paste.
                            LightText(
                                text = "Scan QR",
                                variant = LightTextVariant.Copy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lightClickable {
                                        navigateTo(screenFactory = { SimpleFinQrScannerScreen(it) }) { token ->
                                            if (token != null) {
                                                navigateTo(screenFactory = { SimpleFinConnectScreen(it, initialToken = token) }) {
                                                    viewModel.reload()
                                                }
                                            }
                                        }
                                    }
                                    .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectedSimpleFinSection(
    accountNames: List<String>,
    statusText: String?,
    bridgeError: String?,
    backgroundSyncEnabled: Boolean,
    backgroundSyncHours: Int,
    onSyncNow: () -> Unit,
    onDisconnect: () -> Unit,
    onToggleBackgroundSync: () -> Unit,
    onCycleInterval: () -> Unit,
) {
    LightText(
        text = "SimpleFIN",
        variant = LightTextVariant.Detail,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
    )

    accountNames.forEach { name ->
        LightText(
            text = name,
            variant = LightTextVariant.Copy,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
        )
    }

    statusText?.let {
        LightText(
            text = it,
            variant = LightTextVariant.Detail,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        )
    }

    // Durable "Bridge says: …"/reconnect banner (LedgerJobs.kt LAST_ERROR) — persists across
    // screen visits until the next clean sync or a disconnect, unlike the transient
    // `statusText` above which only reflects the currently-observed job run.
    bridgeError?.let {
        LightText(
            text = it,
            variant = LightTextVariant.Detail,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        )
    }

    LightText(
        text = "Background refresh: " +
            if (backgroundSyncEnabled) "every ${backgroundSyncHours}h" else "Off",
        variant = LightTextVariant.Copy,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onToggleBackgroundSync)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
    )

    if (backgroundSyncEnabled) {
        LightText(
            text = "Interval: ${backgroundSyncHours}h (tap to change)",
            variant = LightTextVariant.Copy,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onCycleInterval)
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
        )

        // LightOS batches background work behind Doze/App Standby, so a scheduled refresh
        // can run later than the chosen interval — set expectations rather than imply a
        // live clock.
        LightText(
            text = "LightOS batches background work — it may run late on battery.",
            variant = LightTextVariant.Detail,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        )
    }

    LightText(
        text = "Sync now",
        variant = LightTextVariant.Copy,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onSyncNow)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
    )

    LightText(
        text = "Disconnect & forget",
        variant = LightTextVariant.Copy,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onDisconnect)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
    )
}
