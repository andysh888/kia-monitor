/*
 * Экран истории завершённых прожигов DPF.
 * Строит таблицу событий регенерации с фоновыми столбиками (высота — пробег, ширина — масса
 * сажи), поддерживает портретную и ландшафтную раскладку, прокрутку/сдвиг и справку по значениям.
 */
package com.kiamonitor.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kiamonitor.app.data.RegenEvent
import com.kiamonitor.app.ui.UiState
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.max

private val LandscapeBarColor = Color(0xFF7F1D1D)
private val DarkColumnColor = Color(0xFF3F0E0E)
private val RegenLabels = listOf(
    "Одометр, км",
    "Пробег, км",
    "Сажа, г",
    "Ср. ΔP, hPa",
    "Макс ΔP, hPa",
    "Ср.T EGT2, °С",
    "Ср.T возд., °С",
    "Ср.T двиг., °С",
    "Топливо, л",
    "Время двигателя, ч",
    "Ср. скорость, км/ч",
    "Холодные пуски",
)

/**
 * Экран истории прожигов, выбирающий раскладку по ориентации экрана.
 *
 * @param ui состояние экрана с событиями прожига.
 * @param onReload перезагрузить историю.
 */
@Composable
fun RegenHistoryScreen(ui: UiState, onReload: () -> Unit) {
    val events = ui.regenEvents
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var showHelp by remember { mutableStateOf(false) }
    var startIndex by remember { mutableStateOf(0) }

    LaunchedEffect(events.size) {
        startIndex = startIndex.coerceIn(0, events.lastIndex.coerceAtLeast(0))
    }

    if (landscape) {
        LandscapeContent(
            events = events,
            startIndex = startIndex,
            onStartIndexChange = { startIndex = it },
            onReload = onReload,
            onShowHelp = { showHelp = true },
        )
    } else {
        PortraitContent(
            events = events,
            onReload = onReload,
            onShowHelp = { showHelp = true },
        )
    }

    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text("История (прожиги)") },
            text = {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Фоновый столбик: высота пропорциональна пробегу до прожига, ширина - массе сажи на момент прожига (более 10г)")
                    Text("значок ≈ — расчётное значение: прожиг восстановлен по пробегу.")
                    Text("<< и >> сдвигают таблицу на один прожиг.")
                    Text("Текущий цикл - это все события с момента начала предыдущего прожига до момента начала текущего прожига.")
                    Text("Если прожиг начался менее чем через 15 км после предыдущего, фон столбца темнее, а у пробега стоит пометка «(доп)».")
                    Text("Описание значений:")
                    Text("Одометр - общий пробег автомобиля на момент начала прожига")
                    Text("Пробег - пробег за текущий цикл")
                    Text("Сажа - накопленная масса сажи в DPF на момент начала прожига")
                    Text("Ср. ΔP - среднее дифференциальное давление DPF за текущий цикл")
                    Text("Макс ΔP - максимальное дифференциальное давление DPF за текущий цикл")
                    Text("Ср.T EGT2 - средняя температура выхлопа на датчике EGT2 за текущий цикл")
                    Text("Ср.T возд. - средняя температура воздуха по датчику на впуске за текущий цикл")
                    Text("Ср.T двиг. - средняя температура двигателя")
                    Text("Топливо - расход топлива за текущий цикл (по статистике ECU)")
                    Text("Время двигателя - время работы двигателя за текущий цикл")
                    Text("Ср. скорость - средняя скорость движения за текущий цикл")
                    Text("Холодные пуски - количество холодных пусков двигателя")
                }
            },
            confirmButton = {
                TextButton(onClick = { showHelp = false }) {
                    Text("Понятно")
                }
            },
        )
    }
}

/**
 * Портретная раскладка истории: горизонтально прокручиваемая таблица событий.
 *
 * @param events список событий прожига.
 * @param onReload перезагрузить историю.
 * @param onShowHelp показать справку.
 */
