/*
 * Хранилище истории телеметрии и прожигов на SQLite.
 * Содержит модели (SamplePoint, ColdStart, RegenEvent, RegenStats, RegenCounterSample)
 * и синглтон HistoryDatabase с методами чтения/записи сэмплов, холодных запусков,
 * событий прожига и счётчика, а также миграции схемы.
 */
package com.kiamonitor.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SamplePoint(
    val ts: Long,
    val odometerKm: Double?,
    val distanceSinceRegenKm: Double?,
    val sootG: Double?,
    val dpHpa: Double?,
    val egt1C: Double?,
    val egt2C: Double?,
    val coolantC: Double?,
    val oilC: Double?,
    val atfC: Double?,
    val ambientC: Double?,
    val fuelSinceRegenL: Double?,
    val regenCounter: Int?,
    val gearRaw: Int?,
    val batteryCurrentA: Double? = null,
    val batteryVoltageV: Double? = null,
    val batterySoc: Double? = null,
    val batterySoh: Double? = null,
    val speedKmh: Double? = null,
    val engineRunTimeS: Double? = null,
    val isRegen: Boolean,
    val regenState: Boolean = isRegen,
)

data class ColdStart(
    val ts: Long,
    val odometerKm: Double?,
)

data class RegenEvent(
    val id: Long = 0,
    val startTs: Long,
    val endTs: Long?,
    val startOdometerKm: Double?,
    val endOdometerKm: Double?,
    val distanceSincePrevKm: Double?,
    val sootStartG: Double?,
    val avgDpHpa: Double?,
    val maxDpHpa: Double?,
    val avgEgt2C: Double?,
    val avgAmbientC: Double?,
    val avgEngineC: Double?,
    val fuelSincePrevL: Double?,
    val durationS: Long?,
    val completed: Boolean?,
    val endEgt2C: Double?,
    val startDistanceKm: Double?,
    val avgSpeedKmh: Double? = null,
    val engineRunTimeS: Double? = null,
    val coldStartsSincePrev: Int? = null,
    val isEstimated: Boolean = false,
)

data class RegenStats(
    val avgDpHpa: Double?,
    val maxDpHpa: Double?,
    val avgEgt2C: Double?,
    val avgAmbientC: Double?,
    val avgEngineC: Double?,
    val avgSpeedKmh: Double?,
)

data class RegenCounterSample(
    val ts: Long,
    val elapsedS: Long,
    val value: Int,
)

object HistoryDatabase {

    private const val DB_NAME = "kia_monitor.db"
    private const val DB_VERSION = 6

    private var helper: Helper? = null

    /** Инициализирует SQLiteOpenHelper приложения; повторные вызовы игнорируются. */
    fun init(context: Context) {
        if (helper == null) {
            helper = Helper(context.applicationContext)
        }
    }

    private val db: SQLiteDatabase?
        get() = helper?.writableDatabase

    /** Вставляет сэмпл телеметрии в таблицу samples. */
    fun insertSample(sample: SamplePoint) {
        val database = db ?: return
        val values = ContentValues().apply {
            put("ts", sample.ts)
            putNullable("odometer_km", sample.odometerKm)
            putNullable("distance_since_regen_km", sample.distanceSinceRegenKm)
            putNullable("soot_g", sample.sootG)
            putNullable("dpf_dp_hpa", sample.dpHpa)
            putNullable("egt1_c", sample.egt1C)
            putNullable("egt2_c", sample.egt2C)
            putNullable("coolant_c", sample.coolantC)
            putNullable("oil_c", sample.oilC)
            putNullable("atf_c", sample.atfC)
            putNullable("ambient_c", sample.ambientC)
            putNullable("fuel_since_regen_l", sample.fuelSinceRegenL)
            putNullable("regen_counter", sample.regenCounter)
            putNullable("gear_raw", sample.gearRaw)
            putNullable("battery_current_a", sample.batteryCurrentA)
            putNullable("battery_voltage_v", sample.batteryVoltageV)
            putNullable("battery_soc", sample.batterySoc)
            putNullable("battery_soh", sample.batterySoh)
            putNullable("speed_kmh", sample.speedKmh)
            putNullable("engine_run_time_s", sample.engineRunTimeS)
            put("is_regen", if (sample.isRegen || sample.regenState) 1 else 0)
            put("regen_state", if (sample.isRegen || sample.regenState) 1 else 0)
        }
        runCatching { database.insert("samples", null, values) }
    }

