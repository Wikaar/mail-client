package com.mailtabs.app.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import com.mailtabs.app.R
import com.mailtabs.app.data.crypto.PasswordCipher
import com.mailtabs.app.data.db.AccountEntity
import com.mailtabs.app.data.db.ActionType
import com.mailtabs.app.data.db.AppDatabase
import com.mailtabs.app.data.db.AttachmentEntity
import com.mailtabs.app.data.db.FolderEntity
import com.mailtabs.app.data.db.FolderRole
import com.mailtabs.app.data.db.MessageEntity
import com.mailtabs.app.data.db.MessageListItem
import com.mailtabs.app.data.db.OutboxEntity
import com.mailtabs.app.data.db.PendingActionEntity
import com.mailtabs.app.data.mail.ImapOps
import com.mailtabs.app.data.mail.MailParser
import com.mailtabs.app.data.mail.MailSessions
import com.mailtabs.app.data.mail.MimeComposer
import com.mailtabs.app.push.Notifier
import com.mailtabs.app.settings.Strings
import com.mailtabs.app.work.OutboxScheduler
import com.mailtabs.app.work.WorkScheduler
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.mail.AuthenticationFailedException
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.FolderNotFoundException
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.UIDFolder
import javax.mail.search.BodyTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.OrTerm
import javax.mail.search.RecipientStringTerm
import javax.mail.search.SearchTerm
import javax.mail.search.SubjectTerm
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

class MailException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class OutgoingMail(
    val accountId: Long,
    val to: String,
    val cc: String,
    val subject: String,
    val body: String,
    val inReplyTo: String? = null,
    val references: String? = null,
    val attachments: List<ComposeAttachment> = emptyList(),
    /** Письмо открыто из черновика: после отправки/пересохранения старую версию удалить. */
    val draftMessageId: Long? = null,
)

