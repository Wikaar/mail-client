package com.mailtabs.app.ui.compose

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.ScheduleSend
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.mailtabs.app.R
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.OutboxEntity
import com.mailtabs.app.data.db.OutboxState
import com.mailtabs.app.ui.components.EmptyState
import com.mailtabs.app.ui.main.currentLocale
import com.mailtabs.app.ui.theme.CardShape
import com.mailtabs.app.ui.theme.PillShape
import com.mailtabs.app.ui.theme.Wikar
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OutboxViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val repo: MailRepository,
) : ViewModel() {
    private val accountId: Long = saved.get<Long>("accountId") ?: -1L

    val items: StateFlow<List<OutboxEntity>> =
        repo.outbox(accountId).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun clearMessage() { _message.value = null }

    fun sendNow(id: Long) = repo.sendScheduledNow(id)
    fun reschedule(id: Long, at: Long) = repo.rescheduleOutbox(id, at)

    fun cancel(id: Long, movedText: String) {
        viewModelScope.launch {
            _message.value = try {
                repo.cancelScheduled(id)
                movedText
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
        }
    }
}

/** «Запланированные»: письма, которые уйдут позже. Отправить сейчас, перенести, отменить (→ Черновики). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OutboxScreen(onBack: () -> Unit, vm: OutboxViewModel = hiltViewModel()) {
    val items by vm.items.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val locale = currentLocale()
    val is24h = DateFormat.is24HourFormat(context)
    var rescheduleFor by remember { mutableStateOf<Long?>(null) }
    var cancelFor by remember { mutableStateOf<Long?>(null) }
    val movedText = stringResource(R.string.outbox_moved_to_drafts)

    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); vm.clearMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.outbox_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                Modifier.widthIn(max = Wikar.dimens.maxContentWidth).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (items.isEmpty()) {
                    item {
                        EmptyState(
                            icon = Icons.Default.ScheduleSend,
                            title = stringResource(R.string.outbox_empty),
                            text = stringResource(R.string.outbox_empty_hint),
                        )
                    }
                }
                items(items, key = { it.id }) { item ->
                    OutboxCard(
                        item = item,
                        timeText = formatSendTime(item.sendAt, locale, is24h),
                        onSendNow = { vm.sendNow(item.id) },
                        onReschedule = { rescheduleFor = item.id },
                        onCancel = { cancelFor = item.id },
                    )
                }
            }
        }
    }

    rescheduleFor?.let { id ->
        ScheduleSendDialog(
            onDismiss = { rescheduleFor = null },
            onPick = { at -> vm.reschedule(id, at); rescheduleFor = null },
        )
    }

    cancelFor?.let { id ->
        AlertDialog(
            onDismissRequest = { cancelFor = null },
            title = { Text(stringResource(R.string.outbox_cancel_title)) },
            text = { Text(stringResource(R.string.outbox_cancel_text)) },
            confirmButton = {
                TextButton(onClick = { vm.cancel(id, movedText); cancelFor = null }) {
                    Text(stringResource(R.string.outbox_cancel_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { cancelFor = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OutboxCard(
    item: OutboxEntity,
    timeText: String,
    onSendNow: () -> Unit,
    onReschedule: () -> Unit,
    onCancel: () -> Unit,
) {
    val failed = item.state == OutboxState.FAILED
    val scheme = MaterialTheme.colorScheme
    Surface(shape = CardShape, color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (failed) Icons.Default.ErrorOutline else Icons.Default.Schedule, null,
                    tint = if (failed) scheme.error else scheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (failed) stringResource(R.string.outbox_failed_state) else timeText,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (failed) scheme.error else scheme.primary,
                )
            }
            Text(
                item.subject.ifBlank { stringResource(R.string.no_subject) },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.outbox_to, item.toList),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (item.lastError != null) {
                Text(item.lastError, style = MaterialTheme.typography.bodySmall, color = scheme.error, maxLines = 3)
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onSendNow, shape = PillShape) {
                    Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (failed) R.string.outbox_retry else R.string.outbox_send_now))
                }
                OutlinedButton(onClick = onReschedule, shape = PillShape) {
                    Icon(Icons.Default.Edit, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.outbox_change_time))
                }
                TextButton(onClick = onCancel) { Text(stringResource(R.string.outbox_cancel)) }
            }
        }
    }
}
