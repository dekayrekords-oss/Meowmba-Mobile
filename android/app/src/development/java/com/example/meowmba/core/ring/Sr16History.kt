package com.example.meowmba.core.ring

import java.time.LocalDateTime
import java.time.ZoneOffset

enum class Sr16HistoryKind(val key: Int, val label: String, val stride: Int) {
    STEPS(2, "Activity", 16), HEART_RATE(3, "Heart rate", 6), SLEEP(5, "Sleep", 7),
    OXYGEN(8, "Blood oxygen", 6), STRESS(10, "Stress estimate", 6), HRV(13, "HRV estimate", 6);
    fun supported(c: Sr16Capabilities) = when (this) {
        STEPS -> c.steps; HEART_RATE -> c.heartRate; SLEEP -> c.sleep; OXYGEN -> c.oxygen; STRESS -> c.stress; HRV -> c.hrv
    }
}
data class Sr16HistorySample(val localTime: LocalDateTime, val value: String)
/** Ring timestamps are big-endian seconds since 2000, representing the ring's local clock. */
fun sr16History(body: ByteArray): Pair<Sr16HistoryKind, List<Sr16HistorySample>>? {
    if (body.size < 3 || body[0].toInt() != 5 || body[2].toInt() != 16) return null
    val kind = Sr16HistoryKind.entries.find { it.key == body[1].toInt() } ?: return null
    if ((body.size - 3) % kind.stride != 0) return null
    fun n(i: Int) = body[i].toInt() and 255
    fun number(start: Int, count: Int): Long = (start until start + count).fold(0L) { value, i -> (value shl 8) or n(i).toLong() }
    val samples = mutableListOf<Sr16HistorySample>()
    for (offset in 3 until body.size step kind.stride) {
        val time = LocalDateTime.ofEpochSecond(946684800L + number(offset, 4), 0, ZoneOffset.UTC)
        val value = when (kind) {
            Sr16HistoryKind.STEPS -> "${number(offset + 5, 3)} steps · ${number(offset + 8, 4) / 10.0} kcal · ${number(offset + 12, 4) / 10000.0} km"
            Sr16HistoryKind.SLEEP -> when (n(offset + 4)) { 0, 3 -> "Awake"; 1 -> "Deep sleep"; 2, 17 -> "Light sleep"; 4 -> "REM sleep"; 34 -> "Sleep ended"; else -> "Sleep state ${n(offset + 4)}" }
            else -> {
                val value = n(offset + 4)
                if (value == 0 || kind == Sr16HistoryKind.OXYGEN && value > 100) continue
                "$value ${when (kind) { Sr16HistoryKind.HEART_RATE -> "bpm"; Sr16HistoryKind.OXYGEN -> "%"; Sr16HistoryKind.HRV -> "ms"; else -> "score" }}"
            }
        }
        samples += Sr16HistorySample(time, value)
    }
    return kind to samples
}
