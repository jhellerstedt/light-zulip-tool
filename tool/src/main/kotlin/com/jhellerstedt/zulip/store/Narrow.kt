package com.jhellerstedt.zulip.store

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val json = Json { ignoreUnknownKeys = true }

/**
 * Whole-stream narrows use `stream:{id}:`. General chat is the empty topic, so it
 * needs a different key. The marker stays outside the topic text so a real topic
 * cannot collide with it, and it is plain text so SQLite does not truncate it.
 */
private const val EMPTY_TOPIC_CACHE_PREFIX = "stream-empty-topic:"

/**
 * Zulip's API fallback when a client does not advertise [empty_topic_name][com.jhellerstedt.zulip.api.routes.buildRegisterQueueFormParams]
 * support. Unread snapshots and message subjects may use this instead of `""`.
 */
const val EMPTY_TOPIC_FALLBACK_NAME = "general chat"

/**
 * Maps Zulip empty-topic aliases onto the canonical empty string used for general chat.
 * Blank/whitespace, the API fallback `"general chat"`, and legacy `"(no topic)"` all count.
 */
fun normalizeTopicName(topic: String): String {
    val trimmed = topic.trim()
    return when {
        trimmed.isEmpty() -> ""
        trimmed.equals(EMPTY_TOPIC_FALLBACK_NAME, ignoreCase = true) -> ""
        trimmed.equals("(no topic)", ignoreCase = true) -> ""
        else -> topic
    }
}

fun isGeneralChatTopicName(topic: String): Boolean = normalizeTopicName(topic).isEmpty()

sealed class Narrow {
    abstract fun toJson(): String
    abstract fun displayTitle(streams: Map<Int, String>, users: Map<Int, String>): String

    data class Topic(
        val streamId: Int,
        val topic: String,
    ) : Narrow() {
        override fun toJson(): String = json.encodeToString(
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("operator", "stream")
                        put("operand", streamId)
                    },
                )
                add(
                    buildJsonObject {
                        put("operator", "topic")
                        put("operand", topic)
                    },
                )
            },
        )

        override fun displayTitle(streams: Map<Int, String>, users: Map<Int, String>): String {
            val streamName = streams[streamId] ?: "stream $streamId"
            return "$streamName > $topic"
        }
    }

    data class Channel(
        val streamId: Int,
    ) : Narrow() {
        override fun toJson(): String = json.encodeToString(
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("operator", "stream")
                        put("operand", streamId)
                    },
                )
            },
        )

        override fun displayTitle(streams: Map<Int, String>, users: Map<Int, String>): String =
            streams[streamId] ?: "stream $streamId"
    }

    data class Dm(
        val userIds: List<Int>,
    ) : Narrow() {
        override fun toJson(): String = json.encodeToString(
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("operator", "dm")
                        put("operand", buildJsonArray {
                            userIds.forEach { add(JsonPrimitive(it)) }
                        })
                    },
                )
            },
        )

        override fun displayTitle(streams: Map<Int, String>, users: Map<Int, String>): String =
            userIds.joinToString(", ") { userId -> users[userId] ?: "User $userId" }
    }
}

fun Narrow.normalized(): Narrow = when (this) {
    is Narrow.Topic -> Narrow.Topic(streamId, normalizeTopicName(topic))
    is Narrow.Channel -> this
    is Narrow.Dm -> Narrow.Dm(userIds.distinct().sorted())
}

/**
 * Cache keys that may hold unread for this narrow. General chat is stored under the
 * empty-topic key; older builds / servers without `empty_topic_name` also wrote
 * whole-stream Channel keys or the literal `"general chat"` topic key (before
 * [normalizeTopicName] folded that name into the empty-topic key).
 */
fun Narrow.unreadPersistenceKeys(): Set<String> = when (val narrow = normalized()) {
    is Narrow.Topic if narrow.topic.isEmpty() -> setOf(
        narrow.cacheKey(),
        Narrow.Channel(narrow.streamId).cacheKey(),
        legacyGeneralChatFallbackKey(narrow.streamId),
    )
    is Narrow.Channel -> setOf(
        narrow.cacheKey(),
        Narrow.Topic(narrow.streamId, "").cacheKey(),
        legacyGeneralChatFallbackKey(narrow.streamId),
    )
    else -> setOf(narrow.cacheKey())
}

/** Pre-normalization Room/live key for Zulip's `"general chat"` empty-topic rewrite. */
internal fun legacyGeneralChatFallbackKey(streamId: Int): String =
    "stream:$streamId:$EMPTY_TOPIC_FALLBACK_NAME"

fun Narrow.cacheKey(): String = when (val narrow = normalized()) {
    is Narrow.Topic -> if (narrow.topic.isEmpty()) {
        "$EMPTY_TOPIC_CACHE_PREFIX${narrow.streamId}"
    } else {
        "stream:${narrow.streamId}:${narrow.topic}"
    }
    is Narrow.Channel -> "stream:${narrow.streamId}:"
    is Narrow.Dm -> "dm:${narrow.userIds.joinToString(",")}"
}

fun narrowFromCacheKey(value: String): Narrow? = when {
    value.startsWith(EMPTY_TOPIC_CACHE_PREFIX) -> {
        val streamId = value.removePrefix(EMPTY_TOPIC_CACHE_PREFIX).toIntOrNull() ?: return null
        Narrow.Topic(streamId, "")
    }
    value.startsWith("stream:") -> {
        val parts = value.removePrefix("stream:").split(":", limit = 2)
        val streamId = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val topic = parts.getOrNull(1).orEmpty()
        if (topic.isEmpty()) Narrow.Channel(streamId) else Narrow.Topic(streamId, topic)
    }
    value.startsWith("dm:") -> {
        val ids = value.removePrefix("dm:").split(",").mapNotNull(String::toIntOrNull).distinct().sorted()
        ids.takeIf { it.isNotEmpty() }?.let(Narrow::Dm)
    }
    else -> null
}

data class InboxConversation(
    val narrow: Narrow,
    val title: String,
    val unreadCount: Int,
    val preview: String? = null,
)
