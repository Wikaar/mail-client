package com.mailtabs.app.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mailtabs.app.R
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.FolderEntity
import com.mailtabs.app.data.db.FolderRole
import com.mailtabs.app.data.db.MessageListItem
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import com.mailtabs.app.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AccountTab(val id: Long, val name: String, val unread: Int)

@HiltViewModel
class MainViewModel @Inject constructor(repo: MailRepository) : ViewModel() {
    /** null — ещё загружается. */
    val tabs: StateFlow<List<AccountTab>?> =
        combine(repo.accounts, repo.inboxUnread) { accounts, unread ->
            accounts.map { AccountTab(it.id, it.name, unread[it.id] ?: 0) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

/**
 * Состояние одной вкладки (одного ящика): своя папка, свой список, свои действия.
 * Создаётся по ключу "account_<id>", поэтому письма разных ящиков никогда не смешиваются.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = AccountViewModel.Factory::class)
class AccountViewModel @AssistedInject constructor(
    @Assisted val accountId: Long,
    private val repo: MailRepository,
    settings: AppSettings,
) : ViewModel() {

    @AssistedFactory
    interface Factory {
        fun create(accountId: Long): AccountViewModel
    }

    private val _folder = MutableStateFlow("INBOX")
    val folderName: StateFlow<String> = _folder.asStateFlow()

    val folders: StateFlow<List<FolderEntity>> =
        repo.folders(accountId).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Запланированные письма ящика — пункт «Запланированные» в списке папок. */
    val outboxCount: StateFlow<Int> =
        repo.outboxCount(accountId).stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val currentFolder: StateFlow<FolderEntity?> =
        combine(folders, _folder) { list, name -> list.firstOrNull { it.fullName == name } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _onlyFlagged = MutableStateFlow(false)
    /** Фильтр «Только важные» (звёздочка). */
    val onlyFlagged: StateFlow<Boolean> = _onlyFlagged.asStateFlow()

    // ---------- Поиск ----------

    private val _query = MutableStateFlow<String?>(null)
    /** null — поиск закрыт; строка — открыт (может быть пустой). */
    val query: StateFlow<String?> = _query.asStateFlow()

    private val _serverSearch = MutableStateFlow<ServerSearchState>(ServerSearchState.Idle)
    val serverSearch: StateFlow<ServerSearchState> = _serverSearch.asStateFlow()

    @OptIn(FlowPreview::class)
    private val debouncedQuery = _query.debounce { if (it.isNullOrBlank()) 0L else 200L }

    private val baseMessages =
        combine(_folder, debouncedQuery) { folder, q -> folder to q }
            .flatMapLatest { (folder, q) ->
                // Пока поиск открыт и запрос не пустой — в списке результаты по всему ящику.
                if (q.isNullOrBlank()) repo.messages(accountId, folder) else repo.search(accountId, q)
            }
            .combine(_onlyFlagged) { list, only -> if (only) list.filter { it.flagged } else list }

    /**
     * Список с цепочками: письма одной переписки в папке — одна строка (самое новое письмо),
     * непрочитано, если непрочитано хоть одно. В поиске и при выключенной настройке — без группировки.
     */
    private val listState: StateFlow<ListState> =
        combine(
            baseMessages,
            repo.threadCounts(accountId),
            settings.state.map { it.threadsEnabled }.distinctUntilChanged(),
            debouncedQuery,
        ) { list, counts, threadsOn, q ->
            if (!threadsOn || !q.isNullOrBlank()) ListState(list, emptyMap()) else groupThreads(list, counts)
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ListState())

    val messages: StateFlow<List<MessageListItem>> =
        listState.map { it.rows }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Цепочки по id строки списка. */
    val threads: StateFlow<Map<Long, ThreadInfo>> =
        listState.map { it.threads }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** id строки → id всех писем, которые она представляет (письма цепочки в этой папке). */
    private fun expand(ids: Collection<Long>): Set<Long> {
        val t = listState.value.threads
        return ids.flatMapTo(HashSet()) { t[it]?.members ?: listOf(it) }
    }

    fun openSearch() {
        if (_query.value == null) _query.value = ""
        clearSelection()
    }

    fun closeSearch() {
        _query.value = null
        _serverSearch.value = ServerSearchState.Idle
    }

    fun setQuery(q: String) {
        _query.value = q
        _serverSearch.value = ServerSearchState.Idle
    }

    /** «Искать на сервере» — в текущей папке, в том числе в письмах, которых нет на телефоне. */
    fun searchOnServer() {
        val q = _query.value?.trim().orEmpty()
        if (q.isEmpty() || _serverSearch.value == ServerSearchState.Running) return
        val folder = _folder.value
        _serverSearch.value = ServerSearchState.Running
        viewModelScope.launch {
            _serverSearch.value = try {
                ServerSearchState.Done(repo.searchServer(accountId, folder, q))
            } catch (e: Exception) {
                _error.value = e.message ?: e.toString()
                ServerSearchState.Idle
            }
        }
    }

    // ---------- Выбор писем ----------

    private val _selected = MutableStateFlow<Set<Long>>(emptySet())
    val selected: StateFlow<Set<Long>> = _selected.asStateFlow()

    fun toggleSelected(id: Long) {
        _selected.value = _selected.value.let { if (id in it) it - id else it + id }
    }

    fun selectAll() {
        val all = messages.value.map { it.id }.toSet()
        // Повторное нажатие «Выбрать все», когда всё уже выбрано, снимает выбор.
        _selected.value = if (_selected.value.containsAll(all)) emptySet() else all
    }

    fun clearSelection() { _selected.value = emptySet() }

    /** Выбранные письма, которые ещё есть в списке (цепочки — всеми письмами в папке). */
    private fun selection(): Set<Long> {
        val visible = messages.value.mapTo(HashSet()) { it.id }
        return expand(_selected.value.filter { it in visible })
    }

    fun selectionHasUnread(): Boolean {
        val sel = _selected.value
        return messages.value.any { it.id in sel && !it.seen }
    }

    fun selectionAllFlagged(): Boolean {
        val sel = _selected.value
        val items = messages.value.filter { it.id in sel }
        return items.isNotEmpty() && items.all { it.flagged }
    }

    /** Есть непрочитанные среди выбранных — отмечаем все прочитанными, иначе — все непрочитанными. */
    fun markSelectedReadToggle() {
        val ids = selection()
        repo.setSeenMany(ids, seen = selectionHasUnread())
        clearSelection()
    }

    fun flagSelectedToggle() {
        val ids = selection()
        repo.setFlaggedMany(ids, flagged = !selectionAllFlagged())
        clearSelection()
    }

    fun moveSelected(target: String) {
        repo.moveMany(selection(), target)
        clearSelection()
    }

    /** Скрыть выбранные до решения в Snackbar; возвращает их id для «Отменить» / окончательного удаления. */
    fun hideSelected(): Set<Long> {
        val ids = selection()
        repo.setHiddenMany(ids, true)
        clearSelection()
        return ids
    }

    fun undoHideMany(ids: Set<Long>) { repo.setHiddenMany(ids, false) }
    fun commitDeleteMany(ids: Set<Long>) { repo.deleteMany(ids) }

    fun toggleOnlyFlagged() { _onlyFlagged.value = !_onlyFlagged.value }
    fun toggleFlagged(messageId: Long) {
        val t = listState.value.threads[messageId]
        val row = listState.value.rows.firstOrNull { it.id == messageId }
        if (t != null && row != null) repo.setFlaggedMany(t.members, !row.flagged) else repo.toggleFlagged(messageId)
    }

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Когда последний раз обновляли с сервера — чтобы не дёргать сервер при каждом повороте экрана. */
    private var lastRefreshAt = 0L

    init {
        repo.unhideAll(accountId)
        lastRefreshAt = System.currentTimeMillis()
        viewModelScope.launch {
            _refreshing.value = true
            try {
                repo.syncFolders(accountId)
                repo.syncFolder(accountId, _folder.value)
            } catch (e: Exception) {
                _error.value = e.message ?: e.toString()
            } finally {
                _refreshing.value = false
            }
        }
    }

    fun clearError() { _error.value = null }

    fun selectFolder(fullName: String) {
        if (_folder.value == fullName) return
        clearSelection()
        closeSearch()
        _folder.value = fullName
        refresh()
    }

    /** Приложение снова на экране: тихо обновляем текущую папку, если давно не обновляли. */
    fun refreshOnResume() {
        if (_refreshing.value || System.currentTimeMillis() - lastRefreshAt < RESUME_REFRESH_GAP_MS) return
        refresh(silent = true)
    }

    fun refresh() = refresh(silent = false)

    private fun refresh(silent: Boolean) {
        lastRefreshAt = System.currentTimeMillis()
        val folder = _folder.value
        viewModelScope.launch {
            // Тихое обновление не крутит индикатор и не показывает ошибку сети при каждом открытии.
            if (!silent) _refreshing.value = true
            try {
                repo.syncFolder(accountId, folder)
                if (folders.value.isEmpty()) repo.syncFolders(accountId)
            } catch (e: Exception) {
                if (!silent) _error.value = e.message ?: e.toString()
            } finally {
                if (!silent) _refreshing.value = false
            }
        }
    }

    fun toggleSeen(messageId: Long) {
        val t = listState.value.threads[messageId]
        val row = listState.value.rows.firstOrNull { it.id == messageId }
        if (t != null && row != null) repo.setSeenMany(t.members, !row.seen) else repo.toggleSeen(messageId)
    }

    /** Скрыть строку (письмо или всю цепочку в папке) до решения в Snackbar; вернуть id скрытых писем. */
    fun hideRow(messageId: Long): Set<Long> {
        val ids = expand(listOf(messageId))
        repo.setHiddenMany(ids, true)
        return ids
    }
    fun move(messageId: Long, target: String) { repo.moveMessage(messageId, target) }
    fun markAllRead() { repo.markAllRead(accountId, _folder.value) }
    fun deleteAll() { repo.deleteAll(accountId, _folder.value) }

    /** Количество писем для диалога «Удалить все»: с сервера, если известно. */
    suspend fun countForDeleteAll(): Int {
        val serverTotal = currentFolder.value?.total ?: 0
        return maxOf(serverTotal, repo.localCount(accountId, _folder.value))
    }

    fun isTrash() = currentFolder.value?.role == FolderRole.TRASH

    fun createFolder(parent: String?, name: String) = folderOp { repo.createFolder(accountId, parent, name) }
    fun renameFolder(fullName: String, newName: String) = folderOp {
        repo.renameFolder(accountId, fullName, newName)
        if (_folder.value == fullName) _folder.value = "INBOX"
    }
    fun deleteFolder(fullName: String) = folderOp {
        repo.deleteFolder(accountId, fullName)
        if (_folder.value == fullName) _folder.value = "INBOX"
    }

    private fun folderOp(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() } catch (e: Exception) { _error.value = e.message ?: e.toString() }
        }
    }
}

private const val RESUME_REFRESH_GAP_MS = 15_000L

/** Цепочка, которую представляет строка списка. */
data class ThreadInfo(
    val key: String,
    /** Письма цепочки в текущей папке (на них действуют свайпы и выбор). */
    val members: List<Long>,
    /** Всего писем в переписке по всему ящику (вместе с отправленными). */
    val total: Int,
)

data class ListState(
    val rows: List<MessageListItem> = emptyList(),
    val threads: Map<Long, ThreadInfo> = emptyMap(),
)

/** Группировка списка (уже отсортирован по дате, новые сверху) по ключу цепочки. */
internal fun groupThreads(list: List<MessageListItem>, counts: Map<String, Int>): ListState {
    val groups = LinkedHashMap<String, MutableList<MessageListItem>>()
    for (m in list) groups.getOrPut(m.threadKey ?: "id:${m.id}") { ArrayList(2) }.add(m)
    val rows = ArrayList<MessageListItem>(groups.size)
    val threads = HashMap<Long, ThreadInfo>()
    for ((key, ms) in groups) {
        val top = ms.first()
        val total = maxOf(counts[key] ?: 1, ms.size)
        if (ms.size == 1 && total <= 1) {
            rows += top
            continue
        }
        rows += top.copy(
            seen = ms.all { it.seen },
            flagged = ms.any { it.flagged },
            hasAttachments = ms.any { it.hasAttachments },
        )
        threads[top.id] = ThreadInfo(key, ms.map { it.id }, total)
    }
    return ListState(rows, threads)
}

sealed interface ServerSearchState {
    data object Idle : ServerSearchState
    data object Running : ServerSearchState
    data class Done(val found: Int) : ServerSearchState
}

@Composable
fun accountViewModel(accountId: Long): AccountViewModel =
    hiltViewModel<AccountViewModel, AccountViewModel.Factory>(key = "account_$accountId") { it.create(accountId) }

@Composable
fun folderTitle(f: FolderEntity?, fallback: String): String = when (f?.role) {
    FolderRole.INBOX -> stringResource(R.string.folder_inbox)
    FolderRole.SENT -> stringResource(R.string.folder_sent)
    FolderRole.DRAFTS -> stringResource(R.string.folder_drafts)
    FolderRole.TRASH -> stringResource(R.string.folder_trash)
    FolderRole.SPAM -> stringResource(R.string.folder_spam)
    FolderRole.ARCHIVE -> stringResource(R.string.folder_archive)
    else -> f?.name ?: if (fallback == "INBOX") stringResource(R.string.folder_inbox) else fallback
}
