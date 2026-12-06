package com.kiamonitor.app.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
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

private val LandscapeRowHeight = 18.dp
private val LandscapeTableHeight = LandscapeRowHeight * 10f
private val LandscapeBarColor = Color(0xFF7F1D1D)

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
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Высота и «тёмно-красный» столбик — км с прошлого прожига, " +
                            "ширина — накопленная масса сажи, цвет в портрете — средняя температура воздуха.",
                    )
                    Text("Строки таблицы сверху вниз:")
                    Text(
                        "1. Пробег, км\n2. Сажа, г\n3. Ср. ΔP\n4. Макс ΔP\n5. Ср. EGT2\n" +
                            "6. Ср. возд.\n7. Ср. двиг.\n8. Топливо, л\n" +
                            "9. Время двигателя, ч\n10. Ср. скорость, км/ч",
                    )
                    Text("≈ — расчётное значение: прожиг восстановлен по пробегу.")
                    Text("<< и >> сдвигают таблицу на один прожиг.")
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
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "История (прожиги)",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Высота — км с прошлого прожига, цвет — средняя температура воздуха.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            RegenHelpButton(onClick = onShowHelp, fontSize = 20.sp)
        }

        if (events.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Text(
                    text = "Завершённых прожигов пока нет. Данные появятся после первого цикла.",
                    modifier = Modifier.padding(24.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        val maxDistance = max(1.0, events.maxOf { it.distanceSincePrevKm ?: 0.0 })

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
            ) {
                TableLabels(maxDistance)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(scrollState),
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    events.forEachIndexed { index, event ->
                        RegenEventColumn(
                            event = event,
                            maxDistance = maxDistance,
                            engineHours = engineHours(events, index),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RegenButton(
                label = "<<",
                onClick = {
                    scope.launch { scrollState.animateScrollBy(-320f) }
                },
                modifier = Modifier.weight(1f),
            )
            RegenButton(
                label = ">>",
                onClick = {
                    scope.launch { scrollState.animateScrollBy(320f) }
                },
                modifier = Modifier.weight(1f),
            )
            RegenButton(
                label = "Обновить",
                onClick = onReload,
                modifier = Modifier.weight(1.6f),
            )
        }

        Text(
            text = "Ширина столбца пропорциональна накопленной массе сажи: минимум при ≤10 г, " +
                "далее растёт. Таблица под графиком прокручивается вместе со столбцами.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "≈ — расчётное значение: прожиг восстановлен по пробегу после регенерации.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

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
        verticalAlignment = Alignment.Top,
    ) {
        LandscapeLabels()

        Box(
            modifier = Modifier
                .weight(1f)
                .height(LandscapeTableHeight)
                .clipToBounds(),
        ) {
            Row(
                modifier = Modifier.offset(x = 0.dp - offset),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                events.forEachIndexed { index, event ->
                    RegenEventColumnLandscape(
                        event = event,
                        maxDistance = maxDistance,
                        engineHours = engineHours(events, index),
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

@Composable
private fun LandscapeLabels() {
    Column(modifier = Modifier.width(140.dp)) {
        listOf(
            "Пробег, км",
            "Сажа, г",
            "Ср. ΔP",
            "Макс ΔP",
            "Ср. EGT2",
            "Ср. возд.",
            "Ср. двиг.",
            "Топливо, л",
            "Время двигателя, ч",
            "Ср. скорость, км/ч",
        ).forEach { label ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(LandscapeRowHeight)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = label,
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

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

@Composable
private fun RegenButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 20.sp,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.border(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outline,
            shape = RoundedCornerShape(8.dp),
        ),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
    ) {
        Text(label, fontSize = fontSize, maxLines = 1)
    }
}

@Composable
private fun RegenHelpButton(
    onClick: () -> Unit,
    fontSize: TextUnit = 16.sp,
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .width(44.dp)
            .height(40.dp)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outline,
                shape = RoundedCornerShape(8.dp),
            ),
        contentPadding = PaddingValues(0.dp),
    ) {
        Text("?", fontSize = fontSize, maxLines = 1)
    }
}

@Composable
private fun TableLabels(maxDistance: Double) {
    val labelStyle = MaterialTheme.typography.labelSmall
    Column(modifier = Modifier.width(140.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(170.dp)
                .padding(horizontal = 8.dp),
        ) {
            Text(
                text = "км",
                style = labelStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopStart),
            )
            Text(
                text = Decimal(maxDistance, 0),
                style = labelStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopEnd),
            )
            Text(
                text = "0",
                style = labelStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomStart),
            )
        }
        TableLabel("Пробег, км")
        TableLabel("Сажа, г")
        TableLabel("Ср. ΔP")
        TableLabel("Макс ΔP")
        TableLabel("Ср. EGT2")
        TableLabel("Ср. возд.")
        TableLabel("Ср. двиг.")
        TableLabel("Топливо, л")
        TableLabel("Время двигателя, ч")
        TableLabel("Ср. скорость, км/ч")
    }
}

@Composable
private fun TableLabel(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun RegenEventColumn(
    event: RegenEvent,
    maxDistance: Double,
    engineHours: Double?,
) {
    val barWidth = barWidth(event.sootStartG)
    val columnWidth = barWidth + 8.dp
    val fraction = ((event.distanceSincePrevKm ?: 0.0) / maxDistance)
        .coerceIn(0.0, 1.0)
        .toFloat()

    Column(modifier = Modifier.width(columnWidth)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(170.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                modifier = Modifier
                    .width(barWidth)
                    .fillMaxHeight(fraction)
                    .background(LandscapeBarColor),
            )
        }

        TableCell(
            (if (event.isEstimated) "≈ " else "") + Decimal(event.distanceSincePrevKm, 1),
        )
        TableCell(Decimal(event.sootStartG, 1))
        TableCell(Decimal(event.avgDpHpa, 1))
        TableCell(Decimal(event.maxDpHpa, 1))
        TableCell(Decimal(event.avgEgt2C, 0))
        TableCell(Decimal(event.avgAmbientC, 0))
        TableCell(Decimal(event.avgEngineC, 0))
        TableCell(Decimal(event.fuelSincePrevL, 1))
        TableCell(Decimal(engineHours, 2))
        TableCell(Decimal(event.avgSpeedKmh, 0))
    }
}

@Composable
private fun RegenEventColumnLandscape(
    event: RegenEvent,
    maxDistance: Double,
    engineHours: Double?,
) {
    val barWidth = barWidth(event.sootStartG)
    val columnWidth = barWidth + 8.dp
    val fraction = ((event.distanceSincePrevKm ?: 0.0) / maxDistance)
        .coerceIn(0.0, 1.0)
        .toFloat()

    Box(
        modifier = Modifier
            .width(columnWidth)
            .height(LandscapeTableHeight),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .width(barWidth)
                .fillMaxHeight(fraction)
                .background(LandscapeBarColor),
        )

        Column(modifier = Modifier.fillMaxSize()) {
            LandscapeCell(
                (if (event.isEstimated) "≈ " else "") + Decimal(event.distanceSincePrevKm, 1),
            )
            LandscapeCell(Decimal(event.sootStartG, 1))
            LandscapeCell(Decimal(event.avgDpHpa, 1))
            LandscapeCell(Decimal(event.maxDpHpa, 1))
            LandscapeCell(Decimal(event.avgEgt2C, 0))
            LandscapeCell(Decimal(event.avgAmbientC, 0))
            LandscapeCell(Decimal(event.avgEngineC, 0))
            LandscapeCell(Decimal(event.fuelSincePrevL, 1))
            LandscapeCell(Decimal(engineHours, 2))
            LandscapeCell(Decimal(event.avgSpeedKmh, 0))
        }
    }
}

@Composable
private fun TableCell(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

@Composable
private fun LandscapeCell(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(LandscapeRowHeight)
            .padding(horizontal = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 9.sp,
            color = Color.White,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

private fun columnWidth(event: RegenEvent): androidx.compose.ui.unit.Dp =
    barWidth(event.sootStartG) + 8.dp

private fun engineHours(events: List<RegenEvent>, index: Int): Double? {
    val current = events.getOrNull(index)?.engineRunTimeS ?: return null
    val previous = events.getOrNull(index - 1)?.engineRunTimeS ?: return null
    return if (current >= previous) (current - previous) / 3600.0 else null
}

private fun barWidth(soot: Double?): androidx.compose.ui.unit.Dp {
    val extra = ((soot ?: 0.0) - 10.0).coerceAtLeast(0.0) * 4.0
    return androidx.compose.ui.unit.Dp((72.0 + extra).toFloat()).coerceAtMost(150.dp)
}

private fun ambientColor(temperature: Double?): Color {
    if (temperature == null) return Color(0xFF6B7785)
    return when {
        temperature <= 0.0 -> lerp(
            Color(0xFF4A90E2),
            Color(0xFF4FC3F7),
            ((temperature + 20.0) / 20.0).toFloat().coerceIn(0f, 1f),
        )

        temperature <= 20.0 -> lerp(
            Color(0xFF4FC3F7),
            Color(0xFF5BD68A),
            (temperature / 20.0).toFloat().coerceIn(0f, 1f),
        )

        temperature <= 35.0 -> lerp(
            Color(0xFF5BD68A),
            Color(0xFFFFC857),
            ((temperature - 20.0) / 15.0).toFloat().coerceIn(0f, 1f),
        )

        else -> lerp(
            Color(0xFFFFC857),
            Color(0xFFFF5252),
            ((temperature - 35.0) / 15.0).toFloat().coerceIn(0f, 1f),
        )
    }
}

private fun Decimal(value: Double?, decimals: Int): String {
    if (value == null) return "—"
    val format = when (decimals) {
        0 -> "%.0f"
        2 -> "%.2f"
        else -> "%.1f"
    }
    return format.format(Locale.getDefault(), value)
}
