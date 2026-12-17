package com.jhellerstedt.zulip.store

import com.jhellerstedt.zulip.api.ZulipClient
import com.jhellerstedt.zulip.api.models.RecentPrivateConversation
import com.jhellerstedt.zulip.api.models.RegisterQueueResponse
import com.jhellerstedt.zulip.api.models.ZulipMessage
import com.jhellerstedt.zulip.api.models.ZulipReaction
import com.jhellerstedt.zulip.api.models.ZulipStream
import com.jhellerstedt.zulip.api.models.ZulipTopic
import com.jhellerstedt.zulip.api.models.ZulipUser
import com.jhellerstedt.zulip.api.routes.getMessages
import com.jhellerstedt.zulip.api.routes.getStreamTopics
import com.jhellerstedt.zulip.api.routes.markMessagesRead
import com.jhellerstedt.zulip.api.routes.registerQueue
import com.jhellerstedt.zulip.api.routes.sendMessage
import com.jhellerstedt.zulip.api.routes.uploadFile
import com.jhellerstedt.zulip.data.CachedAccountSnapshot
import com.jhellerstedt.zulip.data.StoredZulipAccount
import com.jhellerstedt.zulip.ui.UploadedAttachmentLink
import com.jhellerstedt.zulip.ui.buildComposeMessageBody
import com.jhellerstedt.zulip.util.ReactionEmoji
import com.jhellerstedt.zulip.util.messageImageUrls
import com.jhellerstedt.zulip.util.presentMessageContent
import com.jhellerstedt.zulip.util.replacingOwnReaction
import com.jhellerstedt.zulip.util.withReactionEvent
import com.jhellerstedt.zulip.util.withoutOwnReactions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

data class PendingUploadAttachment(
    val displayName: String,
    val mimeType: String,
    val file: File,
)

enum class ConnectionState { ONLINE, REFRESHING, OFFLINE }

data class HydrationResult(val hasCachedState: Boolean)

