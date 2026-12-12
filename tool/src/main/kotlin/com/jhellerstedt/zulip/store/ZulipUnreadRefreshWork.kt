package com.jhellerstedt.zulip.store

import com.jhellerstedt.zulip.ZulipServices
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import kotlin.time.Duration.Companion.minutes

internal const val UNREAD_REFRESH_JOB_KEY = "zulip-unread-refresh"

/** WorkManager's periodic floor; shorter values are rounded up by [LightWork.enqueuePeriodic]. */
val UNREAD_REFRESH_INTERVAL = 15.minutes

/**
 * Schedule the closed-tool unread snapshot job. Idempotent (WorkManager UPDATE policy).
 * Safe to call from home open and from the job itself after a process restart.
 */
fun ensurePeriodicUnreadRefresh(context: SealedLightContext): Boolean =
    LightWork.enqueuePeriodic(
        lightContext = context,
        jobKey = UNREAD_REFRESH_JOB_KEY,
        repeatInterval = UNREAD_REFRESH_INTERVAL,
    )

suspend fun runUnreadRefreshJob(
    refresh: suspend () -> Unit,
    syncAsterisk: suspend () -> Unit,
): LightJobResult =
    try {
        refresh()
        syncAsterisk()
        LightJobResult.Success(outputFilePath = null, message = null)
    } catch (_: Exception) {
        // Transient network / realm outages — try again on the next period or WorkManager retry.
        LightJobResult.Retry
    }

@LightJob(UNREAD_REFRESH_JOB_KEY)
val zulipUnreadRefreshJob: LightJobHandler = { context, _ ->
    ensurePeriodicUnreadRefresh(context)
    runUnreadRefreshJob(
        refresh = { ZulipServices.refreshCachedUnreadsForAllAccounts(context) },
        syncAsterisk = { ZulipServices.syncToolListAsteriskFromCache(context) },
    )
}
