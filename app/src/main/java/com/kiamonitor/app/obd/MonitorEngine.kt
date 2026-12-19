/*
 * Движок опроса: циклично читает стандартные PID и Mode 21/22 приоритетными
 * блоками, поддерживает multi-PID, отслеживает регенерацию DPF, копит средние
 * между сохранениями и публикует состояние в MonitorRepository.
 */
package com.kiamonitor.app.obd

import android.os.SystemClock
import com.kiamonitor.app.data.HistoryDatabase
import com.kiamonitor.app.data.RegenEvent
import com.kiamonitor.app.data.RegenSanity
import com.kiamonitor.app.data.SamplePoint
import com.kiamonitor.app.settings.OverlaySettings
import com.kiamonitor.app.settings.PowerPolicy
import com.kiamonitor.app.settings.PowerState
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

object MonitorEngine {

    private const val TICK_MS = 60L
    private const val SAVE_INTERVAL_MS = 60_000L
    private const val REGEN_END_EGT_C = 430.0
    private const val LOW_EGT_CONFIRMATIONS = 3
    private const val DEFAULT_REFERENCE_KM = 300.0
    private const val MAX_REMAINING_S = 3600L
    private const val ECONOMY_CONFIRM_DELAY_MS = 1_000L
    private const val EGT_FRESH_MS = 6_000L

