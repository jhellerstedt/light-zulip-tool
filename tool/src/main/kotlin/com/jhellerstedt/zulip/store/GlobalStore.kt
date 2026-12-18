package com.jhellerstedt.zulip.store

import com.jhellerstedt.zulip.api.DefaultZulipGateway
import com.jhellerstedt.zulip.api.ZulipApiException
import com.jhellerstedt.zulip.api.ZulipClient
import com.jhellerstedt.zulip.api.ZulipGateway
import com.jhellerstedt.zulip.api.routes.addMessageReaction
import com.jhellerstedt.zulip.api.routes.removeMessageReaction
import com.jhellerstedt.zulip.data.OutboxSummary
import com.jhellerstedt.zulip.data.StoredZulipAccount
import com.jhellerstedt.zulip.data.ZulipAccountStore
import com.jhellerstedt.zulip.data.ZulipCacheRepository
import com.jhellerstedt.zulip.data.ZulipOutboxRepository
import com.jhellerstedt.zulip.util.ReactionEmoji
import com.jhellerstedt.zulip.util.matches
import com.jhellerstedt.zulip.util.reactorId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

fun shouldDowngradeIdleQueueTimeout(error: Throwable): Boolean {
    val apiError = error as? ZulipApiException.ApiError ?: return false
    return apiError.message?.contains("idle_queue_timeout", ignoreCase = true) == true &&
        apiError.message?.contains("not valid JSON", ignoreCase = true) == true
}

fun shouldReregisterEventQueue(error: Throwable): Boolean {
    val apiError = error as? ZulipApiException.ApiError ?: return false
    if (apiError.code.equals("BAD_EVENT_QUEUE_ID", ignoreCase = true)) return true
    val message = apiError.message ?: return false
    return message.contains("Bad event queue ID", ignoreCase = true) ||
        message.contains("was not in this queue", ignoreCase = true)
}

internal enum class EventPollFailure {
    QueueLost,
    Transient,
    Stopped,
}

internal fun classifyEventPollFailure(error: Throwable): EventPollFailure {
    if (shouldReregisterEventQueue(error)) return EventPollFailure.QueueLost
    if (error is ZulipApiException.Network || error is IOException) return EventPollFailure.Transient
    val apiError = error as? ZulipApiException.ApiError ?: return EventPollFailure.Transient
    if (apiError.statusCode == 408 || apiError.statusCode == 429 || apiError.statusCode >= 500) {
        return EventPollFailure.Transient
    }
    return EventPollFailure.Stopped
}

internal const val EVENT_SYNC_REREGISTER_AFTER_PAUSE_MILLIS = 10 * 60 * 1000L

private suspend fun ignoreExistingReaction(block: suspend () -> Unit) {
    try {
        block()
    } catch (error: ZulipApiException.ApiError) {
        val code = error.code?.uppercase()
        if (code == "REACTION_ALREADY_EXISTS" || code == "REACTION_DOES_NOT_EXIST") return
        throw error
    }
}

