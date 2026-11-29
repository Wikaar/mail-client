package com.mailtabs.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY position, id")
    fun observeAll(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts ORDER BY position, id")
    suspend fun getAll(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun get(id: Long): AccountEntity?

    @Insert
    suspend fun insert(account: AccountEntity): Long

    @Update
    suspend fun update(account: AccountEntity)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface FolderDao {
    @Query("SELECT * FROM folders WHERE accountId = :accountId ORDER BY position")
    fun observe(accountId: Long): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders WHERE accountId = :accountId ORDER BY position")
    suspend fun getAll(accountId: Long): List<FolderEntity>

    @Query("SELECT * FROM folders WHERE accountId = :accountId AND fullName = :fullName")
    suspend fun get(accountId: Long, fullName: String): FolderEntity?

    @Query("SELECT * FROM folders WHERE accountId = :accountId AND role = :role LIMIT 1")
    suspend fun byRole(accountId: Long, role: String): FolderEntity?

    @Query("SELECT accountId, unread FROM folders WHERE role = 'INBOX'")
    fun observeInboxUnread(): Flow<List<InboxUnread>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(folders: List<FolderEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(folder: FolderEntity)

    @Query("DELETE FROM folders WHERE accountId = :accountId AND fullName = :fullName")
    suspend fun delete(accountId: Long, fullName: String)

    @Query(
        "UPDATE folders SET unread = :unread, total = :total, uidValidity = :uidValidity " +
            "WHERE accountId = :accountId AND fullName = :fullName"
    )
    suspend fun updateSyncState(accountId: Long, fullName: String, unread: Int, total: Int, uidValidity: Long)

    @Query(
        "UPDATE folders SET unread = MAX(0, unread + :unreadDelta), total = MAX(0, total + :totalDelta) " +
            "WHERE accountId = :accountId AND fullName = :fullName"
    )
    suspend fun adjustCounts(accountId: Long, fullName: String, unreadDelta: Int, totalDelta: Int)

    @Query("UPDATE folders SET unread = :unread, total = :total WHERE accountId = :accountId AND fullName = :fullName")
    suspend fun setCounts(accountId: Long, fullName: String, unread: Int, total: Int)
}

@Dao
interface MessageDao {
    @Query(
        "SELECT id, accountId, folder, uid, fromName, fromAddress, subject, preview, date, seen, flagged, hasAttachments, threadKey " +
            "FROM messages WHERE accountId = :accountId AND folder = :folder AND hidden = 0 ORDER BY date DESC"
    )
    fun observeFolder(accountId: Long, folder: String): Flow<List<MessageListItem>>

    @Query("SELECT * FROM messages WHERE id = :id")
    fun observe(id: Long): Flow<MessageEntity?>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: Long): MessageEntity?

    @Query("SELECT uid, seen, flagged FROM messages WHERE accountId = :accountId AND folder = :folder")
    suspend fun flagsForFolder(accountId: Long, folder: String): List<LocalFlags>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(messages: List<MessageEntity>): List<Long>

    @Query("UPDATE messages SET seen = :seen, flagged = :flagged WHERE accountId = :accountId AND folder = :folder AND uid = :uid")
    suspend fun updateFlags(accountId: Long, folder: String, uid: Long, seen: Boolean, flagged: Boolean)

    @Query("DELETE FROM messages WHERE accountId = :accountId AND folder = :folder AND uid IN (:uids)")
    suspend fun deleteUids(accountId: Long, folder: String, uids: List<Long>)

    @Query("DELETE FROM messages WHERE accountId = :accountId AND folder = :folder")
    suspend fun deleteFolder(accountId: Long, folder: String)

    @Query("UPDATE messages SET preview = :preview, hasAttachments = :hasAttachments WHERE accountId = :accountId AND folder = :folder AND uid = :uid")
    suspend fun setPreview(accountId: Long, folder: String, uid: Long, preview: String, hasAttachments: Boolean)

    @Query("UPDATE messages SET seen = :seen WHERE id = :id")
    suspend fun setSeen(id: Long, seen: Boolean)

    @Query("UPDATE messages SET flagged = :flagged WHERE id = :id")
    suspend fun setFlagged(id: Long, flagged: Boolean)

    @Query("UPDATE messages SET hidden = :hidden WHERE id = :id")
    suspend fun setHidden(id: Long, hidden: Boolean)

    @Query("UPDATE messages SET hidden = 0 WHERE accountId = :accountId AND hidden = 1")
    suspend fun unhideAll(accountId: Long)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE messages SET bodyHtml = :html, bodyText = :text, refsHeader = :refs WHERE id = :id")
    suspend fun setBody(id: Long, html: String?, text: String?, refs: String?)

    @Query("UPDATE messages SET seen = 1 WHERE accountId = :accountId AND folder = :folder")
    suspend fun markAllSeen(accountId: Long, folder: String)

    @Query("SELECT MAX(uid) FROM messages WHERE accountId = :accountId AND folder = :folder")
    suspend fun maxUid(accountId: Long, folder: String): Long?

    /**
     * Все письма ящика для поиска. Фильтрация — в Kotlin: LIKE в SQLite не различает регистр
     * только для латиницы, а искать нужно и по-русски.
     */
    @Query(
        "SELECT id, accountId, folder, uid, fromName, fromAddress, subject, preview, date, seen, flagged, hasAttachments, threadKey, toList " +
            "FROM messages WHERE accountId = :accountId AND hidden = 0 ORDER BY date DESC"
    )
    fun observeSearchable(accountId: Long): Flow<List<SearchableMessage>>

    @Query("SELECT uid FROM messages WHERE accountId = :accountId AND folder = :folder")
    suspend fun uids(accountId: Long, folder: String): List<Long>

    // ---------- Цепочки ----------

    /** Письма папки, у которых ещё нет ключа цепочки (сохранены до 1.6). */
    @Query("SELECT uid FROM messages WHERE accountId = :accountId AND folder = :folder AND threadKey IS NULL")
    suspend fun uidsWithoutThread(accountId: Long, folder: String): List<Long>

    @Query("UPDATE messages SET threadKey = :key, refsHeader = COALESCE(:refs, refsHeader) WHERE accountId = :accountId AND folder = :folder AND uid = :uid")
    suspend fun setThread(accountId: Long, folder: String, uid: Long, key: String, refs: String?)

    /**
     * Сколько писем в каждой цепочке ящика (все папки, кроме Корзины и Спама) — только цепочки из 2+ писем.
     */
    @Query(
        "SELECT threadKey, COUNT(*) AS count FROM messages WHERE accountId = :accountId AND threadKey IS NOT NULL " +
            "AND hidden = 0 AND folder NOT IN (SELECT fullName FROM folders WHERE accountId = :accountId AND role IN ('TRASH', 'SPAM')) " +
            "GROUP BY threadKey HAVING COUNT(*) > 1"
    )
    fun observeThreadCounts(accountId: Long): Flow<List<ThreadCount>>

    /** Вся переписка по порядку (без Корзины и Спама). */
    @Query(
        "SELECT id, accountId, folder, uid, fromName, fromAddress, subject, preview, date, seen, flagged, hasAttachments, threadKey " +
            "FROM messages WHERE accountId = :accountId AND threadKey = :key AND hidden = 0 " +
            "AND folder NOT IN (SELECT fullName FROM folders WHERE accountId = :accountId AND role IN ('TRASH', 'SPAM')) " +
            "ORDER BY date"
    )
    fun observeThread(accountId: Long, key: String): Flow<List<MessageListItem>>

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun getMany(ids: List<Long>): List<MessageEntity>

    @Query("UPDATE messages SET hidden = :hidden WHERE id IN (:ids)")
    suspend fun setHiddenMany(ids: List<Long>, hidden: Boolean)

    @Query("SELECT COUNT(*) FROM messages WHERE accountId = :accountId AND folder = :folder AND hidden = 0")
    suspend fun count(accountId: Long, folder: String): Int
}

@Dao
interface AttachmentDao {
    @Query("SELECT * FROM attachments WHERE messageId = :messageId ORDER BY id")
    fun observe(messageId: Long): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun get(id: Long): AttachmentEntity?

    @Insert
    suspend fun insertAll(attachments: List<AttachmentEntity>)

    @Query("DELETE FROM attachments WHERE messageId = :messageId")
    suspend fun deleteFor(messageId: Long)
}

@Dao
interface PendingActionDao {
    @Insert
    suspend fun insert(action: PendingActionEntity): Long

    @Query("SELECT * FROM pending_actions WHERE accountId = :accountId ORDER BY id")
    suspend fun getAll(accountId: Long): List<PendingActionEntity>

    @Query("DELETE FROM pending_actions WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE pending_actions SET attempts = attempts + 1 WHERE id = :id")
    suspend fun incAttempts(id: Long)

    @Query("SELECT COUNT(*) FROM pending_actions WHERE accountId = :accountId AND folder = :folder")
    suspend fun countForFolder(accountId: Long, folder: String): Int
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM outbox WHERE accountId = :accountId ORDER BY sendAt")
    fun observe(accountId: Long): Flow<List<OutboxEntity>>

    @Query("SELECT COUNT(*) FROM outbox WHERE accountId = :accountId")
    fun observeCount(accountId: Long): Flow<Int>

    @Query("SELECT * FROM outbox WHERE id = :id")
    suspend fun get(id: Long): OutboxEntity?

    @Insert
    suspend fun insert(item: OutboxEntity): Long

    @Query("DELETE FROM outbox WHERE id = :id")
    suspend fun delete(id: Long)

    /** Письма, которым пора уйти (кроме окончательно не отправленных). */
    @Query("SELECT * FROM outbox WHERE state != 'FAILED' AND sendAt <= :now ORDER BY sendAt")
    suspend fun due(now: Long): List<OutboxEntity>

    /** Берёт письмо в работу; 0 — его уже отправляет другой путь (будильник или WorkManager). */
    @Query(
        "UPDATE outbox SET state = 'SENDING', claimedAt = :now WHERE id = :id AND " +
            "(state = 'PENDING' OR (state = 'SENDING' AND claimedAt < :staleBefore))"
    )
    suspend fun claim(id: Long, now: Long, staleBefore: Long): Int

    @Query("UPDATE outbox SET state = 'PENDING', attempts = attempts + 1, lastError = :error WHERE id = :id")
    suspend fun release(id: Long, error: String?)

    @Query("UPDATE outbox SET state = 'FAILED', attempts = attempts + 1, lastError = :error WHERE id = :id")
    suspend fun markFailed(id: Long, error: String?)

    @Query("UPDATE outbox SET sendAt = :at, state = 'PENDING', attempts = 0, lastError = NULL WHERE id = :id")
    suspend fun reschedule(id: Long, at: Long)

    @Query("SELECT MIN(sendAt) FROM outbox WHERE state != 'FAILED'")
    suspend fun nextSendAt(): Long?
}
