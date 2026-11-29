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
        OutboxEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun folderDao(): FolderDao
    abstract fun messageDao(): MessageDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun pendingActionDao(): PendingActionDao
    abstract fun outboxDao(): OutboxDao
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

    /** 1.5: «Исходящие» — запланированные письма. SQL совпадает с тем, что генерирует Room. */
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `outbox` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`accountId` INTEGER NOT NULL, `sendAt` INTEGER NOT NULL, `emlPath` TEXT NOT NULL, " +
                    "`subject` TEXT NOT NULL, `toList` TEXT NOT NULL, `draftMessageId` INTEGER, " +
                    "`state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `lastError` TEXT, " +
                    "`claimedAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_accountId` ON `outbox` (`accountId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_sendAt` ON `outbox` (`sendAt`)")
        }
    }

    /** 1.6: цепочки писем. Ключ для старых писем догружается при синхронизации. */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE messages ADD COLUMN threadKey TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_accountId_threadKey` ON `messages` (`accountId`, `threadKey`)")
        }
    }

    val ALL = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
}
