/*
 * Экран диагностических параметров.
 * Показывает ключевые метрики Mode 01 и Mode 22, блок DPF/прожига с прогнозом, дополнительные
 * параметры Mode 22, стандартные PID, список поддерживаемых PID и форму запроса Mode 22/21,
 * а также переключение LIVE-режима и обновление данных.
 */
package com.kiamonitor.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.Mode22Value
import com.kiamonitor.app.obd.PidReading
import com.kiamonitor.app.obd.PidRegistry
import com.kiamonitor.app.obd.RegenEtaEstimator
import com.kiamonitor.app.ui.UiState
import com.kiamonitor.app.ui.theme.Amber
import com.kiamonitor.app.ui.theme.Danger
import com.kiamonitor.app.ui.theme.Success
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Экран параметров: карточки метрик, PID и запросов Mode 22.
 *
 * @param ui состояние экрана.
 * @param onRefresh обновить показания.
 * @param onToggleLive включить или выключить живой опрос.
 * @param onReadSupportedPids запросить поддерживаемые PID.
 * @param onProbeMode22 отправить запрос Mode 22/21.
 * @param onMode22Input обновить текст запроса Mode 22.
 */
@Composable
fun ParametersScreen(
    ui: UiState,
    onRefresh: () -> Unit,
    onToggleLive: (Boolean) -> Unit,
    onReadSupportedPids: () -> Unit,
    onProbeMode22: () -> Unit,
    onMode22Input: (String) -> Unit,
) {
    if (ui.connection !is ConnectionState.Connected) {
        NotConnectedState()
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Параметры",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Mode 01 и Mode 22 с KIA Sorento Prime D4HB",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onRefresh, enabled = !ui.isBusy) {
                Text("Обновить")
            }
            Button(
                onClick = { onToggleLive(!ui.isLive) },
                enabled = !ui.isBusy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (ui.isLive) Danger else Amber,
                    contentColor = if (ui.isLive) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text(if (ui.isLive) "Стоп" else "LIVE")
            }
        }

        if (ui.isBusy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        KeyMetrics(ui)
        DpfMode22Card(ui)
        AdditionalMode22Card(ui)
        StandardPidsCard(ui.readings)
        SupportedPidsCard(ui, onReadSupportedPids)
        Mode22Card(ui, onMode22Input, onProbeMode22)
    }
}

/** Заглушка, показываемая при отсутствии подключения к адаптеру. */
@Composable
private fun NotConnectedState() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Нет подключения", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Подключитесь к ELM327 на вкладке «Подключение».",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private data class MetricUi(
    val label: String,
    val value: String,
    val unit: String,
    val highlight: Boolean = false,
)

/**
 * Блок ключевых параметров из Mode 01 и Mode 22 в виде сетки карточек.
 *
 * @param ui состояние экрана.
 */