class ZulipStore(
    account: StoredZulipAccount,
    val client: ZulipClient,
) {
    var account: StoredZulipAccount = account
        private set
    var eventRequestTimeoutMillis: Long = 90_000L
        private set
    var queueId: String = ""
        private set
    var lastEventId: Int = -1
        private set

    private val streams = mutableMapOf<Int, ZulipStream>()
    private val users = mutableMapOf<Int, ZulipUser>()
    private val messagesLock = Any()
    private val messagesByNarrow = mutableMapOf<String, MutableList<ZulipMessage>>()

    /** Relative image URLs on a message that just arrived. The UI caches those bytes. */
    var onMessageImages: (List<String>) -> Unit = {}
    private val unreadByNarrow = mutableMapOf<String, Int>()
    private val unreadIdsByNarrow = mutableMapOf<String, MutableSet<Int>>()
    private val unreadLatestByStream = mutableMapOf<Int, Int>()
    private val streamActivity = mutableMapOf<Int, Int>()

    private val _inbox = MutableStateFlow<List<InboxConversation>>(emptyList())
    val inbox: StateFlow<List<InboxConversation>> = _inbox.asStateFlow()

    private val _streamsList = MutableStateFlow<List<ZulipStream>>(emptyList())
    val streamsList: StateFlow<List<ZulipStream>> = _streamsList.asStateFlow()

    private val _unreadCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val unreadCounts: StateFlow<Map<String, Int>> = _unreadCounts.asStateFlow()

    private val _recentDirectMessages = MutableStateFlow<List<DirectMessageConversation>>(emptyList())
    val recentDirectMessages: StateFlow<List<DirectMessageConversation>> = _recentDirectMessages.asStateFlow()

    private val _selectableUsers = MutableStateFlow<List<ZulipUser>>(emptyList())
    val selectableUsersFlow: StateFlow<List<ZulipUser>> = _selectableUsers.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState.REFRESHING)
    private val _messagesRevision = MutableStateFlow(0)
    val messagesRevision: StateFlow<Int> = _messagesRevision.asStateFlow()
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    fun setConnectionState(state: ConnectionState) {
        _connectionState.value = state
    }

    fun applyCachedSnapshot(snapshot: CachedAccountSnapshot) {
        streams.clear()
        snapshot.streams.forEach { stream -> streams[stream.streamId] = stream }
        users.clear()
        snapshot.users.forEach { user -> users[user.userId] = user }
        synchronized(messagesLock) {
            messagesByNarrow.clear()
            snapshot.messagesByNarrow.forEach { (narrow, cachedMessages) ->
                messagesByNarrow[narrow.cacheKey()] = cachedMessages.sortedBy { it.id }.toMutableList()
            }
        }
        unreadByNarrow.clear()
        unreadIdsByNarrow.clear()
        unreadLatestByStream.clear()
        streamActivity.clear()
        snapshot.conversations.forEach { conversation ->
            if (conversation.unreadCount > 0) {
                unreadByNarrow[conversation.narrowKey] = conversation.unreadCount
            }
            rememberStreamActivity(conversation.narrowKey, conversation.lastMessageId)
        }
        // Union DM conversation rows (which mainly cover currently-unread DMs, since
        // toInboxConversations() only emits unread narrows) with DM narrows that only
        // have cached messages, so previously opened but now-read DMs still restore.
        val dmFromConversations = snapshot.conversations.mapNotNull { conversation ->
            val dm = narrowFromCacheKey(conversation.narrowKey) as? Narrow.Dm ?: return@mapNotNull null
            DirectMessageConversation(dm.userIds.sorted(), conversation.lastMessageId)
        }
        val dmFromMessages = snapshot.messagesByNarrow.mapNotNull { (narrow, cachedMessages) ->
            val dm = narrow as? Narrow.Dm ?: return@mapNotNull null
            val maxMessageId = cachedMessages.maxOfOrNull { it.id } ?: return@mapNotNull null
            DirectMessageConversation(dm.userIds.sorted(), maxMessageId)
        }
        _recentDirectMessages.value = (dmFromConversations + dmFromMessages)
            .groupBy { it.userIds }
            .map { (userIds, entries) -> DirectMessageConversation(userIds, entries.maxOf { it.maxMessageId }) }
            .sortedByDescending { it.maxMessageId }
        publishSelectableUsers()
        publishStreams()
        publishUnread()
        rebuildInbox()
    }

    fun applyMessages(narrow: Narrow, messages: List<ZulipMessage>) {
        synchronized(messagesLock) {
            messagesByNarrow[narrow.cacheKey()] = messages.sortedBy { it.id }.toMutableList()
        }
        _messagesRevision.value += 1
        publishStreams()
    }

    fun narrowForEvent(event: com.jhellerstedt.zulip.api.models.ZulipEvent): Narrow? =
        event.message?.let { narrowForMessage(it) }

    /**
     * Computes the [InboxConversation] projection an event would produce, without mutating
     * any state. Callers can use this to persist cache rows before [handleEvent] updates memory.
     *
     * Only real [message][com.jhellerstedt.zulip.api.models.ZulipEvent.type] events count toward
     * unread. Reaction (and other) events must not invent an unread conversation even if a
     * payload happens to include a nested message object.
     */
    fun projectedConversationForEvent(event: com.jhellerstedt.zulip.api.models.ZulipEvent): InboxConversation? {
        if (event.type != "message") return null
        val message = event.messageWithEventFlags() ?: return null
        val narrow = narrowForMessage(message) ?: return null
        val key = narrow.cacheKey()
        val streamNames = streams.mapValues { it.value.name }
        val userNames = users.mapValues { it.value.fullName }
        val currentUnread = unreadByNarrow[key] ?: 0
        val projectedUnread = if (countsTowardUnread(message)) currentUnread + 1 else currentUnread
        return InboxConversation(
            narrow = narrow,
            title = narrow.displayTitle(streamNames, userNames),
            unreadCount = projectedUnread,
        )
    }

    suspend fun register(): Result<Unit> = runCatching {
        _isLoading.value = true
        try {
            val response = registerQueue(client, account.zulipFeatureLevel)
            applyRegisterResponse(response)
        } finally {
            _isLoading.value = false
        }
    }

    fun applyRegisterResponse(response: RegisterQueueResponse) {
        eventRequestTimeoutMillis = response.eventRequestTimeoutMillis()
        queueId = response.queueId
        lastEventId = response.lastEventId
        streams.clear()
        response.subscriptions.forEach { stream ->
            streams[stream.streamId] = stream
        }
        users.clear()
        response.realmUsers.forEach { user ->
            users[user.userId] = user
        }
        syncRecentDirectMessages(response.recentPrivateConversations)
        response.messages.forEach { addMessage(it) }
        // A register response that omits unread_msgs did not fetch that state.
        // Replacing the cache with an empty map would hide every asterisk.
        response.unreadMsgs?.let { rebuildUnreadFromSnapshot(it) }
        response.messages.forEach { message ->
            rememberStreamActivity(message)
        }
        publishSelectableUsers()
        publishStreams()
        publishUnread()
        rebuildInbox()
    }

    /**
     * Newest message id per stream, from a recent-message window that is not itself unread state.
     * [publishStreams] uses this so a read stream still sorts above quieter ones.
     */
    fun recordStreamActivity(messages: List<ZulipMessage>) {
        messages.forEach { rememberStreamActivity(it) }
        publishStreams()
    }

    fun noteStreamActivity(streamId: Int, messageId: Int) {
        if (messageId > (streamActivity[streamId] ?: 0)) {
            streamActivity[streamId] = messageId
            publishStreams()
        }
    }

    fun handleEvent(event: com.jhellerstedt.zulip.api.models.ZulipEvent) {
        if (event.id > lastEventId) {
            lastEventId = event.id
        }
        when (event.type) {
            "message" -> event.messageWithEventFlags()?.let {
                addMessage(it)
                updateRecentDirectMessages(it)
            }
            "subscription" -> {
                when (event.op) {
                    "add" -> event.subscriptions?.forEach { stream ->
                        streams[stream.streamId] = stream
                    }
                    "remove" -> event.subscriptions?.forEach { stream ->
                        streams.remove(stream.streamId)
                        unreadLatestByStream.remove(stream.streamId)
                        streamActivity.remove(stream.streamId)
                    }
                }
                publishStreams()
            }
            "update_message_flags" -> {
                if (event.operation == "add" && event.flag == "read") {
                    event.messages?.forEach { messageId ->
                        markMessageReadLocally(messageId)
                    }
                }
            }
            "realm_user" -> {
                handleRealmUserEvent(event)
            }
            "reaction" -> applyReactionEvent(event)
            "heartbeat" -> Unit
        }
        if (event.type == "message") {
            publishStreams()
        }
        publishUnread()
        rebuildInbox()
    }

    suspend fun loadMessages(narrow: Narrow): Result<List<ZulipMessage>> = runCatching {
        val key = narrow.cacheKey()
        val response = getMessages(client, narrow)
        val sorted = response.messages.sortedBy { it.id }
        synchronized(messagesLock) {
            messagesByNarrow[key] = sorted.toMutableList()
        }
        _messagesRevision.value += 1
        publishStreams()
        sorted
    }

    suspend fun loadTopics(streamId: Int): Result<List<ZulipTopic>> = runCatching {
        getStreamTopics(client, streamId).topics.byLatestActivity().also { topics ->
            noteStreamActivity(streamId, topics.maxOfOrNull { it.maxId } ?: 0)
        }
    }

    suspend fun send(
        narrow: Narrow,
        content: String,
        attachments: List<PendingUploadAttachment> = emptyList(),
    ): Result<Int> = runCatching {
        val finalContent = if (attachments.isEmpty()) {
            content
        } else {
            val uploadedLinks = attachments.map { attachment ->
                require(attachment.file.isFile) { "Selected photo is no longer available" }
                val response = uploadFile(
                    client = client,
                    fileName = attachment.displayName,
                    mimeType = attachment.mimeType,
                    bytes = attachment.file.readBytes(),
                )
                UploadedAttachmentLink(
                    displayName = response.filename.ifBlank { attachment.displayName },
                    url = response.url.ifBlank { response.uri },
                )
            }
            buildComposeMessageBody(content, uploadedLinks)
        }
        val response = sendMessage(client, narrow, finalContent)
        response.id
    }

    suspend fun markNarrowRead(narrow: Narrow) {
        val keys = narrow.unreadPersistenceKeys()
        val unreadIds = keys.flatMap { key ->
            unreadIdsByNarrow[key].orEmpty() +
                synchronized(messagesLock) { messagesByNarrow[key].orEmpty().toList() }
                    .filter { !it.flags.contains("read") }
                    .map { it.id }
        }.distinct()
        // Clear the asterisk before the network round-trip so a slow or hung mark-read
        // request cannot leave the tool-list mark up after the user opened the conversation.
        clearUnreadLocally(narrow)
        if (unreadIds.isNotEmpty()) {
            runCatching { markMessagesRead(client, unreadIds) }
        }
    }

    /** Drops the asterisk for this narrow once its messages are on screen. */
    internal fun clearUnreadLocally(narrow: Narrow) {
        narrow.unreadPersistenceKeys().forEach { key ->
            synchronized(messagesLock) {
                messagesByNarrow[key]?.let { messages ->
                    messages.forEachIndexed { index, message ->
                        if (!message.flags.contains("read")) {
                            messages[index] = message.copy(flags = message.flags + "read")
                        }
                    }
                }
            }
            unreadIdsByNarrow.remove(key)
            unreadByNarrow.remove(key)
        }
        publishUnread()
        rebuildInbox()
    }

    fun getMessagesFor(narrow: Narrow): List<ZulipMessage> = synchronized(messagesLock) {
        messagesByNarrow[narrow.cacheKey()]?.toList().orEmpty()
    }

    fun reactionsFor(messageId: Int): List<ZulipReaction> = synchronized(messagesLock) {
        messagesByNarrow.values.firstNotNullOfOrNull { messages ->
            messages.firstOrNull { it.id == messageId }?.reactions
        }.orEmpty()
    }

    fun replaceOwnReaction(messageId: Int, emoji: ReactionEmoji) {
        val userId = account.userId
        updateReactions(messageId) { it.replacingOwnReaction(userId, emoji) }
    }

    fun removeOwnReactions(messageId: Int) {
        val userId = account.userId
        updateReactions(messageId) { it.withoutOwnReactions(userId) }
    }

    fun restoreReactions(messageId: Int, reactions: List<ZulipReaction>) {
        updateReactions(messageId) { it.copy(reactions = reactions) }
    }

    fun streamName(streamId: Int): String? = streams[streamId]?.name

    fun userName(userId: Int): String? = users[userId]?.fullName

    fun userNames(): Map<Int, String> = users.mapValues { it.value.fullName }

    fun selectableUsers(): List<ZulipUser> = selectableUsersFlow.value

    fun clearError() {
        _error.value = null
    }

    fun setError(message: String) {
        _error.value = message
    }

    fun updateAccountMetadata(account: StoredZulipAccount) {
        this.account = account
        publishSelectableUsers()
    }

    private fun publishSelectableUsers() {
        _selectableUsers.value = users.values
            .filter { it.userId != account.userId && it.isActive }
            .sortedBy { it.fullName.lowercase() }
    }

    private fun handleRealmUserEvent(event: com.jhellerstedt.zulip.api.models.ZulipEvent) {
        val person = event.person?.jsonObject ?: return
        val userId = person["user_id"]?.jsonPrimitive?.intOrNull ?: return
        when (event.op) {
            "add" -> {
                users[userId] = mergeRealmUserEventPerson(
                    existing = users[userId],
                    userId = userId,
                    person = person,
                )
                publishSelectableUsers()
            }
            "update" -> {
                val existing = users[userId]
                if (existing != null || person.containsKey("full_name") || person.containsKey("email") || person.containsKey("is_active")) {
                    users[userId] = mergeRealmUserEventPerson(
                        existing = existing,
                        userId = userId,
                        person = person,
                    )
                    publishSelectableUsers()
                }
            }
            "remove" -> {
                users.remove(userId)
                publishSelectableUsers()
            }
        }
    }

    private fun mergeRealmUserEventPerson(
        existing: ZulipUser?,
        userId: Int,
        person: Map<String, kotlinx.serialization.json.JsonElement>,
    ): ZulipUser = ZulipUser(
        userId = userId,
        fullName = person["full_name"]?.jsonPrimitive?.contentOrNull
            ?: existing?.fullName
            ?: "User $userId",
        email = person["email"]?.jsonPrimitive?.contentOrNull
            ?: existing?.email
            .orEmpty(),
        isActive = person["is_active"]?.jsonPrimitive?.booleanOrNull
            ?: existing?.isActive
            ?: true,
    )

    private fun addMessage(message: ZulipMessage) {
        val narrow = narrowForMessage(message) ?: return
        val key = narrow.cacheKey()
        synchronized(messagesLock) {
            val list = messagesByNarrow.getOrPut(key) { mutableListOf() }
            val existingIndex = list.indexOfFirst { it.id == message.id }
            if (existingIndex >= 0) {
                list[existingIndex] = message
            } else {
                list.add(message)
                list.sortBy { it.id }
            }
        }
        rememberStreamActivity(message)
        if (countsTowardUnread(message)) {
            val ids = unreadIdsByNarrow.getOrPut(key) { mutableSetOf() }
            if (ids.add(message.id)) {
                unreadByNarrow[key] = (unreadByNarrow[key] ?: 0) + 1
            }
        }
        // The screen must get its own list. Publishing the live list lets an instant
        // bot reply mutate it while Compose is still drawing the mention that triggered it.
        _messagesRevision.value += 1
        val images = runCatching { messageImageUrls(message.content) }.getOrDefault(emptyList())
        if (images.isNotEmpty()) onMessageImages(images)
    }

    /**
     * Own sends and already-read messages must not raise asterisks. Zulip may put `"read"`
     * only on the event's [ZulipEvent.flags]; [messageWithEventFlags] merges that in first.
     */
    private fun countsTowardUnread(message: ZulipMessage): Boolean {
        if (message.flags.contains("read")) return false
        val senderId = message.senderId ?: message.sender?.userId
        if (senderId != null && senderId == account.userId) return false
        return true
    }


    private fun applyReactionEvent(event: com.jhellerstedt.zulip.api.models.ZulipEvent) {
        val messageId = event.messageId ?: return
        val userId = event.userId ?: return
        val emojiName = event.emojiName ?: return
        val emojiCode = event.emojiCode ?: return
        val op = event.op ?: return
        updateReactions(messageId) { message ->
            message.withReactionEvent(
                op = op,
                userId = userId,
                emojiName = emojiName,
                emojiCode = emojiCode,
                reactionType = event.reactionType ?: "unicode_emoji",
            )
        }
    }

    private fun updateReactions(messageId: Int, transform: (ZulipMessage) -> ZulipMessage) {
        var changed = false
        synchronized(messagesLock) {
            messagesByNarrow.values.forEach { messages ->
                val index = messages.indexOfFirst { it.id == messageId }
                if (index >= 0) {
                    val updated = transform(messages[index])
                    if (updated != messages[index]) {
                        messages[index] = updated
                        changed = true
                    }
                }
            }
        }
        if (changed) _messagesRevision.value += 1
    }

    private fun markMessageReadLocally(messageId: Int) {
        val keysTouched = linkedSetOf<String>()
        synchronized(messagesLock) {
            messagesByNarrow.forEach { (key, messages) ->
                val index = messages.indexOfFirst { it.id == messageId }
                if (index >= 0) {
                    val message = messages[index]
                    if (!message.flags.contains("read")) {
                        messages[index] = message.copy(flags = message.flags + "read")
                        keysTouched += key
                    }
                }
            }
        }
        // Unread IDs may live under a fallback "general chat" key while the message body
        // was loaded under the empty-topic key — clear the ID from every unread bucket.
        unreadIdsByNarrow.forEach { (key, ids) ->
            if (messageId in ids) keysTouched += key
        }
        keysTouched.forEach { key ->
            unreadIdsByNarrow[key]?.remove(messageId)
            val ids = unreadIdsByNarrow[key]
            val remaining = when {
                ids != null && ids.isEmpty() -> 0
                unreadByNarrow.containsKey(key) -> maxOf(0, (unreadByNarrow[key] ?: 0) - 1)
                else -> 0
            }
            if (remaining == 0) {
                unreadByNarrow.remove(key)
                unreadIdsByNarrow.remove(key)
            } else {
                unreadByNarrow[key] = remaining
            }
        }
    }

    private fun rebuildUnreadFromSnapshot(unreadMsgs: com.jhellerstedt.zulip.api.models.UnreadMsgs?) {
        unreadByNarrow.clear()
        unreadIdsByNarrow.clear()
        unreadLatestByStream.clear()
        unreadMsgs?.streams?.forEach { unreadStream ->
            // Zulip always keys stream unreads by topic; blank / "general chat" / "(no topic)"
            // is general chat, not a whole-stream Channel narrow.
            val topic = normalizeTopicName(unreadStream.topic)
            val narrow = Narrow.Topic(unreadStream.streamId, topic)
            val key = narrow.cacheKey()
            rememberUnread(key, unreadStream.unreadIds)
            val latestUnread = unreadStream.unreadIds.maxOrNull() ?: 0
            if (latestUnread > (unreadLatestByStream[unreadStream.streamId] ?: 0)) {
                unreadLatestByStream[unreadStream.streamId] = latestUnread
            }
            rememberStreamActivity(key, latestUnread)
        }
        unreadMsgs?.pms?.forEach { pm ->
            rememberUnread(Narrow.Dm(listOf(pm.senderId)).cacheKey(), pm.unreadIds)
        }
        unreadMsgs?.huddles?.forEach { huddle ->
            val ids = huddle.userIdsString.split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it != account.userId }
                .distinct()
                .sorted()
            if (ids.isEmpty()) return@forEach
            rememberUnread(Narrow.Dm(ids).cacheKey(), huddle.unreadIds)
        }
    }

    private fun rememberUnread(key: String, messageIds: List<Int>) {
        if (messageIds.isEmpty()) return
        unreadByNarrow[key] = messageIds.size
        unreadIdsByNarrow[key] = messageIds.toMutableSet()
    }

    private fun publishUnread() {
        remapLegacyChannelUnreads()
        remapLegacyGeneralChatFallbackUnreads()
        _unreadCounts.value = unreadByNarrow.filterValues { it > 0 }
    }

    /**
     * Moves leftover whole-stream unread keys onto general chat so the topic list and stream
     * row read the same snapshot without waiting for a home refresh/register.
     */
    private fun remapLegacyChannelUnreads() {
        val legacy = unreadByNarrow.keys.mapNotNull { key ->
            val channel = narrowFromCacheKey(key) as? Narrow.Channel ?: return@mapNotNull null
            key to channel.streamId
        }
        legacy.forEach { (key, streamId) ->
            mergeUnreadOntoGeneralChat(key, streamId)
        }
    }

    /**
     * Servers that omit `empty_topic_name` rewrite unread topic `""` to `"general chat"`.
     * Fold those onto the empty-topic key so the italic general-chat row and mark-read agree.
     */
    private fun remapLegacyGeneralChatFallbackUnreads() {
        val legacy = unreadByNarrow.keys.mapNotNull { key ->
            val topic = narrowFromCacheKey(key) as? Narrow.Topic ?: return@mapNotNull null
            if (!isGeneralChatTopicName(topic.topic) || topic.topic.isEmpty()) return@mapNotNull null
            key to topic.streamId
        }
        legacy.forEach { (key, streamId) ->
            mergeUnreadOntoGeneralChat(key, streamId)
        }
    }

    private fun mergeUnreadOntoGeneralChat(fromKey: String, streamId: Int) {
        val count = unreadByNarrow.remove(fromKey) ?: return
        val ids = unreadIdsByNarrow.remove(fromKey).orEmpty()
        val topicKey = Narrow.Topic(streamId, "").cacheKey()
        if (fromKey == topicKey) {
            unreadByNarrow[topicKey] = count
            if (ids.isNotEmpty()) {
                unreadIdsByNarrow[topicKey] = ids.toMutableSet()
            }
            return
        }
        unreadByNarrow[topicKey] = (unreadByNarrow[topicKey] ?: 0) + count
        if (ids.isNotEmpty()) {
            unreadIdsByNarrow.getOrPut(topicKey) { mutableSetOf() }.addAll(ids)
        }
    }

    private fun rebuildInbox() {
        val streamNames = streams.mapValues { it.value.name }
        val userNames = users.mapValues { it.value.fullName }
        val conversations = mutableListOf<InboxConversation>()

        unreadByNarrow.forEach { (key, count) ->
            if (count <= 0) return@forEach
            val narrow = narrowFromCacheKey(key) ?: return@forEach
            val preview = synchronized(messagesLock) {
                messagesByNarrow[key]?.lastOrNull()?.let { presentMessageContent(it.content) }
            }
            conversations.add(
                InboxConversation(
                    narrow = narrow,
                    title = narrow.displayTitle(streamNames, userNames),
                    unreadCount = count,
                    preview = preview,
                ),
            )
        }

        if (conversations.isEmpty()) {
            streams.values.sortedBy { it.name.lowercase() }.take(10).forEach { stream ->
                conversations.add(
                    InboxConversation(
                        narrow = Narrow.Channel(stream.streamId),
                        title = stream.name,
                        unreadCount = 0,
                        preview = stream.description.ifBlank { null },
                    ),
                )
            }
        }

        _inbox.value = conversations.sortedWith(
            compareByDescending<InboxConversation> { it.unreadCount }
                .thenBy { it.title.lowercase() },
        )
    }

    private fun publishStreams() {
        val latestByStream = mutableMapOf<Int, Int>()
        fun note(streamId: Int, messageId: Int) {
            if (messageId > (latestByStream[streamId] ?: 0)) {
                latestByStream[streamId] = messageId
            }
        }
        streamActivity.forEach { (streamId, messageId) -> note(streamId, messageId) }
        unreadLatestByStream.forEach { (streamId, messageId) -> note(streamId, messageId) }
        synchronized(messagesLock) {
            messagesByNarrow.forEach { (key, messages) ->
                val streamId = when (val narrow = narrowFromCacheKey(key)) {
                    is Narrow.Topic -> narrow.streamId
                    is Narrow.Channel -> narrow.streamId
                    else -> return@forEach
                }
                messages.maxOfOrNull { it.id }?.let { note(streamId, it) }
            }
        }
        _streamsList.value = streams.values.sortedWith(
            compareByDescending<ZulipStream> { latestByStream[it.streamId] ?: 0 }
                .thenBy { it.name.lowercase() },
        )
    }

    private fun rememberStreamActivity(message: ZulipMessage) {
        if (message.type != "stream") return
        val streamId = message.streamId ?: return
        rememberStreamActivity(streamId, message.id)
    }

    private fun rememberStreamActivity(narrowKey: String, messageId: Int) {
        val streamId = when (val narrow = narrowFromCacheKey(narrowKey)) {
            is Narrow.Topic -> narrow.streamId
            is Narrow.Channel -> narrow.streamId
            else -> return
        }
        rememberStreamActivity(streamId, messageId)
    }

    private fun rememberStreamActivity(streamId: Int, messageId: Int) {
        if (messageId > (streamActivity[streamId] ?: 0)) {
            streamActivity[streamId] = messageId
        }
    }

    private fun narrowForMessage(message: ZulipMessage): Narrow? {
        return when (message.type) {
            "stream" -> {
                val streamId = message.streamId ?: return null
                val topic = normalizeTopicName(message.subject.ifBlank { message.topic })
                Narrow.Topic(streamId, topic)
            }
            "private" -> Narrow.Dm(dmOtherUserIds(message))
            else -> null
        }
    }

    private fun syncRecentDirectMessages(conversations: List<RecentPrivateConversation>) {
        _recentDirectMessages.value = conversations
            .map { DirectMessageConversation(it.userIds.sorted(), it.maxMessageId) }
            .sortedByDescending { it.maxMessageId }
    }

    private fun updateRecentDirectMessages(message: ZulipMessage) {
        if (message.type != "private") return
        val userIds = dmOtherUserIds(message).sorted()
        val updated = _recentDirectMessages.value
            .filterNot { it.userIds == userIds }
            .toMutableList()
        updated.add(0, DirectMessageConversation(userIds, message.id))
        _recentDirectMessages.value = updated
    }

    private fun dmOtherUserIds(message: ZulipMessage): List<Int> {
        val idsFromRecipient = runCatching { message.displayRecipient?.jsonArray }
            .getOrNull()
            ?.mapNotNull { recipient ->
                recipient.jsonObject["id"]?.jsonPrimitive?.intOrNull
                    ?: recipient.jsonObject["user_id"]?.jsonPrimitive?.intOrNull
            }
            ?.filter { it != account.userId }
            ?.distinct()
            ?.sorted()
            .orEmpty()
        if (idsFromRecipient.isNotEmpty() || message.senderId == account.userId) {
            return idsFromRecipient
        }
        val senderId = message.senderId ?: message.sender?.userId
        return if (senderId != null && senderId != account.userId) listOf(senderId) else emptyList()
    }

}

data class DirectMessageConversation(
    val userIds: List<Int>,
    val maxMessageId: Int,
)
