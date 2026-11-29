package com.mailtabs.app.push

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.AccountEntity
import com.mailtabs.app.di.AppEntryPoint
import com.mailtabs.app.settings.AppSettings
import com.mailtabs.app.settings.SyncMode
import dagger.hilt.android.EntryPointAccessors
import com.sun.mail.imap.IMAPFolder
import dagger.hilt.android.AndroidEntryPoint
import javax.mail.Folder
import javax.mail.Message
import javax.mail.event.MessageCountAdapter
import javax.mail.event.MessageCountEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

/**
 * Foreground-сервис: на каждый ящик держит IMAP-соединение с IDLE на INBOX.
 * Тип remoteMessaging (Android 14+): не имеет 6-часового лимита dataSync из Android 15
 * и разрешён к запуску из BOOT_COMPLETED.
 */
@AndroidEntryPoint
class PushService : Service() {

    @Inject lateinit var repo: MailRepository
    @Inject lateinit var notifier: Notifier
    @Inject lateinit var settings: AppSettings
    @Inject lateinit var status: PushStatus
    @Inject lateinit var keepAlive: KeepAlive

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loops = HashMap<Long, Pair<AccountEntity, Job>>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNetwork: Network? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground()
        scope.launch {
            // В режиме «Мгновенно» IDLE держим для всех ящиков: мгновенная доставка не зависит
            // от уведомлений (их Notifier проверяет сам).
            combine(repo.accounts, settings.state) { accounts, s ->
                if (s.syncMode != SyncMode.INSTANT) emptyList() else accounts
            }.distinctUntilChanged().collect { list -> reconcile(list) }
        }
        registerNetworkCallback()
        keepAlive.scheduleNext()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (intent?.action == ACTION_RECONNECT) restartAll()
        return START_STICKY
    }

    override fun onDestroy() {
        networkCallback?.let {
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        }
        scope.cancel()
        keepAlive.cancel()
        status.clear()
        super.onDestroy()
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        ServiceCompat.startForeground(this, Notifier.SERVICE_NOTIFICATION_ID, notifier.serviceNotification(), type)
    }

    private fun reconcile(accounts: List<AccountEntity>) {
        if (accounts.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        synchronized(loops) {
            val ids = accounts.map { it.id }.toSet()
            loops.keys.filter { it !in ids }.forEach {
                loops.remove(it)?.second?.cancel()
                status.remove(it)
            }
            for (a in accounts) {
                val cur = loops[a.id]
                if (cur == null || cur.first != a.copy(position = cur.first.position)) {
                    cur?.second?.cancel()
                    loops[a.id] = a to scope.launch { idleLoop(a) }
                }
            }
        }
    }

    private fun restartAll() = synchronized(loops) {
        for ((id, pair) in loops.toMap()) {
            pair.second.cancel()
            loops[id] = pair.first to scope.launch { idleLoop(pair.first) }
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val previous = lastNetwork
                lastNetwork = network
                // Сеть сменилась (Wi-Fi <-> мобильная) — старые сокеты мертвы, переподключаемся,
                // заодно пересчитается интервал проверки.
                if (previous != null && previous != network) restartAll()
                keepAlive.scheduleNext()
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }.onSuccess { networkCallback = cb }
    }

    private suspend fun idleLoop(account: AccountEntity) {
        var attempt = 0
        while (coroutineContext.isActive) {
            try {
                status.update(account.id) { it.copy(phase = AccountPushState.Phase.CONNECTING) }
                runCatching { repo.syncFolder(account.id, INBOX, notify = true) }
                idleSession(account)
                attempt = 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "IDLE ${account.name}: ${e.message}")
                val now = System.currentTimeMillis()
                status.update(account.id) { it.copy(lastError = e.message ?: e.javaClass.simpleName, lastErrorAt = now) }
            }
            // Первые попытки — почти сразу (обрыв сокета — обычное дело), дальше реже.
            val wait = RETRY_DELAYS_MS.getOrElse(attempt) { RETRY_DELAYS_MS.last() }
            attempt++
            status.update(account.id) {
                it.copy(phase = AccountPushState.Phase.WAITING_RETRY, reconnects = it.reconnects + 1)
            }
            delay(wait)
        }
    }

    /** Одна IDLE-сессия; возвращается или бросает исключение при обрыве соединения. */
    private suspend fun idleSession(account: AccountEntity) {
        val interval = keepAlive.intervalMs()
        val store = repo.openIdleStore(account, readTimeoutMs = KeepAlive.readTimeoutFor(interval))
        try {
            val inbox = store.getFolder(INBOX) as IMAPFolder
            inbox.open(Folder.READ_ONLY)
            val newMail = Channel<Array<Message>>(Channel.UNLIMITED)
            inbox.addMessageCountListener(object : MessageCountAdapter() {
                override fun messagesAdded(e: MessageCountEvent) {
                    val now = System.currentTimeMillis()
                    status.update(account.id) { it.copy(lastNewMailAt = now, lastAliveAt = now) }
                    newMail.trySend(e.messages)
                }
            })
            val supportsIdle = store.hasCapability("IDLE")
            val now = System.currentTimeMillis()
            status.update(account.id) {
                it.copy(
                    phase = AccountPushState.Phase.LIVE, connectedAt = now, lastAliveAt = now,
                    idleSupported = supportsIdle, keepAliveMs = interval,
                )
            }
            val noopLock = Mutex()
            var lastNoop = 0L
            suspend fun keepAliveNow(): Unit = noopLock.withLock {
                if (System.currentTimeMillis() - lastNoop < MIN_NOOP_GAP_MS) return@withLock
                lastNoop = System.currentTimeMillis()
                // NOOP прерывает IDLE; ошибка здесь значит, что соединение мертво — его добьёт поток IDLE.
                runCatching { noop(inbox) }.onSuccess {
                    val t = System.currentTimeMillis()
                    status.update(account.id) { it.copy(lastAliveAt = t) }
                }
                if (!supportsIdle) runCatching { repo.syncFolder(account.id, INBOX, notify = true) }
                Unit
            }
            coroutineScope {
                launch {
                    for (batch in newMail) {
                        val started = System.currentTimeMillis()
                        // Быстрый путь — через это же соединение; если неприменим — обычная синхронизация.
                        val fast = runCatching { repo.ingestFromIdle(account, inbox, batch) }
                            .onFailure { Log.w(TAG, "fast ingest ${account.name}: ${it.message}") }
                            .getOrNull()
                        if (fast == null) runCatching { repo.syncFolder(account.id, INBOX, notify = true) }
                        val took = System.currentTimeMillis() - started
                        status.update(account.id) { it.copy(lastDeliveryMs = took) }
                    }
                }
                launch {
                    // Пока телефон не спит — проверяем по таймеру.
                    while (true) {
                        delay(if (supportsIdle) interval else POLL_MS)
                        keepAliveNow()
                    }
                }
                launch {
                    // Во сне таймер стоит — будит AlarmManager (см. KeepAlive).
                    keepAlive.ticks.collect { keepAliveNow() }
                }
                launch {
                    try {
                        awaitCancellation()
                    } finally {
                        runCatching { noop(inbox) }
                    }
                }
                try {
                    while (isActive && inbox.isOpen && store.isConnected) {
                        if (supportsIdle) inbox.idle() else delay(POLL_MS)
                        status.update(account.id) { it.copy(lastAliveAt = System.currentTimeMillis()) }
                    }
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
        } finally {
            runCatching { store.close() }
        }
    }

    private fun noop(f: IMAPFolder) {
        f.doCommand { p ->
            p.simpleCommand("NOOP", null)
            null
        }
    }

    companion object {
        private const val TAG = "PushService"
        private const val INBOX = "INBOX"
        private const val POLL_MS = 2 * 60_000L
        private const val MIN_NOOP_GAP_MS = 30_000L
        private val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 15_000, 30_000, 60_000, 2 * 60_000, 5 * 60_000)

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, PushService::class.java))
            } catch (e: Exception) {
                // Android 12+: запуск FGS из фона запрещён — попробуем при следующем открытии приложения.
                Log.w(TAG, "Cannot start push service: ${e.message}")
            }
        }

        private const val ACTION_RECONNECT = "com.mailtabs.app.action.RECONNECT"

        /** Кнопка «Переподключить» на экране диагностики. */
        fun reconnect(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context, Intent(context, PushService::class.java).setAction(ACTION_RECONNECT),
                )
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PushService::class.java))
        }
    }
}

/** После перезагрузки/обновления запускает выбранный в настройках механизм получения писем. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val ep = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
                val pending = goAsync()
                ep.repository().scope.launch {
                    try {
                        runCatching { ep.syncController().apply(startService = true) }
                        // Будильники не переживают перезагрузку: отложенные письма и напоминания — заново.
                        runCatching { ep.outboxScheduler().reschedule() }
                        runCatching { ep.notesRepository().rescheduleAll() }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
