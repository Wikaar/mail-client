package com.mailtabs.app.push

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Будильник для проверки IDLE-соединений.
 *
 * Обычный `delay` в корутине не срабатывает, пока телефон спит (Doze): процессор остановлен,
 * NOOP не уходит, оператор или роутер тихо рвут соединение — и письма приходят только после
 * пробуждения. AlarmManager будит телефон, ресивер берёт короткий wakelock и сообщает
 * сервису, что пора проверить соединения.
 */
@Singleton
class KeepAlive @Inject constructor(@ApplicationContext private val ctx: Context) {

    private val _ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val ticks: SharedFlow<Unit> = _ticks.asSharedFlow()

    private val alarms get() = ctx.getSystemService(AlarmManager::class.java)

    /** Мобильная сеть — NAT операторов рвёт молчащие соединения быстро, проверяем чаще. */
    fun isCellular(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    fun intervalMs(): Long = if (isCellular()) CELLULAR_MS else WIFI_MS

    fun canExact(): Boolean = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()

    fun scheduleNext() {
        val at = SystemClock.elapsedRealtime() + intervalMs()
        val pi = pendingIntent()
        runCatching {
            if (canExact()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        }
    }

    fun cancel() {
        runCatching { alarms.cancel(pendingIntent()) }
    }

    internal fun tick() {
        _ticks.tryEmit(Unit)
    }

    private fun pendingIntent(): PendingIntent = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, KeepAliveReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val CELLULAR_MS = 2 * 60_000L + 30_000L
        const val WIFI_MS = 5 * 60_000L

        /** Таймаут чтения сокета: если сервер молчит дольше — соединение считаем мёртвым. */
        fun readTimeoutFor(intervalMs: Long): Int = (intervalMs + 45_000L).toInt()
    }
}

class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
            context.applicationContext, com.mailtabs.app.di.AppEntryPoint::class.java,
        )
        // Сеть и сокет нужны на несколько секунд — держим процессор, wakelock отпустится сам.
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WikarMail:keepalive")?.acquire(20_000L)
        val keepAlive = ep.keepAlive()
        keepAlive.tick()
        keepAlive.scheduleNext()
    }
}
