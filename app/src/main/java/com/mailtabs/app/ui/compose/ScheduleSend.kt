package com.mailtabs.app.ui.compose

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.filled.WbTwilight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mailtabs.app.R
import com.mailtabs.app.ui.main.currentLocale
import com.mailtabs.app.ui.theme.CardShape
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Подпись времени отправки: «сегодня, 18:00», «завтра, 8:00», «пт, 5 дек., 9:30». */
fun formatSendTime(epochMs: Long, locale: Locale, is24h: Boolean): String {
    val zone = ZoneId.systemDefault()
    val dt = Instant.ofEpochMilli(epochMs).atZone(zone)
    val today = LocalDate.now(zone)
    val time = dt.format(DateTimeFormatter.ofPattern(if (is24h) "H:mm" else "h:mm a", locale))
    return when (dt.toLocalDate()) {
        today -> "${todayWord(locale)}, $time"
        today.plusDays(1) -> "${tomorrowWord(locale)}, $time"
        else -> dt.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) + ", " + time
    }
}

private fun todayWord(locale: Locale) = when (locale.language) {
    "ru" -> "сегодня"; "de" -> "heute"; else -> "today"
}

private fun tomorrowWord(locale: Locale) = when (locale.language) {
    "ru" -> "завтра"; "de" -> "morgen"; else -> "tomorrow"
}

/**
 * Выбор времени отправки: готовые варианты и «Выбрать дату и время».
 * @param onPick время в epoch ms (всегда в будущем).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleSendDialog(onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    val context = LocalContext.current
    val locale = currentLocale()
    val is24h = DateFormat.is24HourFormat(context)
    val zone = ZoneId.systemDefault()
    val now = remember { LocalDateTime.now(zone) }
    var pickDate by remember { mutableStateOf(false) }
    var pickedDate by remember { mutableStateOf<LocalDate?>(null) }

    data class Preset(val icon: ImageVector, val title: Int, val at: LocalDateTime)

    val presets = remember(now) {
        buildList {
            add(Preset(Icons.Default.Schedule, R.string.schedule_in_hour, now.plusHours(1).truncatedTo(ChronoUnit.MINUTES)))
            if (now.toLocalTime().isBefore(LocalTime.of(17, 0))) {
                add(Preset(Icons.Default.WbTwilight, R.string.schedule_this_evening, now.toLocalDate().atTime(18, 0)))
            }
            add(Preset(Icons.Default.WbSunny, R.string.schedule_tomorrow_morning, now.toLocalDate().plusDays(1).atTime(8, 0)))
        }
    }

    if (!pickDate && pickedDate == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.schedule_send)) },
            text = {
                Column {
                    presets.forEach { p ->
                        val ms = p.at.atZone(zone).toInstant().toEpochMilli()
                        PresetRow(p.icon, stringResource(p.title), formatSendTime(ms, locale, is24h)) { onPick(ms) }
                    }
                    PresetRow(Icons.Default.CalendarMonth, stringResource(R.string.schedule_pick), null) { pickDate = true }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (pickDate) {
        val todayUtc = LocalDate.now(zone).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val state = rememberDatePickerState(
            initialSelectedDateMillis = todayUtc,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= todayUtc
            },
        )
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    val ms = state.selectedDateMillis ?: todayUtc
                    pickedDate = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                    pickDate = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DatePicker(state = state) }
    }

    pickedDate?.let { date ->
        val initial = now.plusHours(1)
        val state = rememberTimePickerState(initialHour = initial.hour, initialMinute = 0, is24Hour = is24h)
        AlertDialog(
            onDismissRequest = { pickedDate = null },
            title = { Text(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale))) },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    var at = date.atTime(state.hour, state.minute).atZone(zone).toInstant().toEpochMilli()
                    // Время в прошлом (сегодня, но уже прошло) — отправим через минуту.
                    val soon = System.currentTimeMillis() + 60_000L
                    if (at < soon) at = soon
                    onPick(at)
                }) { Text(stringResource(R.string.schedule_confirm)) }
            },
            dismissButton = { TextButton(onClick = { pickedDate = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PresetRow(icon: ImageVector, title: String, subtitle: String?, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (subtitle != null) {
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
