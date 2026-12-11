/*
 * Экран живого мониторинга ключевых параметров.
 * Показывает блоки DPF, температур и электрики в портретной или ландшафтной раскладке,
 * переключает режим средних/максимальных значений, автоматически подбирает размер шрифта
 * под размер ячейки и приглушает значения при устаревших данных.
 */
package com.kiamonitor.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kiamonitor.app.obd.Mode22Value
import com.kiamonitor.app.ui.UiState
import com.kiamonitor.app.ui.theme.Amber
import kotlinx.coroutines.delay
import java.util.Locale

private val LocalCompactCells = staticCompositionLocalOf { false }
private val LocalStale = staticCompositionLocalOf { false }
private val LocalSharedValueFont = staticCompositionLocalOf { 20.sp }
private val LocalValueFitSink = staticCompositionLocalOf<((String, TextUnit) -> Unit)?> { null }

/**
 * Экран мониторинга, выбирающий раскладку по ориентации экрана.
 *
 * @param ui состояние экрана с текущими параметрами.
 * @param stale признак устаревших данных.
 */
@Composable
fun MonitoringScreen(
    ui: UiState,
    stale: Boolean,
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val fits = remember(landscape) { mutableStateMapOf<String, TextUnit>() }
    var sharedValueFont by remember(landscape) { mutableStateOf(24.sp) }
    var fontLocked by remember(landscape) { mutableStateOf(false) }
    var avgMode by remember { mutableStateOf(false) }
    val avgModeState = rememberUpdatedState(avgMode)
    val toggleAvg: () -> Unit = { avgMode = !avgMode }

    LaunchedEffect(landscape) {
        fontLocked = false
        delay(1_500L)
        fontLocked = true
    }

    LaunchedEffect(avgMode) {
        if (avgMode) {
            delay(15_000L)
            avgMode = false
        }
    }

    val fitSink = remember(landscape) {
        { key: String, fit: TextUnit ->
            if (!fontLocked && !avgModeState.value) {
                fits[key] = fit
                sharedValueFont = fits.values.minByOrNull { it.value } ?: fit
            }
        }
    }

    CompositionLocalProvider(
        LocalStale provides stale,
        LocalSharedValueFont provides sharedValueFont,
        LocalValueFitSink provides fitSink,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (landscape) {
                LandscapeBlocks(ui, avgMode, toggleAvg, Modifier.weight(1f))
            } else {
                PortraitBlocks(ui, avgMode, toggleAvg, Modifier.weight(1f))
            }
        }
    }
}

/**
 * Портретная раскладка: вертикальный стек блоков DPF, температур и электрики.
 *
 * @param ui состояние экрана.
 * @param avgMode включён ли режим средних/максимальных значений.
 * @param onToggleAvg переключить режим средних/максимальных значений.
 * @param modifier модификатор контейнера.
 */
