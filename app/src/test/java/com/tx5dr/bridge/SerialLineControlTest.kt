package com.tx5dr.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class SerialLineControlTest {
    private class RecordingDriver : SerialLineDriver {
        val writes = mutableListOf<String>()
        var failNext: String? = null

        override fun setDtr(value: Boolean) = record("dtr=$value")
        override fun setRts(value: Boolean) = record("rts=$value")

        private fun record(write: String) {
            failNext?.let { failNext = null; throw IOException(it) }
            writes += write
        }
    }

    private fun run(state: SerialLineState, vararg requests: String): List<JSONObject> {
        val output = ByteArrayOutputStream()
        val input = ByteArrayInputStream(requests.joinToString("") { "$it\n" }.toByteArray())
        SerialLineControlConnection(input, output, state, "/opt/tx5dr-data/android-dev/ttyUSB0").run()
        return output.toString(Charsets.UTF_8.name()).lines().filter { it.isNotBlank() }.map(::JSONObject)
    }

    @Test
    fun helloReportsProtocolPathAndUnknownLevels() {
        val driver = RecordingDriver()
        val response = run(SerialLineState(driver), """{"id":7,"op":"hello"}""").single()
        assertEquals(7L, response.getLong("id"))
        assertTrue(response.getBoolean("ok"))
        assertEquals(1, response.getInt("protocol"))
        assertEquals("/opt/tx5dr-data/android-dev/ttyUSB0", response.getString("path"))
        assertTrue(response.isNull("dtr"))
        assertTrue(response.isNull("rts"))
        // Lines never commanded through the channel are not touched on disconnect.
        assertTrue(driver.writes.isEmpty())
    }

    @Test
    fun setDrivesOnlyTheGivenLinesAndAcknowledgesInOrder() {
        val driver = RecordingDriver()
        val responses = run(
            SerialLineState(driver),
            """{"id":1,"op":"set","rts":true}""",
            """{"id":2,"op":"set","dtr":true}""",
            """{"id":3,"op":"set","rts":false}""",
        )
        assertEquals(listOf(1L, 2L, 3L), responses.map { it.getLong("id") })
        assertTrue(responses.all { it.getBoolean("ok") })
        assertEquals(true, responses[1].getBoolean("rts"))
        assertEquals(false, responses[2].getBoolean("rts"))
        assertEquals(true, responses[2].getBoolean("dtr"))
        // The last client disconnect releases DTR, which was still asserted.
        assertEquals(listOf("rts=true", "dtr=true", "rts=false", "dtr=false"), driver.writes)
    }

    @Test
    fun lastClientDisconnectReleasesAssertedLinesOnlyOnce() {
        val driver = RecordingDriver()
        val state = SerialLineState(driver)
        state.clientOpened()
        state.clientOpened()
        state.apply(nextDtr = null, nextRts = true)
        assertEquals(null, state.clientClosed())
        assertEquals(listOf("rts=true"), driver.writes)
        state.clientClosed()
        assertEquals(listOf("rts=true", "rts=false"), driver.writes)
        assertEquals(SerialLineLevels(dtr = null, rts = false), state.levels())
    }

    @Test
    fun releaseAllDropsAssertedLinesWhileClientsAreStillConnected() {
        val driver = RecordingDriver()
        val state = SerialLineState(driver)
        state.clientOpened()
        state.apply(nextDtr = true, nextRts = false)
        state.releaseAll()
        assertEquals(listOf("dtr=true", "rts=false", "dtr=false"), driver.writes)
        // The later disconnect has nothing left to release.
        state.clientClosed()
        assertEquals(3, driver.writes.size)
    }

    @Test
    fun disconnectWithoutAssertedLinesWritesNothing() {
        val driver = RecordingDriver()
        val state = SerialLineState(driver)
        run(state, """{"id":1,"op":"set","dtr":false,"rts":false}""")
        assertEquals(listOf("dtr=false", "rts=false"), driver.writes)
    }

    @Test
    fun driverFailureIsReportedAndLeavesTheLineUnknownSoDisconnectReleasesIt() {
        val driver = RecordingDriver().apply { failNext = "USB control transfer failed" }
        val response = run(SerialLineState(driver), """{"id":4,"op":"set","rts":true}""").single()
        assertFalse(response.getBoolean("ok"))
        assertEquals("driver-error", response.getString("code"))
        assertEquals("USB control transfer failed", response.getString("error"))
        // The failed line may be high, so disconnect releases it; DTR was never touched.
        assertEquals(listOf("rts=false"), driver.writes)
    }

    @Test
    fun rejectsMalformedRequestsWithoutTouchingTheLines() {
        val driver = RecordingDriver()
        val responses = run(
            SerialLineState(driver),
            "not json",
            """{"id":1,"op":"set","rts":"yes"}""",
            """{"id":2,"op":"set"}""",
            """{"id":3,"op":"pulse"}""",
        )
        assertEquals(
            listOf("invalid-request", "invalid-request", "invalid-request", "unsupported-op"),
            responses.map { it.getString("code") },
        )
        assertTrue(responses.none { it.getBoolean("ok") })
        assertTrue(driver.writes.isEmpty())
    }

    @Test(expected = IOException::class)
    fun oversizedRequestClosesTheConnection() {
        val state = SerialLineState(RecordingDriver())
        val input = ByteArrayInputStream(ByteArray(SerialLineControlProtocol.MAX_LINE_BYTES + 1) { 'x'.code.toByte() })
        SerialLineControlConnection(input, ByteArrayOutputStream(), state, "/dev/null").run()
    }
}
