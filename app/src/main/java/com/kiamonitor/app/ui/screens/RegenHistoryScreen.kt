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
private val RegenLabels = listOf(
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
)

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
                            "ширина — накопленная масса сажи.",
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
                        .width(132.dp)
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
                .width(140.dp)
                .fillMaxHeight(),
            fontSize = 13.sp,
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
                        fontSize = 13.sp,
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

@Composable
private fun RegenEventColumn(
    event: RegenEvent,
    maxDistance: Double,
    engineHours: Double?,
    fontSize: TextUnit,
) {
    val barWidth = barWidth(event.sootStartG)
    val columnWidth = barWidth + 8.dp
    val fraction = ((event.distanceSincePrevKm ?: 0.0) / maxDistance)
        .coerceIn(0.0, 1.0)
        .toFloat()

    Box(
        modifier = Modifier
            .width(columnWidth)
            .fillMaxHeight(),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .width(barWidth)
                .fillMaxHeight(fraction)
                .background(LandscapeBarColor),
        )

        Column(modifier = Modifier.fillMaxSize()) {
            RegenValueCell(
                (if (event.isEstimated) "≈ " else "") + Decimal(event.distanceSincePrevKm, 1),
                fontSize,
            )
            RegenValueCell(Decimal(event.sootStartG, 1), fontSize)
            RegenValueCell(Decimal(event.avgDpHpa, 1), fontSize)
            RegenValueCell(Decimal(event.maxDpHpa, 1), fontSize)
            RegenValueCell(Decimal(event.avgEgt2C, 0), fontSize)
            RegenValueCell(Decimal(event.avgAmbientC, 0), fontSize)
            RegenValueCell(Decimal(event.avgEngineC, 0), fontSize)
            RegenValueCell(Decimal(event.fuelSincePrevL, 1), fontSize)
            RegenValueCell(Decimal(engineHours, 2), fontSize)
            RegenValueCell(Decimal(event.avgSpeedKmh, 0), fontSize)
        }
    }
}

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

private fun Decimal(value: Double?, decimals: Int): String {
    if (value == null) return "—"
    val format = when (decimals) {
        0 -> "%.0f"
        2 -> "%.2f"
        else -> "%.1f"
    }
    return format.format(Locale.getDefault(), value)
}