    private val cumulativeKeys = setOf(
        "odometer",
        "distance_since_regen",
        "distance_last_regen",
        "fuel_since_regen",
        "engine_run_time",
        "regen_counter",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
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

    private val regenDetector = RegenStartDetector()
    private val averages = mutableMapOf<String, RunningAverage>()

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
    private var lastEgtSuccessAtMs: Long? = null
    private var missedRegenChecked = false

    val isRunning: Boolean
        get() = job?.isActive == true

    /** Запускает фоновый цикл опроса, если он ещё не активен. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        resetSession()

        job = scope.launch {
            MonitorRepository.setLive(true)
            var nextPollAt = SystemClock.elapsedRealtime()
            var nextSaveAt = nextPollAt + SAVE_INTERVAL_MS
            var lastMode: PollMode? = null
            var session: ConnectionState.Connected? = null

            try {
                while (isActive) {
                    val connected = ObdController.state.value as? ConnectionState.Connected
                    if (connected == null) {
                        delay(500L)
                        continue
                    }

                    val settings = SettingsRepository.settings.value
                    GearSelector.byteIndex = settings.gearByteIndex
                    updateAdaptiveSafety()
                    val now = SystemClock.elapsedRealtime()
                    val firstBlock = session !== connected
                    if (firstBlock) {
                        session = connected
                        PollScheduler.reset()
                        tcmDefinition = null
                        lastMode = null
                        nextPollAt = now
                    }

                    when {
                        now >= nextPollAt -> {
                            val mode = currentMode(settings)
                            ObdController.pollMode = mode
                            if (mode != lastMode) {
                                lastMode = mode
                                ObdController.addInfo("mode=${mode.name}")
                            }
                            val multiAvailable = settings.multiPid && (
                                MultiPidState.canAttempt(0x01) ||
                                    MultiPidState.canAttempt(0x21) ||
                                    MultiPidState.canAttempt(0x22)
                                )
                            val singleRequests = mode == PollMode.REGEN || !multiAvailable
                            val block = if (firstBlock && singleRequests) {
                                PollBlock(listOf(PollRegistry.egt))
                            } else {
                                PollScheduler.nextBlock(mode, singleRequests)
                            }
                            ObdController.withPollSession(connected) {
                                pollBlock(block, mode, settings)
                                publishRegenState()
                            }
                            val finishedAt = SystemClock.elapsedRealtime()
                            val nextMode = currentMode(SettingsRepository.settings.value)
                            val interval = if (firstBlock && singleRequests) {
                                0L
                            } else {
                                PollScheduler.intervalAfter(block, nextMode)
                            }
                            nextPollAt = finishedAt + interval
                            if (interval > 0L) {
                                ObdController.addPause(interval, nextMode)
                            }
                        }

                        now >= nextSaveAt -> {
                            saveSample(System.currentTimeMillis())
                            nextSaveAt = SystemClock.elapsedRealtime() + SAVE_INTERVAL_MS
                        }

                        else -> delay(TICK_MS)
                    }
                }
            } finally {
                MonitorRepository.setLive(false)
            }
        }
    }

    /** Останавливает цикл опроса, сбрасывает флаг live и оценщик ETA. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        MonitorRepository.setLive(false)
        RegenEtaEstimator.reset()
    }

    /** Один разовый опрос основных PID и Mode 22 с публикацией снимка (для ручного обновления). */
    suspend fun refreshOnce() {
        val connected = ObdController.state.value as? ConnectionState.Connected ?: return

        ObdController.withPollSession(connected) {
            GearSelector.byteIndex = SettingsRepository.settings.value.gearByteIndex
            val values = mutableListOf<Mode22Value>()
            val definitions = listOf(
                Mode22Registry.dpfEgt,
                Mode22Registry.dpfPressure,
                Mode22Registry.sootMass,
                Mode22Registry.engineOil,
                Mode22Registry.batterySensor,
            )

            for (definition in definitions) {
                ObdController.readMode22(definition)?.values?.let { values += it }
            }
            for (candidate in Mode22Registry.tcmCandidates) {
                val result = ObdController.readMode22(candidate, probe = true) ?: continue
                if (result.supported) {
                    values += result.values
                    break
                }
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
            if (values.any { it.key == "egt2" && it.value != null }) {
                lastEgtSuccessAtMs = System.currentTimeMillis()
            }
            if (readings.isNotEmpty()) {
                MonitorRepository.update { it.copy(readings = it.readings + readings) }
            }
            publishRegenState()
            updateAdaptiveSafety()
        }
    }

    /** Определяет режим опроса по регенерации и питанию. */
    private fun currentMode(settings: OverlaySettings): PollMode = when {
        regenActive -> PollMode.REGEN
        PowerPolicy.noBatterySaving(settings, PowerState.plugged.value) ->
            PollMode.NORMAL_NETWORK

        else -> PollMode.NORMAL_BATTERY
    }

    /** Выполняет один блок: multi-PID или одиночные запросы, затем применяет значения. */
    private suspend fun pollBlock(
        block: PollBlock,
        mode: PollMode,
        settings: OverlaySettings,
    ) {
        val selector = block.parameters.firstOrNull { it.id == PollRegistry.selector.id }
        if (selector != null) {
            val selectorBlock = PollBlock(listOf(selector))
            val selectorRequests = resolveRequests(selectorBlock)
            if (selectorRequests.isNotEmpty()) {
                val selectorResponses = ObdController.readMulti(selectorRequests)
                applyResponses(selectorResponses, selectorBlock)
            }
        }

        val remaining = block.copy(
            parameters = block.parameters.filterNot { it.id == PollRegistry.selector.id },
        )
        if (remaining.parameters.isEmpty()) return

        val requests = resolveRequests(remaining)
        if (requests.isEmpty()) return

        val responses = if (settings.multiPid) {
            ObdController.readMulti(requests)
        } else {
            requests.flatMap { ObdController.readMulti(listOf(it)) }
        }

        applyResponses(responses, remaining)
        applyOilFallback(remaining)

        if (responses.any { it.request.pid == 0xED03 && it.data != null }) {
            afterEgtPoll(System.currentTimeMillis(), mode)
        } else if (remaining.parameters.any { it.id == PollRegistry.coolant.id }) {
            handleColdStart()
        }
    }

    /** Декодирует и немедленно публикует ответы одного запроса/блока. */
    private fun applyResponses(
        responses: List<ObdResponse>,
        block: PollBlock,
    ) {
        val values = mutableListOf<Mode22Value>()
        val readings = mutableMapOf<Int, PidReading>()

        for (response in responses) {
            val data = response.data ?: continue
            val request = response.request
            if (request.service == 0x01) {
                val value = PidRegistry.decode(request.pid, data) ?: continue
                val reading = PidReading(
                    pid = request.pid,
                    name = PidRegistry.displayName(request.pid),
                    value = value,
                    unit = PidRegistry.displayUnit(request.pid),
                    rawHex = Elm327Parser.bytesToHex(data),
                )
                readings[request.pid] = reading
                val key = block.parameters
                    .firstOrNull { it.mode01Pid == request.pid }
                    ?.mode01Key
                    ?: continue
                values += Mode22Value(
                    key = key,
                    name = PidRegistry.displayName(request.pid),
                    value = value,
                    unit = PidRegistry.displayUnit(request.pid),
                )
            } else {
                val definition = request.mode22Definition ?: continue
                values += definition.decode(data)
            }
        }

        applyValues(values, readings)
    }

    /** Разрешает TCM-кандидатов и превращает параметры блока в конкретные запросы. */
    private suspend fun resolveRequests(block: PollBlock): List<ObdRequest> =
        block.parameters.mapNotNull { parameter ->
            if (parameter.mode01Pid != null) {
                parameter.request()
            } else {
                val definition = resolveDefinition(parameter) ?: return@mapNotNull null
                parameter.request(definition)
            }
        }

    /** Передаёт контроллеру ATST актуальный контекст безопасности. */
    private fun updateAdaptiveSafety() {
        val now = System.currentTimeMillis()
        val egtFresh = lastEgtSuccessAtMs?.let { now - it <= EGT_FRESH_MS } == true
        val egt = latestEgt2
        val regenSuspected = egtFresh && egt != null && egt > 450.0
        val normalReliable = egtFresh && !regenActive && egt != null && egt <= 450.0
        val approachOrStop = latestSpeedKmh?.let { it <= 25.0 } ?: true
        ObdController.adaptiveAtst.updateSafetyContext(
            regenActive = regenActive,
            regenSuspected = regenSuspected,
            approachOrStop = approachOrStop,
            manualDiagnostics = ObdController.manualDiagnostics,
            reconnecting = ObdController.state.value is ConnectionState.Connecting,
            normalReliable = normalReliable,
        )
    }

    /** Возвращает рабочий вариант PID TCM, запоминая его на сессию. */
    private suspend fun resolveDefinition(parameter: PollParameter): Mode22PidDefinition? {
        if (parameter.mode22Candidates.size == 1) return parameter.mode22Candidates.first()

        tcmDefinition?.let { return it }
        for (candidate in parameter.mode22Candidates) {
            val result = ObdController.readMode22(candidate, probe = true) ?: continue
            if (result.supported) {
                tcmDefinition = candidate
                applyValues(result.values)
                return candidate
            }
        }
        return null
    }

    /** Применяет декодированные значения, обновляет снимок и накопительные средние. */
    private fun applyValues(
        values: List<Mode22Value>,
        readings: Map<Int, PidReading> = emptyMap(),
    ) {
        if (values.isNotEmpty()) {
            updateLatest(values)
            MonitorRepository.mergeMode22(values)
            if (values.any { it.key == "egt2" && it.value != null }) {
                lastEgtSuccessAtMs = System.currentTimeMillis()
            }
            for (value in values) {
                val numeric = value.value ?: continue
                if (value.key in cumulativeKeys) continue
                averages.getOrPut(value.key) { RunningAverage() }.add(numeric)
            }
        }
        if (readings.isNotEmpty()) {
            MonitorRepository.update { it.copy(readings = it.readings + readings) }
        }
        updateAdaptiveSafety()
    }

    /** Если ED02 вернул недостоверное значение, читает стандартный PID 0x5C. */
    private suspend fun applyOilFallback(block: PollBlock) {
        if (block.parameters.none { it.id == PollRegistry.oil.id }) return
        val oil = latestOil
        if (oil != null && oil >= -40.0 && oil <= 200.0) return

        val reading = ObdController.readPid(0x5C) ?: return
        val value = reading.value ?: return
        applyValues(
            listOf(Mode22Value("oil_temp", "Температура масла", value, "°C")),
            mapOf(0x5C to reading),
        )
    }

    /** После ED03: пропущенная регенерация, холодный старт, счётчик и старт/конец прожига. */
    private suspend fun afterEgtPoll(wall: Long, mode: PollMode) {
        checkMissedRegen(wall)
        handleColdStart()

        if (regenActive) {
            updateRegenCounter(wall)
            handleRegenEnd(wall)
        } else {
            evaluateRegenStart(wall, mode)
        }
    }

    /** Проверяет условия старта, при необходимости делает две внеочередные проверки на батарее. */
    private suspend fun evaluateRegenStart(wall: Long, mode: PollMode) {
        val previousDistance = lastDistanceKm
        when (regenDetector.onReading(latestEgt2, latestDistanceKm, mode)) {
            RegenStartDetector.Decision.START -> {
                startRegen(wall, latestDistanceKm, previousDistance)
            }

            RegenStartDetector.Decision.NEEDS_ECONOMY_CHECK -> {
                val first = readEgtSample()
                delay(ECONOMY_CONFIRM_DELAY_MS)
                val second = readEgtSample()
                if (regenDetector.confirmEconomy(first, second) && !regenActive) {
                    startRegen(
                        wall = System.currentTimeMillis(),
                        currentDistanceKm = second.distanceKm,
                        previousDistanceKm = first.distanceKm,
                    )
                }
            }

            RegenStartDetector.Decision.NONE -> Unit
        }

        latestDistanceKm?.let { lastDistanceKm = it }
    }

    /** Дополнительное чтение ED03 для двухшаговой проверки на батарее. */
    private suspend fun readEgtSample(): RegenStartDetector.Sample {
        val result = ObdController.readMode22(Mode22Registry.dpfEgt)
        if (result != null) applyValues(result.values)
        return RegenStartDetector.Sample(latestEgt2, latestDistanceKm)
    }

    /** Записывает изменение счётчика регенерации для активного события. */
    private fun updateRegenCounter(wall: Long) {
        val counter = latestCounter
        if (counter == lastCounterValue) return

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

    /** Раскладывает значения Mode 22 по полям последних отсчётов по ключам. */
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

    /** Один раз за сессию фиксирует холодный старт по порогу температуры ОЖ/ATF и одометру. */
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
        ObdController.addInfo("cold start odometer=%.1fkm".format(Locale.US, odometer))
    }

    /** Детектирует пропущенную регенерацию по падению пробега и записывает оценочное событие. */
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
        if (RegenSanity.isAnomalousRegen(distanceSincePrev)) return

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
        val coldStartsSincePrev = HistoryDatabase.coldStartsBetweenOdometer(
            HistoryDatabase.lastCompletedRegenEndOdometer(),
            regenOdometer,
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
                coldStartsSincePrev = coldStartsSincePrev,
                isEstimated = true,
            ),
        )

        maxDpSinceRegenHpa = latestDp
    }

