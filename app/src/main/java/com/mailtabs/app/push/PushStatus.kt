package com.mailtabs.app.push

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** Состояние постоянного соединения одного ящика — для экрана «Диагностика доставки». */
data class AccountPushState(
    val phase: Phase = Phase.OFF,
    /** Когда соединение последний раз установлено. */
    val connectedAt: Long = 0,
    /** Последний ответ сервера (событие IDLE или успешный NOOP) — признак живого соединения. */
    val lastAliveAt: Long = 0,
    /** Когда сервер последний раз сообщил о новом письме. */
    val lastNewMailAt: Long = 0,
    /** Сколько секунд заняла доставка последнего письма в список (от события сервера до записи в базу). */
    val lastDeliveryMs: Long = -1,
    /** Переподключения с момента запуска сервиса. */
    val reconnects: Int = 0,
    val lastError: String? = null,
    val lastErrorAt: Long = 0,
    /** Сервер поддерживает IDLE; false — опрос по таймеру. */
    val idleSupported: Boolean = true,
    /** Интервал проверки соединения, мс. */
    val keepAliveMs: Long = 0,
) {
    enum class Phase { OFF, CONNECTING, LIVE, WAITING_RETRY }
}

@Singleton
class PushStatus @Inject constructor() {
    private val _state = MutableStateFlow<Map<Long, AccountPushState>>(emptyMap())
    val state: StateFlow<Map<Long, AccountPushState>> = _state.asStateFlow()

    fun update(accountId: Long, block: (AccountPushState) -> AccountPushState) {
        _state.update { map -> map + (accountId to block(map[accountId] ?: AccountPushState())) }
    }

    fun remove(accountId: Long) = _state.update { it - accountId }

    fun clear() = _state.update { emptyMap() }
}