@Composable
private fun PortraitBlocks(
    ui: UiState,
    avgMode: Boolean,
    onToggleAvg: () -> Unit,
    modifier: Modifier,
) {
    val avgColor = MaterialTheme.colorScheme.secondary
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SectionCard(
            title = "DPF (сажевый фильтр)",
            modifier = Modifier.weight(2f),
            action = { AvgMaxButton(avgMode, onToggleAvg) },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DeltaPressureCell(ui, avgMode, Modifier.weight(1f))
                MetricCell(
                    label = if (avgMode) "Сажа, г/100км" else "Сажа, г",
                    value = if (avgMode) sootPer100(ui) else number(ui, "soot_mass", 1),
                    modifier = Modifier.weight(1f),
                    highlight = !avgMode,
                    valueColorOverride = if (avgMode) avgColor else null,
                )
                MetricCell(
                        label = if (avgMode) "Сажа, км/г" else "От прожига, км",
                    value = if (avgMode) kmPerGram(ui) else number(ui, "distance_since_regen", 1),
                    modifier = Modifier.weight(1f),
                    valueColorOverride = if (avgMode) avgColor else null,
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricCell(
                    label = "Режим",
                    value = if (avgMode) {
                        "—"
                    } else {
                        display(ui, "regen_counter") ?: number(ui, "regen_counter", 0)
                    },
                    modifier = Modifier.weight(1f),
                    valueColorOverride = if (avgMode) avgColor else null,
                )
                MetricCell(
                    label = "EGT1, °C",
                    value = if (avgMode) averageEgt(ui) else number(ui, "egt1", 0),
                    modifier = Modifier.weight(1f),
                    valueColorOverride = if (avgMode) avgColor else null,
                )
                MetricCell(
                    label = "EGT2, °C",
                    value = if (avgMode) averageEgt(ui) else number(ui, "egt2", 0),
                    modifier = Modifier.weight(1f),
                    highlight = !avgMode,
                    valueColorOverride = if (avgMode) avgColor else null,
                )
            }
        }

        SectionCard("Температуры", Modifier.weight(1.15f)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricCell(
                    label = "Антифриз, °C",
                    value = number(ui, "coolant_temp", 0),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "Масло, °C",
                    value = number(ui, "oil_temp", 0),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "ATF, °C",
                    value = number(ui, "atf_temp", 0),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        SectionCard("Электрика", Modifier.weight(1.15f)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MetricCell(
                    label = "Ток AMS, A",
                    value = number(ui, "battery_current", 1),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "Напряж, В",
                    value = number(ui, "battery_voltage", 2),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = if (avgMode) "SoH, %" else "SoC, %",
                    value = if (avgMode) {
                        number(ui, "battery_soh", 0)
                    } else {
                        number(ui, "battery_soc", 0)
                    },
                    modifier = Modifier.weight(1f),
                    valueColorOverride = if (avgMode) avgColor else null,
                )
            }
        }
    }
}

/**
 * Ландшафтная раскладка: горизонтальные блоки DPF, температур и электрики с кнопкой режима.
 *
 * @param ui состояние экрана.
 * @param avgMode включён ли режим средних/максимальных значений.
 * @param onToggleAvg переключить режим средних/максимальных значений.
 * @param modifier модификатор контейнера.
 */
@Composable
private fun LandscapeBlocks(
    ui: UiState,
    avgMode: Boolean,
    onToggleAvg: () -> Unit,
    modifier: Modifier,
) {
    val avgColor = MaterialTheme.colorScheme.secondary
    CompositionLocalProvider(LocalCompactCells provides true) {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
        SectionCard(
            title = "DPF (сажевый фильтр)",
            modifier = Modifier.weight(2.1f),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DeltaPressureCell(ui, avgMode, Modifier.weight(1f))
                    MetricCell(
                        label = if (avgMode) "Сажа, г/100км" else "Сажа, г",
                        value = if (avgMode) sootPer100(ui) else number(ui, "soot_mass", 1),
                        modifier = Modifier.weight(1f),
                        highlight = !avgMode,
                        valueColorOverride = if (avgMode) avgColor else null,
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MetricCell(
                    label = if (avgMode) "Сажа, км/г" else "От прожига, км",
                        value = if (avgMode) kmPerGram(ui) else number(ui, "distance_since_regen", 1),
                        modifier = Modifier.weight(1f),
                        valueColorOverride = if (avgMode) avgColor else null,
                    )
                    MetricCell(
                        label = "Режим",
                        value = if (avgMode) {
                            "—"
                        } else {
                            display(ui, "regen_counter") ?: number(ui, "regen_counter", 0)
                        },
                        modifier = Modifier.weight(1f),
                        valueColorOverride = if (avgMode) avgColor else null,
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MetricCell(
                        label = "EGT1, °C",
                        value = if (avgMode) averageEgt(ui) else number(ui, "egt1", 0),
                        modifier = Modifier.weight(1f),
                        valueColorOverride = if (avgMode) avgColor else null,
                    )
                    MetricCell(
                        label = "EGT2, °C",
                        value = if (avgMode) averageEgt(ui) else number(ui, "egt2", 0),
                        modifier = Modifier.weight(1f),
                        highlight = !avgMode,
                        valueColorOverride = if (avgMode) avgColor else null,
                    )
                }
            }
        }

        SectionCard("Температуры", Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MetricCell(
                    label = "Антифриз, °C",
                    value = number(ui, "coolant_temp", 0),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "Масло, °C",
                    value = number(ui, "oil_temp", 0),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "ATF, °C",
                    value = number(ui, "atf_temp", 0),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        SectionCard("Электрика", Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MetricCell(
                    label = "Ток AMS, A",
                    value = number(ui, "battery_current", 1),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "Напряж, В",
                    value = number(ui, "battery_voltage", 2),
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = if (avgMode) "SoH, %" else "SoC, %",
                    value = if (avgMode) {
                        number(ui, "battery_soh", 0)
                    } else {
                        number(ui, "battery_soc", 0)
                    },
                    modifier = Modifier.weight(1f),
                    valueColorOverride = if (avgMode) avgColor else null,
                )
            }
        }

        AvgMaxLandscapeButton(
            active = avgMode,
            onClick = onToggleAvg,
            modifier = Modifier
                .width(42.dp)
                .padding(top = 4.dp),
        )
    }
    }
}