    /** Отслеживает конец регенерации по снижению EGT2. */
    private fun handleRegenEnd(wall: Long) {
        val egt2 = latestEgt2 ?: return
        if (egt2 < REGEN_END_EGT_C) {
            lowEgtCount++
        } else {
            lowEgtCount = 0
        }

        if (lowEgtCount >= LOW_EGT_CONFIRMATIONS) {
            endRegen(wall)
        }
    }

    /** Фиксирует старт регенерации, создаёт событие с накопленной статистикой. */
    private fun startRegen(
        wall: Long,
        currentDistanceKm: Double?,
        previousDistanceKm: Double? = lastDistanceKm,
    ) {
        val startDistance = if (
            currentDistanceKm != null &&
            previousDistanceKm != null &&
            currentDistanceKm < previousDistanceKm
        ) {
            previousDistanceKm
        } else {
            currentDistanceKm
        }
        val startOdometer = latestOdometerKm

        regenActive = true
        regenStartTs = wall
        regenStartDistanceKm = startDistance
        regenStartOdometerKm = startOdometer
        lowEgtCount = 0
        regenDetector.reset()

        val fromTs = HistoryDatabase.lastCompletedRegenEndTs() ?: 0L
        val stats = HistoryDatabase.regenStats(fromTs, wall)
        val lastSample = HistoryDatabase.lastSample()
        val sootStart = listOfNotNull(lastSample?.sootG, latestSootG).maxOrNull()
        val previousRegenState = lastSample?.let { it.isRegen || it.regenState } == true
        val coldStartsSincePrev = HistoryDatabase.coldStartsBetweenOdometer(
            HistoryDatabase.lastCompletedRegenEndOdometer(),
            startOdometer,
        )

        val id = if (previousRegenState) {
            -1L
        } else {
            HistoryDatabase.insertRegenEvent(
                RegenEvent(
                    startTs = wall,
                    endTs = null,
                    startOdometerKm = startOdometer,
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
                    coldStartsSincePrev = coldStartsSincePrev,
                ),
            )
        }

        currentRegenId = id.takeIf { it > 0 }
        lastCounterValue = latestCounter
        currentRegenId?.let { regenId ->
            HistoryDatabase.insertRegenCounter(regenId, wall, 0, latestCounter)
        }

        maxDpSinceRegenHpa = latestDp
        updateReferenceDistance()

        val egt = latestEgt2?.let { "%.0f°C".format(Locale.US, it) } ?: "—"
        val distance = startDistance?.let { "%.1fkm".format(Locale.US, it) } ?: "—"
        ObdController.addInfo("regen start egt2=$egt dist=$distance")
    }

