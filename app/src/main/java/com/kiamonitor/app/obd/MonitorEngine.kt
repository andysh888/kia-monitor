package com.kiamonitor.app.obd

import android.os.SystemClock
import com.kiamonitor.app.data.HistoryDatabase
import com.kiamonitor.app.data.RegenEvent
import com.kiamonitor.app.data.SamplePoint
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object MonitorEngine {

    private const val TICK_MS = 60L
    private const val WINDOW_MS = 60_000L
    private const val REGEN_START_EGT_C = 450.0
    private const val REGEN_END_EGT_C = 430.0
    private const val REGEN_DISTANCE_DROP_KM = 0.01
    private const val LOW_EGT_CONFIRMATIONS = 3
    private const val DEFAULT_REFERENCE_KM = 300.0
    private const val MAX_REMAINING_S = 3600L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private var job: Job? = null

    private var regenActive = false
    private var regenStartTs: Long? = null
    private var regenStartDistanceKm: Double? = null
    private var regenStartOdometerKm: Double? = null
    private var currentRegenId: Long? = null
    private var lastCounterValue: Int? = null
    private var lastDistanceKm: Double? = null
    private var tcmDefinition: Mode22PidDefinition? = null
    private var lowEgtCount = 0
    private var coldStartChecked = false

    private var maxDpSinceRegenHpa: Double? = null
    private var referenceDistanceKm = DEFAULT_REFERENCE_KM

    private var latestOdometerKm: Double? = null
    private var latestDistanceKm: Double? = null
    private var latestSootG: Double? = null
    private var latestDp: Double? = null
    private var latestEgt1: Double? = null
    private var latestEgt2: Double? = null
    private var latestCoolant: Double? = null
    private var latestOil: Double? = null
    private var latestAtf: Double? = null
    private var latestAmbient: Double? = null
    private var latestFuelL: Double? = null
    private var latestCounter: Int? = null
    private var latestGearRaw: Int? = null
    private var latestBatteryCurrentA: Double? = null
    private var latestBatteryVoltageV: Double? = null
    private var latestBatterySoc: Double? = null
    private var latestBatterySoh: Double? = null
    private var latestSpeedKmh: Double? = null
    private var latestEngineRunTimeS: Double? = null
    private var missedRegenChecked = false

    private val dpWindow = MetricWindow()
    private val egt1Window = MetricWindow()
    private val egt2Window = MetricWindow()
    private val sootWindow = MetricWindow()
    private val coolantWindow = MetricWindow()
    private val ambientWindow = MetricWindow()
    private val oilWindow = MetricWindow()
    private val atfWindow = MetricWindow()

    private var nextGear = 0L
    private var nextEd03 = 0L
    private var nextSoot = 0L
    private var nextDp = 0L
    private var nextCoolant = 0L
    private var nextAmbient = 0L
    private var nextOil = 0L
    private var nextBattery = 0L
    private var nextSpeed = 0L
    private var nextRunTime = 0L
    private var nextSave = 0L

    val isRunning: Boolean
        get() = job?.isActive == true

    fun start() {
        if (job?.isActive == true) return

        resetSession()

        job = scope.launch {
            MonitorRepository.setLive(true)
            val mono = SystemClock.elapsedRealtime()
            nextGear = mono
            nextEd03 = mono
            nextSoot = mono
            nextDp = mono
            nextCoolant = mono
            nextAmbient = mono
            nextOil = mono
            nextBattery = mono
            nextSpeed = mono
            nextRunTime = mono
            nextSave = mono + saveInterval(SettingsRepository.settings.value.noBatterySaving)

            try {
                while (isActive) {
                    if (ObdController.state.value !is ConnectionState.Connected) {
                        delay(500L)
                        continue
                    }

                    val settings = SettingsRepository.settings.value
                    GearSelector.byteIndex = settings.gearByteIndex
                    val noEconomy = settings.noBatterySaving
                    val monoNow = SystemClock.elapsedRealtime()
                    val wallNow = System.currentTimeMillis()

                    when {
                        monoNow >= nextGear -> {
                            pollGear()
                            nextGear = monoNow + gearInterval()
                        }

                        monoNow >= nextEd03 -> {
                            pollEgt(wallNow)
                            nextEd03 = monoNow + egtInterval(noEconomy)
                        }

                        monoNow >= nextSoot -> {
                            pollSoot()
                            nextSoot = monoNow + sootInterval(noEconomy)
                        }

                        monoNow >= nextDp -> {
                            pollDp(wallNow)
                            nextDp = monoNow + dpInterval(noEconomy)
                        }

                        monoNow >= nextCoolant -> {
                            pollStandard(0x05, "coolant_temp", "Охлаждающая жидкость")
                            nextCoolant = monoNow + slowInterval(noEconomy)
                        }

                        monoNow >= nextAmbient -> {
                            pollStandard(0x46, "ambient_temp", "Температура воздуха")
                            nextAmbient = monoNow + slowInterval(noEconomy)
                        }

                        monoNow >= nextOil -> {
                            pollOil()
                            nextOil = monoNow + oilInterval(noEconomy)
                        }

                        monoNow >= nextBattery -> {
                            pollBattery()
                            nextBattery = monoNow + batteryInterval(noEconomy)
                        }

                        monoNow >= nextSpeed -> {
                            pollStandard(0x0D, "speed", "Скорость")
                            nextSpeed = monoNow + slowInterval(noEconomy)
                        }

                        monoNow >= nextRunTime -> {
                            pollStandard(0x7F, "engine_run_time", "Время работы двигателя")
                            nextRunTime = monoNow + slowInterval(noEconomy)
                        }

                        monoNow >= nextSave -> {
                            saveSample(wallNow)
                            nextSave = monoNow + saveInterval(noEconomy)
                        }

                        else -> delay(TICK_MS)
                    }

                    publishRegenState()
                }
            } finally {
                MonitorRepository.setLive(false)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        MonitorRepository.setLive(false)
        RegenEtaEstimator.reset()
    }

    suspend fun refreshOnce() {
        if (ObdController.state.value !is ConnectionState.Connected) return

        refreshMutex.withLock {
            GearSelector.byteIndex = SettingsRepository.settings.value.gearByteIndex
            val values = mutableListOf<Mode22Value>()
            val definitions = listOf(
                Mode22Registry.dpfEgt,
                Mode22Registry.dpfPressure,
                Mode22Registry.sootMass,
                Mode22Registry.engineOil,
                Mode22Registry.batterySensor,
            ) + Mode22Registry.tcmCandidates

            for (definition in definitions) {
                ObdController.readMode22(definition)?.values?.let { values += it }
            }

            val readings = mutableMapOf<Int, PidReading>()
            for ((pid, key, name) in listOf(
                Triple(0x05, "coolant_temp", "Охлаждающая жидкость"),
                Triple(0x46, "ambient_temp", "Температура воздуха"),
            )) {
                val reading = ObdController.readPid(pid) ?: continue
                readings[pid] = reading
                reading.value?.let {
                    values += Mode22Value(key, name, it, reading.unit)
                }
            }

            updateLatest(values)
            MonitorRepository.mergeMode22(values)
            if (readings.isNotEmpty()) {
                MonitorRepository.update { it.copy(readings = it.readings + readings) }
            }
            publishRegenState()
        }
    }

    private suspend fun pollGear() {
        val cached = tcmDefinition
        if (cached != null) {
            val result = ObdController.readMode22(cached)
            if (result != null && result.supported) {
                applyGearResult(result)
                return
            }
            tcmDefinition = null
        }

        for (definition in Mode22Registry.tcmCandidates) {
            val result = ObdController.readMode22(definition) ?: continue
            if (result.supported) {
                tcmDefinition = definition
                applyGearResult(result)
                return
            }
        }
    }

    private fun applyGearResult(result: Mode22Result) {
        updateLatest(result.values)
        MonitorRepository.mergeMode22(result.values)
        val now = System.currentTimeMillis()
        latestAtf?.let { atfWindow.add(now, it) }
    }

    private suspend fun pollEgt(wall: Long) {
        val result = ObdController.readMode22(Mode22Registry.dpfEgt) ?: return
        updateLatest(result.values)
        MonitorRepository.mergeMode22(result.values)

        latestEgt1?.let { egt1Window.add(wall, it) }
        latestEgt2?.let { egt2Window.add(wall, it) }
        checkMissedRegen(wall)
        handleColdStart()
        handleRegen(wall)

        if (regenActive) {
            val counter = latestCounter
            if (counter != lastCounterValue) {
                val startTs = regenStartTs
                val elapsed = if (startTs != null) {
                    ((wall - startTs) / 1000).coerceAtLeast(0)
                } else {
                    0
                }
                currentRegenId?.let { id ->
                    HistoryDatabase.insertRegenCounter(id, wall, elapsed, counter)
                }
                lastCounterValue = counter
            }
        }
    }

    private suspend fun pollSoot() {
        val result = ObdController.readMode22(Mode22Registry.sootMass) ?: return
        updateLatest(result.values)
        MonitorRepository.mergeMode22(result.values)
        val now = System.currentTimeMillis()
        latestSootG?.let { sootWindow.add(now, it) }
    }

    private suspend fun pollDp(wall: Long) {
        val result = ObdController.readMode22(Mode22Registry.dpfPressure) ?: return
        updateLatest(result.values)
        MonitorRepository.mergeMode22(result.values)

        val dp = latestDp ?: return
        dpWindow.add(wall, dp)
        maxDpSinceRegenHpa = maxOf(maxDpSinceRegenHpa ?: dp, dp)
    }

    private suspend fun pollOil() {
        val now = System.currentTimeMillis()
        val result = ObdController.readMode22(Mode22Registry.engineOil)
        if (result != null) {
            updateLatest(result.values)
            MonitorRepository.mergeMode22(result.values)
        }

        val ed02Value = latestOil
        if (ed02Value == null || ed02Value < -40.0 || ed02Value > 200.0) {
            val reading = ObdController.readPid(0x5C)
            val standardValue = reading?.value
            if (standardValue != null) {
                latestOil = standardValue
                MonitorRepository.mergeMode22(
                    listOf(
                        Mode22Value(
                            key = "oil_temp",
                            name = "Температура масла",
                            value = standardValue,
                            unit = "°C",
                        ),
                    ),
                )
            }
        }

        latestOil?.let { oilWindow.add(now, it) }
    }

    private suspend fun pollBattery() {
        val result = ObdController.readMode22(Mode22Registry.batterySensor) ?: return
        updateLatest(result.values)
        MonitorRepository.mergeMode22(result.values)
    }

    private suspend fun pollStandard(pid: Int, key: String, name: String) {
        val reading = ObdController.readPid(pid) ?: return
        val value = reading.value ?: return

        MonitorRepository.mergeMode22(
            listOf(Mode22Value(key, name, value, reading.unit)),
        )
        MonitorRepository.update { it.copy(readings = it.readings + (pid to reading)) }

        when (pid) {
            0x05 -> {
                latestCoolant = value
                coolantWindow.add(System.currentTimeMillis(), value)
            }

            0x46 -> {
                latestAmbient = value
                ambientWindow.add(System.currentTimeMillis(), value)
            }

            0x0D -> latestSpeedKmh = value
            0x7F -> latestEngineRunTimeS = value
        }
        if (pid == 0x05) {
            handleColdStart()
        }
    }

    private fun updateLatest(values: List<Mode22Value>) {
        for (value in values) {
            when (value.key) {
                "egt1" -> latestEgt1 = value.value ?: latestEgt1
                "egt2" -> latestEgt2 = value.value ?: latestEgt2
                "distance_since_regen" -> latestDistanceKm = value.value ?: latestDistanceKm
                "odometer" -> latestOdometerKm = value.value ?: latestOdometerKm
                "fuel_since_regen" -> latestFuelL = value.value ?: latestFuelL
                "regen_counter" -> latestCounter = value.value?.toInt() ?: latestCounter
                "soot_mass" -> latestSootG = value.value ?: latestSootG
                "dpf_dp" -> latestDp = value.value ?: latestDp
                "oil_temp" -> latestOil = value.value ?: latestOil
                "atf_temp" -> latestAtf = value.value ?: latestAtf
                "gear_raw" -> latestGearRaw = value.value?.toInt() ?: latestGearRaw
                "coolant_temp" -> latestCoolant = value.value ?: latestCoolant
                "ambient_temp" -> latestAmbient = value.value ?: latestAmbient
                "battery_current" -> latestBatteryCurrentA = value.value ?: latestBatteryCurrentA
                "battery_voltage" -> latestBatteryVoltageV = value.value ?: latestBatteryVoltageV
                "battery_soc" -> latestBatterySoc = value.value ?: latestBatterySoc
                "battery_soh" -> latestBatterySoh = value.value ?: latestBatterySoh
                "speed" -> latestSpeedKmh = value.value ?: latestSpeedKmh
                "engine_run_time" -> latestEngineRunTimeS = value.value ?: latestEngineRunTimeS
            }
        }
    }

    private fun handleColdStart() {
        if (coldStartChecked) return
        val coolant = latestCoolant ?: return
        val atf = latestAtf
        val threshold = SettingsRepository.settings.value.coldStartThresholdC.toDouble()

        val coolantCold = coolant < threshold
        val atfCold = atf != null && atf < threshold
        if (!coolantCold && !atfCold) {
            if (atf != null) {
                coldStartChecked = true
            }
            return
        }

        val odometer = latestOdometerKm ?: return
        HistoryDatabase.insertColdStart(System.currentTimeMillis(), odometer)
        coldStartChecked = true
    }

    private fun checkMissedRegen(wall: Long) {
        if (missedRegenChecked) return
        missedRegenChecked = true

        val last = HistoryDatabase.lastSample() ?: return
        val lastDistance = last.distanceSinceRegenKm ?: return
        val currentDistance = latestDistanceKm ?: return
        if (currentDistance >= lastDistance - 0.001) return

        val currentOdometer = latestOdometerKm
        val lastOdometer = last.odometerKm
        val regenOdometer = currentOdometer?.minus(currentDistance)
        val previousRegenOdometer = lastOdometer?.minus(lastDistance)
        val distanceSincePrev = when {
            regenOdometer != null &&
                previousRegenOdometer != null &&
                regenOdometer > previousRegenOdometer -> {
                regenOdometer - previousRegenOdometer
            }

            else -> lastDistance + currentDistance
        }
        if (distanceSincePrev <= 0.0) return

        if (last.isRegen || last.regenState) {
            maxDpSinceRegenHpa = latestDp
            return
        }

        val factor = if (lastDistance > 0.0) distanceSincePrev / lastDistance else 1.0
        val estimatedSoot = last.sootG?.let { it * factor }
        val estimatedFuel = last.fuelSinceRegenL?.let { it * factor }
        val stats = HistoryDatabase.regenStats(
            HistoryDatabase.lastCompletedRegenEndTs() ?: 0L,
            wall,
        )

        HistoryDatabase.insertRegenEvent(
            RegenEvent(
                startTs = wall,
                endTs = wall,
                startOdometerKm = regenOdometer,
                endOdometerKm = regenOdometer,
                distanceSincePrevKm = distanceSincePrev,
                sootStartG = estimatedSoot,
                avgDpHpa = stats?.avgDpHpa,
                maxDpHpa = stats?.maxDpHpa,
                avgEgt2C = stats?.avgEgt2C,
                avgAmbientC = stats?.avgAmbientC,
                avgEngineC = stats?.avgEngineC,
                fuelSincePrevL = estimatedFuel,
                durationS = 0L,
                completed = true,
                endEgt2C = null,
                startDistanceKm = distanceSincePrev,
                avgSpeedKmh = stats?.avgSpeedKmh,
                engineRunTimeS = latestEngineRunTimeS,
                isEstimated = true,
            ),
        )

        maxDpSinceRegenHpa = latestDp
        saveSample(wall)
    }

    private fun handleRegen(wall: Long) {
        val egt2 = latestEgt2
        val distance = latestDistanceKm

        if (!regenActive) {
            val byTemperature = egt2 != null && egt2 > REGEN_START_EGT_C
            val byDistance = distance != null &&
                lastDistanceKm != null &&
                distance < lastDistanceKm!! - REGEN_DISTANCE_DROP_KM

            if (byTemperature || byDistance) {
                startRegen(wall, distance)
            }
        } else {
            if (egt2 != null && egt2 < REGEN_END_EGT_C) {
                lowEgtCount++
            } else {
                lowEgtCount = 0
            }

            if (lowEgtCount >= LOW_EGT_CONFIRMATIONS) {
                endRegen(wall)
            }
        }

        if (distance != null) {
            lastDistanceKm = distance
        }
    }

    private fun startRegen(wall: Long, currentDistanceKm: Double?) {
        val previousDistance = lastDistanceKm
        val startDistance = if (
            currentDistanceKm != null &&
            previousDistance != null &&
            currentDistanceKm < previousDistance
        ) {
            previousDistance
        } else {
            currentDistanceKm
        }

        regenActive = true
        regenStartTs = wall
        regenStartDistanceKm = startDistance
        regenStartOdometerKm = latestOdometerKm
        lowEgtCount = 0

        val fromTs = HistoryDatabase.lastCompletedRegenEndTs() ?: 0L
        val stats = HistoryDatabase.regenStats(fromTs, wall)
        val lastSample = HistoryDatabase.lastSample()
        val sootStart = listOfNotNull(lastSample?.sootG, latestSootG).maxOrNull()
        val previousRegenState = lastSample?.let { it.isRegen || it.regenState } == true

        val id = if (previousRegenState) {
            -1L
        } else {
            HistoryDatabase.insertRegenEvent(
                RegenEvent(
                    startTs = wall,
                    endTs = null,
                    startOdometerKm = latestOdometerKm,
                    endOdometerKm = null,
                    distanceSincePrevKm = startDistance,
                    sootStartG = sootStart,
                    avgDpHpa = stats?.avgDpHpa,
                    maxDpHpa = listOfNotNull(
                        maxDpSinceRegenHpa,
                        stats?.maxDpHpa,
                        latestDp,
                    ).maxOrNull(),
                    avgEgt2C = stats?.avgEgt2C,
                    avgAmbientC = stats?.avgAmbientC,
                    avgEngineC = stats?.avgEngineC,
                    fuelSincePrevL = latestFuelL,
                    durationS = null,
                    completed = null,
                    endEgt2C = null,
                    startDistanceKm = startDistance,
                    avgSpeedKmh = stats?.avgSpeedKmh,
                    engineRunTimeS = latestEngineRunTimeS,
                ),
            )
        }

        currentRegenId = id.takeIf { it > 0 }
        lastCounterValue = latestCounter
        currentRegenId?.let { regenId ->
            HistoryDatabase.insertRegenCounter(regenId, wall, 0, latestCounter)
        }

        maxDpSinceRegenHpa = latestDp
        saveSample(wall)

        nextGear = SystemClock.elapsedRealtime()
        nextSoot = SystemClock.elapsedRealtime()
        updateReferenceDistance()
    }

    private fun endRegen(wall: Long) {
        val startTs = regenStartTs ?: return
        val duration = ((wall - startTs) / 1000).coerceAtLeast(0)
        val completed = latestEgt2?.let { it < REGEN_END_EGT_C } ?: false

        currentRegenId?.let { id ->
            HistoryDatabase.finishRegenEvent(
                id = id,
                endTs = wall,
                endOdometerKm = latestOdometerKm,
                durationS = duration,
                completed = completed,
                endEgt2C = latestEgt2,
            )
        }

        regenActive = false
        regenStartTs = null
        regenStartDistanceKm = null
        regenStartOdometerKm = null
        currentRegenId = null
        lastCounterValue = null
        lowEgtCount = 0
        updateReferenceDistance()
    }

    private fun saveSample(wall: Long) {
        val dp = dpWindow.average(wall, WINDOW_MS) ?: latestDp
        val egt2 = egt2Window.average(wall, WINDOW_MS) ?: latestEgt2

        HistoryDatabase.insertSample(
            SamplePoint(
                ts = wall,
                odometerKm = latestOdometerKm,
                distanceSinceRegenKm = latestDistanceKm,
                sootG = sootWindow.average(wall, WINDOW_MS) ?: latestSootG,
                dpHpa = dp,
                egt1C = egt1Window.average(wall, WINDOW_MS) ?: latestEgt1,
                egt2C = egt2,
                coolantC = coolantWindow.average(wall, WINDOW_MS) ?: latestCoolant,
                oilC = oilWindow.average(wall, WINDOW_MS) ?: latestOil,
                atfC = atfWindow.average(wall, WINDOW_MS) ?: latestAtf,
                ambientC = ambientWindow.average(wall, WINDOW_MS) ?: latestAmbient,
                fuelSinceRegenL = latestFuelL,
                regenCounter = latestCounter,
                gearRaw = latestGearRaw,
                batteryCurrentA = latestBatteryCurrentA,
                batteryVoltageV = latestBatteryVoltageV,
                batterySoc = latestBatterySoc,
                batterySoh = latestBatterySoh,
                speedKmh = latestSpeedKmh,
                engineRunTimeS = latestEngineRunTimeS,
                isRegen = regenActive,
                regenState = regenActive,
            ),
        )
    }

    private fun publishRegenState() {
        val startTs = regenStartTs
        val startDistance = regenStartDistanceKm
        val currentDistance = latestDistanceKm

        val progress = if (
            regenActive &&
            startDistance != null &&
            startDistance > 0.0 &&
            currentDistance != null
        ) {
            ((1.0 - currentDistance / startDistance) * 100.0).coerceIn(0.0, 100.0)
        } else {
            null
        }

        val elapsed = if (startTs != null) {
            ((System.currentTimeMillis() - startTs) / 1000).coerceAtLeast(0)
        } else {
            null
        }

        val remaining = if (
            progress != null &&
            progress > 0.5 &&
            progress < 100.0 &&
            elapsed != null
        ) {
            (elapsed * (100.0 - progress) / progress)
                .toLong()
                .coerceIn(0L, MAX_REMAINING_S)
        } else {
            null
        }

        MonitorRepository.update { state ->
            state.copy(
                regenActive = regenActive,
                regenStartTs = startTs,
                regenStartDistanceKm = startDistance,
                regenProgressPercent = progress,
                regenRemainingSeconds = remaining,
                maxDpSinceRegenHpa = maxDpSinceRegenHpa,
                regenReferenceDistanceKm = referenceDistanceKm,
            )
        }
    }

    private fun updateReferenceDistance() {
        val distances = HistoryDatabase.recentRegenDistances(3)
        referenceDistanceKm = if (distances.isEmpty()) {
            DEFAULT_REFERENCE_KM
        } else {
            distances.average()
        }
    }

    private fun resetSession() {
        regenActive = false
        regenStartTs = null
        regenStartDistanceKm = null
        regenStartOdometerKm = null
        currentRegenId = null
        lastCounterValue = null
        lastDistanceKm = null
        tcmDefinition = null
        missedRegenChecked = false
        lowEgtCount = 0
        coldStartChecked = false

        latestOdometerKm = null
        latestDistanceKm = null
        latestSootG = null
        latestDp = null
        latestEgt1 = null
        latestEgt2 = null
        latestCoolant = null
        latestOil = null
        latestAtf = null
        latestAmbient = null
        latestFuelL = null
        latestCounter = null
        latestGearRaw = null
        latestBatteryCurrentA = null
        latestBatteryVoltageV = null
        latestBatterySoc = null
        latestBatterySoh = null
        latestSpeedKmh = null
        latestEngineRunTimeS = null

        dpWindow.clear()
        egt1Window.clear()
        egt2Window.clear()
        sootWindow.clear()
        coolantWindow.clear()
        ambientWindow.clear()
        oilWindow.clear()
        atfWindow.clear()

        referenceDistanceKm = DEFAULT_REFERENCE_KM
        updateReferenceDistance()
        maxDpSinceRegenHpa = HistoryDatabase.maxDpSince(
            HistoryDatabase.lastRegenStartTs() ?: 0L,
        )
    }

    private fun gearInterval(): Long = if (regenActive) 300L else 2_000L

    private fun egtInterval(noEconomy: Boolean): Long = when {
        regenActive -> 1_000L
        noEconomy -> 2_000L
        else -> 30_000L
    }

    private fun sootInterval(noEconomy: Boolean): Long = when {
        regenActive -> 1_000L
        noEconomy -> 2_000L
        else -> 60_000L
    }

    private fun dpInterval(noEconomy: Boolean): Long =
        if (noEconomy) 2_000L else 30_000L

    private fun slowInterval(noEconomy: Boolean): Long =
        if (noEconomy) 2_000L else 60_000L

    private fun oilInterval(noEconomy: Boolean): Long =
        if (noEconomy) 2_000L else 10_000L

    private fun batteryInterval(noEconomy: Boolean): Long =
        if (noEconomy) 2_000L else 10_000L

    private fun saveInterval(noEconomy: Boolean): Long =
        if (noEconomy) 30_000L else 60_000L

    private class MetricWindow {
        private val values = ArrayDeque<Pair<Long, Double>>()

        fun add(ts: Long, value: Double) {
            values.addLast(ts to value)
            prune(ts)
        }

        fun average(now: Long, windowMs: Long): Double? {
            prune(now)
            val recent = values.filter { now - it.first <= windowMs }
            return if (recent.isEmpty()) null else recent.map { it.second }.average()
        }

        fun clear() {
            values.clear()
        }

        private fun prune(now: Long) {
            while (values.isNotEmpty() && now - values.first().first > 10 * 60_000L) {
                values.removeFirst()
            }
        }
    }
}
