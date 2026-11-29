package com.mailtabs.app.ui.settings

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.mailtabs.app.R
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.AccountEntity
import com.mailtabs.app.push.AccountPushState
import com.mailtabs.app.push.KeepAlive
import com.mailtabs.app.push.PushService
import com.mailtabs.app.push.PushStatus
import com.mailtabs.app.settings.AppSettings
import com.mailtabs.app.settings.SettingsState
import com.mailtabs.app.settings.SyncMode
import com.mailtabs.app.ui.components.SectionCard
import com.mailtabs.app.ui.components.SectionLabel
import com.mailtabs.app.ui.theme.PillShape
import com.mailtabs.app.ui.theme.Wikar
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    repo: MailRepository,
    status: PushStatus,
    settings: AppSettings,
    val keepAlive: KeepAlive,
) : ViewModel() {
    val accounts: StateFlow<List<AccountEntity>> =
        repo.accounts.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val push: StateFlow<Map<Long, AccountPushState>> = status.state
    val settings: StateFlow<SettingsState> =
        settings.state.stateIn(viewModelScope, SharingStarted.Eagerly, settings.cached)
}

/**
 * «Диагностика доставки»: видно, живо ли постоянное соединение каждого ящика, когда сервер
 * последний раз отвечал и сообщал о письме, сколько заняла доставка. Плюс кнопки системных
 * настроек, без которых Xiaomi и другие оболочки усыпляют фоновую работу.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit, vm: DiagnosticsViewModel = hiltViewModel()) {
    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val push by vm.push.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    // Разрешения могли изменить в системных настройках — перепроверяем при возврате.
    var batteryOk by remember { mutableStateOf(isIgnoringBattery(context)) }
    var exactOk by remember { mutableStateOf(vm.keepAlive.canExact()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryOk = isIgnoringBattery(context)
                exactOk = vm.keepAlive.canExact()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diag_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = Wikar.dimens.maxContentWidth)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp),
            ) {
                // ---------- Телефон ----------
                SectionLabel(stringResource(R.string.diag_phone))
                SectionCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CheckLine(
                            ok = settings.syncMode == SyncMode.INSTANT,
                            text = stringResource(
                                if (settings.syncMode == SyncMode.INSTANT) R.string.diag_mode_instant else R.string.diag_mode_periodic
                            ),
                        )
                        CheckLine(
                            ok = batteryOk,
                            text = stringResource(if (batteryOk) R.string.diag_battery_ok else R.string.diag_battery_bad),
                        )
                        CheckLine(
                            ok = exactOk,
                            text = stringResource(if (exactOk) R.string.diag_alarm_ok else R.string.diag_alarm_bad),
                        )
                        Text(
                            stringResource(
                                R.string.diag_network,
                                stringResource(if (vm.keepAlive.isCellular()) R.string.diag_net_cellular else R.string.diag_net_wifi),
                                vm.keepAlive.intervalMs() / 1000,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Wikar.colors.divider)
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!batteryOk) {
                            OutlinedButton(onClick = { requestIgnoreBattery(context) }, shape = PillShape) {
                                Icon(Icons.Default.BatteryChargingFull, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.diag_battery_button))
                            }
                        }
                        OutlinedButton(onClick = { openAutostart(context) }, shape = PillShape) {
                            Icon(Icons.Default.RocketLaunch, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.diag_autostart_button))
                        }
                        if (!exactOk && Build.VERSION.SDK_INT >= 31) {
                            OutlinedButton(onClick = { openExactAlarmSettings(context) }, shape = PillShape) {
                                Text(stringResource(R.string.diag_alarm_button))
                            }
                        }
                        Text(
                            stringResource(R.string.diag_xiaomi_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // ---------- Ящики ----------
                SectionLabel(stringResource(R.string.diag_accounts))
                if (settings.syncMode != SyncMode.INSTANT) {
                    SectionCard {
                        Text(
                            stringResource(R.string.diag_no_instant),
                            Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                } else {
                    accounts.forEach { a ->
                        SectionCard(Modifier.padding(bottom = 8.dp)) {
                            AccountStatus(a, push[a.id] ?: AccountPushState(), now)
                        }
                    }
                    Box(Modifier.fillMaxWidth().padding(16.dp)) {
                        OutlinedButton(onClick = { PushService.reconnect(context) }, shape = PillShape) {
                            Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.diag_reconnect))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountStatus(account: AccountEntity, s: AccountPushState, now: Long) {
    val (color, phase) = when (s.phase) {
        AccountPushState.Phase.LIVE -> Color(0xFF3FB950) to stringResource(R.string.diag_phase_live)
        AccountPushState.Phase.CONNECTING -> Color(0xFFD29922) to stringResource(R.string.diag_phase_connecting)
        AccountPushState.Phase.WAITING_RETRY -> MaterialTheme.colorScheme.error to stringResource(R.string.diag_phase_retry)
        AccountPushState.Phase.OFF -> MaterialTheme.colorScheme.outline to stringResource(R.string.diag_phase_off)
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(10.dp))
            Text(account.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(phase, style = MaterialTheme.typography.labelMedium, color = color)
        }
        Text(account.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.size(4.dp))
        InfoLine(R.string.diag_connected, ago(s.connectedAt, now))
        InfoLine(R.string.diag_alive, ago(s.lastAliveAt, now))
        InfoLine(R.string.diag_new_mail, ago(s.lastNewMailAt, now))
        if (s.lastDeliveryMs >= 0) {
            InfoLine(R.string.diag_delivery, stringResource(R.string.diag_seconds_fmt, s.lastDeliveryMs / 1000.0))
        }
        InfoLine(R.string.diag_reconnects, s.reconnects.toString())
        if (!s.idleSupported) {
            Text(stringResource(R.string.diag_no_idle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (s.lastError != null) {
            Text(
                stringResource(R.string.diag_last_error, ago(s.lastErrorAt, now), s.lastError),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun InfoLine(label: Int, value: String) {
    Row {
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CheckLine(ok: Boolean, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(10.dp).clip(CircleShape)
                .background(if (ok) Color(0xFF3FB950) else MaterialTheme.colorScheme.error)
        )
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ago(at: Long, now: Long): String {
    if (at <= 0) return "—"
    val sec = ((now - at) / 1000).coerceAtLeast(0)
    return when {
        sec < 60 -> stringResource(R.string.diag_ago_sec, sec)
        sec < 3600 -> stringResource(R.string.diag_ago_min, sec / 60)
        else -> stringResource(R.string.diag_ago_hour, sec / 3600)
    }
}

private fun isIgnoringBattery(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

@SuppressLint("BatteryLife")
private fun requestIgnoreBattery(context: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    if (!tryStart(context, direct)) tryStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
}

/** Автозапуск в MIUI/HyperOS; на других телефонах — карточка приложения. */
private fun openAutostart(context: Context) {
    val candidates = listOf(
        ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
    )
    for (c in candidates) {
        if (tryStart(context, Intent().setComponent(c))) return
    }
    tryStart(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
}

private fun openExactAlarmSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= 31) {
        tryStart(context, Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
    }
}

private fun tryStart(context: Context, intent: Intent): Boolean = runCatching {
    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}.isSuccess
