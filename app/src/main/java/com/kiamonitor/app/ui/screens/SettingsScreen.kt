/*
 * Экран настроек приложения.
 * Содержит карточки выбора адаптера ELM327, программ-исключений, режима опроса и экономии,
 * настроек плавающего индикатора, автозапуска и фоновых разрешений.
 */
package com.kiamonitor.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.MultiPidCapability
import com.kiamonitor.app.settings.OverlayAnchor
import com.kiamonitor.app.settings.OverlaySide
import com.kiamonitor.app.ui.UiState
import com.kiamonitor.app.ui.theme.Success

/**
 * Экран настроек, собирающий все карточки параметров и колбэки их изменения.
 *
 * @param ui состояние экрана.
 * @param onSideChange смена стороны индикатора.
 * @param onAnchorChange смена вертикальной привязки индикатора.
 * @param onOffsetChange смена отступа индикатора.
 * @param onEnabledChange включение показа индикатора.
 * @param onAutoShowOnRegenChange автопоказ индикатора при прожиге.
 * @param onRegenStartNotificationChange уведомление о начале прожига.
 * @param onRegenForecastChange показ прогноза прожига.
 * @param onGearByteChange смена индекса байта селектора.
 * @param onNoBatterySavingChange режим без экономии аккумулятора.
 * @param onPowerAwareEconomyChange учёт питания.
 * @param onMultiPidChange объединение запросов multi-PID.
 * @param onColdStartThresholdChange порог холодного пуска.
 * @param onAutoStartBackgroundChange автозапуск после загрузки.
 * @param onRequestBluetoothPermissions запрос разрешений Bluetooth.
 * @param onEnableBluetooth включение Bluetooth.
 * @param onStartDiscovery запуск поиска устройств.
 * @param onRefreshDevices обновление списка устройств.
 * @param onConnect подключение к устройству.
 * @param onDisconnect отключение.
 * @param onInitialize инициализация адаптера.
 * @param onRequestOverlayPermission запрос разрешения overlay.
 * @param onRequestNotificationPermission запрос разрешения уведомлений.
 * @param onRequestBatteryOptimization запрос отключения оптимизации батареи.
 * @param onRequestUsageAccess запрос доступа к статистике использования.
 * @param onExcludedPackagesChange смена списка программ-исключений.
 */
@Composable
fun SettingsScreen(
    ui: UiState,
    onSideChange: (OverlaySide) -> Unit,
    onAnchorChange: (OverlayAnchor) -> Unit,
    onOffsetChange: (Int) -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onAutoShowOnRegenChange: (Boolean) -> Unit,
    onRegenStartNotificationChange: (Boolean) -> Unit,
    onRegenForecastChange: (Boolean) -> Unit,
    onGearByteChange: (Int) -> Unit,
    onNoBatterySavingChange: (Boolean) -> Unit,
    onPowerAwareEconomyChange: (Boolean) -> Unit,
    onMultiPidChange: (Boolean) -> Unit,
    onRetestMultiPid: () -> Unit,
    onColdStartThresholdChange: (Int) -> Unit,
    onAutoStartBackgroundChange: (Boolean) -> Unit,
    onRequestBluetoothPermissions: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onStartDiscovery: () -> Unit,
    onRefreshDevices: () -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onInitialize: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onRequestUsageAccess: () -> Unit,
    onExcludedPackagesChange: (Set<String>) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Настройки",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )

        AdapterCard(
            ui = ui,
            onRequestBluetoothPermissions = onRequestBluetoothPermissions,
            onEnableBluetooth = onEnableBluetooth,
            onStartDiscovery = onStartDiscovery,
            onRefreshDevices = onRefreshDevices,
            onConnect = onConnect,
            onDisconnect = onDisconnect,
            onInitialize = onInitialize,
        )

        ProgramsCard(
            ui = ui,
            onRequestUsageAccess = onRequestUsageAccess,
            onExcludedPackagesChange = onExcludedPackagesChange,
        )

        SamplingCard(
            ui = ui,
            onNoBatterySavingChange = onNoBatterySavingChange,
            onPowerAwareEconomyChange = onPowerAwareEconomyChange,
            onMultiPidChange = onMultiPidChange,
            onRetestMultiPid = onRetestMultiPid,
            onColdStartThresholdChange = onColdStartThresholdChange,
        )

        OverlayCard(
            ui = ui,
            onSideChange = onSideChange,
            onAnchorChange = onAnchorChange,
            onOffsetChange = onOffsetChange,
            onEnabledChange = onEnabledChange,
            onAutoShowOnRegenChange = onAutoShowOnRegenChange,
            onRegenStartNotificationChange = onRegenStartNotificationChange,
            onRegenForecastChange = onRegenForecastChange,
        )

        AutoStartCard(ui, onAutoStartBackgroundChange)

        PermissionsCard(
            ui = ui,
            onRequestOverlayPermission = onRequestOverlayPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
            onRequestBatteryOptimization = onRequestBatteryOptimization,
        )
    }
}

