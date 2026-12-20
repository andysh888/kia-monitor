/*
 * Экран подключения к адаптеру ELM327.
 * Показывает статус соединения и данные адаптера, предлагает выдать разрешения Bluetooth,
 * включить Bluetooth либо выбрать и подключить сопряжённое устройство.
 */
package com.kiamonitor.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kiamonitor.app.obd.AdapterInfo
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.ui.BtDevice
import com.kiamonitor.app.ui.UiState
import com.kiamonitor.app.ui.theme.Danger
import com.kiamonitor.app.ui.theme.Success
import com.kiamonitor.app.ui.theme.Warning

/**
 * Основной экран подключения: статус, разрешения, Bluetooth и список устройств.
 *
 * @param ui состояние экрана.
 * @param onRefresh обновить список устройств.
 * @param onRequestPermissions запросить разрешения Bluetooth.
 * @param onEnableBluetooth включить Bluetooth.
 * @param onStartDiscovery запустить поиск устройств.
 * @param onConnect подключиться к устройству по адресу.
 * @param onDisconnect отключиться от адаптера.
 * @param onInitialize повторно инициализировать адаптер.
 */
@Composable
fun ConnectionScreen(
    ui: UiState,
    onRefresh: () -> Unit,
    onRequestPermissions: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onStartDiscovery: () -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onInitialize: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "KIA Monitor",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "ELM327 • KIA Sorento Prime 2.2 CRDi (D4HB)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        ConnectionStatusCard(ui, onDisconnect, onInitialize)

        if (!ui.permissionsGranted) {
            PermissionCard(onRequestPermissions)
        } else if (!ui.bluetoothEnabled) {
            BluetoothOffCard(onEnableBluetooth)
        } else {
            DevicesCard(ui, onRefresh, onStartDiscovery, onConnect)
        }
    }
}

/**
 * Карточка статуса подключения с данными адаптера и кнопками управления.
 *
 * @param ui состояние экрана.
 * @param onDisconnect отключиться от адаптера.
 * @param onInitialize повторно инициализировать адаптер.
 */
@Composable
private fun ConnectionStatusCard(
    ui: UiState,
    onDisconnect: () -> Unit,
    onInitialize: () -> Unit,
) {
    val statusColor: Color
    val statusTitle: String

    when (val connection = ui.connection) {
        is ConnectionState.Connected -> {
            statusColor = Success
            statusTitle = "Подключено"
        }

        is ConnectionState.Paused -> {
            statusColor = Warning
            statusTitle = "Мониторинг приостановлен"
        }

        is ConnectionState.Connecting -> {
            statusColor = Warning
            statusTitle = "Подключение…"
        }

        is ConnectionState.Failed -> {
            statusColor = Danger
            statusTitle = "Ошибка"
        }

        ConnectionState.Disconnected -> {
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
            statusTitle = "Не подключено"
        }
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(statusColor, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(statusTitle, style = MaterialTheme.typography.titleMedium)
            }

            when (val connection = ui.connection) {
                is ConnectionState.Connected -> {
                    InfoRow("Устройство", connection.deviceName)
                    InfoRow("MAC", connection.address)
                    AdapterInfoBlock(ui.adapterInfo)
                    if (ui.isBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onDisconnect,
                            enabled = !ui.isBusy,
                        ) {
                            Text("Отключить")
                        }
                        Button(
                            onClick = onInitialize,
                            enabled = !ui.isBusy,
                        ) {
                            Text("Инициализировать")
                        }
                    }
                }

                is ConnectionState.Paused -> {
                    Text(connection.description, style = MaterialTheme.typography.bodySmall)
                }

                is ConnectionState.Failed -> {
                    Text(
                        text = connection.description,
                        color = Danger,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                is ConnectionState.Connecting -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = connection.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                ConnectionState.Disconnected -> {
                    Text(
                        text = "Спарьте ELM327 в настройках Bluetooth телефона и выберите его в списке ниже.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Блок с информацией об адаптере: прошивка, протокол и напряжение.
 *
 * @param info данные адаптера.
 */
@Composable
private fun AdapterInfoBlock(info: AdapterInfo) {
    InfoRow("Прошивка", info.firmware.ifBlank { "—" })
    InfoRow("Протокол", info.protocol.ifBlank { "—" })
    InfoRow(
        "Напряжение",
        info.voltage?.let { "%.1f В".format(it) } ?: "—",
    )
}

/**
 * Строка «подпись — значение» с выравниванием по краям.
 *
 * @param label подпись слева.
 * @param value значение справа.
 */
@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * Карточка с запросом разрешений Bluetooth.
 *
 * @param onRequestPermissions запросить разрешения.
 */
@Composable
private fun PermissionCard(onRequestPermissions: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Нужны разрешения Bluetooth", style = MaterialTheme.typography.titleMedium)
            Text(
                "Без доступа к Bluetooth приложение не сможет найти ELM327 и подключиться к нему.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onRequestPermissions) {
                Text("Разрешить")
            }
        }
    }
}

/**
 * Карточка с предложением включить Bluetooth.
 *
 * @param onEnableBluetooth запросить включение Bluetooth.
 */
@Composable
private fun BluetoothOffCard(onEnableBluetooth: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Bluetooth выключен", style = MaterialTheme.typography.titleMedium)
            Text(
                "Включите Bluetooth, чтобы подключиться к адаптеру.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onEnableBluetooth) {
                Text("Включить Bluetooth")
            }
        }
    }
}

/**
 * Карточка списка сопряжённых устройств с обновлением и поиском.
 *
 * @param ui состояние экрана.
 * @param onRefresh обновить список.
 * @param onStartDiscovery запустить поиск.
 * @param onConnect подключиться к устройству по адресу.
 */
@Composable
private fun DevicesCard(
    ui: UiState,
    onRefresh: () -> Unit,
    onStartDiscovery: () -> Unit,
    onConnect: (String) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Сопряжённые устройства",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRefresh, enabled = !ui.isBusy) {
                    Text("Обновить")
                }
            }

            if (ui.devices.isEmpty()) {
                Text(
                    text = "Нет устройств. Сначала спарьте ELM327 в настройках Bluetooth телефона.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                ui.devices.forEachIndexed { index, device ->
                    DeviceRow(
                        device = device,
                        enabled = !ui.isBusy,
                        onConnect = onConnect,
                    )
                    if (index != ui.devices.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }

            if (ui.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            OutlinedButton(
                onClick = onStartDiscovery,
                enabled = !ui.isBusy && !ui.isDiscovering,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (ui.isDiscovering) "Поиск…" else "Найти устройства")
            }
        }
    }
}

/**
 * Строка устройства с именем, адресом и кнопкой подключения.
 *
 * @param device данные устройства.
 * @param enabled доступна ли кнопка подключения.
 * @param onConnect подключиться к устройству по адресу.
 */
@Composable
private fun DeviceRow(
    device: BtDevice,
    enabled: Boolean,
    onConnect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(device.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = device.address,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(
            onClick = { onConnect(device.address) },
            enabled = enabled,
        ) {
            Text("Подключить")
        }
    }
}