class GlobalStore(
    private val accountRepository: ZulipAccountStore,
    private val cacheRepository: ZulipCacheRepository,
    private val gateway: ZulipGateway = DefaultZulipGateway(),
    private val coordinator: ZulipSyncCoordinator = ZulipSyncCoordinator(
        gateway = gateway,
        cache = cacheRepository,
        onFeatureLevelDowngraded = { downgraded ->
            withContext(Dispatchers.IO) {
                accountRepository.updateAccountMetadata(
                    id = downgraded.id,
                    realmName = downgraded.realmName,
                    zulipFeatureLevel = downgraded.zulipFeatureLevel,
                )
            }
        },
    ),
    private val outboxRepository: ZulipOutboxRepository? = null,
    private val outboxScheduler: OutboxScheduler? = null,
    private val deliverOutbox: (suspend (Long) -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val onToolUnreadMayHaveChanged: () -> Unit = {},
    private val prefetchImages: (ZulipClient, List<String>) -> Unit = { _, _ -> },
) {
    private val poller = EventPoller(scope, gateway, coordinator)
    private val switchMutex = Mutex()
    private var eventSyncPaused = false
    private var eventSyncPausedAtMillis: Long? = null
    private var resumeReregisterJob: Job? = null

    private val stores = mutableMapOf<Long, ZulipStore>()
    private val clients = mutableMapOf<Long, ZulipClient>()

    private val _activeAccount = MutableStateFlow<StoredZulipAccount?>(null)
    val activeAccount: StateFlow<StoredZulipAccount?> = _activeAccount.asStateFlow()

    private val _activeStore = MutableStateFlow<ZulipStore?>(null)
    val activeStore: StateFlow<ZulipStore?> = _activeStore.asStateFlow()

    // Incremented each time background account refresh completes, allowing ViewModels to react
    private val _accountRefreshTrigger = MutableStateFlow(0)
    val accountRefreshTrigger: StateFlow<Int> = _accountRefreshTrigger.asStateFlow()

    var selectedNarrow: Narrow? = null

    suspend fun loadMessages(narrow: Narrow): List<com.jhellerstedt.zulip.api.models.ZulipMessage> {
        val store = requireNotNull(activeStore.value) { "No active account" }
        return coordinator.cachedMessages(store, narrow)
    }

    suspend fun refreshMessages(narrow: Narrow): Result<List<com.jhellerstedt.zulip.api.models.ZulipMessage>> {
        val store = requireNotNull(activeStore.value) { "No active account" }
        return coordinator.refreshMessages(store, narrow)
    }

    suspend fun loadTopics(streamId: Int): List<com.jhellerstedt.zulip.api.models.ZulipTopic> {
        val store = requireNotNull(activeStore.value) { "No active account" }
        return coordinator.cachedTopics(store, streamId)
    }

    suspend fun refreshTopics(streamId: Int): Result<List<com.jhellerstedt.zulip.api.models.ZulipTopic>> {
        val store = requireNotNull(activeStore.value) { "No active account" }
        return coordinator.refreshTopics(store, streamId)
    }

    suspend fun setReaction(messageId: Int, emoji: ReactionEmoji): Result<Unit> {
        val store = activeStore.value ?: return Result.failure(IllegalStateException("No active account"))
        val previous = store.reactionsFor(messageId)
        val ownId = store.account.userId
        store.replaceOwnReaction(messageId, emoji)
        return try {
            for (old in previous.filter { it.reactorId() == ownId && !it.matches(emoji) }) {
                ignoreExistingReaction {
                    removeMessageReaction(store.client, messageId, old.emojiName, old.emojiCode, old.reactionType)
                }
            }
            if (previous.none { it.reactorId() == ownId && it.matches(emoji) }) {
                ignoreExistingReaction {
                    addMessageReaction(store.client, messageId, emoji.name, emoji.code)
                }
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            store.restoreReactions(messageId, previous)
            throw cancelled
        } catch (error: Throwable) {
            store.restoreReactions(messageId, previous)
            Result.failure(error)
        }
    }

    suspend fun removeOwnReaction(messageId: Int): Result<Unit> {
        val store = activeStore.value ?: return Result.failure(IllegalStateException("No active account"))
        val previous = store.reactionsFor(messageId)
        val own = previous.filter { it.reactorId() == store.account.userId }
        if (own.isEmpty()) return Result.success(Unit)
        store.removeOwnReactions(messageId)
        return try {
            for (reaction in own) {
                ignoreExistingReaction {
                    removeMessageReaction(
                        store.client,
                        messageId,
                        reaction.emojiName,
                        reaction.emojiCode,
                        reaction.reactionType,
                    )
                }
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            store.restoreReactions(messageId, previous)
            throw cancelled
        } catch (error: Throwable) {
            store.restoreReactions(messageId, previous)
            Result.failure(error)
        }
    }

    suspend fun markNarrowRead(narrow: Narrow) {
        val store = activeStore.value ?: return
        store.markNarrowRead(narrow)
        withContext(Dispatchers.IO) {
            narrow.unreadPersistenceKeys().forEach { key ->
                cacheRepository.clearConversationUnread(store.account.id, key)
            }
            // Live is empty for this account → drop any leftover Room unread rows so a later
            // closed-tool cache sync cannot resurrect the tool-list asterisk.
            if (store.unreadCounts.value.isEmpty()) {
                cacheRepository.clearAllConversationUnreads(store.account.id)
            }
        }
        // Live unreadCounts may already have emitted while Room was still dirty.
        // Republish realm rows and poke the tool-menu watcher after Room is clear.
        _accountRefreshTrigger.value += 1
        onToolUnreadMayHaveChanged()
    }

    suspend fun enqueueMessage(
        accountId: Long,
        narrow: Narrow,
        content: String,
        attachments: List<PendingUploadAttachment>,
    ): Result<String> {
        val repository = outboxRepository
            ?: return Result.failure(IllegalStateException("Zulip outbox repository is not registered"))
        val result = repository.enqueue(accountId, narrow, content, attachments)
        return result.map { localId ->
            flushOutbox(accountId)
            localId
        }
    }

    fun outboxSummary(accountId: Long): Flow<OutboxSummary> =
        outboxRepository?.observeSummary(accountId) ?: flowOf(OutboxSummary(pendingCount = 0, firstFailure = null))

    suspend fun retryOutboxMessage(messageId: String, accountId: Long) {
        outboxRepository?.retry(messageId)
        flushOutbox(accountId)
    }

    suspend fun discardOutboxMessage(messageId: String) {
        outboxRepository?.discard(messageId)
    }

    fun pauseEventSync() {
        if (!eventSyncPaused) {
            eventSyncPausedAtMillis = nowMillis()
        }
        eventSyncPaused = true
        poller.stop()
        // Leaving a screen (including leaving the tool) re-checks the menu asterisk
        // after the last read, so a cleared unread cannot stay posted on the tool list.
        onToolUnreadMayHaveChanged()
    }

    fun resumeEventSync() {
        val pausedAt = eventSyncPausedAtMillis
        val pausedForMillis = if (pausedAt == null) 0L else nowMillis() - pausedAt
        eventSyncPaused = false
        eventSyncPausedAtMillis = null
        val store = _activeStore.value ?: return
        if (pausedForMillis >= EVENT_SYNC_REREGISTER_AFTER_PAUSE_MILLIS) {
            resumeReregisterJob?.cancel()
            resumeReregisterJob = scope.launch {
                coordinator.register(store)
                if (!isActive) return@launch
                if (_activeStore.value !== store || eventSyncPaused) return@launch
                startEventSyncIfNeeded(store)
            }
            return
        }
        if (resumeReregisterJob?.isActive == true) return
        startEventSyncIfNeeded(store)
    }

    private fun startEventSyncIfNeeded(store: ZulipStore) {
        if (eventSyncPaused) return
        if (_activeStore.value !== store) return
        if (poller.isRunning) return
        poller.start(store)
    }

    suspend fun initialize(): Result<ZulipStore> {
        val accounts = withContext(Dispatchers.IO) { accountRepository.getAllAccounts() }
        if (accounts.isEmpty()) return Result.failure(IllegalStateException("No accounts to restore"))
        val activeId = accountRepository.getActiveAccountId()
        val target = accounts.firstOrNull { it.id == activeId } ?: accounts.first()
        return switchAccount(target.id)
    }

    fun listAccounts(): List<StoredZulipAccount> = accountRepository.getAllAccounts()

    /** Realms other than the open one, whose saved conversations still have unread messages. */
    suspend fun cachedUnreadAccountIds(excludingAccountId: Long? = null): Set<Long> =
        withContext(Dispatchers.IO) {
            accountRepository.getAllAccounts().mapNotNull { account ->
                if (account.id == excludingAccountId) return@mapNotNull null
                if (cacheRepository.hasUnread(account.id)) account.id else null
            }.toSet()
        }

    /**
     * Refresh unread counts for all inactive realms by registering a temporary event queue
     * for each one, fetching fresh unread data, and updating the cache. The active realm's
     * unread counts are already kept up-to-date by its ongoing event polling.
     */
    suspend fun refreshAllInactiveRealms() {
        refreshAccountsUnreads(excludeActiveAccount = true)
    }

    /**
     * Launch a background refresh of all accounts in GlobalStore's scope, ensuring it continues
     * even if the caller's scope is cancelled. Used when viewing the account list to show
     * fresh unread status for all realms. Increments accountRefreshTrigger when complete.
     */
    fun launchRefreshAllAccountsInBackground() {
        scope.launch {
            refreshAccountsUnreads(excludeActiveAccount = false)
            _accountRefreshTrigger.value += 1
        }
    }

    /**
     * Refresh unread counts for all realms (or all inactive realms) by registering temporary
     * event queues to fetch fresh unread data and update the cache.
     *
     * The open realm's asterisk reads live [ZulipStore.unreadCounts], not the Room cache.
     * Refreshing that account must re-register the live store (not a throwaway temp store),
     * or a desktop mark-read would update the cache while the realm-list asterisk stayed.
     *
     * @param excludeActiveAccount If true, skip the active account (default behavior for
     *        refreshAllInactiveRealms). If false, refresh all accounts including the active one.
     */
    suspend fun refreshAccountsUnreads(excludeActiveAccount: Boolean = true) {
        val activeAccountId = if (excludeActiveAccount) _activeAccount.value?.id else null
        val accounts = withContext(Dispatchers.IO) {
            accountRepository.getAllAccounts().filter { it.id != activeAccountId }
        }

        accounts.forEach { account ->
            runCatching {
                withContext(Dispatchers.IO) {
                    refreshAccountUnreadLocked(account)
                }
            }.onFailure {
                // Silently ignore failures for individual realms - this is a background refresh
                // and we don't want to block the UI or show errors for realms that might be
                // temporarily unreachable.
            }
        }
    }

    private suspend fun refreshAccountUnreadLocked(account: StoredZulipAccount) {
        val active = _activeStore.value
        if (active != null && active.account.id == account.id) {
            poller.stop()
            coordinator.register(active).getOrThrow()
            startEventSyncIfNeeded(active)
            return
        }
        val apiKey = accountRepository.getApiKey(account.id) ?: return
        val client = ZulipClient(account.realmUrl, account.email, apiKey)
        try {
            val tempStore = ZulipStore(account, client)
            coordinator.register(tempStore).getOrThrow()
        } finally {
            client.close()
        }
    }

    /**
     * Closed-tool periodic job: refresh every account into Room, and into the live store
     * when this process still has one open. Always bumps [accountRefreshTrigger] so the
     * realm list can show asterisks from the new snapshot without a manual refresh.
     */
    suspend fun refreshCachedUnreadsForAllAccounts() {
        refreshAccountsUnreads(excludeActiveAccount = false)
        _accountRefreshTrigger.value += 1
    }

    suspend fun switchAccount(accountId: Long): Result<ZulipStore> = switchMutex.withLock {
        runCatching { switchAccountLocked(accountId) }
    }

    suspend fun addAccount(
        realmUrl: String,
        realmName: String,
        email: String,
        apiKey: String,
        userId: Int,
        zulipFeatureLevel: Int,
    ): Result<ZulipStore> {
        val account = withContext(Dispatchers.IO) {
            accountRepository.insertAccount(
                realmUrl = realmUrl,
                realmName = realmName,
                email = email,
                apiKey = apiKey,
                userId = userId,
                zulipFeatureLevel = zulipFeatureLevel,
            )
        }
        return switchAccount(account.id)
    }

    suspend fun removeAccount(accountId: Long) {
        var nextAccountId: Long? = null
        switchMutex.withLock {
            outboxScheduler?.cancel(accountId)
            if (_activeAccount.value?.id == accountId) {
                poller.stop()
                _activeStore.value = null
                _activeAccount.value = null
                accountRepository.setActiveAccountId(null)
            }
            stores.remove(accountId)
            clients.remove(accountId)?.close()
            withContext(Dispatchers.IO) {
                outboxRepository?.deleteAccount(accountId)
                cacheRepository.deleteAccount(accountId)
                accountRepository.deleteAccount(accountId)
            }
            val remaining = accountRepository.getAllAccounts()
            if (remaining.isNotEmpty() && _activeAccount.value == null) {
                nextAccountId = remaining.first().id
            }
        }
        if (nextAccountId != null) {
            switchAccount(nextAccountId)
        }
    }

    fun shutdown() {
        poller.stop()
        clients.values.forEach { it.close() }
        clients.clear()
        stores.clear()
    }

    /**
     * Recovers the narrow case where local persistence succeeded but process death occurred
     * before WorkManager enqueueing: if an account has pending outbox rows when it becomes
     * active, make sure its worker is (re)scheduled.
     */
    private suspend fun scheduleOutboxWorkerIfPending(accountId: Long) {
        val repository = outboxRepository ?: return
        if (repository.observeSummary(accountId).first().pendingCount > 0) {
            flushOutbox(accountId)
        }
    }

    private suspend fun flushOutbox(accountId: Long) {
        tryScheduleOutbox(accountId)
        try {
            deliverOutbox?.invoke(accountId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The row stays queued. The scheduled worker can try again.
        }
    }

    private fun tryScheduleOutbox(accountId: Long) {
        try {
            outboxScheduler?.enqueue(accountId)
        } catch (_: Exception) {
            // Best-effort; pending rows are recovered on account activation.
        }
    }

    private suspend fun switchAccountLocked(accountId: Long): ZulipStore {
        poller.stop()
        val account = requireNotNull(accountRepository.getAccount(accountId)) {
            "Account not found"
        }
        accountRepository.setActiveAccountId(accountId)
        _activeAccount.value = account

        val store = stores.getOrPut(accountId) {
            val apiKey = requireNotNull(accountRepository.getApiKey(accountId)) {
                "Missing API key"
            }
            val client = ZulipClient(account.realmUrl, account.email, apiKey)
            clients[accountId] = client
            ZulipStore(account, client)
        }
        store.onMessageImages = { urls -> prefetchImages(store.client, urls) }
        store.updateAccountMetadata(account)
        scheduleOutboxWorkerIfPending(accountId)

        val hydration = coordinator.hydrate(store)
        _activeStore.value = store
        if (hydration.hasCachedState) {
            scope.launch {
                coordinator.register(store)
                    .onSuccess {
                        // The account may have been switched away from again while this
                        // background register was in flight; only (re)start the poller if
                        // `store` is still the active one, otherwise this would silently
                        // hijack the poller back onto a stale/previous account.
                        if (_activeStore.value === store) {
                            startEventSyncIfNeeded(store)
                        }
                        scope.launch { coordinator.indexStreamActivity(store) }
                    }
            }
        } else {
            coordinator.register(store).getOrThrow()
            startEventSyncIfNeeded(store)
            scope.launch { coordinator.indexStreamActivity(store) }
        }
        return store
    }
}