@Singleton
class MailRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: AppDatabase,
    private val cipher: PasswordCipher,
    private val scheduler: WorkScheduler,
    private val notifier: Notifier,
    private val strings: Strings,
    private val attachmentStore: ComposeAttachmentStore,
    private val outboxScheduler: OutboxScheduler,
) {
    private val accountDao = db.accountDao()
    private val folderDao = db.folderDao()
    private val messageDao = db.messageDao()
    private val attachmentDao = db.attachmentDao()
    private val pendingDao = db.pendingActionDao()
    private val outboxDao = db.outboxDao()

    /** Скоуп для действий, которые должны пережить экран (удаление после Snackbar и т.п.). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val locks = ConcurrentHashMap<Long, Mutex>()
    private fun lock(accountId: Long) = locks.getOrPut(accountId) { Mutex() }

    // ---------- Наблюдение ----------

    val accounts: Flow<List<AccountEntity>> = accountDao.observeAll()

    val inboxUnread: Flow<Map<Long, Int>> =
        folderDao.observeInboxUnread().map { list -> list.associate { it.accountId to it.unread } }

    fun folders(accountId: Long): Flow<List<FolderEntity>> = folderDao.observe(accountId)
    fun messages(accountId: Long, folder: String): Flow<List<MessageListItem>> = messageDao.observeFolder(accountId, folder)
    fun observeMessage(id: Long): Flow<MessageEntity?> = messageDao.observe(id)
    fun attachments(messageId: Long): Flow<List<AttachmentEntity>> = attachmentDao.observe(messageId)

    suspend fun getMessage(id: Long) = messageDao.get(id)
    suspend fun getAccount(id: Long) = accountDao.get(id)
    suspend fun allAccounts() = accountDao.getAll()
    suspend fun folder(accountId: Long, fullName: String) = folderDao.get(accountId, fullName)
    suspend fun localCount(accountId: Long, folder: String) = messageDao.count(accountId, folder)

    fun password(account: AccountEntity): String = cipher.decrypt(account.encryptedPassword)

    suspend fun <T> withStore(
        account: AccountEntity,
        readTimeoutMs: Int = 60_000,
        block: suspend (IMAPStore) -> T,
    ): T = withContext(Dispatchers.IO) {
        val store = try {
            MailSessions.connectImap(account, password(account), readTimeoutMs)
        } catch (e: AuthenticationFailedException) {
            throw MailException(strings.get(R.string.err_auth_failed, account.name), e)
        } catch (e: MessagingException) {
            throw MailException(strings.get(R.string.err_no_connection, account.name, e.message.orEmpty()), e)
        }
        try {
            block(store)
        } finally {
            runCatching { store.close() }
        }
    }

    fun openIdleStore(account: AccountEntity, readTimeoutMs: Int): IMAPStore =
        MailSessions.connectImap(account, password(account), readTimeoutMs)

    // ---------- Ящики ----------

    suspend fun testConnection(account: AccountEntity, password: String) = withContext(Dispatchers.IO) {
        try {
            MailSessions.connectImap(account, password, 30_000).close()
        } catch (e: AuthenticationFailedException) {
            throw MailException(strings.get(R.string.err_imap_auth), e)
        } catch (e: Exception) {
            throw MailException(strings.get(R.string.err_imap_connect, account.imapHost, account.imapPort, e.message.orEmpty()), e)
        }
        try {
            MailSessions.connectSmtp(account, password).close()
        } catch (e: AuthenticationFailedException) {
            throw MailException(strings.get(R.string.err_smtp_auth), e)
        } catch (e: Exception) {
            throw MailException(strings.get(R.string.err_smtp_connect, account.smtpHost, account.smtpPort, e.message.orEmpty()), e)
        }
    }

    /**
     * Проверяет подключение и сохраняет ящик. [plainPassword] пустой при редактировании —
     * оставить прежний пароль.
     */
    suspend fun saveAccount(draft: AccountEntity, plainPassword: String): Long {
        val existing = if (draft.id > 0) accountDao.get(draft.id) else null
        val password = plainPassword.ifEmpty {
            existing?.let { password(it) } ?: throw MailException(strings.get(R.string.err_enter_password))
        }
        testConnection(draft, password)
        val entity = draft.copy(
            encryptedPassword = cipher.encrypt(password),
            position = existing?.position ?: (accountDao.getAll().maxOfOrNull { it.position + 1 } ?: 0),
        )
        val id = if (existing != null) {
            accountDao.update(entity); entity.id
        } else {
            accountDao.insert(entity)
        }
        scope.launch {
            runCatching { syncFolders(id) }
            runCatching { syncFolder(id, "INBOX") }
        }
        return id
    }

    suspend fun deleteAccount(id: Long) = accountDao.delete(id)

    // ---------- Папки ----------

    suspend fun syncFolders(accountId: Long) {
        val account = accountDao.get(accountId) ?: return
        val remote = withStore(account) { store -> ImapOps.listFolders(store) }
        val existing = folderDao.getAll(accountId).associateBy { it.fullName }
        val entities = remote.mapIndexed { i, r ->
            FolderEntity(
                accountId = accountId,
                fullName = r.fullName,
                name = r.name,
                parent = r.parent,
                depth = r.depth,
                role = r.role,
                selectable = r.selectable,
                unread = r.unread,
                total = r.total,
                uidValidity = existing[r.fullName]?.uidValidity ?: 0,
                position = i,
            )
        }
        db.withTransaction {
            val keep = entities.map { it.fullName }.toSet()
            for (name in existing.keys) if (name !in keep) {
                folderDao.delete(accountId, name)
                messageDao.deleteFolder(accountId, name)
            }
            folderDao.upsertAll(entities)
        }
    }

    suspend fun createFolder(accountId: Long, parent: String?, name: String) {
        val account = accountDao.get(accountId) ?: return
        withStore(account) { store ->
            val full = if (parent.isNullOrEmpty()) name else {
                val sep = store.getFolder(parent).separator
                "$parent$sep$name"
            }
            val f = store.getFolder(full)
            if (f.exists()) throw MailException(strings.get(R.string.err_folder_exists, name))
            if (!f.create(Folder.HOLDS_MESSAGES)) throw MailException(strings.get(R.string.err_folder_not_created, name))
            f.setSubscribed(true)
        }
        syncFolders(accountId)
    }

    suspend fun renameFolder(accountId: Long, fullName: String, newName: String) {
        val account = accountDao.get(accountId) ?: return
        withStore(account) { store ->
            val f = store.getFolder(fullName)
            val sep = f.separator
            val newFull = if (fullName.contains(sep)) fullName.substringBeforeLast(sep) + sep + newName else newName
            if (!f.renameTo(store.getFolder(newFull))) throw MailException(strings.get(R.string.err_folder_not_renamed))
        }
        messageDao.deleteFolder(accountId, fullName)
        syncFolders(accountId)
    }

    suspend fun deleteFolder(accountId: Long, fullName: String) {
        val account = accountDao.get(accountId) ?: return
        withStore(account) { store ->
            val f = store.getFolder(fullName)
            if (f.exists() && !f.delete(true)) throw MailException(strings.get(R.string.err_folder_not_deleted))
        }
        messageDao.deleteFolder(accountId, fullName)
        folderDao.delete(accountId, fullName)
        syncFolders(accountId)
    }

    // ---------- Синхронизация писем ----------

    /**
     * Синхронизирует последние [WINDOW] писем папки. Возвращает новые непрочитанные
     * письма (пусто при первой синхронизации). При [notify] показывает уведомления.
     */
    suspend fun syncFolder(accountId: Long, folderName: String, notify: Boolean = false): List<MessageEntity> =
        lock(accountId).withLock {
            val account = accountDao.get(accountId) ?: return@withLock emptyList()
            runCatching { flushQueueLocked(account) }
            // Пока на сервер не ушли локальные изменения папки — не перетираем их.
            if (pendingDao.countForFolder(accountId, folderName) > 0) return@withLock emptyList()

            val fresh = withStore(account) { store -> syncFolderWith(store, account, folderName) }
            if (notify && fresh.isNotEmpty()) notifier.notifyNew(account, fresh)
            fresh
        }

    private suspend fun syncFolderWith(store: IMAPStore, account: AccountEntity, folderName: String): List<MessageEntity> {
        val accountId = account.id
        val f = store.getFolder(folderName) as IMAPFolder
        if (!f.exists()) {
            folderDao.delete(accountId, folderName)
            messageDao.deleteFolder(accountId, folderName)
            return emptyList()
        }
        f.open(Folder.READ_ONLY)
        try {
            val uidValidity = f.uidValidity
            val folderEntity = folderDao.get(accountId, folderName)
            val prevValidity = folderEntity?.uidValidity ?: 0L
            val firstSync = prevValidity == 0L
            if (prevValidity != 0L && prevValidity != uidValidity) messageDao.deleteFolder(accountId, folderName)

            val count = f.messageCount
            val unread = runCatching { f.unreadMessageCount }.getOrDefault(0)
            if (folderEntity == null) {
                folderDao.upsert(
                    FolderEntity(
                        accountId = accountId, fullName = folderName, name = f.name, parent = null, depth = 0,
                        role = if (folderName.equals("INBOX", true)) FolderRole.INBOX else FolderRole.OTHER,
                        selectable = true, unread = unread, total = count, uidValidity = uidValidity,
                    )
                )
            } else {
                folderDao.updateSyncState(accountId, folderName, unread, count, uidValidity)
            }
            if (count == 0) {
                messageDao.deleteFolder(accountId, folderName)
                return emptyList()
            }

            val msgs = f.getMessages(max(1, count - WINDOW + 1), count)
            // Лёгкий проход: только UID и флаги для всего окна. Тяжёлые заголовки — только для новых писем.
            f.fetch(msgs, FetchProfile().apply {
                add(FetchProfile.Item.FLAGS)
                add(UIDFolder.FetchProfileItem.UID)
            })

            val local = messageDao.flagsForFolder(accountId, folderName).associateBy { it.uid }
            val serverUids = HashSet<Long>()
            val newMsgs = ArrayList<Message>()
            val flagChanges = ArrayList<Triple<Long, Boolean, Boolean>>()
            for (m in msgs) {
                if (m.isExpunged) continue
                val uid = f.getUID(m)
                serverUids += uid
                val seen = m.isSet(Flags.Flag.SEEN)
                val flagged = m.isSet(Flags.Flag.FLAGGED)
                val l = local[uid]
                if (l == null) {
                    newMsgs += m
                } else if (l.seen != seen || l.flagged != flagged) {
                    flagChanges += Triple(uid, seen, flagged)
                }
            }
            val minUid = serverUids.minOrNull() ?: 0L
            val removed = local.keys.filter { it >= minUid && it !in serverUids }

            db.withTransaction {
                removed.chunked(500).forEach { messageDao.deleteUids(accountId, folderName, it) }
                for ((uid, seen, flagged) in flagChanges) messageDao.updateFlags(accountId, folderName, uid, seen, flagged)
            }
            val withPreview = insertNew(account, f, folderName, newMsgs.toTypedArray())
            runCatching { backfillThreads(f, accountId, folderName, msgs) }
                .onFailure { android.util.Log.w("MailRepository", "thread backfill: ${it.message}") }
            return if (firstSync) emptyList() else withPreview.filter { !it.seen }
        } finally {
            runCatching { f.close(false) }
        }
    }

    /**
     * Письма, сохранённые до версии 1.6, не знают своей цепочки: догружаем три заголовка
     * (Message-ID, References, In-Reply-To) — это быстро, тела писем не скачиваются.
     */
    private suspend fun backfillThreads(f: IMAPFolder, accountId: Long, folderName: String, window: Array<Message>) {
        val missing = messageDao.uidsWithoutThread(accountId, folderName).toHashSet()
        if (missing.isEmpty()) return
        val targets = window.filter { !it.isExpunged && f.getUID(it) in missing }.toTypedArray()
        if (targets.isEmpty()) return
        f.fetch(targets, FetchProfile().apply {
            add("Message-ID")
            add("References")
            add("In-Reply-To")
        })
        db.withTransaction {
            for (m in targets) {
                val key = threadKeyOf(m) ?: "uid:$folderName:${f.getUID(m)}"
                messageDao.setThread(accountId, folderName, f.getUID(m), key, threadRefs(m))
            }
        }
    }

    // ---------- Цепочки ----------

    /** Размер цепочек ящика (2+ письма), ключ → количество. */
    fun threadCounts(accountId: Long): Flow<Map<String, Int>> =
        messageDao.observeThreadCounts(accountId).map { list -> list.associate { it.threadKey to it.count } }

    fun thread(accountId: Long, key: String): Flow<List<MessageListItem>> = messageDao.observeThread(accountId, key)

    /** Открыли цепочку — подтягиваем «Отправленные», чтобы в переписке были и свои ответы. */
    fun refreshSentFor(accountId: Long) = scope.launch {
        val sent = folderDao.byRole(accountId, FolderRole.SENT.name)?.fullName ?: return@launch
        runCatching { syncFolder(accountId, sent) }
    }

    /**
     * Загружает заголовки и превью для [msgs] (писем, которых ещё нет в базе), записывает их
     * и возвращает записанные строки с настоящими id.
     */
    private suspend fun insertNew(
        account: AccountEntity,
        f: IMAPFolder,
        folderName: String,
        msgs: Array<Message>,
    ): List<MessageEntity> {
        if (msgs.isEmpty()) return emptyList()
        f.fetch(msgs, FetchProfile().apply {
            add(FetchProfile.Item.ENVELOPE)
            add(FetchProfile.Item.FLAGS)
            add(FetchProfile.Item.CONTENT_INFO)
            add(UIDFolder.FetchProfileItem.UID)
            // Для цепочек писем.
            add("Message-ID")
            add("References")
            add("In-Reply-To")
        })
        val entities = msgs.filter { !it.isExpunged }.map { m ->
            m to toEntity(
                account.id, folderName, f.getUID(m), m,
                seen = m.isSet(Flags.Flag.SEEN), flagged = m.isSet(Flags.Flag.FLAGGED),
            )
        }
        val rowIds = messageDao.insertAll(entities.map { it.second })
        // Настоящие id строк Room — нужны уведомлениям (кнопки и переход к письму).
        val inserted = entities.mapIndexedNotNull { i, (m, e) ->
            val id = rowIds.getOrNull(i) ?: -1L
            if (id > 0) m to e.copy(id = id) else null
        }
        // Второй проход: превью текста (заголовки уже видны в списке).
        val withPreview = ArrayList<MessageEntity>(inserted.size)
        for ((m, e) in inserted.sortedByDescending { it.second.date }) {
            val preview = runCatching { MailParser.preview(m) }.getOrDefault("")
            val hasAtt = e.hasAttachments || MailParser.hasAttachments(m)
            messageDao.setPreview(account.id, folderName, e.uid, preview, hasAtt)
            withPreview += e.copy(preview = preview, hasAttachments = hasAtt)
        }
        return withPreview
    }

    /**
     * Быстрая доставка: новые письма, о которых сервер сообщил в IDLE, догружаются через то же
     * открытое соединение — без нового подключения и без перечитывания всей папки.
     * Возвращает null, если быстрый путь неприменим (папка ещё не синхронизирована, сменился
     * UIDVALIDITY, есть неотправленные изменения) — тогда нужна обычная [syncFolder].
     */
    suspend fun ingestFromIdle(account: AccountEntity, f: IMAPFolder, added: Array<Message>): List<MessageEntity>? =
        lock(account.id).withLock {
            withContext(Dispatchers.IO) {
                val folderName = f.fullName
                val stored = folderDao.get(account.id, folderName) ?: return@withContext null
                if (stored.uidValidity == 0L || stored.uidValidity != f.uidValidity) return@withContext null
                if (pendingDao.countForFolder(account.id, folderName) > 0) return@withContext null
                val fresh = insertNew(account, f, folderName, added)
                runCatching {
                    folderDao.updateSyncState(
                        account.id, folderName, f.unreadMessageCount, f.messageCount, f.uidValidity,
                    )
                }
                if (fresh.isNotEmpty()) notifier.notifyNew(account, fresh.filter { !it.seen })
                fresh
            }
        }

    private fun toEntity(accountId: Long, folder: String, uid: Long, m: Message, seen: Boolean, flagged: Boolean): MessageEntity {
        val from = m.from?.firstOrNull() as? InternetAddress
        return MessageEntity(
            accountId = accountId,
            folder = folder,
            uid = uid,
            messageIdHeader = (m as? MimeMessage)?.messageID,
            refsHeader = threadRefs(m),
            // Без Message-ID письмо — сама себе цепочка (и не попадёт в догрузку повторно).
            threadKey = threadKeyOf(m) ?: "uid:$folder:$uid",
            fromName = from?.personal ?: "",
            fromAddress = from?.address ?: "",
            toList = addresses(m, Message.RecipientType.TO),
            ccList = addresses(m, Message.RecipientType.CC),
            subject = m.subject ?: "",
            preview = "",
            date = (m.receivedDate ?: m.sentDate)?.time ?: 0L,
            seen = seen,
            flagged = flagged,
            hasAttachments = runCatching { m.isMimeType("multipart/mixed") }.getOrDefault(false),
        )
    }

    /**
     * Ключ цепочки: Message-ID первого письма переписки. Почтовые программы пишут в References всю
     * цепочку от первого письма; если References нет — родитель из In-Reply-To; у первого письма — свой Message-ID.
     */
    private fun threadKeyOf(m: Message): String? = runCatching {
        val refs = m.getHeader("References")?.firstOrNull()?.let { messageIds(it) }.orEmpty()
        val reply = m.getHeader("In-Reply-To")?.firstOrNull()?.let { messageIds(it) }.orEmpty()
        // Заголовок Message-ID загружен вместе с References (без лишнего запроса к серверу).
        val own = (m.getHeader("Message-ID")?.firstOrNull() ?: (m as? MimeMessage)?.messageID)?.let { messageIds(it) }.orEmpty()
        refs.firstOrNull() ?: reply.firstOrNull() ?: own.firstOrNull()
    }.getOrNull()

    private fun messageIds(header: String): List<String> =
        MESSAGE_ID.findAll(MimeUtility.unfold(header)).map { it.value.lowercase() }.toList()

    /** References, а если их нет — In-Reply-To: по ним письма собираются в цепочки. */
    private fun threadRefs(m: Message): String? = runCatching {
        val refs = m.getHeader("References")?.firstOrNull()
        val reply = m.getHeader("In-Reply-To")?.firstOrNull()
        (refs ?: reply)?.let { MimeUtility.unfold(it) }?.trim()?.ifBlank { null }
    }.getOrNull()

    private fun addresses(m: Message, type: Message.RecipientType): String =
        runCatching {
            m.getRecipients(type)?.joinToString(", ") { (it as? InternetAddress)?.toUnicodeString() ?: it.toString() }
        }.getOrNull() ?: ""

    suspend fun loadBody(messageId: Long) {
        val msg = messageDao.get(messageId) ?: return
        if (msg.bodyHtml != null || msg.bodyText != null) return
        val account = accountDao.get(msg.accountId) ?: return
        withStore(account) { store ->
            val f = store.getFolder(msg.folder) as IMAPFolder
            f.open(Folder.READ_ONLY)
            try {
                val m = f.getMessageByUID(msg.uid) ?: throw MailException(strings.get(R.string.err_message_not_on_server))
                val parsed = MailParser.parse(m)
                val refs = runCatching { m.getHeader("References")?.firstOrNull() }.getOrNull()
                db.withTransaction {
                    messageDao.setBody(messageId, parsed.html, parsed.text ?: if (parsed.html == null) "" else null, refs)
                    attachmentDao.deleteFor(messageId)
                    attachmentDao.insertAll(parsed.attachments.map {
                        AttachmentEntity(messageId = messageId, partPath = it.path, fileName = it.fileName, mimeType = it.mimeType, size = it.size)
                    })
                }
            } finally {
                runCatching { f.close(false) }
            }
        }
    }

    suspend fun downloadAttachment(attachmentId: Long): Pair<Uri, String> {
        val att = attachmentDao.get(attachmentId) ?: throw MailException(strings.get(R.string.err_attachment_not_found))
        val msg = messageDao.get(att.messageId) ?: throw MailException(strings.get(R.string.err_message_not_found))
        val account = accountDao.get(msg.accountId) ?: throw MailException(strings.get(R.string.err_account_not_found))
        val uri = withStore(account) { store ->
            val f = store.getFolder(msg.folder) as IMAPFolder
            f.open(Folder.READ_ONLY)
            try {
                val m = f.getMessageByUID(msg.uid) ?: throw MailException(strings.get(R.string.err_message_not_on_server))
                val part = MailParser.findPart(m, att.partPath)
                part.inputStream.use { saveToDownloads(att.fileName, att.mimeType, it) }
            } finally {
                runCatching { f.close(false) }
            }
        }
        return uri to att.mimeType
    }

    private fun saveToDownloads(name: String, mime: String, input: InputStream): Uri {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "attachment" }
        return if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safe)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw MailException(strings.get(R.string.err_save_file))
            resolver.openOutputStream(uri)!!.use { input.copyTo(it) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val file = File(dir, safe)
            file.outputStream().use { input.copyTo(it) }
            FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        }
    }

    // ---------- Действия с письмами (локально сразу, на сервер — через очередь) ----------

    fun toggleSeen(messageId: Long) = scope.launch {
        val m = messageDao.get(messageId) ?: return@launch
        setSeen(m, !m.seen)
    }

    suspend fun setSeen(m: MessageEntity, seen: Boolean) {
        if (m.seen == seen) return
        messageDao.setSeen(m.id, seen)
        folderDao.adjustCounts(m.accountId, m.folder, if (seen) -1 else 1, 0)
        enqueue(PendingActionEntity(accountId = m.accountId, type = if (seen) ActionType.SET_SEEN else ActionType.SET_UNSEEN, folder = m.folder, uid = m.uid))
    }

    /** Важное письмо (звёздочка) ↔ IMAP-флаг \Flagged. */
    fun toggleFlagged(messageId: Long) = scope.launch {
        val m = messageDao.get(messageId) ?: return@launch
        val flagged = !m.flagged
        messageDao.setFlagged(m.id, flagged)
        enqueue(
            PendingActionEntity(
                accountId = m.accountId,
                type = if (flagged) ActionType.SET_FLAGGED else ActionType.SET_UNFLAGGED,
                folder = m.folder, uid = m.uid,
            )
        )
    }

    fun setHidden(messageId: Long, hidden: Boolean) = scope.launch { messageDao.setHidden(messageId, hidden) }

    fun unhideAll(accountId: Long) = scope.launch { messageDao.unhideAll(accountId) }

    /** Удалить письмо: в Корзину, а из самой Корзины — окончательно. */
    fun deleteMessage(messageId: Long) = scope.launch { deleteMessageNow(messageId) }

    /** Отметить письмо прочитанным (кнопка «Прочитано» в уведомлении). */
    suspend fun markRead(messageId: Long) {
        val m = messageDao.get(messageId) ?: return
        setSeen(m, true)
    }

    suspend fun deleteMessageNow(messageId: Long) {
        val m = messageDao.get(messageId) ?: return
        val inTrash = folderDao.get(m.accountId, m.folder)?.role == FolderRole.TRASH
        val action = if (inTrash) {
            PendingActionEntity(accountId = m.accountId, type = ActionType.DELETE_PERMANENT, folder = m.folder, uid = m.uid)
        } else {
            PendingActionEntity(accountId = m.accountId, type = ActionType.MOVE, folder = m.folder, uid = m.uid, targetFolder = trashTarget(m.accountId))
        }
        enqueue(action)
        removeLocal(m)
    }

    fun moveMessage(messageId: Long, target: String) = scope.launch {
        val m = messageDao.get(messageId) ?: return@launch
        if (m.folder == target) return@launch
        enqueue(PendingActionEntity(accountId = m.accountId, type = ActionType.MOVE, folder = m.folder, uid = m.uid, targetFolder = target))
        removeLocal(m)
        folderDao.adjustCounts(m.accountId, target, if (m.seen) 0 else 1, 1)
    }

    private suspend fun removeLocal(m: MessageEntity) {
        messageDao.delete(m.id)
        folderDao.adjustCounts(m.accountId, m.folder, if (m.seen) 0 else -1, -1)
    }

    fun markAllRead(accountId: Long, folder: String) = scope.launch {
        val maxUid = messageDao.maxUid(accountId, folder) ?: 0L
        messageDao.markAllSeen(accountId, folder)
        val f = folderDao.get(accountId, folder)
        folderDao.setCounts(accountId, folder, 0, f?.total ?: 0)
        if (maxUid > 0) enqueue(PendingActionEntity(accountId = accountId, type = ActionType.MARK_ALL_SEEN, folder = folder, uid = maxUid))
    }

    fun deleteAll(accountId: Long, folder: String) = scope.launch {
        val maxUid = messageDao.maxUid(accountId, folder) ?: 0L
        val inTrash = folderDao.get(accountId, folder)?.role == FolderRole.TRASH
        if (maxUid > 0) {
            enqueue(
                if (inTrash) PendingActionEntity(accountId = accountId, type = ActionType.DELETE_ALL_PERMANENT, folder = folder, uid = maxUid)
                else PendingActionEntity(accountId = accountId, type = ActionType.MOVE_ALL, folder = folder, uid = maxUid, targetFolder = trashTarget(accountId))
            )
        }
        messageDao.deleteFolder(accountId, folder)
        folderDao.setCounts(accountId, folder, 0, 0)
    }

    // ---------- Несколько писем сразу (режим выбора) ----------

    /** Действия над выбранными письмами: всё уходит в очередь и отправляется на сервер за одно подключение. */
    fun setSeenMany(ids: Collection<Long>, seen: Boolean) = scope.launch {
        for (m in messageDao.getMany(ids.toList())) setSeen(m, seen)
    }

    fun setFlaggedMany(ids: Collection<Long>, flagged: Boolean) = scope.launch {
        for (m in messageDao.getMany(ids.toList())) {
            if (m.flagged == flagged) continue
            messageDao.setFlagged(m.id, flagged)
            enqueue(
                PendingActionEntity(
                    accountId = m.accountId,
                    type = if (flagged) ActionType.SET_FLAGGED else ActionType.SET_UNFLAGGED,
                    folder = m.folder, uid = m.uid,
                )
            )
        }
    }

    fun setHiddenMany(ids: Collection<Long>, hidden: Boolean) = scope.launch {
        messageDao.setHiddenMany(ids.toList(), hidden)
    }

    fun deleteMany(ids: Collection<Long>) = scope.launch {
        for (id in ids) deleteMessageNow(id)
    }

    fun moveMany(ids: Collection<Long>, target: String) = scope.launch {
        for (m in messageDao.getMany(ids.toList())) {
            if (m.folder == target) continue
            enqueue(PendingActionEntity(accountId = m.accountId, type = ActionType.MOVE, folder = m.folder, uid = m.uid, targetFolder = target))
            removeLocal(m)
            folderDao.adjustCounts(m.accountId, target, if (m.seen) 0 else 1, 1)
        }
    }

    // ---------- Поиск ----------

    /**
     * Поиск по письмам ящика на телефоне (все папки): тема, отправитель, получатели, превью.
     * Без учёта регистра, в том числе для кириллицы. Слова запроса ищутся по отдельности.
     */
    fun search(accountId: Long, query: String): Flow<List<MessageListItem>> {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return messageDao.observeSearchable(accountId).map { rows ->
            if (words.isEmpty()) emptyList()
            else rows.asSequence().filter { r ->
                val i = r.item
                words.all { w ->
                    i.subject.contains(w, true) || i.fromName.contains(w, true) || i.fromAddress.contains(w, true) ||
                        r.toList.contains(w, true) || i.preview.contains(w, true)
                }
            }.map { it.item }.take(SEARCH_LIMIT).toList()
        }.flowOn(Dispatchers.Default)
    }

    /**
     * Поиск на сервере (IMAP SEARCH) в папке: по теме, отправителю, получателю и тексту письма.
     * Найденные письма, которых нет на телефоне, загружаются в базу и сразу видны в локальном поиске.
     * @return сколько писем нашёл сервер.
     */
    suspend fun searchServer(accountId: Long, folderName: String, query: String): Int = lock(accountId).withLock {
        val account = accountDao.get(accountId) ?: return@withLock 0
        val q = query.trim()
        if (q.isEmpty()) return@withLock 0
        withStore(account) { store ->
            val f = store.getFolder(folderName) as IMAPFolder
            f.open(Folder.READ_ONLY)
            try {
                val term = OrTerm(
                    arrayOf<SearchTerm>(
                        SubjectTerm(q), FromStringTerm(q),
                        RecipientStringTerm(Message.RecipientType.TO, q), BodyTerm(q),
                    )
                )
                val found = f.search(term)
                if (found.isEmpty()) return@withStore 0
                val newest = found.takeLast(SERVER_SEARCH_LIMIT).toTypedArray()
                f.fetch(newest, FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) })
                val known = messageDao.uids(accountId, folderName).toHashSet()
                val missing = newest.filter { !it.isExpunged && f.getUID(it) !in known }.toTypedArray()
                insertNew(account, f, folderName, missing)
                found.size
            } finally {
                runCatching { f.close(false) }
            }
        }
    }

    private suspend fun trashTarget(accountId: Long): String =
        folderDao.byRole(accountId, FolderRole.TRASH.name)?.fullName ?: ImapOps.TRASH_TOKEN

    private suspend fun enqueue(action: PendingActionEntity) {
        pendingDao.insert(action)
        scheduler.flushActions(action.accountId)
    }

    /** @return true, если очередь полностью отправлена. */
    suspend fun flushQueue(accountId: Long): Boolean = lock(accountId).withLock {
        val account = accountDao.get(accountId) ?: return@withLock true
        flushQueueLocked(account)
    }

    private suspend fun flushQueueLocked(account: AccountEntity): Boolean {
        val actions = pendingDao.getAll(account.id)
        if (actions.isEmpty()) return true
        val trash = folderDao.byRole(account.id, FolderRole.TRASH.name)?.fullName ?: "Trash"
        return withStore(account) { store ->
            for (a in actions) {
                try {
                    ImapOps.apply(store, a) { trash }
                    pendingDao.delete(a.id)
                } catch (e: FolderNotFoundException) {
                    pendingDao.delete(a.id)
                } catch (e: MessagingException) {
                    if (!store.isConnected) throw e
                    if (a.attempts >= 4) {
                        pendingDao.delete(a.id)
                    } else {
                        pendingDao.incAttempts(a.id)
                        return@withStore false
                    }
                }
            }
            true
        }
    }

    // ---------- Отправка и черновики ----------

    private fun buildMime(account: AccountEntity, mail: OutgoingMail, requireRecipient: Boolean): MimeMessage {
        val to = parseAddresses(mail.to)
        if (requireRecipient && to.isEmpty()) throw MailException(strings.get(R.string.err_specify_recipient))
        mail.attachments.firstOrNull { !it.file.exists() }?.let { throw MailException(strings.get(R.string.err_attach, it.name)) }
        return MimeComposer.build(
            session = MailSessions.smtpSession(account),
            from = InternetAddress(account.email, account.senderName.ifBlank { null }, "UTF-8"),
            to = to,
            cc = parseAddresses(mail.cc),
            subject = mail.subject,
            body = mail.body,
            inReplyTo = mail.inReplyTo,
            references = mail.references,
            attachments = mail.attachments,
        )
    }

    suspend fun send(mail: OutgoingMail) = withContext(Dispatchers.IO) {
        val account = accountDao.get(mail.accountId) ?: throw MailException(strings.get(R.string.err_account_not_found))
        val mime = buildMime(account, mail, requireRecipient = true)
        transmit(account, mime)
        // Отправленный черновик больше не нужен.
        mail.draftMessageId?.let { runCatching { deleteDraft(it) } }
        attachmentStore.deleteAll(mail.attachments)
        Unit
    }

    /** Отправка по SMTP и копия в «Отправленные». */
    private suspend fun transmit(account: AccountEntity, mime: MimeMessage) {
        val pwd = password(account)
        val transport = try {
            MailSessions.connectSmtp(account, pwd, mime.session)
        } catch (e: AuthenticationFailedException) {
            throw MailException(strings.get(R.string.err_smtp_auth), e)
        } catch (e: MessagingException) {
            throw MailException(strings.get(R.string.err_smtp_no_connection, e.message.orEmpty()), e)
        }
        try {
            transport.sendMessage(mime, mime.allRecipients)
        } finally {
            runCatching { transport.close() }
        }

        if (account.saveSentCopy) runCatching {
            val sent = folderDao.byRole(account.id, FolderRole.SENT.name)?.fullName ?: return@runCatching
            withStore(account) { store ->
                mime.setFlag(Flags.Flag.SEEN, true)
                store.getFolder(sent).appendMessages(arrayOf(mime))
            }
            // Свой ответ сразу появится в цепочке.
            scope.launch { runCatching { syncFolder(account.id, sent) } }
        }
    }

    // ---------- Отложенная отправка («Исходящие») ----------

    fun outbox(accountId: Long): Flow<List<OutboxEntity>> = outboxDao.observe(accountId)
    fun outboxCount(accountId: Long): Flow<Int> = outboxDao.observeCount(accountId)

    private val outboxDir: File get() = File(context.filesDir, "outbox").apply { mkdirs() }

    /**
     * «Отправить позже»: письмо собирается сейчас (с вложениями) и кладётся файлом в «Исходящие»;
     * в [sendAt] его отправит будильник, а если не было сети — WorkManager, как только она появится.
     */
    suspend fun scheduleSend(mail: OutgoingMail, sendAt: Long): Long = withContext(Dispatchers.IO) {
        val account = accountDao.get(mail.accountId) ?: throw MailException(strings.get(R.string.err_account_not_found))
        val mime = buildMime(account, mail, requireRecipient = true)
        mime.saveChanges()
        val file = File(outboxDir, "${UUID.randomUUID()}.eml")
        file.outputStream().buffered().use { mime.writeTo(it) }
        val id = outboxDao.insert(
            OutboxEntity(
                accountId = account.id, sendAt = sendAt, emlPath = file.absolutePath,
                subject = mail.subject, toList = mail.to, draftMessageId = mail.draftMessageId,
            )
        )
        attachmentStore.deleteAll(mail.attachments)
        outboxScheduler.reschedule()
        id
    }

    /**
     * Отправляет всё, чему пора уйти. @return true — очередь на сейчас пуста (или остались только
     * окончательно не отправленные), false — есть письма для повторной попытки.
     */
    suspend fun sendDueOutbox(): Boolean = withContext(Dispatchers.IO) {
        var allDone = true
        val now = System.currentTimeMillis()
        for (item in outboxDao.due(now + 30_000L)) {
            if (outboxDao.claim(item.id, System.currentTimeMillis(), staleBefore = now - 5 * 60_000L) == 0) continue
            val account = accountDao.get(item.accountId)
            val file = File(item.emlPath)
            if (account == null || !file.exists()) {
                outboxDao.delete(item.id)
                file.delete()
                continue
            }
            try {
                val mime = file.inputStream().buffered().use { MimeMessage(MailSessions.smtpSession(account), it) }
                // Дата письма — момент реальной отправки, а не постановки в очередь.
                mime.sentDate = Date()
                mime.saveChanges()
                transmit(account, mime)
                outboxDao.delete(item.id)
                file.delete()
                item.draftMessageId?.let { runCatching { deleteDraft(it) } }
                notifier.notifyScheduledSent(account, item.subject, item.toList)
            } catch (e: Exception) {
                val message = e.message ?: e.toString()
                val authFailed = e.cause is AuthenticationFailedException
                if (authFailed || item.attempts + 1 >= OUTBOX_MAX_ATTEMPTS) {
                    outboxDao.markFailed(item.id, message)
                    notifier.notifyScheduledFailed(account, item.subject, message)
                } else {
                    outboxDao.release(item.id, message)
                    allDone = false
                }
            }
        }
        allDone
    }

    /** «Отправить сейчас» для запланированного (или повторить неотправленное). */
    fun sendScheduledNow(id: Long) = scope.launch {
        outboxDao.reschedule(id, System.currentTimeMillis())
        runCatching { sendDueOutbox() }
        outboxScheduler.reschedule()
    }

    fun rescheduleOutbox(id: Long, at: Long) = scope.launch {
        outboxDao.reschedule(id, at)
        outboxScheduler.reschedule()
    }

    /** Отменить отправку: письмо не теряется — уходит в «Черновики» на сервере. */
    suspend fun cancelScheduled(id: Long) = withContext(Dispatchers.IO) {
        val item = outboxDao.get(id) ?: return@withContext
        val account = accountDao.get(item.accountId)
        val file = File(item.emlPath)
        if (account != null && file.exists()) {
            val drafts = folderDao.byRole(account.id, FolderRole.DRAFTS.name)?.fullName
                ?: throw MailException(strings.get(R.string.err_no_drafts_folder))
            val mime = file.inputStream().buffered().use { MimeMessage(MailSessions.smtpSession(account), it) }
            mime.setFlags(Flags().apply { add(Flags.Flag.DRAFT); add(Flags.Flag.SEEN) }, true)
            withStore(account) { store -> store.getFolder(drafts).appendMessages(arrayOf(mime)) }
            scope.launch { runCatching { syncFolder(account.id, drafts) } }
        }
        outboxDao.delete(id)
        file.delete()
        outboxScheduler.reschedule()
    }

    /**
     * Сохраняет письмо в папку «Черновики» на сервере (флаг \Draft), вместе с вложениями.
     * Если письмо открыто из черновика, прежняя версия удаляется.
     */
    suspend fun saveDraft(mail: OutgoingMail) = withContext(Dispatchers.IO) {
        val account = accountDao.get(mail.accountId) ?: throw MailException(strings.get(R.string.err_account_not_found))
        val drafts = folderDao.byRole(account.id, FolderRole.DRAFTS.name)?.fullName
            ?: throw MailException(strings.get(R.string.err_no_drafts_folder))
        val mime = buildMime(account, mail, requireRecipient = false)
        mime.setFlags(Flags().apply { add(Flags.Flag.DRAFT); add(Flags.Flag.SEEN) }, true)
        withStore(account) { store -> store.getFolder(drafts).appendMessages(arrayOf(mime)) }
        mail.draftMessageId?.let { runCatching { deleteDraft(it) } }
        attachmentStore.deleteAll(mail.attachments)
        scope.launch { runCatching { syncFolder(account.id, drafts) } }
        Unit
    }

    /** Удаляет черновик навсегда (не в Корзину). */
    private suspend fun deleteDraft(messageId: Long) {
        val m = messageDao.get(messageId) ?: return
        enqueue(PendingActionEntity(accountId = m.accountId, type = ActionType.DELETE_PERMANENT, folder = m.folder, uid = m.uid))
        removeLocal(m)
        scope.launch { runCatching { flushQueue(m.accountId) } }
    }

    private fun parseAddresses(s: String): Array<InternetAddress> {
        val cleaned = s.replace(';', ',').trim().trimEnd(',')
        if (cleaned.isBlank()) return emptyArray()
        return try {
            InternetAddress.parse(cleaned, false)
        } catch (e: Exception) {
            throw MailException(strings.get(R.string.err_bad_address, s))
        }
    }

    /**
     * Копирует вложения письма с сервера в локальные файлы — для «Переслать»
     * и для продолжения черновика.
     */
    suspend fun copyAttachments(messageId: Long): List<ComposeAttachment> {
        val msg = messageDao.get(messageId) ?: return emptyList()
        val account = accountDao.get(msg.accountId) ?: return emptyList()
        return withStore(account) { store ->
            val f = store.getFolder(msg.folder) as IMAPFolder
            f.open(Folder.READ_ONLY)
            try {
                val m = f.getMessageByUID(msg.uid) ?: throw MailException(strings.get(R.string.err_message_not_on_server))
                MailParser.parse(m).attachments.map { a ->
                    val src = MailParser.findPart(m, a.path)
                    src.inputStream.use { attachmentStore.save(a.fileName, a.mimeType, it) }
                }
            } finally {
                runCatching { f.close(false) }
            }
        }
    }

    companion object {
        const val WINDOW = 150
        const val SEARCH_LIMIT = 300
        const val SERVER_SEARCH_LIMIT = 100
        const val OUTBOX_MAX_ATTEMPTS = 6
        private val MESSAGE_ID = Regex("<[^<>\\s]+>")
    }
}
