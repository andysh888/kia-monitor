/*
 * Агрегированная статистика RTT физических диагностических транзакций
 * по фактически применённой ступени ATST и точной команде.
 */
package com.kiamonitor.app.obd

/** Хранит RTT и ошибки по паре «применённый ATST + команда». */
class AtstMetrics(private val connectionId: Long) {
    private companion object {
        const val MAX_SAMPLES = 200
    }

    private data class Stat(
        val samples: ArrayDeque<Long> = ArrayDeque(),
        var valid: Int = 0,
        var extraFrames: Int = 0,
        val failures: MutableMap<AtstError, Int> = mutableMapOf(),
    )

    private val stats = mutableMapOf<String, Stat>()

    /** Учитывает одну физическую диагностическую транзакцию. */
    @Synchronized
    fun record(
        command: String,
        atstMs: Int?,
        durationMs: Long,
        error: AtstError,
        extraFrames: Int = 0,
    ) {
        val key = "${atstMs?.let { "${it}ms" } ?: "?ms"}|$command"
        val stat = stats.getOrPut(key) { Stat() }
        if (error == AtstError.NONE) {
            stat.valid++
            stat.extraFrames += extraFrames
            if (stat.samples.size >= MAX_SAMPLES) stat.samples.removeFirst()
            stat.samples.addLast(durationMs)
        } else {
            stat.failures[error] = (stat.failures[error] ?: 0) + 1
        }
    }

    /** Короткая сводка n/median/P95/ошибок для записи в лог. */
    @Synchronized
    fun summary(): String {
        val prefix = "ATST RTT: connection=$connectionId "
        if (stats.isEmpty()) return "${prefix}нет измерений"
        return stats.entries.sortedBy { it.key }.joinToString(
            prefix = prefix,
            separator = "; ",
        ) { (key, stat) ->
            val sorted = stat.samples.sorted()
            val n = sorted.size
            val median = if (n == 0) null else (sorted[(n - 1) / 2] + sorted[n / 2]) / 2.0
            val p95 = sorted.getOrNull((n * 95 + 99) / 100 - 1)
            val errors = stat.failures.values.sum()
            val reasons = stat.failures.entries.joinToString("") { " ${it.key}=${it.value}" }
            val extras = if (stat.extraFrames > 0) " EXTRA_FRAMES=${stat.extraFrames}" else ""
            "$key total=${stat.valid + errors} valid=${stat.valid} err=$errors n=$n " +
                "med=${median ?: "-"}ms p95=${p95 ?: "-"}ms$reasons$extras"
        }
    }

}
