package dev.tyler.lightledger.ui.shared

import com.thelightphone.sdk.LightJobState
import kotlinx.coroutines.flow.Flow

/**
 * Collects a LightWork sync-job [flow] and dispatches only *meaningful* transitions, owning the
 * `sawActiveSync` guard that Home and Settings would otherwise each duplicate: WorkManager retains
 * the last terminal WorkInfo, so a terminal state seen before any Enqueued/Running this session is
 * a stale retained result — treated as idle ([onIdle]), never as a just-finished sync. [onSucceeded]
 * / [onFailed] fire only for a sync that actually ran during this observation. Call inside a
 * `LaunchedEffect`, passing `LightWork.observe(lightContext, jobKey)` as [flow].
 */
suspend fun collectSyncJobState(
    flow: Flow<LightJobState>,
    onActive: () -> Unit,
    onSucceeded: () -> Unit = {},
    onFailed: () -> Unit = {},
    onIdle: () -> Unit = {},
) {
    var sawActiveSync = false
    flow.collect { jobState ->
        when (jobState) {
            is LightJobState.Enqueued, is LightJobState.Running -> {
                sawActiveSync = true
                onActive()
            }
            is LightJobState.Succeeded -> if (sawActiveSync) onSucceeded() else onIdle()
            is LightJobState.Failed -> if (sawActiveSync) onFailed() else onIdle()
            else -> onIdle()
        }
    }
}
