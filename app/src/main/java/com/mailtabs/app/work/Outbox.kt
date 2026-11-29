package com.mailtabs.app.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.AppDatabase
import com.mailtabs.app.di.AppEntryPoint
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Планирует отправку писем из «Исходящих».
 *
 * Два пути, чтобы письмо ушло вовремя и точно ушло:
 *  1. Точный будильник AlarmManager будит телефон в назначенную минуту — ресивер сразу отправляет.
 *  2. WorkManager с ожиданием сети — запасной путь: если в ту минуту не было интернета или
 *     отправка сорвалась, письмо уйдёт, как только связь появится.
 * Двойная отправка исключена: письмо берётся в работу атомарно (OutboxDao.claim).
 */
@Singleton
class OutboxScheduler @Inject constructor(
    @ApplicationContext private val ctx: Context,
    db: AppDatabase,
) {
    private val dao = db.outboxDao()
    private val alarms get() = ctx.getSystemService(AlarmManager::class.java)

    suspend fun reschedule() {
        val next = dao.nextSendAt()
        if (next == null) {
            runCatching { alarms.cancel(alarmIntent()) }
            WorkManager.getInstance(ctx).cancelUniqueWork(WORK)
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarmIntent())
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, alarmIntent())
            }
        }
        val delay = (next - System.currentTimeMillis()).coerceAtLeast(0)
        val req = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, req)
    }

    private fun alarmIntent(): PendingIntent = PendingIntent.getBroadcast(
        ctx, 1, Intent(ctx, OutboxAlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private companion object {
        const val WORK = "outbox_send"
    }
}

/** Будильник «пора отправлять»: телефон проснулся — отправляем сразу, не дожидаясь WorkManager. */
class OutboxAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ep = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
        val wake = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WikarMail:outbox")
        wake?.acquire(60_000L)
        val pending = goAsync()
        ep.repository().scope.launch {
            try {
                withTimeoutOrNull(45_000L) { runCatching { ep.repository().sendDueOutbox() } }
                runCatching { ep.outboxScheduler().reschedule() }
            } finally {
                runCatching { if (wake?.isHeld == true) wake.release() }
                pending.finish()
            }
        }
    }
}

@HiltWorker
class OutboxWorker @AssistedInject constructor(
    @Assisted ctx: Context,
    @Assisted params: WorkerParameters,
    private val repo: MailRepository,
    private val scheduler: OutboxScheduler,
) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val done = runCatching { repo.sendDueOutbox() }.getOrDefault(false)
        if (done) runCatching { scheduler.reschedule() }
        return if (done) Result.success() else Result.retry()
    }
}
