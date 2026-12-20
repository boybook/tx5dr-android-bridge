package com.tx5dr.bridge

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Serial modem-control line channel (DTR/RTS) for one bridged USB serial port.
 *
 * Linux PTYs inside PRoot have no modem-control ioctls, so TX-5DR drives the
 * lines through a separate Unix socket served here, next to the data socket.
 * The wire format is documented in docs/serial-line-control.md; this file has
 * no Android framework dependencies so the protocol is unit-testable on a JVM.
 */
object SerialLineControlProtocol {
    const val VERSION = 1
    const val MAX_LINE_BYTES = 1024
}

/** Physical line writer. Implementations may block on a USB control transfer. */
interface SerialLineDriver {
    fun setDtr(value: Boolean)
    fun setRts(value: Boolean)
}

data class SerialLineLevels(val dtr: Boolean?, val rts: Boolean?)

/**
 * Last commanded DTR/RTS levels of one port, shared by every control client.
 *
 * Writes are serialized because the USB serial drivers keep the line state in
 * unsynchronized fields and send it in one control transfer. When the last
 * control client disconnects, asserted lines are dropped like a Linux tty
 * closed with HUPCL, so a crashed TX-5DR cannot leave PTT or a CW key held.
 */
class SerialLineState(private val driver: SerialLineDriver) {
    private val lock = Any()
    private var dtr: Boolean? = null
    private var rts: Boolean? = null
    // A line may be high when it was commanded high or a write to it failed.
    private var dtrMayBeHigh = false
    private var rtsMayBeHigh = false
    private var clients = 0

    fun levels(): SerialLineLevels = synchronized(lock) { SerialLineLevels(dtr, rts) }

    fun clientCount(): Int = synchronized(lock) { clients }

    /** Apply only the given lines. A failed write leaves that line's level unknown. */
    fun apply(nextDtr: Boolean?, nextRts: Boolean?): SerialLineLevels = synchronized(lock) {
        if (nextDtr != null) {
            dtr = null
            dtrMayBeHigh = true
            driver.setDtr(nextDtr)
            dtr = nextDtr
            dtrMayBeHigh = nextDtr
        }
        if (nextRts != null) {
            rts = null
            rtsMayBeHigh = true
            driver.setRts(nextRts)
            rts = nextRts
            rtsMayBeHigh = nextRts
        }
        SerialLineLevels(dtr, rts)
    }

    fun clientOpened() = synchronized(lock) { clients += 1 }

    /** Drive every line that may be high low, regardless of clients; used before the port closes. */
    fun releaseAll(): SerialLineLevels = synchronized(lock) {
        if (!dtrMayBeHigh && !rtsMayBeHigh) return SerialLineLevels(dtr, rts)
        apply(if (dtrMayBeHigh) false else null, if (rtsMayBeHigh) false else null)
    }

    /**
     * Returns the levels after releasing, or null when other clients remain.
     * Lines never commanded through this channel are left alone.
     */
    fun clientClosed(): SerialLineLevels? = synchronized(lock) {
        clients = (clients - 1).coerceAtLeast(0)
        if (clients > 0) return null
        releaseAll()
    }
}

/**
 * One control client: newline-delimited JSON requests, one response per
 * request, in order. A response is written only after the driver call returned,
 * so an `ok` reply confirms the USB control transfer completed.
 */
class SerialLineControlConnection(
    private val input: InputStream,
    private val output: OutputStream,
    private val state: SerialLineState,
    private val portPath: String,
    private val onApplied: (latencyMs: Double) -> Unit = {},
    private val onError: (message: String) -> Unit = {},
) {
    fun run() {
        state.clientOpened()
        try {
            while (true) {
                val line = readLine() ?: break
                if (line.isBlank()) continue
                val response = handle(line)
                output.write((response.toString() + "\n").toByteArray(Charsets.UTF_8))
                output.flush()
            }
        } finally {
            try {
                state.clientClosed()
            } catch (error: Throwable) {
                onError("release on disconnect failed: ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    fun handle(line: String): JSONObject {
        val request = try {
            JSONObject(line)
        } catch (_: Throwable) {
            return failure(null, "invalid-request", "Request is not a JSON object")
        }
        val id = if (request.has("id") && request.opt("id") is Number) request.getLong("id") else null
        return when (request.optString("op", "")) {
            "hello" -> success(id, state.levels())
                .put("protocol", SerialLineControlProtocol.VERSION)
                .put("path", portPath)
            "get" -> success(id, state.levels())
            "set" -> {
                val dtr = optionalBoolean(request, "dtr") ?: return failure(id, "invalid-request", "dtr must be a boolean")
                val rts = optionalBoolean(request, "rts") ?: return failure(id, "invalid-request", "rts must be a boolean")
                if (dtr.value == null && rts.value == null) return failure(id, "invalid-request", "set needs dtr or rts")
                val started = System.nanoTime()
                try {
                    val levels = state.apply(dtr.value, rts.value)
                    onApplied((System.nanoTime() - started) / 1_000_000.0)
                    success(id, levels)
                } catch (error: Throwable) {
                    val message = error.message ?: error.javaClass.simpleName
                    onError("set dtr=${dtr.value} rts=${rts.value} failed: $message")
                    failure(id, "driver-error", message)
                }
            }
            else -> failure(id, "unsupported-op", "Unsupported op")
        }
    }

    /** Reads one UTF-8 line; returns null on EOF. Oversized lines fail the connection. */
    private fun readLine(): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else buffer.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) return buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
            if (buffer.size() >= SerialLineControlProtocol.MAX_LINE_BYTES) {
                throw IOException("Serial line control request exceeds ${SerialLineControlProtocol.MAX_LINE_BYTES} bytes")
            }
            buffer.write(b)
        }
    }

    private class OptionalBoolean(val value: Boolean?)

    private fun optionalBoolean(request: JSONObject, key: String): OptionalBoolean? {
        if (!request.has(key) || request.isNull(key)) return OptionalBoolean(null)
        val value = request.opt(key)
        return if (value is Boolean) OptionalBoolean(value) else null
    }

    private fun success(id: Long?, levels: SerialLineLevels): JSONObject = JSONObject()
        .put("id", id ?: JSONObject.NULL)
        .put("ok", true)
        .put("dtr", levels.dtr ?: JSONObject.NULL)
        .put("rts", levels.rts ?: JSONObject.NULL)

    private fun failure(id: Long?, code: String, message: String): JSONObject = JSONObject()
        .put("id", id ?: JSONObject.NULL)
        .put("ok", false)
        .put("code", code)
        .put("error", message)
}
