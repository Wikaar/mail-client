package com.mailtabs.app.data.notes

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.DateFormat
import com.mailtabs.app.R
import com.mailtabs.app.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.launch
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/** Будильники напоминаний заметок: один будильник на заметку (requestCode — id заметки). */
@Singleton
class ReminderScheduler @Inject constructor(@ApplicationContext private val ctx: Context) {
    private val alarms get() = ctx.getSystemService(AlarmManager::class.java)

    fun schedule(note: NoteEntity) {
        val at = note.remindAt()
        if (at == null || at <= System.currentTimeMillis()) {
            cancel(note.id)
            return
        }
        val pi = intent(note.id)
        runCatching {
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        }
    }

    fun cancel(noteId: Long) {
        runCatching { alarms.cancel(intent(noteId)) }
    }

    private fun intent(noteId: Long): PendingIntent = PendingIntent.getBroadcast(
        ctx, (noteId % Int.MAX_VALUE).toInt(),
        Intent(ctx, ReminderReceiver::class.java).putExtra(EXTRA_NOTE_ID, noteId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val EXTRA_NOTE_ID = "noteId"
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val noteId = intent.getLongExtra(ReminderScheduler.EXTRA_NOTE_ID, -1L)
        if (noteId <= 0) return
        val ep = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
        val pending = goAsync()
        ep.repository().scope.launch {
            try {
                // Заметку могли удалить или изменить — показываем то, что есть сейчас.
                val note = ep.notesRepository().get(noteId) ?: return@launch
                if (note.remindBefore == null) return@launch
                val t = note.timeMinutes
                val whenText = if (t == null) {
                    ep.strings().get(R.string.note_all_day)
                } else {
                    val d = Date(note.remindAt()!! + note.remindBefore * 60_000L)
                    DateFormat.getTimeFormat(context).format(d)
                }
                ep.notifier().notifyReminder(note.id, note.day, note.title, note.text, whenText)
            } finally {
                pending.finish()
            }
        }
    }
}