    /** Возвращает самый свежий сэмпл или null, если данных нет. */
    fun lastSample(): SamplePoint? {
        val database = db ?: return null
        return runCatching {
            database.query(
                "samples",
                null,
                null,
                null,
                null,
                null,
                "ts DESC",
                "1",
            ).use { cursor ->
                if (cursor.moveToFirst()) readSample(cursor) else null
            }
        }.getOrNull()
    }

    /** Возвращает последнее сохранённое состояние прожига из таблицы samples. */
    fun lastSampleRegenState(): Boolean? {
        val database = db ?: return null
        return runCatching {
            database.rawQuery(
                "SELECT regen_state FROM samples ORDER BY ts DESC LIMIT 1",
                null,
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) != 0 else null
            }
        }.getOrNull()
    }

    /**
     * Возвращает последние сэмплы в хронологическом порядке.
     * @param limit максимальное число извлекаемых сэмплов
     */
    fun samples(limit: Int = 20000): List<SamplePoint> {
        val database = db ?: return emptyList()
        return runCatching {
            val result = mutableListOf<SamplePoint>()
            database.query(
                "samples",
                null,
                null,
                null,
                null,
                null,
                "ts DESC",
                limit.toString(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(readSample(cursor))
                }
            }
            result.reverse()
            result
        }.getOrDefault(emptyList())
    }

    /** Возвращает максимальное значение дифференциального давления DPF после указанного времени. */
    fun maxDpSince(ts: Long): Double? {
        val database = db ?: return null
        return runCatching {
            database.rawQuery(
                "SELECT MAX(dpf_dp_hpa) FROM samples WHERE ts > ?",
                arrayOf(ts.toString()),
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getDouble(0) else null
            }
        }.getOrNull()
    }

    /**
     * Агрегирует статистику по сэмплам за интервал времени.
     * @param fromTs начало интервала (включительно)
     * @param toTs конец интервала (включительно)
     * @return средние/максимальные значения или null при отсутствии данных
     */
    fun regenStats(fromTs: Long, toTs: Long): RegenStats? {
        val database = db ?: return null
        return runCatching {
            database.rawQuery(
                """
                SELECT
                    AVG(dpf_dp_hpa),
                    MAX(dpf_dp_hpa),
                    AVG(egt2_c),
                    AVG(ambient_c),
                    AVG(coolant_c),
                    AVG(speed_kmh)
                FROM samples
                WHERE ts >= ? AND ts <= ?
                """.trimIndent(),
                arrayOf(fromTs.toString(), toTs.toString()),
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                RegenStats(
                    avgDpHpa = if (cursor.isNull(0)) null else cursor.getDouble(0),
                    maxDpHpa = if (cursor.isNull(1)) null else cursor.getDouble(1),
                    avgEgt2C = if (cursor.isNull(2)) null else cursor.getDouble(2),
                    avgAmbientC = if (cursor.isNull(3)) null else cursor.getDouble(3),
                    avgEngineC = if (cursor.isNull(4)) null else cursor.getDouble(4),
                    avgSpeedKmh = if (cursor.isNull(5)) null else cursor.getDouble(5),
                )
            }
        }.getOrNull()
    }

    /** Записывает событие холодного запуска с необязательным пробегом. */
    fun insertColdStart(ts: Long, odometerKm: Double?) {
        val database = db ?: return
        val values = ContentValues().apply {
            put("ts", ts)
            putNullable("odometer_km", odometerKm)
        }
        runCatching { database.insert("cold_starts", null, values) }
    }

    /** Возвращает все холодные запуски в порядке возрастания времени. */
    fun coldStarts(): List<ColdStart> {
        val database = db ?: return emptyList()
        return runCatching {
            val result = mutableListOf<ColdStart>()
            database.query(
                "cold_starts",
                null,
                null,
                null,
                null,
                null,
                "ts ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(
                        ColdStart(
                            ts = cursor.getLong(cursor.getColumnIndexOrThrow("ts")),
                            odometerKm = cursor.doubleOrNull("odometer_km"),
                        ),
                    )
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    /** Считает холодные запуски в диапазоне пробега (fromKm, toKm]; null при неизвестном toKm. */
    fun coldStartsBetweenOdometer(fromKm: Double?, toKm: Double?): Int? {
        if (toKm == null) return null
        val database = db ?: return null
        return runCatching {
            if (fromKm == null) {
                database.rawQuery(
                    "SELECT COUNT(*) FROM cold_starts WHERE odometer_km IS NOT NULL AND odometer_km <= ?",
                    arrayOf(toKm.toString()),
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else null
                }
            } else {
                database.rawQuery(
                    "SELECT COUNT(*) FROM cold_starts " +
                        "WHERE odometer_km IS NOT NULL AND odometer_km > ? AND odometer_km <= ?",
                    arrayOf(fromKm.toString(), toKm.toString()),
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else null
                }
            }
        }.getOrNull()
    }

    /** Возвращает пробег на завершении последнего завершённого прожига. */
    fun lastCompletedRegenEndOdometer(): Double? {
        val database = db ?: return null
        return runCatching {
            database.rawQuery(
                "SELECT end_odometer_km FROM regen_events " +
                    "WHERE end_ts IS NOT NULL AND end_odometer_km IS NOT NULL " +
                    "ORDER BY start_ts DESC LIMIT 1",
                null,
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getDouble(0) else null
            }
        }.getOrNull()
    }

    /** Вставляет событие прожига и возвращает его id (или -1 при ошибке). */
    fun insertRegenEvent(event: RegenEvent): Long {
        val database = db ?: return -1L
        val values = ContentValues().apply {
            put("start_ts", event.startTs)
            putNullable("end_ts", event.endTs)
            putNullable("start_odometer_km", event.startOdometerKm)
            putNullable("end_odometer_km", event.endOdometerKm)
            putNullable("distance_since_prev_km", event.distanceSincePrevKm)
            putNullable("soot_start_g", event.sootStartG)
            putNullable("avg_dp_hpa", event.avgDpHpa)
            putNullable("max_dp_hpa", event.maxDpHpa)
            putNullable("avg_egt2_c", event.avgEgt2C)
            putNullable("avg_ambient_c", event.avgAmbientC)
            putNullable("avg_engine_c", event.avgEngineC)
            putNullable("fuel_since_prev_l", event.fuelSincePrevL)
            putNullable("duration_s", event.durationS)
            putNullable("completed", event.completed?.let { if (it) 1 else 0 })
            putNullable("end_egt2_c", event.endEgt2C)
            putNullable("start_distance_km", event.startDistanceKm)
            putNullable("avg_speed_kmh", event.avgSpeedKmh)
            putNullable("engine_run_time_s", event.engineRunTimeS)
            putNullable("cold_starts_since_prev", event.coldStartsSincePrev)
            put("is_estimated", if (event.isEstimated) 1 else 0)
        }
        return runCatching { database.insert("regen_events", null, values) }
            .getOrDefault(-1L)
    }

    /** Завершает событие прожига, записывая параметры окончания по его id. */
    fun finishRegenEvent(
        id: Long,
        endTs: Long,
        endOdometerKm: Double?,
        durationS: Long,
        completed: Boolean,
        endEgt2C: Double?,
    ) {
        val database = db ?: return
        val values = ContentValues().apply {
            put("end_ts", endTs)
            putNullable("end_odometer_km", endOdometerKm)
            put("duration_s", durationS)
            put("completed", if (completed) 1 else 0)
            putNullable("end_egt2_c", endEgt2C)
        }
        runCatching {
            database.update(
                "regen_events",
                values,
                "id = ?",
                arrayOf(id.toString()),
            )
        }
    }

    /** Удаляет события с аномальным пробегом между регенерациями и связанные счётчики. */
    fun deleteAnomalousRegenEvents(maxDistanceKm: Double = RegenSanity.MAX_DISTANCE_KM): Int {
        val database = db ?: return 0
        return runCatching {
            val limit = maxDistanceKm.toString()
            database.execSQL(
                "DELETE FROM regen_counter_samples WHERE regen_id IN (" +
                    "SELECT id FROM regen_events " +
                    "WHERE distance_since_prev_km IS NOT NULL AND distance_since_prev_km > ?)",
                arrayOf(limit),
            )
            database.delete(
                "regen_events",
                "distance_since_prev_km IS NOT NULL AND distance_since_prev_km > ?",
                arrayOf(limit),
            )
        }.getOrDefault(0)
    }

    /** Возвращает все события прожига в порядке возрастания времени начала. */
    fun regenEvents(): List<RegenEvent> {
        val database = db ?: return emptyList()
        return runCatching {
            val result = mutableListOf<RegenEvent>()
            database.query(
                "regen_events",
                null,
                null,
                null,
                null,
                null,
                "start_ts ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(readRegenEvent(cursor))
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    /** Возвращает время окончания самого позднего завершённого прожига. */
    fun lastCompletedRegenEndTs(): Long? {
        val database = db ?: return null
        return runCatching {
            database.rawQuery(
                "SELECT MAX(end_ts) FROM regen_events WHERE end_ts IS NOT NULL",
                null,
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()
    }

    /** Возвращает время начала самого позднего события прожига. */
    fun lastRegenStartTs(): Long? {
        val database = db ?: return null
        return runCatching {
            database.rawQuery("SELECT MAX(start_ts) FROM regen_events", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()
    }

    /**
     * Возвращает пробеги между последними прожигами (от новых к старым).
     * @param limit сколько последних значений вернуть
     */
    fun recentRegenDistances(limit: Int = 3): List<Double> {
        val database = db ?: return emptyList()
        return runCatching {
            val result = mutableListOf<Double>()
            database.rawQuery(
                """
                SELECT distance_since_prev_km
                FROM regen_events
                WHERE end_ts IS NOT NULL AND distance_since_prev_km IS NOT NULL
                ORDER BY start_ts DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(limit.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(cursor.getDouble(0))
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    /** Записывает сэмпл счётчика прожига, пропуская некорректные id и пустые значения. */
    fun insertRegenCounter(regenId: Long, ts: Long, elapsedS: Long, value: Int?) {
        if (regenId <= 0 || value == null) return
        val database = db ?: return
        val values = ContentValues().apply {
            put("regen_id", regenId)
            put("ts", ts)
            put("elapsed_s", elapsedS)
            put("value", value)
        }
        runCatching { database.insert("regen_counter_samples", null, values) }
    }

    /** Возвращает сэмплы счётчика для указанного прожига в порядке возрастания времени. */
    fun regenCounterSamples(regenId: Long): List<RegenCounterSample> {
        val database = db ?: return emptyList()
        return runCatching {
            val result = mutableListOf<RegenCounterSample>()
            database.query(
                "regen_counter_samples",
                null,
                "regen_id = ?",
                arrayOf(regenId.toString()),
                null,
                null,
                "ts ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(
                        RegenCounterSample(
                            ts = cursor.getLong(cursor.getColumnIndexOrThrow("ts")),
                            elapsedS = cursor.getLong(cursor.getColumnIndexOrThrow("elapsed_s")),
                            value = cursor.getInt(cursor.getColumnIndexOrThrow("value")),
                        ),
                    )
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    /** Читает сэмпл телеметрии из текущей строки курсора. */
    private fun readSample(cursor: Cursor): SamplePoint = SamplePoint(
        ts = cursor.getLong(cursor.getColumnIndexOrThrow("ts")),
        odometerKm = cursor.doubleOrNull("odometer_km"),
        distanceSinceRegenKm = cursor.doubleOrNull("distance_since_regen_km"),
        sootG = cursor.doubleOrNull("soot_g"),
        dpHpa = cursor.doubleOrNull("dpf_dp_hpa"),
        egt1C = cursor.doubleOrNull("egt1_c"),
        egt2C = cursor.doubleOrNull("egt2_c"),
        coolantC = cursor.doubleOrNull("coolant_c"),
        oilC = cursor.doubleOrNull("oil_c"),
        atfC = cursor.doubleOrNull("atf_c"),
        ambientC = cursor.doubleOrNull("ambient_c"),
        fuelSinceRegenL = cursor.doubleOrNull("fuel_since_regen_l"),
        regenCounter = cursor.intOrNull("regen_counter"),
        gearRaw = cursor.intOrNull("gear_raw"),
        batteryCurrentA = cursor.doubleOrNull("battery_current_a"),
        batteryVoltageV = cursor.doubleOrNull("battery_voltage_v"),
        batterySoc = cursor.doubleOrNull("battery_soc"),
        batterySoh = cursor.doubleOrNull("battery_soh"),
        speedKmh = cursor.doubleOrNull("speed_kmh"),
        engineRunTimeS = cursor.doubleOrNull("engine_run_time_s"),
        isRegen = cursor.getInt(cursor.getColumnIndexOrThrow("is_regen")) != 0,
        regenState = cursor.intOrNull("regen_state")?.let { it != 0 }
            ?: (cursor.getInt(cursor.getColumnIndexOrThrow("is_regen")) != 0),
    )

    /** Читает событие прожига из текущей строки курсора. */
    private fun readRegenEvent(cursor: Cursor): RegenEvent = RegenEvent(
        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
        startTs = cursor.getLong(cursor.getColumnIndexOrThrow("start_ts")),
        endTs = cursor.longOrNull("end_ts"),
        startOdometerKm = cursor.doubleOrNull("start_odometer_km"),
        endOdometerKm = cursor.doubleOrNull("end_odometer_km"),
        distanceSincePrevKm = cursor.doubleOrNull("distance_since_prev_km"),
        sootStartG = cursor.doubleOrNull("soot_start_g"),
        avgDpHpa = cursor.doubleOrNull("avg_dp_hpa"),
        maxDpHpa = cursor.doubleOrNull("max_dp_hpa"),
        avgEgt2C = cursor.doubleOrNull("avg_egt2_c"),
        avgAmbientC = cursor.doubleOrNull("avg_ambient_c"),
        avgEngineC = cursor.doubleOrNull("avg_engine_c"),
        fuelSincePrevL = cursor.doubleOrNull("fuel_since_prev_l"),
        durationS = cursor.longOrNull("duration_s"),
        completed = cursor.intOrNull("completed")?.let { it != 0 },
        endEgt2C = cursor.doubleOrNull("end_egt2_c"),
        startDistanceKm = cursor.doubleOrNull("start_distance_km"),
        avgSpeedKmh = cursor.doubleOrNull("avg_speed_kmh"),
        engineRunTimeS = cursor.doubleOrNull("engine_run_time_s"),
        coldStartsSincePrev = cursor.intOrNull("cold_starts_since_prev"),
        isEstimated = cursor.intOrNull("is_estimated")?.let { it != 0 } ?: false,
    )

    /** Читает nullable Double из колонки курсора. */
    private fun Cursor.doubleOrNull(column: String): Double? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getDouble(index)
    }

    /** Читает nullable Int из колонки курсора. */
    private fun Cursor.intOrNull(column: String): Int? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getInt(index)
    }

    /** Читает nullable Long из колонки курсора. */
    private fun Cursor.longOrNull(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    /** Кладёт nullable Double, записывая NULL при null-значении. */
    private fun ContentValues.putNullable(key: String, value: Double?) {
        if (value == null) putNull(key) else put(key, value)
    }

    /** Кладёт nullable Int, записывая NULL при null-значении. */
    private fun ContentValues.putNullable(key: String, value: Int?) {
        if (value == null) putNull(key) else put(key, value)
    }

    /** Кладёт nullable Long, записывая NULL при null-значении. */
    private fun ContentValues.putNullable(key: String, value: Long?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        /** Создаёт таблицы samples, cold_starts, regen_events и regen_counter_samples с индексами. */
        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL(
                """
                CREATE TABLE samples (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    odometer_km REAL,
                    distance_since_regen_km REAL,
                    soot_g REAL,
                    dpf_dp_hpa REAL,
                    egt1_c REAL,
                    egt2_c REAL,
                    coolant_c REAL,
                    oil_c REAL,
                    atf_c REAL,
                    ambient_c REAL,
                    fuel_since_regen_l REAL,
                    regen_counter INTEGER,
                    gear_raw INTEGER,
                    battery_current_a REAL,
                    battery_voltage_v REAL,
                    battery_soc REAL,
                    battery_soh REAL,
                    speed_kmh REAL,
                    engine_run_time_s REAL,
                    is_regen INTEGER NOT NULL DEFAULT 0,
                    regen_state INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            database.execSQL("CREATE INDEX idx_samples_ts ON samples(ts)")

            database.execSQL(
                """
                CREATE TABLE cold_starts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    odometer_km REAL
                )
                """.trimIndent(),
            )

            database.execSQL(
                """
                CREATE TABLE regen_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    start_ts INTEGER NOT NULL,
                    end_ts INTEGER,
                    start_odometer_km REAL,
                    end_odometer_km REAL,
                    distance_since_prev_km REAL,
                    soot_start_g REAL,
                    avg_dp_hpa REAL,
                    max_dp_hpa REAL,
                    avg_egt2_c REAL,
                    avg_ambient_c REAL,
                    avg_engine_c REAL,
                    fuel_since_prev_l REAL,
                    duration_s INTEGER,
                    completed INTEGER,
                    end_egt2_c REAL,
                    start_distance_km REAL,
                    avg_speed_kmh REAL,
                    engine_run_time_s REAL,
                    cold_starts_since_prev INTEGER,
                    is_estimated INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )

            database.execSQL(
                """
                CREATE TABLE regen_counter_samples (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    regen_id INTEGER NOT NULL,
                    ts INTEGER NOT NULL,
                    elapsed_s INTEGER NOT NULL,
                    value INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            database.execSQL(
                "CREATE INDEX idx_counter_regen ON regen_counter_samples(regen_id, ts)",
            )
        }

        /** Последовательно применяет миграции схемы к текущей версии базы. */
        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                database.execSQL("ALTER TABLE samples ADD COLUMN battery_current_a REAL")
                database.execSQL("ALTER TABLE samples ADD COLUMN battery_voltage_v REAL")
                database.execSQL("ALTER TABLE samples ADD COLUMN battery_soc REAL")
                database.execSQL(
                    "DELETE FROM samples WHERE odometer_km IS NOT NULL AND odometer_km > 1000000",
                )
                database.execSQL(
                    "DELETE FROM cold_starts WHERE odometer_km IS NOT NULL AND odometer_km > 1000000",
                )
                database.execSQL(
                    "DELETE FROM regen_events WHERE distance_since_prev_km IS NOT NULL AND distance_since_prev_km > 100000",
                )
            }
            if (oldVersion < 3) {
                database.execSQL(
                    "ALTER TABLE regen_events ADD COLUMN is_estimated INTEGER NOT NULL DEFAULT 0",
                )
            }
            if (oldVersion < 4) {
                database.execSQL("ALTER TABLE samples ADD COLUMN speed_kmh REAL")
                database.execSQL("ALTER TABLE samples ADD COLUMN engine_run_time_s REAL")
                database.execSQL("ALTER TABLE regen_events ADD COLUMN avg_speed_kmh REAL")
                database.execSQL("ALTER TABLE regen_events ADD COLUMN engine_run_time_s REAL")
            }
            if (oldVersion < 5) {
                database.execSQL("ALTER TABLE samples ADD COLUMN battery_soh REAL")
                database.execSQL(
                    "ALTER TABLE samples ADD COLUMN regen_state INTEGER NOT NULL DEFAULT 0",
                )
                database.execSQL("UPDATE samples SET regen_state = is_regen")
            }
            if (oldVersion < 6) {
                database.execSQL(
                    "ALTER TABLE regen_events ADD COLUMN cold_starts_since_prev INTEGER",
                )
            }
        }
    }
}
