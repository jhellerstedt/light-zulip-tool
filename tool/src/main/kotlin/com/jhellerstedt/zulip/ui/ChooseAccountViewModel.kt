package com.jhellerstedt.zulip.ui

import androidx.lifecycle.viewModelScope
import com.jhellerstedt.zulip.data.StoredZulipAccount
import com.jhellerstedt.zulip.store.GlobalStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ChooseAccountUiState(
    val accounts: List<StoredZulipAccount> = emptyList(),
    val unreadAccountIds: Set<Long> = emptySet(),
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val navigateHome: Boolean = false,
    val navigateLogin: Boolean = false,
    val errorMessage: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class ChooseAccountViewModel(
    private val globalStore: GlobalStore,
    private val autoRestoreActiveAccount: Boolean,
) : ZulipViewModel<Unit>(globalStore) {
    private val _uiState = MutableStateFlow(ChooseAccountUiState())
    val uiState: StateFlow<ChooseAccountUiState> = _uiState.asStateFlow()
    private val unreadMutex = Mutex()

    init {
        viewModelScope.launch {
            globalStore.activeStore
                .flatMapLatest { store -> store?.unreadCounts ?: flowOf(emptyMap()) }
                .collect { publishRealmUnread() }
        }
        viewModelScope.launch {
            globalStore.accountRefreshTrigger.collect {
                // Background refresh completed, update unread status
                publishRealmUnread()
            }
        }
    }

    fun initialize() {
        viewModelScope.launch {
            val accounts = withContext(Dispatchers.IO) { globalStore.listAccounts() }
            if (accounts.isEmpty()) {
                _uiState.update {
                    it.copy(
                        accounts = emptyList(),
                        isLoading = false,
                        navigateLogin = true,
                    )
                }
                return@launch
            }
            _uiState.update { it.copy(accounts = accounts, isLoading = false) }

            // Show whatever Room already has (including a prior periodic snapshot).
            publishRealmUnread()

            if (!autoRestoreActiveAccount) {
                // Cold start / realm picker: also kick a live refresh so asterisks catch
                // up if the periodic job has not run yet.
                globalStore.launchRefreshAllAccountsInBackground()
                return@launch
            }
            withContext(Dispatchers.IO) { globalStore.initialize() }
                .onSuccess {
                    _uiState.update { it.copy(navigateHome = true) }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(errorMessage = error.message ?: "Failed to restore account")
                    }
                }
        }
    }

    fun selectAccount(accountId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            withContext(Dispatchers.IO) {
                globalStore.switchAccount(accountId)
            }.onSuccess {
                _uiState.update { it.copy(isLoading = false, navigateHome = true) }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = error.message ?: "Failed to switch account",
                    )
                }
            }
        }
    }

    fun startAddAccount() {
        _uiState.update { it.copy(navigateLogin = true) }
    }

    fun consumeNavigateHome() {
        _uiState.update { it.copy(navigateHome = false) }
    }

    fun consumeNavigateLogin() {
        _uiState.update { it.copy(navigateLogin = false) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun refreshAllRealms() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            runCatching {
                withContext(Dispatchers.IO) {
                    // Refresh ALL accounts including active to pick up changes from other devices
                    globalStore.refreshAccountsUnreads(excludeActiveAccount = false)
                }
                publishRealmUnread()
            }.onFailure { error ->
                _uiState.update { it.copy(errorMessage = "Refresh failed: ${error.message}") }
            }
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    private suspend fun publishRealmUnread() {
        unreadMutex.withLock {
            val accounts = _uiState.value.accounts
            if (accounts.isEmpty()) return
            val activeId = globalStore.activeAccount.value?.id
            // Include the open realm's Room snapshot so a periodic background refresh
            // (which writes cache first) can mark the row before live re-register finishes.
            val cachedUnreadAccountIds = globalStore.cachedUnreadAccountIds(excludingAccountId = null)
            val activeUnreadCounts = globalStore.activeStore.value?.unreadCounts?.value.orEmpty()
            val unreadAccountIds = accounts.mapNotNull { account ->
                account.id.takeIf {
                    realmHasUnread(
                        accountId = account.id,
                        activeAccountId = activeId,
                        activeUnreadCounts = activeUnreadCounts,
                        cachedUnreadAccountIds = cachedUnreadAccountIds,
                    )
                }
            }.toSet()
            _uiState.update { it.copy(unreadAccountIds = unreadAccountIds) }
        }
    }
}