@Composable
private fun KeyMetrics(ui: UiState) {
    val metrics = listOf(
        standardMetric(0x0C, ui.readings),
        standardMetric(0x0D, ui.readings),
        standardMetric(0x05, ui.readings),
        standardMetric(0x42, ui.readings),
        mode22Metric("soot_mass", "Масса сажи", ui.mode22, 2),
        mode22Metric("egt2", "EGT 2", ui.mode22, 0),
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Ключевые параметры", style = MaterialTheme.typography.titleMedium)

        metrics.chunked(2).forEach { rowMetrics ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowMetrics.forEach { metric ->
                    MetricCard(
                        metric = metric,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (rowMetrics.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * Карточка одной метрики с подписью, значением и единицей измерения.
 *
 * @param metric данные метрики.
 * @param modifier модификатор карточки.
 */
@Composable
private fun MetricCard(metric: MetricUi, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = metric.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = metric.value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (metric.highlight) Amber else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = metric.unit,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Карточка DPF и прожига: состояние, масса сажи, EGT и прогноз завершения.
 *
 * @param ui состояние экрана.
 */
@Composable
private fun DpfMode22Card(ui: UiState) {
    val values = ui.mode22
    val regen = values["regen_state"]
    val regenActive = regen?.value == 1.0

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("DPF / прожиг", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Mode 22 • ECM 7E0 / 7E8",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    color = if (regenActive) {
                        Amber.copy(alpha = 0.18f)
                    } else {
                        Success.copy(alpha = 0.14f)
                    },
                    shape = RoundedCornerShape(50),
                ) {
                    Text(
                        text = regen?.display ?: "нет данных",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        color = if (regenActive) Amber else Success,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Масса сажи",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = values["soot_mass"]?.value?.let { formatDecimals(it, 2) } ?: "—",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Amber,
                    )
                    Text(
                        text = "g",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "EGT 2 перед DPF",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = values["egt2"]?.value?.let { formatDecimals(it, 0) } ?: "—",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "°C",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Mode22Row("EGT 1", values["egt1"], 0, "°C")
            Mode22Row("ΔP DPF", values["dpf_dp"], 1, "у.е.")
            Mode22Row("Пробег после регенерации", values["distance_since_regen"], 3, "km")
            Mode22Row("Топливо после регенерации", values["fuel_since_regen"], 1, "L")
            Mode22Row("Пробег последней регенерации", values["distance_last_regen"], 3, "km")
            Mode22Row("Счётчик регенераций", values["regen_count"], 0, "")

            if (regenActive) {
                val eta = RegenEtaEstimator.etaMinutes()
                Text(
                    text = "Прогноз до завершения: " +
                        (eta?.let { "~$it мин" } ?: "недостаточно данных"),
                    style = MaterialTheme.typography.titleSmall,
                    color = Amber,
                )
            }

            Text(
                text = "Формулы по базам Kia; проверяются на D4HB. ED03 использует префикс 2 байта.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ui.mode22UpdatedAt?.let { timestamp ->
                Text(
                    text = "Обновлено: ${formatTime(timestamp)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Карточка дополнительных параметров Mode 22 (ATF, вентиляторы, АКБ и байт состояния ED03).
 *
 * @param ui состояние экрана.
 */
@Composable
private fun AdditionalMode22Card(ui: UiState) {
    val values = ui.mode22
    val rows = listOf(
        Triple("atf_temp", "Температура ATF", 0),
        Triple("torque", "Крутящий момент", 0),
        Triple("fan_low", "Вентилятор 1", 0),
        Triple("fan_high", "Вентилятор 2", 0),
        Triple("battery_soh", "Состояние АКБ (SOH)", 0),
        Triple("battery_capacity", "Ёмкость АКБ", 0),
        Triple("battery_charging", "Зарядка АКБ", 0),
        Triple("regen_state_byte", "Байт состояния ED03", 0),
    )

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Дополнительно по Mode 22", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "ATF — TCM 7E1/7E9, остальное — ECM. Формулы требуют проверки.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            rows.forEach { (key, label, decimals) ->
                val value = values[key]
                Mode22Row(
                    label = label,
                    value = value,
                    decimals = decimals,
                    unit = value?.unit.orEmpty(),
                )
            }

            val gearPosition = values["gear_position"]?.display
            val gearRaw = values["gear_raw"]?.value?.toInt()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Селектор АКПП",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (gearRaw != null) {
                        "${gearPosition ?: "?"} (raw $gearRaw)"
                    } else {
                        "—"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

/**
 * Строка значения Mode 22 с подписью и единицей измерения.
 *
 * @param label подпись параметра.
 * @param value значение или null при отсутствии данных.
 * @param decimals количество знаков при форматировании числа.
 * @param unit единица измерения.
 */
@Composable
private fun Mode22Row(
    label: String,
    value: Mode22Value?,
    decimals: Int,
    unit: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value?.display ?: value?.value?.let { formatDecimals(it, decimals) } ?: "—",
            style = MaterialTheme.typography.titleMedium,
            color = if (value?.value == null && value?.display == null) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
        if (unit.isNotBlank()) {
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = unit,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Карточка стандартных PID Mode 01 для сравнения с Mode 22.
 *
 * @param readings текущие показания PID.
 */
@Composable
private fun StandardPidsCard(readings: Map<Int, PidReading>) {
    val pids = listOf(0x7C, 0x7A, 0x78, 0x79, 0x7B)

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Стандартные PID Mode 01", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Для сравнения с Mode 22. На D4HB часть PID может не поддерживаться.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            pids.forEach { pid ->
                StandardPidRow(pid, readings[pid])
            }
        }
    }
}

/**
 * Строка стандартного PID с именем, кодом, значением и сырым ответом.
 *
 * @param pid код PID.
 * @param reading показание PID или null.
 */
@Composable
private fun StandardPidRow(pid: Int, reading: PidReading?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(PidRegistry.displayName(pid), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = "01%02X".format(pid),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            val value = reading?.value
            Text(
                text = when {
                    reading == null -> "—"
                    value == null -> "RAW"
                    else -> "${formatValue(value)} ${reading.unit}"
                },
                style = MaterialTheme.typography.titleMedium,
            )
            reading?.let {
                Text(
                    text = it.rawHex,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Карточка списка поддерживаемых PID с кнопкой считывания.
 *
 * @param ui состояние экрана.
 * @param onReadSupportedPids запросить список поддерживаемых PID.
 */
@Composable
private fun SupportedPidsCard(ui: UiState, onReadSupportedPids: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Поддерживаемые PID",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onReadSupportedPids, enabled = !ui.isBusy) {
                    Text("Считать")
                }
            }
            if (ui.supportedPids.isEmpty()) {
                Text(
                    text = "Нажмите «Считать», чтобы запросить список поддерживаемых PID.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "Поддерживается PID: ${ui.supportedPids.size}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = ui.supportedPids.joinToString(", ") { "01%02X".format(it) },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Карточка ручного запроса Mode 22/21 с подсказками и результатом.
 *
 * @param ui состояние экрана.
 * @param onMode22Input обновить текст запроса.
 * @param onProbeMode22 отправить запрос.
 */
@Composable
private fun Mode22Card(
    ui: UiState,
    onMode22Input: (String) -> Unit,
    onProbeMode22: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Запрос Mode 22 / 21", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Введите 4 или 6 hex-символов: 22ED03 (ECM) или 21A0 (TCM).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("22ED03", "22ED94", "22E0F1", "22ED27", "22ED01", "21A0").forEach { pid ->
                    AssistChip(
                        onClick = { onMode22Input(pid) },
                        label = { Text(pid) },
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = ui.mode22Input,
                    onValueChange = onMode22Input,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Запрос") },
                    placeholder = { Text("22ED03") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                )
                Button(onClick = onProbeMode22, enabled = !ui.isBusy) {
                    Text("Отправить")
                }
            }

            ui.mode22Result?.let { result ->
                Text(
                    text = result,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(8.dp),
                        )
                        .padding(8.dp),
                )
            }
        }
    }
}

/**
 * Формирует метрику из стандартного показания PID.
 *
 * @param pid код PID.
 * @param readings текущие показания PID.
 * @return данные метрики для карточки.
 */
private fun standardMetric(pid: Int, readings: Map<Int, PidReading>): MetricUi {
    val reading = readings[pid]
    val value = reading?.value
    return MetricUi(
        label = PidRegistry.displayName(pid),
        value = when {
            reading == null -> "—"
            value == null -> "RAW"
            else -> formatValue(value)
        },
        unit = if (value == null) reading?.rawHex.orEmpty() else reading?.unit.orEmpty(),
    )
}

/**
 * Формирует выделенную метрику из значения Mode 22.
 *
 * @param key ключ параметра.
 * @param fallbackName имя по умолчанию, если значение не пришло.
 * @param values карта значений Mode 22.
 * @param decimals количество знаков при форматировании числа.
 * @return данные метрики для карточки.
 */
private fun mode22Metric(
    key: String,
    fallbackName: String,
    values: Map<String, Mode22Value>,
    decimals: Int,
): MetricUi {
    val value = values[key]
    return MetricUi(
        label = value?.name ?: fallbackName,
        value = value?.display ?: value?.value?.let { formatDecimals(it, decimals) } ?: "—",
        unit = value?.unit.orEmpty(),
        highlight = true,
    )
}

/**
 * Форматирует значение PID с одним знаком после запятой (или без знаков при |value| >= 100).
 *
 * @param value значение.
 * @return отформатированная строка.
 */
private fun formatValue(value: Double): String {
    val format = if (kotlin.math.abs(value) >= 100.0) "%.0f" else "%.1f"
    return format.format(Locale.getDefault(), value)
}

/**
 * Форматирует число с заданным числом знаков после запятой.
 *
 * @param value значение.
 * @param decimals количество знаков (0–3).
 * @return отформатированная строка.
 */
private fun formatDecimals(value: Double, decimals: Int): String {
    val format = when (decimals) {
        0 -> "%.0f"
        1 -> "%.1f"
        2 -> "%.2f"
        else -> "%.3f"
    }
    return format.format(Locale.getDefault(), value)
}

/**
 * Форматирует метку времени как часы:минуты:секунды.
 *
 * @param timestamp время в миллисекундах.
 * @return строка времени.
 */
private fun formatTime(timestamp: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
