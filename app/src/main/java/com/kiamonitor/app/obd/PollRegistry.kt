package com.kiamonitor.app.obd

/**
 * Приоритетные группы опроса. Совместные PID (ED03, 21A0) описаны один раз
 * и могут попадать в несколько списков без дублирования опроса.
 */
enum class PollGroup { SELECTOR, REGEN_CRITICAL, TEMPERATURES, BATTERY, OTHER }

/** Единое описание опрашиваемого параметра для Mode 01 и Mode 21/22. */
data class PollParameter(
    val id: String,
    val group: PollGroup,
    val mode01Pid: Int? = null,
    val mode01Key: String? = null,
    val mode22Candidates: List<Mode22PidDefinition> = emptyList(),
) {
    init {
        require((mode01Pid == null) != mode22Candidates.isEmpty()) {
            "PollParameter $id must have either mode01Pid or mode22Candidates"
        }
    }

    val service: Int
        get() = mode01Pid?.let { 0x01 } ?: mode22Candidates.first().service

    val pid: Int
        get() = mode01Pid ?: mode22Candidates.first().pid

    val ecu: ObdEcu
        get() = mode01Pid?.let { ObdEcu.ECM } ?: mode22Candidates.first().ecu

    val mode22Definition: Mode22PidDefinition?
        get() = mode22Candidates.firstOrNull()

    fun request(definition: Mode22PidDefinition? = null): ObdRequest? {
        mode01Pid?.let { return ObdRequest(0x01, it, ObdEcu.ECM) }
        val resolved = definition ?: mode22Definition ?: return null
        return ObdRequest(resolved.service, resolved.pid, resolved.ecu, resolved)
    }
}

object PollRegistry {

    private fun mode01(id: String, group: PollGroup, pid: Int, key: String): PollParameter =
        PollParameter(id = id, group = group, mode01Pid = pid, mode01Key = key)

    private fun mode22(
        id: String,
        group: PollGroup,
        definition: Mode22PidDefinition,
    ): PollParameter = PollParameter(
        id = id,
        group = group,
        mode22Candidates = listOf(definition),
    )

    // 5.1: селектор и ATF приходят одним ответом TCM, поэтому это один параметр.
    val selector: PollParameter = PollParameter(
        id = "tcm",
        group = PollGroup.SELECTOR,
        mode22Candidates = Mode22Registry.tcmCandidates,
    )

    // 5.2: ED03 содержит и EGT2, и EGT1, и пробеги — второй раз не опрашиваем.
    val egt: PollParameter = mode22("dpf_egt", PollGroup.REGEN_CRITICAL, Mode22Registry.dpfEgt)
    val dpfPressure: PollParameter =
        mode22("dpf_dp", PollGroup.REGEN_CRITICAL, Mode22Registry.dpfPressure)

    // 5.3: EGT1 приходит вместе с ED03; ATF — вместе с селектором.
    val ambient: PollParameter =
        mode01("ambient_temp", PollGroup.TEMPERATURES, 0x46, "ambient_temp")
    val coolant: PollParameter =
        mode01("coolant_temp", PollGroup.TEMPERATURES, 0x05, "coolant_temp")
    val oil: PollParameter = mode22("oil_temp", PollGroup.TEMPERATURES, Mode22Registry.engineOil)
    val speed: PollParameter = mode01("speed", PollGroup.TEMPERATURES, 0x0D, "speed")

    // 5.4: ED27 отдаёт напряжение, ток, SoC, SoH одним ответом.
    val battery: PollParameter =
        mode22("battery_sensor", PollGroup.BATTERY, Mode22Registry.batterySensor)

    // 5.5: остальные показатели.
    val soot: PollParameter = mode22("soot_mass", PollGroup.OTHER, Mode22Registry.sootMass)
    val torque: PollParameter =
        mode22("engine_torque", PollGroup.OTHER, Mode22Registry.manualOnly.first())
    val engineRunTime: PollParameter =
        mode01("engine_run_time", PollGroup.OTHER, 0x7F, "engine_run_time")

    val selectorGroup: List<PollParameter> = listOf(selector)
    val regenCriticalGroup: List<PollParameter> = listOf(egt, dpfPressure)
    val temperaturesGroup: List<PollParameter> =
        listOf(ambient, coolant, oil, speed, selector)
    val batteryGroup: List<PollParameter> = listOf(battery)
    val otherGroup: List<PollParameter> = listOf(soot, torque, engineRunTime)

    /** Высокоприоритетный перебор обычного режима: группы 5.2 и 5.3. */
    val normalHigh: List<PollParameter> =
        (regenCriticalGroup + temperaturesGroup).distinctBy { it.id }

    /** Низкоприоритетный перебор обычного режима: группы 5.4 и 5.5. */
    val normalLow: List<PollParameter> = (batteryGroup + otherGroup).distinctBy { it.id }

    /** В регенерации селектор уже опрашивается каждый тик, остальные идут по кругу. */
    val regenOther: List<PollParameter> =
        (normalHigh + normalLow).filterNot { it.id == selector.id }.distinctBy { it.id }

    val all: List<PollParameter> =
        (selectorGroup + normalHigh + normalLow).distinctBy { it.id }

    fun parameters(group: PollGroup): List<PollParameter> = when (group) {
        PollGroup.SELECTOR -> selectorGroup
        PollGroup.REGEN_CRITICAL -> regenCriticalGroup
        PollGroup.TEMPERATURES -> temperaturesGroup
        PollGroup.BATTERY -> batteryGroup
        PollGroup.OTHER -> otherGroup
    }
}
