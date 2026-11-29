package com.mailtabs.app.ui.accounts

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mailtabs.app.R
import com.mailtabs.app.data.MailRepository
import com.mailtabs.app.data.db.AccountEntity
import com.mailtabs.app.data.db.Security
import com.mailtabs.app.push.SyncController
import com.mailtabs.app.settings.Strings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AccountsViewModel @Inject constructor(
    private val repo: MailRepository,
    private val syncController: SyncController,
) : ViewModel() {
    val accounts: StateFlow<List<AccountEntity>> =
        repo.accounts.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun delete(id: Long) {
        viewModelScope.launch {
            repo.deleteAccount(id)
            runCatching { syncController.apply() }
        }
    }
}

enum class Preset(
    @StringRes val title: Int,
    val imapHost: String, val imapPort: Int,
    val smtpHost: String, val smtpPort: Int,
    val saveSentCopy: Boolean,
    @StringRes val hint: Int,
) {
    IONOS(R.string.preset_ionos, "imap.ionos.de", 993, "smtp.ionos.de", 465, true, 0),
    YANDEX(R.string.preset_yandex, "imap.ya.ru", 993, "smtp.ya.ru", 465, false, R.string.preset_yandex_hint),
    CUSTOM(R.string.preset_custom, "", 993, "", 465, true, 0),
}

data class AccountForm(
    val name: String = "",
    val email: String = "",
    val senderName: String = "",
    val username: String = "",
    val password: String = "",
    val imapHost: String = "",
    val imapPort: String = "993",
    val imapSecurity: Security = Security.SSL,
    val smtpHost: String = "",
    val smtpPort: String = "465",
    val smtpSecurity: Security = Security.SSL,
    val saveSentCopy: Boolean = true,
    val preset: Preset = Preset.CUSTOM,
    val signature: String = "",
)

@HiltViewModel
class AccountEditViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val repo: MailRepository,
    private val strings: Strings,
    private val syncController: SyncController,
) : ViewModel() {

    val editId: Long = saved.get<Long>("accountId") ?: -1L
    val isEdit get() = editId > 0

    var form by mutableStateOf(AccountForm())
    var saving by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
    var done by mutableStateOf(false)
        private set

    init {
        if (isEdit) viewModelScope.launch {
            repo.getAccount(editId)?.let { a ->
                form = AccountForm(
                    name = a.name, email = a.email, senderName = a.senderName, username = a.username,
                    password = "", imapHost = a.imapHost, imapPort = a.imapPort.toString(),
                    imapSecurity = a.imapSecurity, smtpHost = a.smtpHost, smtpPort = a.smtpPort.toString(),
                    smtpSecurity = a.smtpSecurity, saveSentCopy = a.saveSentCopy,
                    signature = a.signature,
                )
            }
        }
    }

    fun applyPreset(p: Preset) {
        form = if (p == Preset.CUSTOM) form.copy(preset = p) else form.copy(
            preset = p,
            imapHost = p.imapHost, imapPort = p.imapPort.toString(), imapSecurity = Security.SSL,
            smtpHost = p.smtpHost, smtpPort = p.smtpPort.toString(), smtpSecurity = Security.SSL,
            saveSentCopy = p.saveSentCopy,
            name = form.name.ifBlank { strings.get(p.title) },
        )
    }

    /** Результат «Проверить подключение»: null — не проверяли. */
    var testOk by mutableStateOf<Boolean?>(null)
        private set
    var testing by mutableStateOf(false)
        private set

    /** Проверка полей; при ошибке заполняет [error] и возвращает null. */
    private fun buildDraft(requirePassword: Boolean): AccountEntity? {
        val f = form
        val imapPort = f.imapPort.toIntOrNull()
        val smtpPort = f.smtpPort.toIntOrNull()
        error = when {
            f.email.isBlank() || !f.email.contains('@') -> strings.get(R.string.err_enter_email)
            f.imapHost.isBlank() || imapPort == null -> strings.get(R.string.err_enter_imap)
            f.smtpHost.isBlank() || smtpPort == null -> strings.get(R.string.err_enter_smtp)
            requirePassword && !isEdit && f.password.isEmpty() -> strings.get(R.string.err_enter_password)
            else -> null
        }
        if (error != null || imapPort == null || smtpPort == null) return null
        return AccountEntity(
            id = if (isEdit) editId else 0,
            name = f.name.ifBlank { f.email },
            email = f.email.trim(),
            senderName = f.senderName.trim(),
            imapHost = f.imapHost.trim(), imapPort = imapPort, imapSecurity = f.imapSecurity,
            smtpHost = f.smtpHost.trim(), smtpPort = smtpPort, smtpSecurity = f.smtpSecurity,
            username = f.username.ifBlank { f.email }.trim(),
            encryptedPassword = "",
            saveSentCopy = f.saveSentCopy,
            signature = f.signature.trimEnd(),
        )
    }

    /** Только проверка IMAP и SMTP, без сохранения (тот же testConnection, что и при сохранении). */
    fun test() {
        if (testing || saving) return
        val draft = buildDraft(requirePassword = true) ?: return
        val typed = form.password
        testing = true
        testOk = null
        viewModelScope.launch {
            try {
                val password = typed.ifEmpty {
                    repo.getAccount(editId)?.let { repo.password(it) }
                        ?: throw IllegalStateException(strings.get(R.string.err_enter_password))
                }
                repo.testConnection(draft, password)
                testOk = true
            } catch (e: Exception) {
                testOk = false
                error = e.message ?: e.toString()
            } finally {
                testing = false
            }
        }
    }

    /** Поля изменились — прежний результат проверки уже не актуален. */
    fun resetTest() { testOk = null }

    fun save() {
        val f = form
        val draft = buildDraft(requirePassword = true) ?: return
        saving = true
        viewModelScope.launch {
            try {
                repo.saveAccount(draft, f.password)
                runCatching { syncController.apply() }
                done = true
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                saving = false
            }
        }
    }
}
