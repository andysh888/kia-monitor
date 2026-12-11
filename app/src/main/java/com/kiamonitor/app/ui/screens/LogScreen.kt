/*
 * Экран журнала обмена с ELM327.
 * Показывает терминал для отправки AT-команд и PID-запросов, список записей обмена с
 * цветовой разметкой направлений, кнопки очистки и экспорта в CSV.
 */
package com.kiamonitor.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.LogEntry
import com.kiamonitor.app.ui.UiState
import com.kiamonitor.app.ui.theme.Amber
import com.kiamonitor.app.ui.theme.Danger
import com.kiamonitor.app.ui.theme.Success
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Экран журнала с терминалом и прокручиваемым списком записей.
 *
 * @param ui состояние экрана.
 * @param onClear очистить журнал.
 * @param onExport экспортировать журнал в CSV.
 * @param onTerminalInput обновить текст команды терминала.
 * @param onSend отправить команду.
 */
@Composable
fun LogScreen(
    ui: UiState,
    onClear: () -> Unit,
    onExport: () -> Unit,
    onTerminalInput: (String) -> Unit,
    onSend: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Лог",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Обмен с ELM327",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onClear) {
                Text("Очистить")
            }
            TextButton(onClick = onExport) {
                Text("CSV")
            }
        }

        TerminalCard(ui, onTerminalInput, onSend)

        Text("Обмен", style = MaterialTheme.typography.titleMedium)

        if (ui.log.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Лог пуст.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val listState = rememberLazyListState()
            LaunchedEffect(ui.log.size) {
                if (ui.log.isNotEmpty()) {
                    listState.animateScrollToItem(ui.log.lastIndex)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(ui.log) { entry ->
                    LogRow(entry)
                }
            }
        }
    }
}

/**
 * Карточка терминала ELM327 с полем ввода и кнопкой отправки.
 *
 * @param ui состояние экрана.
 * @param onTerminalInput обновить текст команды.
 * @param onSend отправить команду.
 */
@Composable
private fun TerminalCard(
    ui: UiState,
    onTerminalInput: (String) -> Unit,
    onSend: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Терминал ELM327", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "AT-команды и запросы PID. Только чтение.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = ui.terminalInput,
                    onValueChange = onTerminalInput,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("ATI или 010C") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                )
                Button(
                    onClick = onSend,
                    enabled = ui.connection is ConnectionState.Connected && ui.terminalInput.isNotBlank(),
                ) {
                    Text("Отправить")
                }
            }
        }
    }
}

/**
 * Строка журнала: время, направление и текст записи.
 *
 * @param entry запись журнала.
 */
@Composable
private fun LogRow(entry: LogEntry) {
    val time = remember(entry.timestamp) {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(entry.timestamp))
    }
    val color = when (entry.direction) {
        LogEntry.Direction.TX -> Amber
        LogEntry.Direction.RX -> MaterialTheme.colorScheme.onSurface
        LogEntry.Direction.INFO -> Success
        LogEntry.Direction.ERROR -> Danger
    }
    val text = remember(entry.text) {
        entry.text.replace("\r", "").replace("\n", " ⏎ ")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = time,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(82.dp),
        )
        Text(
            text = entry.direction.name,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = color,
            modifier = Modifier.width(44.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = color,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
