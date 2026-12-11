package com.kiamonitor.app.data

/** Проверка аномального пробега между регенерациями. */
object RegenSanity {

    const val MAX_DISTANCE_KM = 2000.0

    fun isAnomalousRegen(distanceKm: Double?): Boolean =
        distanceKm != null && distanceKm > MAX_DISTANCE_KM
}
