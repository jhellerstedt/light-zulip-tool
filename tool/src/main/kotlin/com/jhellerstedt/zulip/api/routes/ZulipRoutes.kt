package com.jhellerstedt.zulip.api.routes

import com.jhellerstedt.zulip.api.ZulipClient
import com.jhellerstedt.zulip.api.models.FetchApiKeyResponse
import com.jhellerstedt.zulip.api.models.GetEventsResponse
import com.jhellerstedt.zulip.api.models.GetMessagesResponse
import com.jhellerstedt.zulip.api.models.RegisterQueueResponse
import com.jhellerstedt.zulip.api.models.SendMessageResponse
import com.jhellerstedt.zulip.api.models.ServerSettingsResponse
import com.jhellerstedt.zulip.api.models.StreamTopicsResponse
import com.jhellerstedt.zulip.api.models.UploadFileResponse
import com.jhellerstedt.zulip.store.Narrow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }
private const val IDLE_QUEUE_TIMEOUT_FEATURE_LEVEL = 481

suspend fun fetchServerSettings(client: ZulipClient): ServerSettingsResponse {
    val body = client.get("server_settings", authenticated = false)
    return json.decodeFromString(body)
}

suspend fun fetchApiKey(
    client: ZulipClient,
    username: String,
    password: String,
): FetchApiKeyResponse {
    val body = client.post(
        "fetch_api_key",
        formParams = mapOf(
            "username" to username,
            "password" to password,
        ),
        authenticated = false,
    )
    return json.decodeFromString(body)
}

suspend fun registerQueue(
    client: ZulipClient,
    zulipFeatureLevel: Int,
): RegisterQueueResponse {
    val body = client.post(
        "register",
        formParams = buildRegisterQueueFormParams(zulipFeatureLevel),
    )
    return json.decodeFromString(body)
}

fun buildRegisterQueueFormParams(zulipFeatureLevel: Int): Map<String, String> {
    val params = mutableMapOf(
        "event_types" to json.encodeToString(
            listOf("message", "subscription", "update_message_flags", "realm_user", "reaction"),
        ),
        "fetch_event_types" to json.encodeToString(
            listOf(
                "message",
                // Zulip includes unread_msgs only when both message and
                // update_message_flags are requested.
                "update_message_flags",
                "subscription",
                "realm",
                "realm_user",
                "recent_private_conversations",
            ),
        ),
        "apply_markdown" to "false",
        "slim_presence" to "true",
        "client_gravatar" to "true",
        "include_subscribers" to "false",
        "pushable" to "false",
        // Without empty_topic_name, unread_msgs / message subjects rename "" to
        // "general chat", which desyncs from topics fetched with allow_empty_topic_name.
        "client_capabilities" to json.encodeToString(
            mapOf(
                "notification_settings_null" to true,
                "bulk_message_deletion" to true,
                "empty_topic_name" to true,
            ),
        ),
    )
    if (zulipFeatureLevel >= IDLE_QUEUE_TIMEOUT_FEATURE_LEVEL) {
        params["idle_queue_timeout"] = "mobile"
    }
    return params
}

suspend fun getEvents(
    client: ZulipClient,
    queueId: String,
    lastEventId: Int,
    eventRequestTimeoutMillis: Long,
    dontBlock: Boolean = false,
): GetEventsResponse {
    val params = mutableMapOf(
        "queue_id" to queueId,
        "last_event_id" to lastEventId.toString(),
    )
    if (dontBlock) {
        params["dont_block"] = "true"
    }
    val body = client.get(
        "events",
        params,
        socketTimeoutMillis = eventRequestTimeoutMillis,
    )
    return json.decodeFromString(body)
}

suspend fun getStreamTopics(
    client: ZulipClient,
    streamId: Int,
): StreamTopicsResponse {
    val body = client.get(
        "users/me/$streamId/topics",
        params = mapOf("allow_empty_topic_name" to "true"),
    )
    return json.decodeFromString(body)
}

suspend fun getRecentMessages(
    client: ZulipClient,
    numBefore: Int = 200,
): GetMessagesResponse {
    val body = client.get(
        "messages",
        params = mapOf(
            "anchor" to "newest",
            "num_before" to numBefore.toString(),
            "num_after" to "0",
            "narrow" to "[]",
        ),
    )
    return json.decodeFromString(body)
}

suspend fun getMessages(
    client: ZulipClient,
    narrow: Narrow,
    numBefore: Int = 25,
    anchor: String = "newest",
): GetMessagesResponse {
    val body = client.get(
        "messages",
        params = mapOf(
            "anchor" to anchor,
            "num_before" to numBefore.toString(),
            "num_after" to "0",
            "narrow" to narrow.toJson(),
            // Keep empty-topic subjects as "" so they match Narrow.Topic(streamId, "").
            "allow_empty_topic_name" to "true",
        ),
    )
    return json.decodeFromString(body)
}

internal fun messageFormParams(narrow: Narrow, content: String): Map<String, String> {
    // API clients do not get "sent by me ⇒ read" by default; ask the server to mark
    // the sender's copy read so the echo event / unread_msgs never treat it as new mail.
    val readBySender = "read_by_sender" to "true"
    return when (narrow) {
        is Narrow.Topic -> mapOf(
            "type" to "stream",
            "to" to narrow.streamId.toString(),
            "topic" to narrow.topic,
            "content" to content,
            readBySender,
        )
        is Narrow.Channel -> mapOf(
            "type" to "stream",
            "to" to narrow.streamId.toString(),
            "topic" to "general",
            "content" to content,
            readBySender,
        )
        is Narrow.Dm -> mapOf(
            "type" to "direct",
            "to" to json.encodeToString(narrow.userIds),
            "content" to content,
            readBySender,
        )
    }
}

suspend fun sendMessage(
    client: ZulipClient,
    narrow: Narrow,
    content: String,
): SendMessageResponse {
    val body = client.post("messages", formParams = messageFormParams(narrow, content))
    return json.decodeFromString(body)
}

suspend fun uploadFile(
    client: ZulipClient,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
): UploadFileResponse {
    val body = client.postMultipart(
        path = "user_uploads",
        fileFieldName = "filename",
        fileName = fileName,
        mimeType = mimeType,
        bytes = bytes,
    )
    return json.decodeFromString(body)
}

suspend fun addMessageReaction(
    client: ZulipClient,
    messageId: Int,
    emojiName: String,
    emojiCode: String,
) {
    client.post(
        "messages/$messageId/reactions",
        formParams = mapOf(
            "emoji_name" to emojiName,
            "emoji_code" to emojiCode,
            "reaction_type" to "unicode_emoji",
        ),
    )
}

suspend fun removeMessageReaction(
    client: ZulipClient,
    messageId: Int,
    emojiName: String,
    emojiCode: String,
    reactionType: String,
) {
    client.delete(
        "messages/$messageId/reactions",
        params = mapOf(
            "emoji_name" to emojiName,
            "emoji_code" to emojiCode,
            "reaction_type" to reactionType.ifBlank { "unicode_emoji" },
        ),
    )
}

suspend fun markMessagesRead(
    client: ZulipClient,
    messageIds: List<Int>,
) {
    if (messageIds.isEmpty()) return
    client.post(
        "messages/flags",
        formParams = mapOf(
            "messages" to json.encodeToString(messageIds),
            "op" to "add",
            "flag" to "read",
        ),
    )
}
