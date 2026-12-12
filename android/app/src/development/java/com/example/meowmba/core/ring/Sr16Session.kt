package com.example.meowmba.core.ring

/** One ATT write at a time. A write callback alone never confirms an applied command. */
class Sr16Session(
    private val write: (ByteArray) -> Boolean,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val publish: (Sr16Frame) -> Unit,
    private val status: (String, Boolean) -> Unit,
    private val transportFailure: (String) -> Unit,
    private val maxWriteBytes: () -> Int = { 20 },
) {
    private data class Job(val body: ByteArray, val label: String, val result: (ByteArray?) -> Unit)
    private val queue = ArrayDeque<Job>()
    private val acknowledgements = ArrayDeque<ByteArray>()
    private val decoder = Sr16Decoder()
    private var active: Job? = null
    private var chunks = ArrayDeque<ByteArray>()
    private var writing = false
    private var response: ByteArray? = null
    private var rejected = false
    private var cancelTimeout: (() -> Unit)? = null
    fun request(body: ByteArray, label: String, result: (ByteArray?) -> Unit = {}): Boolean {
        if (queue.size >= 24) { status("Ring is busy. Try again shortly.", true); return false }
        queue.addLast(Job(body.copyOf(), label, result)); next(); return true
    }
    fun change(body: ByteArray, label: String, readKey: Int) {
        request(body, label) { ack ->
            if (ack == null) return@request
            request(Sr16Protocol.query(readKey), "Confirming $label") { readBack ->
                val expected = body.drop(3)
                if (readBack != null && readBack.drop(3).take(expected.size) == expected)
                    status("$label confirmed by ring", false)
                else status("$label could not be confirmed. Refresh ring settings.", false)
            }
        }
    }
    private fun next() {
        if (writing) return
        if (chunks.isNotEmpty()) { sendChunk(); return }
        if (acknowledgements.isNotEmpty()) { sendAck(); return }
        if (active != null) return
        val job = queue.removeFirstOrNull() ?: return
        active = job; response = null; rejected = false
        chunks = ArrayDeque(Sr16Protocol.frame(job.body).asList().chunked(maxWriteBytes().coerceIn(20, 514)).map { it.toByteArray() })
        status(job.label, true)
        cancelTimeout = schedule(6_000) { abort("${job.label}: ring did not respond. Reconnect the ring.") }
        sendChunk()
    }
    private fun sendChunk() {
        val bytes = chunks.removeFirstOrNull() ?: return
        writing = true
        if (!write(bytes)) abort("Bluetooth write could not start. Reconnect the ring.")
    }
    private fun sendAck() {
        writing = true
        if (!write(acknowledgements.removeFirst())) abort("Ring acknowledgement could not be sent. Reconnect.")
    }
    fun onWrite(success: Boolean) {
        if (!writing) return
        writing = false
        if (!success) { abort("Bluetooth write failed. Reconnect the ring."); return }
        if (chunks.isNotEmpty()) { sendChunk(); return }
        if (acknowledgements.isNotEmpty()) { sendAck(); return }
        if (active != null && (response != null || rejected)) finish()
        else next()
    }
    fun receive(bytes: ByteArray) {
        decoder.receive(bytes).forEach { frame ->
            val body = frame.body
            if (frame.direction == 1) {
                if (acknowledgements.size >= 24) { abort("Ring input overflow. Reconnect."); return@forEach }
                // Acknowledge unsolicited data while a query waits, without interleaving ATT packet chunks.
                acknowledgements.addLast(Sr16Protocol.frame(body.copyOf(3), 17))
            }
            publish(frame)
            val job = active
            if (frame.direction == 17 && job != null && body.take(3) == job.body.take(3)) {
                // SR16 2.5.5 also acknowledges with the exact three-byte command triple.
                // This is receipt only; change() still reads settings back before confirming them.
                rejected = job.body[2].toInt() == 0 && body.size > 3 && body[3].toInt() != 0
                response = if (rejected) null else body
            }
            if (!writing && chunks.isEmpty() && acknowledgements.isEmpty() && active != null && (response != null || rejected)) finish()
            else next()
        }
    }
    private fun finish() {
        val job = active ?: return
        val body = response; val failed = rejected
        cancelTimeout?.invoke(); cancelTimeout = null
        active = null; chunks.clear(); response = null; rejected = false
        status(if (failed) "${job.label}: ring rejected the command" else "${job.label}: received", queue.isNotEmpty())
        job.result(body); next()
    }
    private fun abort(reason: String) { val job = active; reset(); job?.result?.invoke(null); status(reason, false); transportFailure(reason) }
    fun reset() {
        cancelTimeout?.invoke(); cancelTimeout = null; active = null; queue.clear(); acknowledgements.clear()
        chunks.clear(); writing = false; response = null; rejected = false; decoder.reset()
    }
}
