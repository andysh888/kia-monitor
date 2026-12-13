/*
 * Экран комбинированного журнала обмена с ELM327.
 * Показывает терминал для отправки AT-команд и PID-запросов, записи обмена в
 * человекочитаемом виде, переключатель записи в файл, выбор сессии для «Поделиться»
 * и экспорт CSV.
 */
package com.kiamonitor.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kiamonitor.app.obd.CombinedLogFormatter
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.LogEntry
import com.kiamonitor.app.obd.LogSession
import com.kiamonitor.app.ui.UiState
import com.kiamonitor.app.ui.theme.Amber
import com.kiamonitor.app.ui.theme.Danger
import com.kiamonitor.app.ui.theme.Success
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val sessionTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss", Locale.US)

/**
 * Экран журнала с терминалом, переключателем записи и прокручиваемым списком записей.
 *
 * @param ui состояние экрана.
 * @param onClear очистить буфер журнала.
 * @param onToggleRecording включить или выключить запись в файл.
 * @param onShare поделиться сессией (null — текущим буфером).
 * @param onExportCsv экспортировать текущий буфер в CSV.
 * @param onTerminalInput обновить текст команды терминала.
 * @param onSend отправить команду.
 */
@Composable
fun LogScreen(
    ui: UiState,
    onClear: () -> Unit,
    onToggleRecording: (Boolean) -> Unit,
    onShare: (String?) -> Unit,
    onExportCsv: () -> Unit,
    onTerminalInput: (String) -> Unit,
    onSend: () -> Unit,
) {
    var shareDialogVisible by remember { mutableStateOf(false) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    if (landscape) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier
                    .widthIn(min = 280.dp, max = 360.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LogHeader(ui, onToggleRecording)
                LogActions(
                    onClear = onClear,
                    onExportCsv = onExportCsv,
                    onShareClick = { shareDialogVisible = true },
                )
                TerminalCard(ui, onTerminalInput, onSend)
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Обмен", style = MaterialTheme.typography.titleMedium)
                LogList(
                    log = ui.log,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogHeader(ui, onToggleRecording)
            LogActions(
                onClear = onClear,
                onExportCsv = onExportCsv,
                onShareClick = { shareDialogVisible = true },
            )
            TerminalCard(ui, onTerminalInput, onSend)
            Text("Обмен", style = MaterialTheme.typography.titleMedium)
            LogList(
                log = ui.log,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }

    if (shareDialogVisible) {
        ShareDialog(
            sessions = ui.logSessions,
            onDismiss = { shareDialogVisible = false },
            onSelect = { sessionId ->
                shareDialogVisible = false
                onShare(sessionId)
            },
        )
    }
}

/**
 * Заголовок журнала со статусом записи и переключателем.
 *
 * @param ui состояние экрана.
 * @param onToggleRecording включить или выключить запись в файл.
 */
@Composable
private fun LogHeader(ui: UiState, onToggleRecording: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Лог",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (ui.logRecording) {
                    "Запись в файл включена"
                } else {
                    "Запись в файл выключена"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = "Запись",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Switch(
            checked = ui.logRecording,
            onCheckedChange = onToggleRecording,
        )
    }
}

/**
 * Кнопки управления журналом.
 *
 * @param onClear очистить буфер.
 * @param onExportCsv экспортировать CSV.
 * @param onShareClick открыть диалог выбора сессии.
 */
@Composable
private fun LogActions(
    onClear: () -> Unit,
    onExportCsv: () -> Unit,
    onShareClick: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = onClear) {
            Text("Очистить")
        }
        TextButton(onClick = onExportCsv) {
            Text("CSV")
        }
        TextButton(onClick = onShareClick) {
            Text("Поделиться")
        }
    }
}

/**
 * Прокручиваемый список журнала с автопрокруткой только у нижнего края.
 *
 * @param log записи журнала.
 * @param modifier модификатор списка.
 */
@Composable
private fun LogList(log: List<LogEntry>, modifier: Modifier) {
    if (log.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = "Лог пуст.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val listState = rememberLazyListState()
    val atBottom by remember(log) {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible >= log.lastIndex - 1
        }
    }

    LaunchedEffect(log.lastOrNull()?.id) {
        if (atBottom && log.isNotEmpty()) {
            listState.scrollToItem(log.lastIndex)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(log, key = { it.id }) { entry ->
            LogRow(entry)
        }
    }
}

/**
 * Диалог выбора сессии журнала или текущего буфера для отправки.
 *
 * @param sessions сохранённые сессии, начиная с самой новой.
 * @param onDismiss закрыть диалог.
 * @param onSelect выбрать сессию (null — текущий буфер).
 */
@Composable
private fun ShareDialog(
    sessions: List<LogSession>,
    onDismiss: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Поделиться логом") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TextButton(onClick = { onSelect(null) }) {
                    Text("Текущий буфер")
                }
                if (sessions.isEmpty()) {
                    Text(
                        text = "Сохранённых сессий нет",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    sessions.forEach { session ->
                        TextButton(onClick = { onSelect(session.id) }) {
                            Text(
                                text = "${formatSessionTime(session.startTs)} • " +
                                    "${session.partCount} ч. • ${formatSize(session.sizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        },
    )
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
            modifier = Modifier.padding(12.dp),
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
 * Блок журнала в том же виде, в котором он попадает в TXT-файл.
 *
 * @param entry запись журнала.
 */
@Composable
private fun LogRow(entry: LogEntry) {
    val color = when (entry.direction) {
        LogEntry.Direction.TX -> Amber
        LogEntry.Direction.RX -> MaterialTheme.colorScheme.onSurface
        LogEntry.Direction.PAUSE -> MaterialTheme.colorScheme.onSurfaceVariant
        LogEntry.Direction.INFO -> Success
        LogEntry.Direction.ERROR -> Danger
    }

    Text(
        text = CombinedLogFormatter.formatEntry(entry),
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        color = color,
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}

private fun formatSessionTime(timestamp: Long): String =
    sessionTimeFormatter.format(
        Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()),
    )

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f МБ".format(Locale.US, bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.0f КБ".format(Locale.US, bytes / 1024.0)
    else -> "$bytes Б"
}
