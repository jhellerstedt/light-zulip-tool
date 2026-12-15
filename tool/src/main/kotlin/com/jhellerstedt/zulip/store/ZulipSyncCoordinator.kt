package com.jhellerstedt.zulip.store

import com.jhellerstedt.zulip.api.ZulipApiException
import com.jhellerstedt.zulip.api.ZulipGateway
import com.jhellerstedt.zulip.api.models.RegisterQueueResponse
import com.jhellerstedt.zulip.api.models.ZulipEvent
import com.jhellerstedt.zulip.api.models.ZulipMessage
import com.jhellerstedt.zulip.api.models.ZulipTopic
import com.jhellerstedt.zulip.data.StoredZulipAccount
import com.jhellerstedt.zulip.data.ZulipCacheRepository
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Hydrates [ZulipStore] instances from the persistent cache and reconciles them
 * with the Zulip network APIs, keeping Room and in-memory state in sync.
 */
class ZulipSyncCoordinator(
    private val gateway: ZulipGateway,
    private val cache: ZulipCacheRepository,
    private val onFeatureLevelDowngraded: suspend (StoredZulipAccount) -> Unit = {},
) {
    suspend fun hydrate(store: ZulipStore): HydrationResult {
        val snapshot = cache.loadAccount(store.account.id)
        store.applyCachedSnapshot(snapshot)
        val hasCachedState = snapshot.streams.isNotEmpty() ||
            snapshot.users.isNotEmpty() ||
            snapshot.conversations.isNotEmpty() ||
            snapshot.messagesByNarrow.values.any { it.isNotEmpty() }
        return HydrationResult(hasCachedState)
    }

    suspend fun register(store: ZulipStore): Result<Unit> {
        store.setConnectionState(ConnectionState.REFRESHING)
        return try {
            val response = registerWithCompatibilityRetry(store)
            cache.replaceRegisterSnapshot(
                store.account.id,
                response,
                response.toInboxConversations(ownUserId = store.account.userId),
            )
            store.applyRegisterResponse(response)
            try {
                store.recordStreamActivity(gateway.recentMessages(store.client).messages)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The register still succeeded. Stream order uses the messages it already has.
            }
            store.setConnectionState(ConnectionState.ONLINE)
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            store.setConnectionState(ConnectionState.OFFLINE)
            Result.failure(error)
        }
    }

    suspend fun cachedMessages(store: ZulipStore, narrow: Narrow): List<ZulipMessage> =
        cache.messages(store.account.id, narrow)

    suspend fun refreshMessages(store: ZulipStore, narrow: Narrow): Result<List<ZulipMessage>> {
        store.setConnectionState(ConnectionState.REFRESHING)
        return try {
            val response = gateway.messages(store.client, narrow)
            val sorted = response.messages.sortedBy { it.id }
            cache.replaceMessages(store.account.id, narrow, sorted)
            store.applyMessages(narrow, sorted)
            store.setConnectionState(ConnectionState.ONLINE)
            Result.success(sorted)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (error.isTransientTransportFailure()) {
                store.setConnectionState(ConnectionState.OFFLINE)
            }
            Result.failure(error)
        }
    }

    suspend fun cachedTopics(store: ZulipStore, streamId: Int): List<ZulipTopic> =
        cache.topics(store.account.id, streamId)

    /**
     * Each stream's newest topic id is the activity used to sort the stream list.
     * One failed stream is skipped so the rest can still move.
     */
    suspend fun indexStreamActivity(store: ZulipStore) {
        val streamIds = store.streamsList.value.map { it.streamId }
        for (streamId in streamIds) {
            try {
                val topics = gateway.topics(store.client, streamId).topics.byLatestActivity()
                cache.replaceTopics(store.account.id, streamId, topics)
                store.noteStreamActivity(streamId, topics.maxOfOrNull { it.maxId } ?: 0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
        }
    }

    suspend fun refreshTopics(store: ZulipStore, streamId: Int): Result<List<ZulipTopic>> {
        store.setConnectionState(ConnectionState.REFRESHING)
        return try {
            val response = gateway.topics(store.client, streamId)
            val topics = response.topics.byLatestActivity()
            cache.replaceTopics(store.account.id, streamId, topics)
            store.noteStreamActivity(streamId, topics.maxOfOrNull { it.maxId } ?: 0)
            store.setConnectionState(ConnectionState.ONLINE)
            Result.success(topics)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (error.isTransientTransportFailure()) {
                store.setConnectionState(ConnectionState.OFFLINE)
            }
            Result.failure(error)
        }
    }

    suspend fun applyEvent(store: ZulipStore, event: ZulipEvent) {
        val conversation = store.projectedConversationForEvent(event)
        cache.applyEvent(store.account.id, event, conversation)
        store.handleEvent(event)
    }

    private suspend fun registerWithCompatibilityRetry(store: ZulipStore): RegisterQueueResponse {
        return try {
            gateway.register(store.client, store.account.zulipFeatureLevel)
        } catch (error: Exception) {
            if (shouldDowngradeIdleQueueTimeout(error)) {
                val downgraded = store.account.copy(zulipFeatureLevel = 0)
                onFeatureLevelDowngraded(downgraded)
                store.updateAccountMetadata(downgraded)
                gateway.register(store.client, store.account.zulipFeatureLevel)
            } else {
                throw error
            }
        }
    }

    private fun RegisterQueueResponse.toInboxConversations(ownUserId: Int): List<InboxConversation> {
        val streamNames = subscriptions.associate { it.streamId to it.name }
        val userNames = realmUsers.associate { it.userId to it.fullName }
        val conversations = mutableListOf<InboxConversation>()
        unreadMsgs?.streams?.forEach { unreadStream ->
            if (unreadStream.unreadIds.isEmpty()) return@forEach
            // Blank / "general chat" / "(no topic)" is general chat, not Channel.
            val topic = normalizeTopicName(unreadStream.topic)
            val narrow = Narrow.Topic(unreadStream.streamId, topic)
            conversations += InboxConversation(
                narrow = narrow,
                title = narrow.displayTitle(streamNames, userNames),
                unreadCount = unreadStream.unreadIds.size,
            )
        }
        unreadMsgs?.pms?.forEach { pm ->
            if (pm.unreadIds.isEmpty()) return@forEach
            val narrow = Narrow.Dm(listOf(pm.senderId))
            conversations += InboxConversation(
                narrow = narrow,
                title = narrow.displayTitle(streamNames, userNames),
                unreadCount = pm.unreadIds.size,
            )
        }
        unreadMsgs?.huddles?.forEach { huddle ->
            if (huddle.unreadIds.isEmpty()) return@forEach
            val ids = huddle.userIdsString.split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it != ownUserId }
                .distinct()
                .sorted()
            if (ids.isEmpty()) return@forEach
            val narrow = Narrow.Dm(ids)
            conversations += InboxConversation(
                narrow = narrow,
                title = narrow.displayTitle(streamNames, userNames),
                unreadCount = huddle.unreadIds.size,
            )
        }
        return conversations
    }

    private fun Throwable.isTransientTransportFailure(): Boolean =
        this is ZulipApiException.Network || this is IOException
}
