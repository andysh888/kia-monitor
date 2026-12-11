/*
 * Экран истории накопления сажи в DPF.
 * Рисует график массы сажи по одометру с цветом линии по средней температуре выхлопа,
 * отмечает холодные пуски, поддерживает масштабирование и сдвиг по пробегу, а также
 * портретную и ландшафтную раскладку со справкой.
 */
package com.kiamonitor.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kiamonitor.app.data.ColdStart
import com.kiamonitor.app.data.SamplePoint
import com.kiamonitor.app.ui.UiState
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Экран истории сажи с графиком и управлением масштабом/сдвигом.
 *
 * @param ui состояние экрана с выборками сажи и холодными пусками.
 * @param onReload перезагрузить историю.
 */
@Composable
fun SootHistoryScreen(ui: UiState, onReload: () -> Unit) {
    val data = remember(ui.sootSamples) {
        ui.sootSamples
            .filter { it.odometerKm != null && it.sootG != null }
            .sortedBy { it.odometerKm }
    }

    var visibleKm by remember { mutableStateOf(1000f) }
    var centerKm by remember { mutableStateOf(0f) }
    var initialized by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    LaunchedEffect(data.size) {
        if (!initialized && data.isNotEmpty()) {
            centerKm = ((data.first().odometerKm!! + data.last().odometerKm!!) / 2.0).toFloat()
            visibleKm = max(100f, (data.last().odometerKm!! - data.first().odometerKm!!).toFloat() * 1.15f)
            initialized = true
        }
    }

    val minCenter = data.firstOrNull()?.odometerKm?.toFloat() ?: 0f
    val maxCenter = data.lastOrNull()?.odometerKm?.toFloat() ?: 0f
    val totalRange = (maxCenter - minCenter).coerceAtLeast(1f)

    if (landscape) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                SootChartCard(
                    data = data,
                    coldStarts = ui.coldStarts,
                    centerKm = centerKm,
                    visibleKm = visibleKm,
                    landscape = true,
                )
                SootHelpButton(
                    onClick = { showHelp = true },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                )
            }

            SootButtonsColumn(
                landscape = true,
                count = data.size,
                onReload = onReload,
                onZoomIn = { visibleKm = (visibleKm * 0.6f).coerceAtLeast(20f) },
                onZoomOut = {
                    visibleKm = (visibleKm * 1.6f).coerceAtMost(max(100f, totalRange * 1.5f))
                },
                onShiftEarlier = {
                    centerKm = (centerKm - visibleKm / 2f).coerceIn(minCenter, maxCenter)
                },
                onShiftLater = {
                    centerKm = (centerKm + visibleKm / 2f).coerceIn(minCenter, maxCenter)
                },
            )
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "История (сажа)",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Сажа по одометру. Цвет линии — средняя температура выхлопа.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                SootChartCard(
                    data = data,
                    coldStarts = ui.coldStarts,
                    centerKm = centerKm,
                    visibleKm = visibleKm,
                    landscape = false,
                )
                SootHelpButton(
                    onClick = { showHelp = true },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SootButton(
                    label = "<<",
                    onClick = {
                        centerKm = (centerKm - visibleKm / 2f).coerceIn(minCenter, maxCenter)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                )
                SootButton(
                    label = ">>",
                    onClick = {
                        centerKm = (centerKm + visibleKm / 2f).coerceIn(minCenter, maxCenter)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                )
                SootButton(
                    label = "Обновить",
                    onClick = onReload,
                    modifier = Modifier
                        .weight(1.4f)
                        .height(44.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SootButton(
                    label = "+",
                    onClick = { visibleKm = (visibleKm * 0.6f).coerceAtLeast(20f) },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                )
                SootButton(
                    label = "−",
                    onClick = {
                        visibleKm = (visibleKm * 1.6f).coerceAtMost(max(100f, totalRange * 1.5f))
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                )
                Text(
                    text = "Записей: ${data.size}",
                    modifier = Modifier.weight(1.6f),
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text = "Синяя вертикальная линия — холодный пуск (ниже порога из настроек).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text("История (сажа)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Сажа по одометру. Цвет линии — средняя температура выхлопа.")
                    Text("Синяя вертикальная линия — холодный пуск (ниже порога из настроек).")
                    Text("Кнопки: «+» — приблизить, «−» — отдалить, «<<» и «>>» — сдвинуть по пробегу.")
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
 * Карточка с графиком сажи или сообщением о недостатке данных.
 *
 * @param data отсортированные точки выборок.
 * @param coldStarts список холодных пусков.
 * @param centerKm центр видимой области по одометру.
 * @param visibleKm ширина видимой области в километрах.
 * @param landscape ландшафтная ли раскладка.
 */
@Composable
private fun SootChartCard(
    data: List<SamplePoint>,
    coldStarts: List<ColdStart>,
    centerKm: Float,
    visibleKm: Float,
    landscape: Boolean,
) {
    Card(
        modifier = Modifier.fillMaxSize(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        if (data.size < 2) {
            Text(
                text = "Недостаточно данных. История заполняется автоматически при подключении.",
                modifier = Modifier.padding(24.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            SootChart(
                data = data,
                coldStarts = coldStarts,
                centerKm = centerKm,
                visibleKm = visibleKm,
                landscape = landscape,
                showLabels = true,
            )
        }
    }
}

/**
 * Колонка кнопок управления графиком для ландшафтной раскладки.
 *
 * @param landscape ландшафтная ли раскладка.
 * @param count количество записей.
 * @param onReload перезагрузить историю.
 * @param onZoomIn приблизить.
 * @param onZoomOut отдалить.
 * @param onShiftEarlier сдвинуть раньше по пробегу.
 * @param onShiftLater сдвинуть позже по пробегу.
 */
@Composable
private fun SootButtonsColumn(
    landscape: Boolean,
    count: Int,
    onReload: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onShiftEarlier: () -> Unit,
    onShiftLater: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(104.dp)
            .fillMaxHeight(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SootButton("Обновить", onReload, Modifier.fillMaxWidth().weight(1f))
        SootButton("+", onZoomIn, Modifier.fillMaxWidth().weight(1f))
        SootButton("−", onZoomOut, Modifier.fillMaxWidth().weight(1f))
        SootButton("<<", onShiftEarlier, Modifier.fillMaxWidth().weight(1f))
        SootButton(">>", onShiftLater, Modifier.fillMaxWidth().weight(1f))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.9f),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Записей\n$count",
                fontSize = 13.sp,
                lineHeight = 16.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Кнопка с рамкой для управления графиком.
 *
 * @param label текст кнопки.
 * @param onClick обработчик нажатия.
 * @param modifier модификатор кнопки.
 */
@Composable
private fun SootButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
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
        Text(label, fontSize = 16.sp, maxLines = 1)
    }
}

/**
 * Кнопка «?» для открытия справки по графику.
 *
 * @param onClick обработчик нажатия.
 * @param modifier модификатор кнопки.
 */
@Composable
private fun SootHelpButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .width(40.dp)
            .height(34.dp)
            .clip(shape)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outline,
                shape = shape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text("?", fontSize = 16.sp, maxLines = 1)
    }
}

/**
 * Рисует график массы сажи по одометру с сеткой, подписями осей и холодными пусками.
 *
 * @param data отсортированные точки выборок.
 * @param coldStarts список холодных пусков.
 * @param centerKm центр видимой области по одометру.
 * @param visibleKm ширина видимой области в километрах.
 * @param landscape ландшафтная ли раскладка.
 * @param showLabels показывать ли подписи осей.
 */
@Composable
private fun SootChart(
    data: List<SamplePoint>,
    coldStarts: List<ColdStart>,
    centerKm: Float,
    visibleKm: Float,
    landscape: Boolean,
    showLabels: Boolean,
) {
    val minOdo = data.first().odometerKm!!
    val maxOdo = data.last().odometerKm!!
    val maxSoot = max(10.0, data.maxOf { it.sootG!! } * 1.1)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val axisColor = MaterialTheme.colorScheme.outlineVariant
    val unitColor = MaterialTheme.colorScheme.primary

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .padding(8.dp),
    ) {
        val left = if (showLabels) 58.dp.toPx() else 12.dp.toPx()
        val right = if (showLabels) 54.dp.toPx() else 12.dp.toPx()
        val top = if (showLabels) 14.dp.toPx() else 6.dp.toPx()
        val bottom = if (showLabels) 42.dp.toPx() else 6.dp.toPx()
        val chartWidth = size.width - left - right
        val chartHeight = size.height - top - bottom
        if (chartWidth <= 0f || chartHeight <= 0f) return@Canvas

        val startKm = (centerKm - visibleKm / 2f).toDouble().coerceAtLeast(minOdo - 50.0)
        val endKm = (centerKm + visibleKm / 2f).toDouble().coerceAtMost(maxOdo + 50.0)
        val rangeKm = (endKm - startKm).coerceAtLeast(1.0)

        /** Переводит одометр в экранную координату X. */
        fun x(odometer: Double): Float =
            left + ((odometer - startKm) / rangeKm * chartWidth).toFloat()

        /** Переводит массу сажи в экранную координату Y. */
        fun y(soot: Double): Float =
            top + chartHeight - (soot / maxSoot * chartHeight).toFloat()

        val gridPaint = android.graphics.Paint().apply {
            color = axisColor.toArgb()
            strokeWidth = 1.dp.toPx()
            isAntiAlias = true
        }
        val textPaint = android.graphics.Paint().apply {
            color = labelColor.toArgb()
            textSize = 15.sp.toPx()
            isAntiAlias = true
        }
        val unitPaint = android.graphics.Paint().apply {
            color = unitColor.toArgb()
            textSize = 16.sp.toPx()
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.LEFT
        }

        for (index in 0..4) {
            val fraction = index / 4f
            val yPos = top + chartHeight * fraction
            drawLine(
                color = axisColor,
                start = Offset(left, yPos),
                end = Offset(left + chartWidth, yPos),
                strokeWidth = 1.dp.toPx(),
            )
            val value = maxSoot * (1.0 - fraction)
            if (showLabels) {
                drawContext.canvas.nativeCanvas.drawText(
                    String.format(Locale.getDefault(), "%.0f", value),
                    left - 46.dp.toPx(),
                    yPos + 5.dp.toPx(),
                    textPaint,
                )
            }
        }

        for (index in 0..2) {
            val fraction = index / 2f
            val xPos = left + chartWidth * fraction
            drawLine(
                color = axisColor,
                start = Offset(xPos, top),
                end = Offset(xPos, top + chartHeight),
                strokeWidth = 1.dp.toPx(),
            )
            if (showLabels) {
                val km = startKm + rangeKm * fraction
                drawContext.canvas.nativeCanvas.drawText(
                    formatKmAxis(km),
                    xPos - 26.dp.toPx(),
                    top + chartHeight + 25.dp.toPx(),
                    textPaint,
                )
            }
        }

        clipRect(left, top, left + chartWidth, top + chartHeight) {
            for (coldStart in coldStarts) {
                val odometer = coldStart.odometerKm ?: continue
                if (odometer < startKm || odometer > endKm) continue
                val xPos = x(odometer)
                drawLine(
                    color = Color(0xFF4A90E2),
                    start = Offset(xPos, top + chartHeight - 10f),
                    end = Offset(xPos, top + chartHeight),
                    strokeWidth = 1f,
                )
            }

            for (index in 0 until data.lastIndex) {
                val first = data[index]
                val second = data[index + 1]
                val firstOdo = first.odometerKm!!
                val secondOdo = second.odometerKm!!
                if (secondOdo < startKm || firstOdo > endKm) continue

                val temps = listOfNotNull(
                    first.egt1C,
                    first.egt2C,
                    second.egt1C,
                    second.egt2C,
                )
                val average = if (temps.isEmpty()) null else temps.average()
                drawLine(
                    color = temperatureColor(average),
                    start = Offset(x(firstOdo), y(first.sootG!!)),
                    end = Offset(x(secondOdo), y(second.sootG!!)),
                    strokeWidth = 2.5.dp.toPx(),
                )
            }
        }

        drawLine(
            color = axisColor,
            start = Offset(left, top),
            end = Offset(left, top + chartHeight),
            strokeWidth = 1.dp.toPx(),
        )
        drawLine(
            color = axisColor,
            start = Offset(left, top + chartHeight),
            end = Offset(left + chartWidth, top + chartHeight),
            strokeWidth = 1.dp.toPx(),
        )

        if (showLabels) {
            drawContext.canvas.nativeCanvas.drawText(
                "g",
                30.dp.toPx(),
                top + chartHeight / 2f,
                unitPaint,
            )
            drawContext.canvas.nativeCanvas.drawText(
                "км",
                left + chartWidth / 2f,
                top + chartHeight + 40.dp.toPx(),
                unitPaint,
            )
        }
    }
}

/**
 * Форматирует значение оси одометра с разделением тысяч пробелом.
 *
 * @param value значение в километрах.
 * @return строка для подписи оси.
 */
private fun formatKmAxis(value: Double): String {
    val text = value.roundToLong().toString()
    return if (text.length > 3) {
        text.dropLast(3) + " " + text.takeLast(3)
    } else {
        text
    }
}

/**
 * Подбирает цвет линии по средней температуре выхлопа (от синего к красному).
 *
 * @param temperature средняя температура или null.
 * @return цвет отрезка графика.
 */
private fun temperatureColor(temperature: Double?): Color {
    if (temperature == null) return Color(0xFF9AA6B2)
    return when {
        temperature <= 200.0 -> lerp(
            Color(0xFF4A90E2),
            Color(0xFF5BD68A),
            (temperature / 200.0).toFloat().coerceIn(0f, 1f),
        )

        temperature <= 400.0 -> lerp(
            Color(0xFF5BD68A),
            Color(0xFFFFC857),
            ((temperature - 200.0) / 200.0).toFloat().coerceIn(0f, 1f),
        )

        else -> lerp(
            Color(0xFFFFC857),
            Color(0xFFFF5252),
            ((temperature - 400.0) / 300.0).toFloat().coerceIn(0f, 1f),
        )
    }
}
