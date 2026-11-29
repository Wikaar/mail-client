package com.mailtabs.app.ui.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Attachment
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.mailtabs.app.R
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.FolderEntity
import com.mailtabs.app.data.db.FolderRole
import com.mailtabs.app.data.db.MessageEntity
import com.mailtabs.app.data.db.MessageListItem
import com.mailtabs.app.data.mail.MailParser
import com.mailtabs.app.ui.components.Avatar
import com.mailtabs.app.ui.main.currentLocale
import com.mailtabs.app.ui.main.folderTitle
import com.mailtabs.app.ui.main.formatTime
import com.mailtabs.app.ui.theme.CardShape
import com.mailtabs.app.ui.theme.PillShape
import com.mailtabs.app.ui.theme.Wikar
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ThreadViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val repo: MailRepository,
) : ViewModel() {
    val accountId: Long = saved.get<Long>("accountId") ?: -1L
    private val key: String = saved.get<String>("key").orEmpty()

    /** Переписка по порядку: от первого письма к последнему. */
    val items: StateFlow<List<MessageListItem>?> =
        repo.thread(accountId, key).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val folders: StateFlow<List<FolderEntity>> =
        repo.folders(accountId).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Последнее письмо цепочки целиком — оно показано развёрнутым. */
    val last: StateFlow<MessageEntity?> = items
        .map { it?.lastOrNull()?.id }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else repo.observeMessage(id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        // Свои ответы лежат в «Отправленных» — подтягиваем их в цепочку.
        repo.refreshSentFor(accountId)
        viewModelScope.launch {
            val list = items.filterNotNull().first()
            // Открыли переписку — она прочитана.
            val unread = list.filter { !it.seen }.map { it.id }
            if (unread.isNotEmpty()) repo.setSeenMany(unread, true)
        }
        viewModelScope.launch {
            items.map { it?.lastOrNull()?.id }.distinctUntilChanged().collect { id ->
                if (id != null) runCatching { repo.loadBody(id) }
            }
        }
    }
}

/** Цепочка писем: вся переписка (входящие и свои ответы) одним списком, последнее письмо развёрнуто. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThreadScreen(
    onBack: () -> Unit,
    onOpenMessage: (Long) -> Unit,
    onReply: (accountId: Long, messageId: Long) -> Unit,
    vm: ThreadViewModel = hiltViewModel(),
) {
    val items by vm.items.collectAsStateWithLifecycle()
    val folders by vm.folders.collectAsStateWithLifecycle()
    val last by vm.last.collectAsStateWithLifecycle()
    val folderByName = remember(folders) { folders.associateBy { it.fullName } }
    val list = items
    val listState = rememberLazyListState()
    // Сразу к последнему письму — с него обычно и читают.
    LaunchedEffect(list?.size) {
        if (!list.isNullOrEmpty()) listState.scrollToItem(list.lastIndex)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            list?.firstOrNull()?.subject?.ifBlank { null } ?: stringResource(R.string.no_subject),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        if (list != null) {
                            Text(
                                stringResource(R.string.thread_messages, list.size),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (list == null) {
                CircularProgressIndicator(Modifier.padding(32.dp))
                return@Box
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.widthIn(max = Wikar.dimens.maxContentWidth).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(list, key = { _, m -> m.id }) { i, m ->
                    val f = folderByName[m.folder]
                    ThreadCard(
                        m = m,
                        folderLabel = if (f?.role == FolderRole.INBOX) null else folderTitle(f, m.folder),
                        expanded = i == list.lastIndex,
                        body = if (i == list.lastIndex && last?.id == m.id) last else null,
                        onOpen = { onOpenMessage(m.id) },
                        onReply = { onReply(m.accountId, m.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ThreadCard(
    m: MessageListItem,
    folderLabel: String?,
    expanded: Boolean,
    body: MessageEntity?,
    onOpen: () -> Unit,
    onReply: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val locale = currentLocale()
    val name = m.fromName.ifBlank { m.fromAddress }.ifBlank { stringResource(R.string.no_sender) }
    Surface(
        onClick = onOpen,
        shape = CardShape,
        color = if (expanded) scheme.surfaceContainerHigh else scheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(name, m.fromAddress)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!m.seen) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(scheme.primary))
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (m.seen) FontWeight.Medium else FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (m.hasAttachments) {
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.Default.Attachment, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
                        }
                    }
                    if (folderLabel != null) {
                        Text(folderLabel, style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                    }
                }
                Text(formatTime(m.date, locale), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
            if (!expanded) {
                Text(
                    m.preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
            } else {
                val text = body?.let { b ->
                    b.bodyText?.takeIf { it.isNotBlank() } ?: b.bodyHtml?.let { MailParser.htmlToText(it) }
                }
                if (text == null) {
                    Text(
                        m.preview,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    CircularProgressIndicator(Modifier.padding(top = 8.dp).size(18.dp), strokeWidth = 2.dp)
                } else {
                    SelectionContainer {
                        Text(text.trim(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 10.dp))
                    }
                }
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onReply, shape = PillShape) {
                        Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.reply))
                    }
                    OutlinedButton(onClick = onOpen, shape = PillShape) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.thread_open_message))
                    }
                }
            }
        }
    }
}