/**
 * Ячейка дифференциального давления DPF: текущее значение или максимум с прошлого прожига.
 *
 * @param ui состояние экрана.
 * @param avgMode показывать ли максимум вместо текущего значения.
 * @param modifier модификатор ячейки.
 */
@Composable
private fun DeltaPressureCell(
    ui: UiState,
    avgMode: Boolean,
    modifier: Modifier,
) {
    MetricCell(
        label = "Δ давл, hPa",
        value = if (avgMode) {
            ui.maxDpSinceRegenHpa?.let { decimal(it, 1) } ?: "—"
        } else {
            number(ui, "dpf_dp", 1)
        },
        modifier = modifier,
        highlight = !avgMode,
        valueColorOverride = if (avgMode) MaterialTheme.colorScheme.secondary else null,
    )
}

/**
 * Карточка-секция с заголовком и необязательным действием в правом верхнем углу.
 *
 * @param title заголовок секции.
 * @param modifier модификатор карточки.
 * @param action необязательный Composable-элемент действия.
 * @param content содержимое секции.
 */
@Composable
private fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val stale = LocalStale.current
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                        alpha = if (stale) 0.55f else 1f,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                action?.invoke()
            }
            content()
        }
    }
}

/**
 * Кнопка переключения режима средних/максимальных значений.
 *
 * @param active включён ли режим.
 * @param onClick обработчик нажатия.
 */
@Composable
private fun AvgMaxButton(active: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(
            contentColor = MaterialTheme.colorScheme.secondary,
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
    ) {
        Text(if (active) "Avg/Max •" else "Avg/Max", fontSize = 11.sp)
    }
}

/**
 * Вертикальная кнопка режима средних/максимальных значений для ландшафта.
 *
 * @param active включён ли режим.
 * @param onClick обработчик нажатия.
 * @param modifier модификатор кнопки.
 */
@Composable
private fun AvgMaxLandscapeButton(
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.border(
            width = 1.dp,
            color = if (active) {
                MaterialTheme.colorScheme.secondary
            } else {
                MaterialTheme.colorScheme.outline
            },
            shape = RoundedCornerShape(8.dp),
        ),
        colors = ButtonDefaults.textButtonColors(
            contentColor = MaterialTheme.colorScheme.secondary,
        ),
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Avg", fontSize = 11.sp, maxLines = 1)
            Text("Max", fontSize = 11.sp, maxLines = 1)
        }
    }
}

/**
 * Ячейка метрики с подписью и автоматически масштабируемым значением.
 *
 * @param label подпись метрики.
 * @param value отформатированное значение.
 * @param modifier модификатор ячейки.
 * @param highlight выделять ли значение акцентным цветом.
 * @param valueColorOverride необязательный цвет значения.
 */
@Composable
private fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    valueColorOverride: Color? = null,
) {
    val compact = LocalCompactCells.current
    val stale = LocalStale.current
    val labelSize = if (compact) 18.sp else 13.sp
    val labelLine = if (compact) 20.sp else 14.sp
    val cellPadding = if (compact) 4.dp else 5.dp

    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(
        alpha = if (stale) 0.55f else 1f,
    )
    val baseValueColor = valueColorOverride
        ?: if (highlight) Amber else MaterialTheme.colorScheme.onSurface
    val valueColor = if (stale) baseValueColor.copy(alpha = 0.42f) else baseValueColor

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp),
            )
            .padding(cellPadding),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = label,
                fontSize = labelSize,
                lineHeight = labelLine,
                color = labelColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            AutoSizeValue(
                text = value,
                fitKey = label,
                color = valueColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }
}

