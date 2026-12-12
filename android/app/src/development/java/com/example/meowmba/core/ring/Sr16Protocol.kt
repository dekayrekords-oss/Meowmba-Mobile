package com.example.meowmba.core.ring

import java.time.LocalDateTime

enum class RingProfile { R08, SR16 }
data class Sr16Capabilities(
    val notifications: Boolean = false, val camera: Boolean = false, val led: Boolean = false,
    val wearHand: Boolean = false, val input: Boolean = false, val book: Boolean = false, val music: Boolean = false,
    val steps: Boolean = false, val sleep: Boolean = false, val heartRate: Boolean = false,
    val oxygen: Boolean = false, val hrv: Boolean = false, val stress: Boolean = false,
)
enum class Sr16Measure(val label: String, val scheduleKey: Int, val measureType: Int, val dataKey: Int, val sensor: RingSensor) {
    HEART_RATE("Heart rate", 22, 3, 36, RingSensor.HEART_RATE),
    OXYGEN("Blood oxygen", 37, 9, 78, RingSensor.OXYGEN),
    HRV("HRV", 106, 10, 105, RingSensor.HRV),
    STRESS("Stress estimate", 107, 13, 79, RingSensor.STRESS);
    fun supported(c: Sr16Capabilities) = when (this) {
        HEART_RATE -> c.heartRate; OXYGEN -> c.oxygen; HRV -> c.hrv; STRESS -> c.stress
    }
}
data class Sr16Schedule(val enabled: Boolean = false, val startMinutes: Int = 0, val endMinutes: Int = 1439, val intervalMinutes: Int = 60) {
    fun valid() = startMinutes in 0..1439 && endMinutes in 0..1439 && intervalMinutes in 1..255
}
data class Sr16State(
    val mediaEnabled: Boolean = false,
    val tapNavigation: Boolean = false, val tapWindowMillis: Int = 1200,
    val firmware: String = "", val capabilities: Sr16Capabilities? = null,
    val hidMode: Int? = null, val hidDefault: Boolean = false,
    val rightHand: Boolean? = null, val ledEnabled: Boolean? = null, val brightness: Int = 1,
    val schedules: Map<Sr16Measure, Sr16Schedule> = emptyMap(),
    val notificationConsent: Boolean = false,
    val notificationsEnabled: Boolean = false, val notificationPackages: String = "",
    val notificationContent: Boolean = false, val notificationAccess: Boolean = false,
    val history: Map<Sr16HistoryKind, List<Sr16HistorySample>> = emptyMap(),
    val historyReceived: Set<Sr16HistoryKind> = emptySet(),
    val customText: String = "", val busy: Boolean = false, val status: String = "Reading ring features…",
    val notificationTextBytes: Int = 0,
)