@Composable
private fun PortraitContent(
    events: List<RegenEvent>,
    onReload: () -> Unit,
    onShowHelp: () -> Unit,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "История (прожиги)",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Высота — км с прошлого прожига, ширина — масса сажи.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RegenHelpButton(onClick = onShowHelp, fontSize = 20.sp)
        }

        if (events.isEmpty()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Завершённых прожигов пока нет. Данные появятся после первого цикла.",
                        modifier = Modifier.padding(24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            return@Column
        }

        val maxDistance = max(1.0, events.maxOf { it.distanceSincePrevKm ?: 0.0 })

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
            ) {
                RegenLabelsColumn(
                    modifier = Modifier
                        .width(170.dp)
                        .fillMaxHeight(),
                    fontSize = 14.sp,
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(scrollState),
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    events.forEachIndexed { index, event ->
                        RegenEventColumn(
                            event = event,
                            maxDistance = maxDistance,
                            engineHours = engineHours(events, index),
                            hasPrevious = index > 0,
                            fontSize = 15.sp,
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RegenButton(
                label = "<<",
                onClick = {
                    scope.launch { scrollState.animateScrollBy(-320f) }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                fontSize = 20.sp,
            )
            RegenButton(
                label = ">>",
                onClick = {
                    scope.launch { scrollState.animateScrollBy(320f) }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                fontSize = 20.sp,
            )
            RegenButton(
                label = "Обновить",
                onClick = onReload,
                modifier = Modifier
                    .weight(1.6f)
                    .height(40.dp),
                fontSize = 20.sp,
            )
        }
    }
}

/**
 * Ландшафтная раскладка истории с кнопками сдвига и фиксированной колонкой подписей.
 *
 * @param events список событий прожига.
 * @param startIndex индекс первого видимого события.
 * @param onStartIndexChange изменить индекс первого видимого события.
 * @param onReload перезагрузить историю.
 * @param onShowHelp показать справку.
 */
@Composable
private fun LandscapeContent(
    events: List<RegenEvent>,
    startIndex: Int,
    onStartIndexChange: (Int) -> Unit,
    onReload: () -> Unit,
    onShowHelp: () -> Unit,
) {
    if (events.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Завершённых прожигов пока нет.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val maxDistance = max(1.0, events.maxOf { it.distanceSincePrevKm ?: 0.0 })
    val offset = events.take(startIndex).fold(0.dp) { acc, event ->
        acc + columnWidth(event)
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(4.dp),
    ) {
        RegenLabelsColumn(
            modifier = Modifier
                .width(180.dp)
                .fillMaxHeight(),
            fontSize = 12.5f.sp,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clipToBounds(),
        ) {
            Row(
                modifier = Modifier
                    .offset(x = 0.dp - offset)
                    .fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                events.forEachIndexed { index, event ->
                    RegenEventColumn(
                        event = event,
                        maxDistance = maxDistance,
                        engineHours = engineHours(events, index),
                        hasPrevious = index > 0,
                        fontSize = 12.5f.sp,
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .width(100.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            LandscapeButton("Обновить", onReload)
            LandscapeButton(
                "<<",
                { onStartIndexChange((startIndex - 1).coerceAtLeast(0)) },
            )
            LandscapeButton(
                ">>",
                { onStartIndexChange((startIndex + 1).coerceAtMost(events.lastIndex)) },
            )
            LandscapeButton("?", onShowHelp)
        }
    }
}

/**
 * Колонка подписей строк таблицы истории.
 *
 * @param modifier модификатор колонки.
 * @param fontSize размер шрифта подписей.
 */
@Composable
private fun RegenLabelsColumn(
    modifier: Modifier,
    fontSize: TextUnit,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        RegenLabels.forEach { label ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = label,
                    fontSize = fontSize,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Кнопка ландшафтной раскладки на всю ширину колонки.
 *
 * @param label текст кнопки.
 * @param onClick обработчик нажатия.
 */
@Composable
private fun LandscapeButton(label: String, onClick: () -> Unit) {
    RegenButton(
        label = label,
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp),
        fontSize = 15.sp,
    )
}

/**
 * Универсальная кнопка с рамкой.
 *
 * @param label текст кнопки.
 * @param onClick обработчик нажатия.
 * @param modifier модификатор кнопки.
 * @param fontSize размер шрифта.
 */
@Composable
private fun RegenButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 20.sp,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outline,
                shape = shape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = fontSize,
            maxLines = 1,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Кнопка «?» для открытия справки.
 *
 * @param onClick обработчик нажатия.
 * @param fontSize размер шрифта.
 */
@Composable
private fun RegenHelpButton(
    onClick: () -> Unit,
    fontSize: TextUnit = 16.sp,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .width(44.dp)
            .height(40.dp)
            .clip(shape)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outline,
                shape = shape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text("?", fontSize = fontSize, maxLines = 1)
    }
}

/**
 * Колонка одного события прожига: фоновый столбик и строки значений.
 *
 * @param event событие прожига.
 * @param maxDistance максимальный пробег среди событий для нормировки высоты.
 * @param engineHours наработка двигателя за цикл, если известна.
 * @param hasPrevious есть ли предыдущее событие в истории.
 * @param fontSize размер шрифта значений.
 */
@Composable
private fun RegenEventColumn(
    event: RegenEvent,
    maxDistance: Double,
    engineHours: Double?,
    hasPrevious: Boolean,
    fontSize: TextUnit,
) {
    val barWidth = barWidth(event.sootStartG)
    val columnWidth = barWidth + 8.dp
    val fraction = ((event.distanceSincePrevKm ?: 0.0) / maxDistance)
        .coerceIn(0.0, 1.0)
        .toFloat()
    val isAdditional = hasPrevious && event.distanceSincePrevKm?.let { it < 15.0 } == true
    val distanceText = buildString {
        if (event.isEstimated) append("≈ ")
        append(Decimal(event.distanceSincePrevKm, 1))
        if (isAdditional) append(" (доп)")
    }

    Box(
        modifier = Modifier
            .width(columnWidth)
            .fillMaxHeight(),
    ) {
        if (isAdditional) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DarkColumnColor),
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .width(barWidth)
                .fillMaxHeight(fraction)
                .background(LandscapeBarColor),
        )

        Column(modifier = Modifier.fillMaxSize()) {
            RegenValueCell(Decimal(event.startOdometerKm, 0), fontSize)
            RegenValueCell(distanceText, fontSize)
            RegenValueCell(Decimal(event.sootStartG, 1), fontSize)
            RegenValueCell(Decimal(event.avgDpHpa, 1), fontSize)
            RegenValueCell(Decimal(event.maxDpHpa, 1), fontSize)
            RegenValueCell(Decimal(event.avgEgt2C, 0), fontSize)
            RegenValueCell(Decimal(event.avgAmbientC, 0), fontSize)
            RegenValueCell(Decimal(event.avgEngineC, 0), fontSize)
            RegenValueCell(Decimal(event.fuelSincePrevL, 1), fontSize)
            RegenValueCell(Decimal(engineHours, 2), fontSize)
            RegenValueCell(Decimal(event.avgSpeedKmh, 0), fontSize)
            RegenValueCell(Decimal(event.coldStartsSincePrev?.toDouble(), 0), fontSize)
        }
    }
}

/**
 * Ячейка значения в колонке события.
 *
 * @param text отображаемый текст.
 * @param fontSize размер шрифта.
 */
@Composable
private fun ColumnScope.RegenValueCell(text: String, fontSize: TextUnit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .padding(horizontal = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = fontSize,
            color = Color.White,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

/**
 * Ширина колонки события по массе сажи.
 *
 * @param event событие прожига.
 * @return ширина колонки.
 */
private fun columnWidth(event: RegenEvent): androidx.compose.ui.unit.Dp =
    barWidth(event.sootStartG) + 8.dp

/**
 * Вычисляет наработку двигателя за цикл как разницу с предыдущим событием.
 *
 * @param events список событий.
 * @param index индекс текущего события.
 * @return часы работы двигателя за цикл или null.
 */
private fun engineHours(events: List<RegenEvent>, index: Int): Double? {
    val current = events.getOrNull(index)?.engineRunTimeS ?: return null
    val previous = events.getOrNull(index - 1)?.engineRunTimeS ?: return null
    return if (current >= previous) (current - previous) / 3600.0 else null
}

/**
 * Ширина столбика по массе сажи (растёт после 10 г, ограничена сверху).
 *
 * @param soot масса сажи на момент прожига.
 * @return ширина столбика.
 */
private fun barWidth(soot: Double?): androidx.compose.ui.unit.Dp {
    val extra = ((soot ?: 0.0) - 10.0).coerceAtLeast(0.0) * 4.0
    return androidx.compose.ui.unit.Dp((72.0 + extra).toFloat()).coerceAtMost(150.dp)
}

/**
 * Форматирует число для ячеек таблицы истории.
 *
 * @param value значение или null.
 * @param decimals количество знаков (0, 2 или иначе 1).
 * @return отформатированная строка или «—».
 */
private fun Decimal(value: Double?, decimals: Int): String {
    if (value == null) return "—"
    val format = when (decimals) {
        0 -> "%.0f"
        2 -> "%.2f"
        else -> "%.1f"
    }
    return format.format(Locale.getDefault(), value)
}
