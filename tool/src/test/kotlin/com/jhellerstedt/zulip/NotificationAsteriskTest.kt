package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.api.models.ZulipTopic
import com.jhellerstedt.zulip.store.byLatestActivity
import com.jhellerstedt.zulip.ui.unreadLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotificationAsteriskTest {
    @Test
    fun openRealmLiveEmptyIgnoresThatRealmsStaleCache() {
        assertFalse(
            toolListHasUnread(
                hasActiveStore = true,
                liveUnread = false,
                activeAccountId = 1L,
                cachedUnreadAccountIds = setOf(1L),
            ),
        )
    }

    @Test
    fun otherRealmCacheStillKeepsTheToolMark() {
        assertTrue(
            toolListHasUnread(
                hasActiveStore = true,
                liveUnread = false,
                activeAccountId = 1L,
                cachedUnreadAccountIds = setOf(2L),
            ),
        )
    }

    @Test
    fun closedToolUsesEveryCachedRealm() {
        assertTrue(
            toolListHasUnread(
                hasActiveStore = false,
                liveUnread = false,
                activeAccountId = null,
                cachedUnreadAccountIds = setOf(1L),
            ),
        )
        assertFalse(
            toolListHasUnread(
                hasActiveStore = false,
                liveUnread = false,
                activeAccountId = null,
                cachedUnreadAccountIds = emptySet(),
            ),
        )
    }

    @Test
    fun asteriskPostsOnlyWhenEnabledUnreadAndAllowed() {
        assertEquals(
            NotificationAsteriskAction.Post,
            notificationAsteriskAction(
                enabled = true,
                anyRealmHasUnread = true,
                permissionGranted = true,
            ),
        )
        assertEquals(
            NotificationAsteriskAction.Clear,
            notificationAsteriskAction(
                enabled = false,
                anyRealmHasUnread = true,
                permissionGranted = true,
            ),
        )
        assertEquals(
            NotificationAsteriskAction.Clear,
            notificationAsteriskAction(
                enabled = true,
                anyRealmHasUnread = false,
                permissionGranted = true,
            ),
        )
        assertEquals(
            NotificationAsteriskAction.Clear,
            notificationAsteriskAction(
                enabled = true,
                anyRealmHasUnread = true,
                permissionGranted = false,
            ),
        )
    }

    @Test
    fun notificationCommandPostsOnceAndAlwaysCancelsWhenClear() {
        assertEquals(
            NotificationAsteriskCommand.Post,
            notificationAsteriskCommand(previous = null, next = NotificationAsteriskAction.Post),
        )
        assertEquals(
            NotificationAsteriskCommand.None,
            notificationAsteriskCommand(
                previous = NotificationAsteriskAction.Post,
                next = NotificationAsteriskAction.Post,
            ),
        )
        assertEquals(
            NotificationAsteriskCommand.Cancel,
            notificationAsteriskCommand(
                previous = NotificationAsteriskAction.Post,
                next = NotificationAsteriskAction.Clear,
            ),
        )
        assertEquals(
            NotificationAsteriskCommand.Cancel,
            notificationAsteriskCommand(
                previous = NotificationAsteriskAction.Clear,
                next = NotificationAsteriskAction.Clear,
            ),
        )
        assertEquals(
            NotificationAsteriskCommand.Post,
            notificationAsteriskCommand(
                previous = NotificationAsteriskAction.Clear,
                next = NotificationAsteriskAction.Post,
            ),
        )
    }

    @Test
    fun blockedNotificationPermissionDoesNotOpenThePrompt() {
        assertTrue(launchNotificationPermissionPrompt(NotificationPermission.Denied))
        assertFalse(launchNotificationPermissionPrompt(NotificationPermission.Granted))
        assertFalse(launchNotificationPermissionPrompt(NotificationPermission.Unavailable))
    }

    @Test
    fun unreadLabelPrefixesOnlyMarkedRows() {
        assertEquals("* general", unreadLabel("general", unread = true))
        assertEquals("general", unreadLabel("general", unread = false))
    }

    @Test
    fun topicsSortByNewestMessageThenName() {
        val sorted = listOf(
            ZulipTopic("zeta", 1),
            ZulipTopic("alpha", 1),
            ZulipTopic("new", 5),
        ).byLatestActivity()

        assertEquals(listOf("new", "alpha", "zeta"), sorted.map { it.name })
    }
}