/** Independently implemented from the observed SR16 2.5.5 wire format. No vendor SDK code. */
object Sr16Protocol {
    const val MAX_BODY = 4096
    fun crc(body: ByteArray): Int {
        var crc = 0
        body.forEach { byte ->
            crc = crc xor (byte.toInt() and 255)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xa001 else crc ushr 1 }
        }
        return crc
    }
    fun body(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }
    fun frame(body: ByteArray, direction: Int = 1): ByteArray {
        require(body.size in 3..MAX_BODY && direction in listOf(1, 17))
        val crc = crc(body)
        return body(0xab, direction, body.size ushr 8, body.size, crc ushr 8, crc) + body
    }
    fun query(key: Int) = body(2, key, 16)
    fun inputMode(mode: Int) : ByteArray { require(mode in 0..3); return body(2, 100, 0, mode, 1) }
    fun brightness(enabled: Boolean, level: Int): ByteArray {
        require(level in 1..3); return body(2, 102, 0, if (enabled) 1 else 0, level)
    }
    fun time(now: LocalDateTime): ByteArray {
        require(now.year in 2000..2255)
        return body(2, 1, 0, now.year - 2000, now.monthValue, now.dayOfMonth, now.hour, now.minute, now.second)
    }
    fun schedule(metric: Sr16Measure, schedule: Sr16Schedule): ByteArray {
        require(schedule.valid())
        return body(2, metric.scheduleKey, 0, if (schedule.enabled) 1 else 0,
            schedule.startMinutes / 60, schedule.startMinutes % 60,
            schedule.endMinutes / 60, schedule.endMinutes % 60, schedule.intervalMinutes)
    }
    fun measure(metric: Sr16Measure, start: Boolean) = body(6, 9, 0, metric.measureType, 5, if (start) 1 else 0)
    /** Never cut a UTF-8 sequence in the fixed-width app/title fields. */
    fun utf8(text: String, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val clean = text.filter { it >= ' ' || it == '\n' }
        var offset = 0
        while (offset < clean.length) {
            val cp = clean.codePointAt(offset)
            val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
            if (out.size() + bytes.size > maxBytes) break
            out.write(bytes); offset += Character.charCount(cp)
        }
        return out.toByteArray()
    }
    fun notification(app: String, title: String, text: String, now: LocalDateTime, maxContentBytes: Int = 250): ByteArray {
        val content = utf8(text, maxContentBytes.coerceIn(0, 250))
        val result = ByteArray(74 + content.size)
        body(4, 1, 0, 127, now.year - 2000, now.monthValue, now.dayOfMonth, now.hour, now.minute, now.second).copyInto(result)
        utf8(app, 32).copyInto(result, 10); utf8(title, 32).copyInto(result, 42); content.copyInto(result, 74)
        return result
    }
    fun capabilities(b: ByteArray): Sr16Capabilities? {
        if (b.size < 94 || !b.take(3).toByteArray().contentEquals(query(99))) return null
        fun on(i: Int) = b[i].toInt() and 1 != 0
        val health = on(83)
        return Sr16Capabilities(on(4), on(5), on(7), on(8), on(9), on(15), on(16),
            health && on(84), health && on(87), health && on(85), health && on(89), health && on(90), health && on(91))
    }
    fun parseSchedule(b: ByteArray): Sr16Schedule? {
        if (b.size < 9 || b[2].toInt() != 16) return null
        fun n(i: Int) = b[i].toInt() and 255
        if (n(3) !in 0..1 || n(4) > 23 || n(5) > 59 || n(6) > 23 || n(7) > 59) return null
        return Sr16Schedule(n(3) == 1, n(4) * 60 + n(5), n(6) * 60 + n(7), n(8)).takeIf { it.valid() }
    }
}
data class Sr16Frame(val direction: Int, val body: ByteArray)
/** Bounded stream decoder handles split headers, split bodies and coalesced frames. */
class Sr16Decoder {
    private var pending = byteArrayOf()
    fun reset() { pending = byteArrayOf() }
    fun receive(bytes: ByteArray): List<Sr16Frame> {
        if (bytes.size + pending.size > (Sr16Protocol.MAX_BODY + 6) * 2) { reset(); return emptyList() }
        pending += bytes
        val result = mutableListOf<Sr16Frame>()
        while (pending.size >= 6) {
            val direction = pending[1].toInt() and 255
            val length = ((pending[2].toInt() and 255) shl 8) or (pending[3].toInt() and 255)
            if (pending[0] != 0xab.toByte() || direction !in listOf(1, 17) || length !in 3..Sr16Protocol.MAX_BODY) {
                pending = pending.drop(1).toByteArray(); continue
            }
            if (pending.size < length + 6) break
            val body = pending.copyOfRange(6, 6 + length)
            val expected = ((pending[4].toInt() and 255) shl 8) or (pending[5].toInt() and 255)
            pending = pending.copyOfRange(6 + length, pending.size)
            if (Sr16Protocol.crc(body) == expected) result += Sr16Frame(direction, body)
        }
        return result
    }
}

/** Useful when firmware reports a single touch as Next for every physical button press. */
fun sr16TapNavigationMappings() = defaultRingMappings() + mapOf(
    "Single tap" to RingAction.CLICK, "Double tap" to RingAction.SCROLL_DOWN,
    "Triple tap" to RingAction.SCROLL_UP, "Quadruple tap" to RingAction.BACK,
    "Next" to RingAction.NONE, "Previous" to RingAction.NONE,
)
