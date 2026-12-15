package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.store.UNREAD_REFRESH_INTERVAL
import com.jhellerstedt.zulip.store.UNREAD_REFRESH_JOB_KEY
import com.jhellerstedt.zulip.store.runUnreadRefreshJob
import com.thelightphone.sdk.LightJobResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class ZulipUnreadRefreshWorkTest {
    @Test
    fun periodicIntervalIsWorkManagerMinimum() {
        assertEquals(15.minutes, UNREAD_REFRESH_INTERVAL)
        assertEquals("zulip-unread-refresh", UNREAD_REFRESH_JOB_KEY)
    }

    @Test
    fun handlerRefreshesThenSyncsAsterisk() = runTest {
        val calls = mutableListOf<String>()
        val result = runUnreadRefreshJob(
            refresh = { calls += "refresh" },
            syncAsterisk = { calls += "asterisk" },
        )

        assertIs<LightJobResult.Success>(result)
        assertEquals(listOf("refresh", "asterisk"), calls)
    }

    @Test
    fun refreshOrderKeepsRealmSnapshotBeforeToolMark() {
        // Realm rows read Room / live via accountRefreshTrigger after refresh();
        // the tool-list mark must not run first or it can post while realms stay blank.
        val calls = mutableListOf<String>()
        runTest {
            runUnreadRefreshJob(
                refresh = { calls += "refresh" },
                syncAsterisk = { calls += "asterisk" },
            )
        }
        assertEquals("refresh", calls.first())
    }

    @Test
    fun handlerRetriesWhenRefreshFails() = runTest {
        val result = runUnreadRefreshJob(
            refresh = { error("network down") },
            syncAsterisk = { error("should not run") },
        )

        assertIs<LightJobResult.Retry>(result)
    }

    @Test
    fun stillUnreadDoesNotRepostTone() {
        val first = notificationAsteriskCommand(null, NotificationAsteriskAction.Post)
        val second = notificationAsteriskCommand(
            NotificationAsteriskAction.Post,
            NotificationAsteriskAction.Post,
        )
        val clear = notificationAsteriskCommand(
            NotificationAsteriskAction.Post,
            NotificationAsteriskAction.Clear,
        )

        assertEquals(NotificationAsteriskCommand.Post, first)
        assertEquals(NotificationAsteriskCommand.None, second)
        assertEquals(NotificationAsteriskCommand.Cancel, clear)
        assertTrue(UNREAD_REFRESH_INTERVAL.inWholeMinutes >= 15)
    }
}