/**
 * Значение, подбирающее единый размер шрифта под доступную область ячейки.
 *
 * @param text отображаемый текст.
 * @param fitKey ключ для согласования размера между ячейками.
 * @param color цвет текста.
 * @param modifier модификатор контейнера.
 */
@Composable
private fun AutoSizeValue(
    text: String,
    fitKey: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val compact = LocalCompactCells.current
    val sharedFont = LocalSharedValueFont.current
    val fitSink = LocalValueFitSink.current

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.BottomEnd,
    ) {
        val measurer = rememberTextMeasurer()
        val maxWidthPx = constraints.maxWidth
        val maxHeightPx = constraints.maxHeight

        LaunchedEffect(fitKey, maxWidthPx, maxHeightPx, compact) {
            var candidate = if (compact) 50.sp else 60.sp
            val minimum = 12.sp
            while (candidate.value > minimum.value) {
                val result = measurer.measure(
                    text = androidx.compose.ui.text.AnnotatedString("000,0"),
                    style = TextStyle(
                        fontSize = candidate,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    softWrap = false,
                )
                if (result.size.width <= maxWidthPx && result.size.height <= maxHeightPx) {
                    break
                }
                candidate = (candidate.value * 0.94f).sp
            }
            fitSink?.invoke(fitKey, candidate)
        }

        Text(
            text = text,
            style = TextStyle(
                fontSize = sharedFont,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End,
            ),
            color = color,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
    }
}

/**
 * Возвращает значение Mode 22 по ключу.
 *
 * @param ui состояние экрана.
 * @param key ключ параметра.
 * @return значение или null, если данных нет.
 */
private fun value(ui: UiState, key: String): Mode22Value? = ui.mode22[key]

/**
 * Форматирует числовое значение Mode 22 с заданным числом знаков.
 *
 * @param ui состояние экрана.
 * @param key ключ параметра.
 * @param decimals количество знаков после запятой.
 * @return отформатированная строка или «—».
 */
private fun number(ui: UiState, key: String, decimals: Int): String =
    value(ui, key)?.value?.let { decimal(it, decimals) } ?: "—"

/**
 * Возвращает текстовое представление значения Mode 22.
 *
 * @param ui состояние экрана.
 * @param key ключ параметра.
 * @return строка отображения или null.
 */
private fun display(ui: UiState, key: String): String? = value(ui, key)?.display

/**
 * Считает массу сажи на 100 км по пробегу после прожига.
 *
 * @param ui состояние экрана.
 * @return отформатированное значение или «—».
 */
private fun sootPer100(ui: UiState): String {
    val soot = value(ui, "soot_mass")?.value
    val distance = value(ui, "distance_since_regen")?.value
    return if (soot != null && distance != null && distance > 0.0) {
        decimal(soot / distance * 100.0, 2)
    } else {
        "—"
    }
}

/**
 * Считает пробег на грамм сажи по массе сажи и пробегу после прожига.
 *
 * @param ui состояние экрана.
 * @return отформатированное значение или «—».
 */
private fun kmPerGram(ui: UiState): String {
    val soot = value(ui, "soot_mass")?.value
    val distance = value(ui, "distance_since_regen")?.value
    return if (soot != null && distance != null && soot > 0.0) {
        decimal(distance / soot, 2)
    } else {
        "—"
    }
}

/**
 * Средняя температура EGT по доступным датчикам EGT1 и EGT2.
 *
 * @param ui состояние экрана.
 * @return отформатированное значение или «—».
 */
private fun averageEgt(ui: UiState): String {
    val values = listOfNotNull(
        value(ui, "egt1")?.value,
        value(ui, "egt2")?.value,
    )
    return if (values.isEmpty()) "—" else decimal(values.average(), 0)
}

/**
 * Форматирует число с заданным числом знаков после запятой.
 *
 * @param value значение.
 * @param decimals количество знаков (0–3).
 * @return отформатированная строка.
 */
private fun decimal(value: Double, decimals: Int): String {
    val format = when (decimals) {
        0 -> "%.0f"
        1 -> "%.1f"
        2 -> "%.2f"
        else -> "%.3f"
    }
    return format.format(Locale.getDefault(), value)
}
