/*
 * Корневой Composable приложения.
 * Собирает каркас экрана с вкладками, нижней панелью действий, snackbar-сообщениями и
 * обработкой разрешений (Bluetooth, overlay, уведомления, батарея, статистика использования),
 * управляет жизненным циклом мониторинга, навигацией по страницам и запуском сервиса.
 */
package com.kiamonitor.app.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.MonitorActivity
import com.kiamonitor.app.overlay.FloatingIndicatorPreview
import com.kiamonitor.app.overlay.RegenIndicatorView
import com.kiamonitor.app.service.MonitorService
import com.kiamonitor.app.ui.screens.LogScreen
import com.kiamonitor.app.ui.screens.MonitoringScreen
import com.kiamonitor.app.ui.screens.RegenHistoryScreen
import com.kiamonitor.app.ui.screens.SettingsScreen
import com.kiamonitor.app.ui.screens.SootHistoryScreen
import kotlinx.coroutines.launch

/**
 * Главный экран приложения с вкладками, нижней панелью и предпросмотром индикатора.
 *
 * @param viewModel модель представления с состоянием и действиями.
 */
@Composable
fun KiaMonitorApp(viewModel: MainViewModel) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val activity = context as? Activity
    var menuExpanded by remember { mutableStateOf(false) }
    val pagerState = rememberPagerState(initialPage = ui.tab, pageCount = { 5 })

    LaunchedEffect(pagerState.currentPage) {
        if (ui.tab != pagerState.currentPage) {
            viewModel.selectTab(pagerState.currentPage)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.refreshDevices()
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshDevices()
    }

    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshPermissions()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.refreshPermissions()
    }

    val batteryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshPermissions()
    }

    val usageAccessLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshPermissions()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        MonitorActivity.appForeground = true
        viewModel.refreshDevices()
        viewModel.refreshPermissions()
        viewModel.refreshSavedDevice()
        viewModel.loadInstalledApps()
        viewModel.ensureMonitoring()
        if (ui.tab == 1 || ui.tab == 2) {
            viewModel.loadHistory()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        MonitorActivity.appForeground = false
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        MonitorActivity.appForeground = false
    }

    LaunchedEffect(ui.message) {
        val message = ui.message
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            viewModel.clearMessage()
        }
    }

    val requestOverlayPermission: () -> Unit = {
        overlayPermissionLauncher.launch(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    }

    val requestNotificationPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val requestBatteryOptimization: () -> Unit = {
        if (!ui.batteryOptimizationIgnored) {
            batteryLauncher.launch(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }
    }

    val connectOrOpenSettings: () -> Unit = {
        if (ui.connection is ConnectionState.Connected) {
            viewModel.disconnect()
        } else {
            val saved = ui.savedDeviceAddress
            if (saved != null && ui.permissionsGranted && ui.bluetoothEnabled) {
                viewModel.connect(saved)
            } else {
                scope.launch { pagerState.animateScrollToPage(3) }
            }
        }
    }

    val minimizeWithMonitoring: () -> Unit = {
        val connection = ui.connection as? ConnectionState.Connected

        when {
            connection == null -> {
                scope.launch {
                    snackbarHostState.showSnackbar("Сначала подключитесь к ELM327")
                }
            }

            !ui.overlayPermission -> {
                requestOverlayPermission()
                scope.launch {
                    snackbarHostState.showSnackbar(
                        "Разрешите «Поверх других приложений» и повторите",
                    )
                }
            }

            !ui.notificationPermission -> {
                requestNotificationPermission()
                scope.launch {
                    snackbarHostState.showSnackbar(
                        "Разрешите уведомления и повторите",
                    )
                }
            }

            else -> {
                viewModel.saveDeviceAddress(connection.address)
                MonitorService.start(context, showOverlay = true)
                activity?.moveTaskToBack(true)
            }
        }
    }

    val minimizeBackground: () -> Unit = {
        if (!ui.notificationPermission) {
            requestNotificationPermission()
            scope.launch {
                snackbarHostState.showSnackbar("Разрешите уведомления и повторите")
            }
        } else if (
            ui.connection !is ConnectionState.Connected &&
            ui.savedDeviceAddress == null
        ) {
            scope.launch {
                snackbarHostState.showSnackbar("Сначала выберите адаптер в настройках")
            }
        } else {
            (ui.connection as? ConnectionState.Connected)?.let {
                viewModel.saveDeviceAddress(it.address)
            }
            MonitorService.start(context, showOverlay = false)
            activity?.moveTaskToBack(true)
        }
    }

    val closeApp: () -> Unit = {
        viewModel.shutdown()
        activity?.finishAffinity()
    }

    val previewIndicatorData = RegenIndicatorView.IndicatorData(
        engineTempC = ui.mode22["coolant_temp"]?.value ?: 80.0,
        oilTempC = ui.mode22["oil_temp"]?.value ?: 90.0,
        atfTempC = ui.mode22["atf_temp"]?.value ?: 70.0,
        egt2C = ui.mode22["egt2"]?.value ?: 250.0,
        distanceSinceRegenKm = ui.mode22["distance_since_regen"]?.value ?: 180.0,
        sootMassG = ui.mode22["soot_mass"]?.value ?: 6.0,
        regenActive = ui.regenActive,
        regenPausedInP = false,
        connected = ui.connection is ConnectionState.Connected,
        regenProgressPercent = ui.regenProgressPercent ?: 45.0,
        regenRemainingSeconds = ui.regenRemainingSeconds ?: 300L,
    )

    FloatingIndicatorPreview(
        visible = pagerState.currentPage == 3,
        settings = ui.settings,
        data = previewIndicatorData,
    )

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = connectOrOpenSettings,
                        enabled = !ui.isBusy && ui.connection !is ConnectionState.Connecting,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = if (ui.connection is ConnectionState.Connected) {
                                "Отключить"
                            } else {
                                "Подключиться"
                            },
                            fontSize = 11.sp,
                        )
                    }
                    Button(
                        onClick = minimizeWithMonitoring,
                        enabled = !ui.isBusy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("Свернуть (монитор)", fontSize = 11.sp)
                    }
                    Box {
                        TextButton(
                            onClick = { menuExpanded = true },
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            Text("⋮", fontSize = 20.sp)
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Свернуть") },
                                onClick = {
                                    menuExpanded = false
                                    minimizeBackground()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Закрыть") },
                                onClick = {
                                    menuExpanded = false
                                    closeApp()
                                },
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (val connection = ui.connection) {
                is ConnectionState.Paused -> Text(
                    connection.description,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
                is ConnectionState.Connecting -> Text(
                    connection.description,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                is ConnectionState.Failed -> Text(
                    connection.description,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> Unit
            }
            ScrollableTabRow(selectedTabIndex = pagerState.currentPage, edgePadding = 0.dp) {
                listOf("Мониторинг", "История (сажа)", "История (прожиги)", "Настройки", "Лог")
                    .forEachIndexed { index, title ->
                        Tab(
                            selected = pagerState.currentPage == index,
                            onClick = {
                                scope.launch { pagerState.animateScrollToPage(index) }
                            },
                            text = { Text(title) },
                        )
                    }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { page ->
                when (page) {
                0 -> MonitoringScreen(
                    ui = ui,
                    stale = ui.isStale,
                )

                1 -> SootHistoryScreen(
                    ui = ui,
                    onReload = viewModel::loadHistory,
                )

                2 -> RegenHistoryScreen(
                    ui = ui,
                    onReload = viewModel::loadHistory,
                )

                3 -> SettingsScreen(
                    ui = ui,
                    onSideChange = viewModel::setOverlaySide,
                    onAnchorChange = viewModel::setOverlayAnchor,
                    onOffsetChange = viewModel::setOverlayOffset,
                    onEnabledChange = viewModel::setOverlayEnabled,
                    onAutoShowOnRegenChange = viewModel::setAutoShowOnRegen,
                    onRegenStartNotificationChange = viewModel::setRegenStartNotification,
                    onRegenForecastChange = viewModel::setRegenForecast,
                    onGearByteChange = viewModel::setGearByteIndex,
                    onNoBatterySavingChange = viewModel::setNoBatterySaving,
                    onPowerAwareEconomyChange = viewModel::setPowerAwareEconomy,
                    onMultiPidChange = viewModel::setMultiPid,
                    onRetestMultiPid = viewModel::retestMultiPid,
                    onColdStartThresholdChange = viewModel::setColdStartThreshold,
                    onAutoStartBackgroundChange = viewModel::setAutoStartBackground,
                    onRequestBluetoothPermissions = {
                        permissionLauncher.launch(viewModel.requiredPermissions())
                    },
                    onEnableBluetooth = {
                        runCatching {
                            enableBluetoothLauncher.launch(
                                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                            )
                        }.onFailure {
                            scope.launch {
                                snackbarHostState.showSnackbar("Не удалось открыть запрос Bluetooth")
                            }
                        }
                    },
                    onStartDiscovery = viewModel::startDiscovery,
                    onRefreshDevices = viewModel::refreshDevices,
                    onConnect = viewModel::connect,
                    onDisconnect = viewModel::disconnect,
                    onInitialize = viewModel::initialize,
                    onRequestOverlayPermission = requestOverlayPermission,
                    onRequestNotificationPermission = requestNotificationPermission,
                    onRequestBatteryOptimization = requestBatteryOptimization,
                    onRequestUsageAccess = {
                        usageAccessLauncher.launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    },
                    onExcludedPackagesChange = viewModel::setExcludedPackages,
                )

                else -> LogScreen(
                    ui = ui,
                    onClear = viewModel::clearLog,
                    onToggleRecording = viewModel::setLogRecording,
                    onShare = viewModel::shareLog,
                    onExportCsv = viewModel::exportLogCsv,
                    onTerminalInput = viewModel::setTerminalInput,
                    onSend = viewModel::sendTerminal,
                )
                }
            }
        }
    }
}
