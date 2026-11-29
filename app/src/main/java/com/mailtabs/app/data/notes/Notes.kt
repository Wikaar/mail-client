package com.mailtabs.app.data.notes

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Заметки календаря. Отдельная база notes.db: почтовая mail.db не меняется
 * (у неё destructive-миграция, и любая правка схемы стёрла бы ящики).
 */
@Entity(tableName = "notes", indices = [Index("day")])
data class NoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** LocalDate.toEpochDay(). */
    val day: Long,
    /** Минуты от начала дня; null — без времени. */
    val timeMinutes: Int? = null,
    val title: String,
    val text: String = "",
    /** Индекс цветной метки (0..4). */
    val color: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * Напоминание: за сколько минут до времени заметки (0 — в момент); null — без напоминания.
     * У заметки без времени отсчёт идёт от 9:00 этого дня. С версии базы 2.
     */
    val remindBefore: Int? = null,
) {
    /** Момент напоминания (epoch ms) или null. */
    fun remindAt(zone: ZoneId = ZoneId.systemDefault()): Long? {
        val before = remindBefore ?: return null
        val base = LocalDate.ofEpochDay(day).atStartOfDay(zone).plusMinutes((timeMinutes ?: DEFAULT_REMIND_MINUTES).toLong())
        return base.minusMinutes(before.toLong()).toInstant().toEpochMilli()
    }

    companion object {
        /** Заметка без времени напоминает в 9:00. */
        const val DEFAULT_REMIND_MINUTES = 9 * 60
    }
}

@Dao
interface NoteDao {
    @Query("SELECT * FROM notes WHERE day BETWEEN :fromDay AND :toDay ORDER BY day, timeMinutes IS NOT NULL, timeMinutes, id")
    fun observeRange(fromDay: Long, toDay: Long): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes WHERE id = :id")
    suspend fun get(id: Long): NoteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(note: NoteEntity): Long

    @Query("DELETE FROM notes WHERE id = :id")
    suspend fun delete(id: Long)

    /** Заметки с напоминаниями начиная с дня [fromDay] — для восстановления будильников после перезагрузки. */
    @Query("SELECT * FROM notes WHERE remindBefore IS NOT NULL AND day >= :fromDay")
    suspend fun withReminders(fromDay: Long): List<NoteEntity>
}

@Database(entities = [NoteEntity::class], version = 2, exportSchema = false)
abstract class NotesDatabase : RoomDatabase() {
    abstract fun noteDao(): NoteDao

    companion object {
        /** 1.5: напоминания. Заметки сохраняются. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notes ADD COLUMN remindBefore INTEGER")
            }
        }
    }
}

@Singleton
class NotesRepository @Inject constructor(db: NotesDatabase, private val reminders: ReminderScheduler) {
    private val dao = db.noteDao()

    fun range(fromDay: Long, toDay: Long): Flow<List<NoteEntity>> = dao.observeRange(fromDay, toDay)

    suspend fun get(id: Long): NoteEntity? = dao.get(id)

    suspend fun save(note: NoteEntity): Long {
        val id = dao.upsert(note.copy(updatedAt = System.currentTimeMillis()))
        val saved = note.copy(id = if (note.id > 0) note.id else id)
        reminders.schedule(saved)
        return saved.id
    }

    suspend fun delete(id: Long) {
        dao.delete(id)
        reminders.cancel(id)
    }

    /** После перезагрузки телефона будильники пропадают — ставим заново. */
    suspend fun rescheduleAll() {
        val today = LocalDate.now().toEpochDay()
        for (n in dao.withReminders(today - 1)) reminders.schedule(n)
    }
}
