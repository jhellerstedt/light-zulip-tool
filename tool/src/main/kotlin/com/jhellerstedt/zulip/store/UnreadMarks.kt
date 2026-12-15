package com.jhellerstedt.zulip.store

fun Map<String, Int>.hasStreamUnread(): Boolean =
    any { (key, count) ->
        count > 0 && when (narrowFromCacheKey(key)) {
            is Narrow.Channel, is Narrow.Topic -> true
            else -> false
        }
    }

fun Map<String, Int>.hasDirectUnread(): Boolean =
    any { (key, count) -> count > 0 && key.startsWith("dm:") }

fun Map<String, Int>.unreadStreamIds(): Set<Int> =
    mapNotNull { (key, count) ->
        if (count <= 0) return@mapNotNull null
        when (val narrow = narrowFromCacheKey(key)) {
            is Narrow.Topic -> narrow.streamId
            is Narrow.Channel -> narrow.streamId
            else -> null
        }
    }.toSet()

fun Map<String, Int>.unreadTopicNames(streamId: Int): Set<String> =
    mapNotNull { (key, count) ->
        if (count <= 0) return@mapNotNull null
        when (val narrow = narrowFromCacheKey(key)) {
            is Narrow.Topic -> if (narrow.streamId == streamId) {
                normalizeTopicName(narrow.topic)
            } else {
                null
            }
            // Legacy blank-topic unreads were stored as Channel; treat as general chat.
            is Narrow.Channel -> if (narrow.streamId == streamId) "" else null
            else -> null
        }
    }.toSet()

/** True when [topicName] should show a topic-list asterisk for [unreadTopicNames]. */
fun topicNameHasUnread(topicName: String, unreadTopicNames: Set<String>): Boolean {
    val normalized = normalizeTopicName(topicName)
    return if (normalized.isEmpty()) {
        unreadTopicNames.any { normalizeTopicName(it).isEmpty() }
    } else {
        topicName in unreadTopicNames || normalized in unreadTopicNames
    }
}