/**
 * Карточка выбора и подключения адаптера ELM327.
 *
 * @param ui состояние экрана.
 * @param onRequestBluetoothPermissions запрос разрешений Bluetooth.
 * @param onEnableBluetooth включение Bluetooth.
 * @param onStartDiscovery запуск поиска.
 * @param onRefreshDevices обновление списка устройств.
 * @param onConnect подключение к устройству.
 * @param onDisconnect отключение.
 * @param onInitialize инициализация адаптера.
 */
@Composable
private fun AdapterCard(
    ui: UiState,
    onRequestBluetoothPermissions: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onStartDiscovery: () -> Unit,
    onRefreshDevices: () -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onInitialize: () -> Unit,
) {
    var deviceMenuExpanded by remember { mutableStateOf(false) }
    val connected = ui.connection as? ConnectionState.Connected
    val savedName = ui.devices.firstOrNull { it.address == ui.savedDeviceAddress }?.name
    val fieldText = when {
        connected != null -> connected.deviceName
        savedName != null -> "$savedName (не подключён)"
        ui.savedDeviceAddress != null -> ui.savedDeviceAddress ?: "Выберите BT адаптер"
        else -> "Выберите BT адаптер"
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Адаптер ELM327",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRefreshDevices, enabled = !ui.isBusy) {
                    Text("Обновить")
                }
            }

            Box {
                OutlinedButton(
                    onClick = { deviceMenuExpanded = true },
                    enabled = !ui.isBusy && ui.permissionsGranted && ui.bluetoothEnabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = fieldText,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text("▾")
                    }
                }
                DropdownMenu(
                    expanded = deviceMenuExpanded,
                    onDismissRequest = { deviceMenuExpanded = false },
                ) {
                    if (ui.devices.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text("Нет сопряжённых устройств") },
                            onClick = {},
                            enabled = false,
                        )
                    } else {
                        ui.devices.forEach { device ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(device.name)
                                        Text(
                                            text = device.address,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = {
                                    deviceMenuExpanded = false
                                    onConnect(device.address)
                                },
                            )
                        }
                    }
                }
            }

            if (!ui.permissionsGranted) {
                Button(onClick = onRequestBluetoothPermissions) {
                    Text("Разрешить Bluetooth")
                }
                return@Column
            }

            if (!ui.bluetoothEnabled) {
                Button(onClick = onEnableBluetooth) {
                    Text("Включить Bluetooth")
                }
                return@Column
            }

            if (ui.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            when (val connection = ui.connection) {
                is ConnectionState.Connected -> {
                    Text(
                        text = "● Подключено",
                        color = Success,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = connection.address,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = ui.adapterInfo.firmware.ifBlank { "ELM327" },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = ui.adapterInfo.protocol.ifBlank { "протокол не определён" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "ATST: (${ui.adapterInfo.atstMs?.let { "$it мс" } ?: "— мс"})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onDisconnect, enabled = !ui.isBusy) {
                            Text("Отключить")
                        }
                        TextButton(onClick = onInitialize, enabled = !ui.isBusy) {
                            Text("Инициализировать")
                        }
                    }
                }

                is ConnectionState.Paused -> {
                    Text(connection.description, style = MaterialTheme.typography.bodySmall)
                }

                is ConnectionState.Connecting -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(connection.description, style = MaterialTheme.typography.bodySmall)
                }

                is ConnectionState.Failed -> {
                    Text(
                        text = connection.description,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                ConnectionState.Disconnected -> {
                    Text(
                        text = "Спарьте адаптер в Bluetooth телефона и выберите его в списке.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            TextButton(
                onClick = onStartDiscovery,
                enabled = !ui.isDiscovering && !ui.isBusy,
            ) {
                Text(if (ui.isDiscovering) "Поиск…" else "Найти устройства")
            }
        }
    }
}

/**
 * Карточка программ-исключений с выбором приложений через диалог.
 *
 * @param ui состояние экрана.
 * @param onRequestUsageAccess запрос доступа к статистике использования.
 * @param onExcludedPackagesChange смена списка исключений.
 */
@Composable
private fun ProgramsCard(
    ui: UiState,
    onRequestUsageAccess: () -> Unit,
    onExcludedPackagesChange: (Set<String>) -> Unit,
) {
    var showDialog by remember { mutableStateOf(false) }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Программы-исключения", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "При открытии выбранной программы мониторинг освобождает ELM327. " +
                    "После переключения в другое приложение автоподключение возобновится через 60 секунд. " +
                    "Кнопка «Подключиться» отменяет ожидание.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            PermissionRow(
                title = "Доступ к статистике использования",
                granted = ui.usageAccessGranted,
                actionLabel = "Разрешить",
                onAction = onRequestUsageAccess,
            )

            Button(
                onClick = { showDialog = true },
                enabled = ui.usageAccessGranted,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Выбрать программы (${ui.settings.excludedPackages.size})")
            }
        }
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text("Программы-исключения") },
            text = {
                if (ui.installedApps.isEmpty()) {
                    Text("Список приложений пуст.")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                        items(ui.installedApps, key = { it.packageName }) { app ->
                            val checked = app.packageName in ui.settings.excludedPackages
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val updated = ui.settings.excludedPackages.toMutableSet()
                                        if (checked) {
                                            updated.remove(app.packageName)
                                        } else {
                                            updated.add(app.packageName)
                                        }
                                        onExcludedPackagesChange(updated)
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null)
                                Column(modifier = Modifier.padding(start = 8.dp)) {
                                    Text(app.label, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        text = app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text("Готово")
                }
            },
        )
    }
}

