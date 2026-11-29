package com.mailtabs.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class Security { SSL, STARTTLS, NONE }

enum class FolderRole { INBOX, DRAFTS, SENT, SPAM, TRASH, ARCHIVE, OTHER }

enum class ActionType {
    SET_SEEN, SET_UNSEEN, SET_FLAGGED, SET_UNFLAGGED, MOVE, DELETE_PERMANENT,
    MARK_ALL_SEEN, MOVE_ALL, DELETE_ALL_PERMANENT,
}

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val email: String,
    val senderName: String,
    val imapHost: String,
    val imapPort: Int,
    val imapSecurity: Security,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpSecurity: Security,
    val username: String,
    val encryptedPassword: String,
    val saveSentCopy: Boolean = true,
    val position: Int = 0,
    /** Подпись, подставляется в новые письма, ответы и пересылки (с версии базы 2). */
    @ColumnInfo(defaultValue = "")
    val signature: String = "",
)

@Entity(
    tableName = "folders",
    primaryKeys = ["accountId", "fullName"],
    foreignKeys = [ForeignKey(
        entity = AccountEntity::class,
        parentColumns = ["id"],
        childColumns = ["accountId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("accountId")],
)
data class FolderEntity(
    val accountId: Long,
    val fullName: String,
    val name: String,
    val parent: String?,
    val depth: Int,
    val role: FolderRole,
    val selectable: Boolean,
    val unread: Int,
    val total: Int,
    val uidValidity: Long = 0,
    val position: Int = 0,
)

@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(
        entity = AccountEntity::class,
        parentColumns = ["id"],
        childColumns = ["accountId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [
        Index(value = ["accountId", "folder", "uid"], unique = true),
        Index("accountId"),
        Index(value = ["accountId", "threadKey"]),
    ],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val folder: String,
    val uid: Long,
    val messageIdHeader: String?,
    val refsHeader: String? = null,
    val fromName: String,
    val fromAddress: String,
    val toList: String,
    val ccList: String,
    val subject: String,
    val preview: String,
    val date: Long,
    val seen: Boolean,
    val flagged: Boolean,
    val hasAttachments: Boolean,
    /** Скрыто локально, пока висит Snackbar «Отменить». */
    val hidden: Boolean = false,
    val bodyHtml: String? = null,
    val bodyText: String? = null,
    /**
     * Ключ цепочки: Message-ID первого письма переписки (первый из References, иначе In-Reply-To,
     * иначе собственный Message-ID). null — заголовки ещё не загружены. С версии базы 4.
     */
    val threadKey: String? = null,
)

@Entity(
    tableName = "attachments",
    foreignKeys = [ForeignKey(
        entity = MessageEntity::class,
        parentColumns = ["id"],
        childColumns = ["messageId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("messageId")],
)
data class AttachmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: Long,
    /** Путь к части MIME-дерева, например "1.0". */
    val partPath: String,
    val fileName: String,
    val mimeType: String,
    val size: Long,
)

/** Офлайн-очередь действий, которые нужно применить на сервере по IMAP. */
@Entity(
    tableName = "pending_actions",
    foreignKeys = [ForeignKey(
        entity = AccountEntity::class,
        parentColumns = ["id"],
        childColumns = ["accountId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("accountId")],
)
data class PendingActionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val type: ActionType,
    val folder: String,
    /** UID письма; для *_ALL — максимальный UID, до которого применять. */
    val uid: Long = 0,
    val targetFolder: String? = null,
    val attempts: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

data class InboxUnread(val accountId: Long, val unread: Int)

data class LocalFlags(val uid: Long, val seen: Boolean, val flagged: Boolean)

data class MessageListItem(
    val id: Long,
    val accountId: Long,
    val folder: String,
    val uid: Long,
    val fromName: String,
    val fromAddress: String,
    val subject: String,
    val preview: String,
    val date: Long,
    val seen: Boolean,
    val flagged: Boolean,
    val hasAttachments: Boolean,
    val threadKey: String? = null,
)

/** Строка для поиска: элемент списка + получатели (по ним тоже ищем). */
data class SearchableMessage(
    @Embedded val item: MessageListItem,
    val toList: String,
)

enum class OutboxState { PENDING, SENDING, FAILED }

/**
 * Запланированное письмо («Отправить позже»). Готовое письмо целиком (с вложениями) лежит
 * файлом .eml в [emlPath] — отправка не зависит от черновика и временных файлов.
 */
@Entity(
    tableName = "outbox",
    foreignKeys = [ForeignKey(
        entity = AccountEntity::class,
        parentColumns = ["id"],
        childColumns = ["accountId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("accountId"), Index("sendAt")],
)
data class OutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    /** Когда отправить, epoch ms. */
    val sendAt: Long,
    val emlPath: String,
    val subject: String,
    val toList: String,
    /** Письмо было открыто из черновика — удалить черновик после отправки. */
    val draftMessageId: Long? = null,
    val state: OutboxState = OutboxState.PENDING,
    val attempts: Int = 0,
    val lastError: String? = null,
    /** Когда отправка взята в работу — защита от двойной отправки будильником и WorkManager. */
    val claimedAt: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

data class ThreadCount(val threadKey: String, val count: Int)
