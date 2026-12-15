package com.jhellerstedt.zulip.ui

import com.jhellerstedt.zulip.store.hasDirectUnread
import com.jhellerstedt.zulip.store.hasStreamUnread

/**
 * A realm row shows an asterisk when that realm still has unread mail.
 *
 * The open realm prefers live [ZulipStore.unreadCounts] (same source as Streams/DMs).
 * The periodic closed-tool job may refresh Room while the live store is paused or
 * absent, so the open realm also accepts a cached unread hit — otherwise the tool-list
 * mark can post from Room while every realm row stays blank.
 */
fun realmHasUnread(
    accountId: Long,
    activeAccountId: Long?,
    activeUnreadCounts: Map<String, Int>,
    cachedUnreadAccountIds: Set<Long>,
): Boolean {
    val cached = accountId in cachedUnreadAccountIds
    if (accountId != activeAccountId) return cached
    val live = activeUnreadCounts.hasStreamUnread() || activeUnreadCounts.hasDirectUnread()
    return live || cached
}