/**
 * Карточка режима опроса и экономии энергии, включая порог холодного пуска.
 *
 * @param ui состояние экрана.
 * @param onNoBatterySavingChange режим без экономии аккумулятора.
 * @param onPowerAwareEconomyChange учёт питания.
 * @param onMultiPidChange объединение запросов multi-PID.
 * @param onColdStartThresholdChange порог холодного пуска.
 */
@Composable
private fun SamplingCard(
    ui: UiState,
    onNoBatterySavingChange: (Boolean) -> Unit,
    onPowerAwareEconomyChange: (Boolean) -> Unit,
    onMultiPidChange: (Boolean) -> Unit,
    onRetestMultiPid: () -> Unit,
    onColdStartThresholdChange: (Int) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Опрос и экономия", style = MaterialTheme.typography.titleMedium)

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Не экономить аккумулятор", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Опрос выполняется чаще. В базу пишется среднее за 60 с раз в минуту.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.noBatterySaving,
                    onCheckedChange = onNoBatterySavingChange,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Учитывать питание", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "На зарядке параметры опрашиваются часто, без зарядки — экономия. " +
                            "Ручной режим выше имеет приоритет.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (ui.pluggedIn) "Сейчас: на зарядке" else "Сейчас: от аккумулятора",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ui.pluggedIn) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.powerAwareEconomy,
                    onCheckedChange = onPowerAwareEconomyChange,
                )
            }

            val multiStatus = ui.multiPidStatus
            val multiStatusText = if (!ui.settings.multiPid) {
                "Сейчас: выключено"
            } else {
                "Mode 01: ${multiStatus.mode01.label()}, " +
                    "Mode 21: ${multiStatus.mode21.label()}, " +
                    "Mode 22: ${multiStatus.mode22.label()}"
            }
            val multiStatusColor = when {
                !ui.settings.multiPid -> MaterialTheme.colorScheme.onSurfaceVariant
                multiStatus.mode01 == MultiPidCapability.UNAVAILABLE ||
                    multiStatus.mode21 == MultiPidCapability.UNAVAILABLE ||
                    multiStatus.mode22 == MultiPidCapability.UNAVAILABLE ->
                    MaterialTheme.colorScheme.error
                multiStatus.mode01 == MultiPidCapability.AVAILABLE &&
                    multiStatus.mode22 == MultiPidCapability.AVAILABLE -> Success
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Использовать при возможности", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Использовать при возможности: до 5 PID в одном запросе. " +
                            "После трёх неудач — одиночный опрос. Результат запоминается для последнего адаптера.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = multiStatusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = multiStatusColor,
                    )
                }
                Switch(
                    checked = ui.settings.multiPid,
                    onCheckedChange = onMultiPidChange,
                )
            }

            TextButton(
                onClick = onRetestMultiPid,
                enabled = ui.settings.multiPid && ui.connection is ConnectionState.Connected && !ui.isBusy,
            ) {
                Text("Проверить Multi-PID заново")
            }

            var thresholdText by remember(ui.settings.coldStartThresholdC) {
                mutableStateOf(ui.settings.coldStartThresholdC.toString())
            }
            OutlinedTextField(
                value = thresholdText,
                onValueChange = { input ->
                    if (input.isEmpty() || input.toIntOrNull() != null || input == "-") {
                        thresholdText = input
                        input.toIntOrNull()?.let(onColdStartThresholdChange)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Порог холодного пуска, °C") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Text(
                text = "Если при подключении температура охлаждающей жидкости ниже порога, " +
                    "на графике сажи ставится синяя вертикальная линия.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Карточка настроек плавающего индикатора: показ, автоматика, положение и отступ.
 *
 * @param ui состояние экрана.
 * @param onSideChange смена стороны.
 * @param onAnchorChange смена вертикальной привязки.
 * @param onOffsetChange смена отступа.
 * @param onEnabledChange включение показа.
 * @param onAutoShowOnRegenChange автопоказ при прожиге.
 * @param onRegenStartNotificationChange уведомление о начале прожига.
 * @param onRegenForecastChange показ прогноза.
 */
@Composable
private fun OverlayCard(
    ui: UiState,
    onSideChange: (OverlaySide) -> Unit,
    onAnchorChange: (OverlayAnchor) -> Unit,
    onOffsetChange: (Int) -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onAutoShowOnRegenChange: (Boolean) -> Unit,
    onRegenStartNotificationChange: (Boolean) -> Unit,
    onRegenForecastChange: (Boolean) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Плавающий индикатор", style = MaterialTheme.typography.titleMedium)

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Показывать индикатор", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Две вертикальные полосы: температуры и прогресс DPF",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.enabled,
                    onCheckedChange = onEnabledChange,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Показывать при прожиге", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Автоматически включать индикатор при начале прожига",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.autoShowOnRegen,
                    onCheckedChange = onAutoShowOnRegenChange,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Уведомление при начале прожига", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Произносить «Прожиг» при обнаружении начала регенерации",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.regenStartNotification,
                    onCheckedChange = onRegenStartNotificationChange,
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Показывать прогноз прожига", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Процент завершения и оставшееся время около индикатора сажи",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.regenForecast,
                    onCheckedChange = onRegenForecastChange,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Text("Край экрана", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = ui.settings.side == OverlaySide.LEFT,
                    onClick = { onSideChange(OverlaySide.LEFT) },
                    label = { Text("Слева") },
                )
                FilterChip(
                    selected = ui.settings.side == OverlaySide.RIGHT,
                    onClick = { onSideChange(OverlaySide.RIGHT) },
                    label = { Text("Справа") },
                )
            }

            Text("Привязка по вертикали", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = ui.settings.anchor == OverlayAnchor.TOP,
                    onClick = { onAnchorChange(OverlayAnchor.TOP) },
                    label = { Text("Сверху") },
                )
                FilterChip(
                    selected = ui.settings.anchor == OverlayAnchor.BOTTOM,
                    onClick = { onAnchorChange(OverlayAnchor.BOTTOM) },
                    label = { Text("Снизу") },
                )
            }

            var offsetText by remember(ui.settings.offsetPx) {
                mutableStateOf(ui.settings.offsetPx.toString())
            }
            OutlinedTextField(
                value = offsetText,
                onValueChange = { input ->
                    if (input.isEmpty() || input.all { it.isDigit() }) {
                        offsetText = input
                        input.toIntOrNull()?.let(onOffsetChange)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Отступ от края, px") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
    }
}

/**
 * Карточка настройки байта положения селектора АКПП для Mode 21.
 *
 * @param ui состояние экрана.
 * @param onGearByteChange смена индекса байта.
 */
@Composable
private fun GearCard(ui: UiState, onGearByteChange: (Int) -> Unit) {
    val gearPosition = ui.mode22["gear_position"]?.display
    val gearRaw = ui.mode22["gear_raw"]?.value?.toInt()

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Селектор АКПП", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "21A0: 1 = N, 2 = R, 3 = P, 4 = M, 0 = D. Положение байта зависит от TCM.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = { onGearByteChange(ui.settings.gearByteIndex - 1) }) {
                    Text("−")
                }
                Text(
                    text = "B${ui.settings.gearByteIndex}",
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                )
                TextButton(onClick = { onGearByteChange(ui.settings.gearByteIndex + 1) }) {
                    Text("+")
                }
                Text(
                    text = when {
                        gearRaw == null -> "текущее: —"
                        else -> "текущее: ${gearPosition ?: "?"} (raw $gearRaw)"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Text(
                text = "Для Sorento Prime селектор — B20 (в данных после 61 A0). Проверьте метку на P/R/N/D.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            ui.mode22["tcm_raw"]?.display?.let { raw ->
                Text(
                    text = "TCM B0…: $raw",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Найдите байт, который меняется 0…4 при переключениях, и задайте его индекс.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Карточка автозапуска мониторинга после загрузки.
 *
 * @param ui состояние экрана.
 * @param onAutoStartBackgroundChange смена настройки автозапуска.
 */
@Composable
private fun AutoStartCard(ui: UiState, onAutoStartBackgroundChange: (Boolean) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Автозапуск", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Запускать мониторинг после загрузки", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "Требуется сохранённый адаптер и разрешение на автозапуск в системе.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ui.settings.autoStartBackground,
                    onCheckedChange = onAutoStartBackgroundChange,
                )
            }
        }
    }
}

/**
 * Карточка фоновых разрешений: overlay, уведомления, оптимизация батареи.
 *
 * @param ui состояние экрана.
 * @param onRequestOverlayPermission запрос разрешения overlay.
 * @param onRequestNotificationPermission запрос разрешения уведомлений.
 * @param onRequestBatteryOptimization запрос отключения оптимизации батареи.
 */
@Composable
private fun PermissionsCard(
    ui: UiState,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Разрешения для фона", style = MaterialTheme.typography.titleMedium)

            PermissionRow(
                title = "Поверх других приложений",
                granted = ui.overlayPermission,
                actionLabel = "Разрешить",
                onAction = onRequestOverlayPermission,
            )
            PermissionRow(
                title = "Уведомления",
                granted = ui.notificationPermission,
                actionLabel = "Разрешить",
                onAction = onRequestNotificationPermission,
            )
            PermissionRow(
                title = "Без оптимизации батареи",
                granted = ui.batteryOptimizationIgnored,
                actionLabel = "Настроить",
                onAction = onRequestBatteryOptimization,
            )
        }
    }
}

/**
 * Строка разрешения с названием, статусом и кнопкой запроса.
 *
 * @param title название разрешения.
 * @param granted выдано ли разрешение.
 * @param actionLabel текст кнопки запроса.
 * @param onAction обработчик запроса.
 */
@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = if (granted) "Разрешено" else "Не разрешено",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!granted) {
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

/** Человекочитаемый статус проверки multi-PID. */
private fun MultiPidCapability.label(): String = when (this) {
    MultiPidCapability.UNKNOWN -> "не проверялся"
    MultiPidCapability.AVAILABLE -> "доступен"
    MultiPidCapability.UNAVAILABLE -> "недоступен"
}
