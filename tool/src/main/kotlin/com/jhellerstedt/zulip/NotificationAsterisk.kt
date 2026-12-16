package com.jhellerstedt.zulip

enum class NotificationAsteriskAction { Post, Clear }

enum class NotificationAsteriskCommand { Post, Cancel, None }

enum class NotificationPermission { Granted, Denied, Unavailable }

/**
 * LightOS shows a dead-end "Not allowed" screen when a tool asks for a permission
 * the phone will not grant. Only a real denial is worth opening that prompt.
 */
fun launchNotificationPermissionPrompt(permission: NotificationPermission): Boolean =
    permission == NotificationPermission.Denied

/**
 * LightOS draws an asterisk beside the tool while a notification is posted.
 * The mark is cleared by cancelling that notification.
 */
fun notificationAsteriskAction(
    enabled: Boolean,
    anyRealmHasUnread: Boolean,
    permissionGranted: Boolean,
): NotificationAsteriskAction =
    if (enabled && anyRealmHasUnread && permissionGranted) {
        NotificationAsteriskAction.Post
    } else {
        NotificationAsteriskAction.Clear
    }

/**
 * LightOS plays a tone each time [com.thelightphone.sdk.LightNotifications.post] runs.
 * Only post when the tool-wide unread mark newly appears. Always cancel when there is no
 * unread so a stale notification cannot leave the tool-list asterisk up. Periodic background
 * refresh must use this so a still-unread realm does not re-tone every 15 minutes.
 */
fun notificationAsteriskCommand(
    previous: NotificationAsteriskAction?,
    next: NotificationAsteriskAction,
): NotificationAsteriskCommand =
    when (next) {
        NotificationAsteriskAction.Post ->
            if (previous == NotificationAsteriskAction.Post) {
                NotificationAsteriskCommand.None
            } else {
                NotificationAsteriskCommand.Post
            }
        NotificationAsteriskAction.Clear -> NotificationAsteriskCommand.Cancel
    }

/**
 * Tool-menu asterisk while a realm is open follows **live** unreads for that realm.
 * Room is only consulted for other realms, and for every realm when no live store
 * exists (tool closed / periodic job). Counting the open realm's Room snapshot
 * keeps the menu mark up after the last read, because live clears before Room does.
 */
fun toolListHasUnread(
    hasActiveStore: Boolean,
    liveUnread: Boolean,
    activeAccountId: Long?,
    cachedUnreadAccountIds: Set<Long>,
): Boolean {
    if (!hasActiveStore) return cachedUnreadAccountIds.isNotEmpty()
    if (liveUnread) return true
    return cachedUnreadAccountIds.any { it != activeAccountId }
}