    /** Завершает активную регенерацию: закрывает событие, сбрасывает флаги и обновляет эталон. */
    private fun endRegen(wall: Long) {
        val startTs = regenStartTs ?: return
        val duration = ((wall - startTs) / 1000).coerceAtLeast(0)
        val completed = latestEgt2?.let { it < REGEN_END_EGT_C } ?: false

        ObdController.addInfo("regen end duration=${duration}s completed=$completed")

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
        regenDetector.reset()
        updateReferenceDistance()
    }

    /** Пишет сэмпл из накопленных средних и сбрасывает аккумуляторы. */
    private fun saveSample(wall: Long) {
        HistoryDatabase.insertSample(
            SamplePoint(
                ts = wall,
                odometerKm = latestOdometerKm,
                distanceSinceRegenKm = latestDistanceKm,
                sootG = averaged("soot_mass", latestSootG),
                dpHpa = averaged("dpf_dp", latestDp),
                egt1C = averaged("egt1", latestEgt1),
                egt2C = averaged("egt2", latestEgt2),
                coolantC = averaged("coolant_temp", latestCoolant),
                oilC = averaged("oil_temp", latestOil),
                atfC = averaged("atf_temp", latestAtf),
                ambientC = averaged("ambient_temp", latestAmbient),
                fuelSinceRegenL = latestFuelL,
                regenCounter = latestCounter,
                gearRaw = latestGearRaw,
                batteryCurrentA = averaged("battery_current", latestBatteryCurrentA),
                batteryVoltageV = averaged("battery_voltage", latestBatteryVoltageV),
                batterySoc = averaged("battery_soc", latestBatterySoc),
                batterySoh = averaged("battery_soh", latestBatterySoh),
                speedKmh = averaged("speed", latestSpeedKmh),
                engineRunTimeS = latestEngineRunTimeS,
                isRegen = regenActive,
                regenState = regenActive,
            ),
        )
        averages.values.forEach { it.reset() }
        ObdController.addInfo("save sample")
        ObdController.atstSummary()?.let { ObdController.addInfo(it) }
    }

    private fun averaged(key: String, fallback: Double?): Double? =
        averages[key]?.average ?: fallback

    /** Вычисляет прогресс/остаток регенерации и публикует состояние в MonitorRepository. */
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

    /** Пересчитывает эталонный пробег регенерации по среднему последних завершённых событий. */
    private fun updateReferenceDistance() {
        val distances = HistoryDatabase.recentRegenDistances(3)
        referenceDistanceKm = if (distances.isEmpty()) {
            DEFAULT_REFERENCE_KM
        } else {
            distances.average()
        }
    }

    /** Сбрасывает всё состояние сессии: последние значения, средние, флаги и счётчики. */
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
        regenDetector.reset()
        PollScheduler.reset()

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
        lastEgtSuccessAtMs = null

        averages.values.forEach { it.reset() }
        averages.clear()

        referenceDistanceKm = DEFAULT_REFERENCE_KM
        updateReferenceDistance()
        maxDpSinceRegenHpa = HistoryDatabase.maxDpSince(
            HistoryDatabase.lastRegenStartTs() ?: 0L,
        )
    }
}
