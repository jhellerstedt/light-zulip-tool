package com.jhellerstedt.zulip.store

import com.jhellerstedt.zulip.api.models.ZulipEvent
import com.jhellerstedt.zulip.api.models.ZulipMessage

/**
 * Zulip puts per-user message flags on the [message][ZulipEvent.type] event object,
 * not inside the nested [ZulipMessage]. Merge them before unread / persist decisions.
 */
internal fun ZulipEvent.messageWithEventFlags(): ZulipMessage? {
    val message = message ?: return null
    if (flags.isEmpty()) return message
    val merged = (message.flags + flags).distinct()
    return if (merged == message.flags) message else message.copy(flags = merged)
}
