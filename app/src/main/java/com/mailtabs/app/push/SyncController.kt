package com.mailtabs.app.push

import android.content.Context
import com.mailtabs.app.data.db.AppDatabase
import com.mailtabs.app.settings.AppSettings
import com.mailtabs.app.settings.SyncMode
import com.mailtabs.app.work.WorkScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Включает нужный механизм получения писем по настройкам:
 * «Мгновенно» — foreground-сервис с IMAP IDLE, «Каждые 15 минут» — PeriodicWorkRequest.
 * «Мгновенно» работает для всех ящиков (даже без уведомлений — чтобы письма сразу были в списке);
 * периодическая задача нужна только ради уведомлений.
 */
@Singleton
class SyncController @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val settings: AppSettings,
    private val db: AppDatabase,
    private val scheduler: WorkScheduler,
) {
    /** @param startService false — когда приложение не на экране и запуск FGS запрещён. */
    suspend fun apply(startService: Boolean = true) {
        val s = settings.current()
        val accounts = db.accountDao().getAll()
        when {
            accounts.isEmpty() -> {
                scheduler.cancelPeriodic()
                PushService.stop(ctx)
            }
            s.syncMode == SyncMode.PERIODIC -> {
                PushService.stop(ctx)
                if (accounts.any { s.notifyFor(it.id) }) scheduler.schedulePeriodic() else scheduler.cancelPeriodic()
            }
            else -> {
                scheduler.cancelPeriodic()
                if (startService) PushService.start(ctx)
            }
        }
    }
}
