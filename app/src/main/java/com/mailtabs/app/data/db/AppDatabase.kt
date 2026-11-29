package com.mailtabs.app.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        AccountEntity::class,
        FolderEntity::class,
        MessageEntity::class,
        AttachmentEntity::class,
        PendingActionEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun folderDao(): FolderDao
    abstract fun messageDao(): MessageDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun pendingActionDao(): PendingActionDao
}

/**
 * Миграции базы. ВАЖНО: в AppModule стоит fallbackToDestructiveMigration — без миграции смена
 * версии стёрла бы ящики и письма. Каждое изменение схемы — только с миграцией здесь.
 */
object Migrations {
    /** 1.4: подпись ящика. */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE accounts ADD COLUMN signature TEXT NOT NULL DEFAULT ''")
        }
    }

    val ALL = arrayOf(MIGRATION_1_2)
}
