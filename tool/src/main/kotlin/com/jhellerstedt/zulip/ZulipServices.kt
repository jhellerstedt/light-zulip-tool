package com.jhellerstedt.zulip

import android.annotation.SuppressLint
import com.jhellerstedt.zulip.api.DefaultZulipGateway
import com.jhellerstedt.zulip.api.ZulipClient
import com.jhellerstedt.zulip.api.ZulipGateway
import com.jhellerstedt.zulip.data.AccountRepository
import com.jhellerstedt.zulip.data.FileOutboxFileStore
import com.jhellerstedt.zulip.data.MessageImageCache
import com.jhellerstedt.zulip.data.ZulipCacheRepository
import com.jhellerstedt.zulip.data.ZulipDatabase
import com.jhellerstedt.zulip.data.ZulipOutboxRepository
import com.jhellerstedt.zulip.data.ZulipPreferences
import com.jhellerstedt.zulip.ui.ScrollWheelController
import com.jhellerstedt.zulip.util.resolveRealmContentUrl
import com.jhellerstedt.zulip.store.GlobalStore
import com.jhellerstedt.zulip.store.LightOutboxScheduler
import com.jhellerstedt.zulip.store.OutboxScheduler
import com.jhellerstedt.zulip.store.ZulipOutboxProcessor
import com.jhellerstedt.zulip.store.ZulipSyncCoordinator
import com.jhellerstedt.zulip.store.ensurePeriodicUnreadRefresh
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.buildDatabase
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.asKotlinResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object ZulipServices {
    @Volatile
    private var globalStore: GlobalStore? = null

    @Volatile
    private var accountRepository: AccountRepository? = null

    @Volatile
    private var cacheRepository: ZulipCacheRepository? = null

    @Volatile
    private var database: ZulipDatabase? = null

    @Volatile
    private var gateway: ZulipGateway? = null

    @Volatile
    private var syncCoordinator: ZulipSyncCoordinator? = null

    @Volatile
    private var outboxRepository: ZulipOutboxRepository? = null

    @Volatile
    private var outboxProcessor: ZulipOutboxProcessor? = null

    @Volatile
    private var outboxScheduler: OutboxScheduler? = null

    @Volatile
    private var preferences: ZulipPreferences? = null

    @Volatile
    private var messageImageCache: MessageImageCache? = null

    private val servicesScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val asteriskPoke = MutableStateFlow(0)
    private var asteriskScope: CoroutineScope? = null
    private var notificationPermissionRequested = false

    @Volatile
    private var previousAsteriskAction: NotificationAsteriskAction? = null

    @Volatile
    private var periodicUnreadScheduled = false

    fun database(context: SealedLightContext): ZulipDatabase {
        return database ?: synchronized(this) {
            // The library SDK opens the database with the class and name only.
            // A new install creates the current schema. Version stays 2 so a
            // database that already migrated locally still opens.
            database ?: context.buildDatabase(
                ZulipDatabase::class.java,
                AccountRepository.DATABASE_NAME,
            ).also { database = it }
        }
    }

    fun accountRepository(context: SealedLightContext): AccountRepository {
        return accountRepository ?: synchronized(this) {
            accountRepository ?: AccountRepository.getInstance(
                databaseProvider = { database(context) },
                dataStore = context.dataStore,
            ).also { accountRepository = it }
        }
    }

    fun cacheRepository(context: SealedLightContext): ZulipCacheRepository {
        return cacheRepository ?: synchronized(this) {
            cacheRepository ?: ZulipCacheRepository(database(context).cacheDao()).also { cacheRepository = it }
        }
    }

    fun gateway(): ZulipGateway {
        return gateway ?: synchronized(this) {
            gateway ?: DefaultZulipGateway().also { gateway = it }
        }
    }

    fun syncCoordinator(context: SealedLightContext): ZulipSyncCoordinator {
        return syncCoordinator ?: synchronized(this) {
            syncCoordinator ?: ZulipSyncCoordinator(
                gateway = gateway(),
                cache = cacheRepository(context),
                onFeatureLevelDowngraded = { downgraded ->
                    accountRepository(context).updateAccountMetadata(
                        id = downgraded.id,
                        realmName = downgraded.realmName,
                        zulipFeatureLevel = downgraded.zulipFeatureLevel,
                    )
                },
            ).also { syncCoordinator = it }
        }
    }

    fun outboxRepository(context: SealedLightContext): ZulipOutboxRepository {
        return outboxRepository ?: synchronized(this) {
            outboxRepository ?: ZulipOutboxRepository(
                dao = database(context).outboxDao(),
                files = FileOutboxFileStore(context.filesDir),
            ).also { outboxRepository = it }
        }
    }

    fun outboxProcessor(context: SealedLightContext): ZulipOutboxProcessor {
        return outboxProcessor ?: synchronized(this) {
            outboxProcessor ?: ZulipOutboxProcessor(
                repository = outboxRepository(context),
                gateway = gateway(),
                clientForAccount = { accountId ->
                    val account = requireNotNull(accountRepository(context).getAccount(accountId)) {
                        "Account $accountId does not exist"
                    }
                    val apiKey = requireNotNull(accountRepository(context).getApiKey(accountId)) {
                        "Account $accountId is missing an API key"
                    }
                    ZulipClient(account.realmUrl, account.email, apiKey)
                },
            ).also { outboxProcessor = it }
        }
    }

    fun outboxScheduler(context: SealedLightContext): OutboxScheduler {
        return outboxScheduler ?: synchronized(this) {
            outboxScheduler ?: LightOutboxScheduler(context).also { outboxScheduler = it }
        }
    }

    fun clientForActiveAccount(context: SealedLightContext): ZulipClient? {
        val account = globalStore(context).activeStore.value?.account ?: return null
        val apiKey = accountRepository(context).getApiKey(account.id) ?: return null
        return ZulipClient(account.realmUrl, account.email, apiKey)
    }

    fun preferences(context: SealedLightContext): ZulipPreferences {
        return preferences ?: synchronized(this) {
            preferences ?: ZulipPreferences(context.dataStore).also { created ->
                preferences = created
                servicesScope.launch {
                    created.scrollWheelMode.collect { mode ->
                        ScrollWheelController.mode = mode
                    }
                }
            }
        }
    }

    fun messageImageCache(context: SealedLightContext): MessageImageCache {
        return messageImageCache ?: synchronized(this) {
            messageImageCache ?: MessageImageCache(
                File(context.filesDir, "message-images"),
            ).also { messageImageCache = it }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun startNotificationAsterisk(context: SealedLightContext) {
        if (asteriskScope != null) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        asteriskScope = scope
        val store = globalStore(context)
        scope.launch {
            combine(
                preferences(context).showNotificationAsterisk,
                store.activeStore.flatMapLatest { active ->
                    active?.unreadCounts ?: flowOf(emptyMap())
                },
                asteriskPoke,
            ) { enabled, counts, _ ->
                enabled to counts.values.any { it > 0 }
            }.collect { (enabled, activeUnread) ->
                val anyUnread = withContext(Dispatchers.IO) {
                    toolMenuHasUnread(context, activeUnread)
                }
                applyNotificationAsterisk(context, enabled, anyUnread)
            }
        }
    }

    fun pokeNotificationAsterisk() {
        asteriskPoke.value += 1
    }

    fun ensurePeriodicUnreadCheck(context: SealedLightContext) {
        if (periodicUnreadScheduled) return
        if (ensurePeriodicUnreadRefresh(context)) {
            periodicUnreadScheduled = true
        }
    }

    /**
     * Periodic / closed-tool path: refresh every account into Room (and the live store when
     * this process still has one), then notify realm-list observers.
     */
    suspend fun refreshCachedUnreadsForAllAccounts(context: SealedLightContext) {
        globalStore(context).refreshCachedUnreadsForAllAccounts()
    }

    /**
     * After a background unread refresh, post/cancel the tool-list mark from Room so the
     * asterisk can update while no screen is open. Uses edge-triggered post to avoid tones.
     * If the tool is open with a live store, prefer live counts for the active realm.
     */
    suspend fun syncToolListAsteriskFromCache(context: SealedLightContext) {
        val enabled = preferences(context).showNotificationAsterisk.first()
        val active = globalStore(context).activeStore.value
        val liveUnread = active?.unreadCounts?.value?.let { counts ->
            counts.values.any { it > 0 }
        } ?: false
        val anyUnread = toolMenuHasUnread(context, liveUnread)
        applyNotificationAsterisk(context, enabled, anyUnread)
        pokeNotificationAsterisk()
    }

    fun requestNotificationPermissionIfNeeded(
        context: SealedLightContext,
        launch: () -> Unit,
    ) {
        if (notificationPermissionRequested) return
        notificationPermissionRequested = true
        val scope = asteriskScope ?: return
        scope.launch {
            val enabled = preferences(context).showNotificationAsterisk.first()
            if (enabled && launchNotificationPermissionPrompt(notificationPermission())) {
                launch()
            }
        }
    }

    suspend fun notificationPermission(): NotificationPermission {
        val result = checkPermission(NOTIFICATION_PERMISSION)
            .asKotlinResult
            .getOrNull()
            ?.permissionResult
        return when (result) {
            LightServiceMethod.GetPermission.Result.Granted -> NotificationPermission.Granted
            LightServiceMethod.GetPermission.Result.Denied -> NotificationPermission.Denied
            else -> NotificationPermission.Unavailable
        }
    }

    /**
     * Open realm: live counts only (Room for that realm is cleared after live, so it must
     * not keep the menu mark). Other realms: Room. No live store: every realm's Room.
     */
    private suspend fun toolMenuHasUnread(context: SealedLightContext, liveUnread: Boolean): Boolean {
        val store = globalStore(context)
        val cachedIds = accountRepository(context).getAllAccounts().mapNotNull { account ->
            account.id.takeIf { cacheRepository(context).hasUnread(account.id) }
        }.toSet()
        return toolListHasUnread(
            hasActiveStore = store.activeStore.value != null,
            liveUnread = liveUnread,
            activeAccountId = store.activeAccount.value?.id,
            cachedUnreadAccountIds = cachedIds,
        )
    }

    private suspend fun notificationPermissionGranted(): Boolean =
        notificationPermission() == NotificationPermission.Granted

    private suspend fun applyNotificationAsterisk(
        context: SealedLightContext,
        enabled: Boolean,
        anyUnread: Boolean,
    ) {
        val granted = notificationPermissionGranted()
        val next = notificationAsteriskAction(enabled, anyUnread, granted)
        when (notificationAsteriskCommand(previousAsteriskAction, next)) {
            NotificationAsteriskCommand.Post -> postToolListAsterisk(context)
            NotificationAsteriskCommand.Cancel -> context.notifications.cancel()
            NotificationAsteriskCommand.None -> Unit
        }
        previousAsteriskAction = next
    }

    /**
     * Permission is checked via [notificationPermissionGranted] before this runs.
     * Lint cannot see that LightOS checkPermission path.
     */
    @SuppressLint("MissingPermission")
    private fun postToolListAsterisk(context: SealedLightContext) {
        context.notifications.post("Zulip", "Unread messages")
    }

    fun globalStore(context: SealedLightContext): GlobalStore {
        return globalStore ?: synchronized(this) {
            globalStore ?: GlobalStore(
                accountRepository = accountRepository(context),
                cacheRepository = cacheRepository(context),
                coordinator = syncCoordinator(context),
                outboxRepository = outboxRepository(context),
                outboxScheduler = outboxScheduler(context),
                deliverOutbox = { accountId ->
                    outboxProcessor(context).process(accountId)
                },
                onToolUnreadMayHaveChanged = { pokeNotificationAsterisk() },
                prefetchImages = { client, urls ->
                    val cache = messageImageCache(context)
                    servicesScope.launch(Dispatchers.IO) {
                        for (raw in urls) {
                            val url = resolveRealmContentUrl(client.realmUrl, raw)
                            if (cache.read(url) != null) continue
                            val bytes = runCatching { client.getBytes(url) }.getOrNull() ?: continue
                            cache.write(url, bytes)
                        }
                    }
                },
            ).also {
                globalStore = it
                ensurePeriodicUnreadCheck(context)
            }
        }
    }

    private const val NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"
}
