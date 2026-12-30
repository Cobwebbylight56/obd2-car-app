package com.rhys.obd2

import com.rhys.obd2.data.BatteryTest
import com.rhys.obd2.data.BatteryTest.Stage
import com.rhys.obd2.data.BatteryTest.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryTestTest {

    private var now = 0L

    private fun BatteryTest.hold(volts: Double, ms: Long, every: Long = 250) {
        val end = now + ms
        while (now <= end) { onVoltage(volts, now); now += every }
    }

    private fun BatteryTest.verdict(name: String) = findings.single { it.name == name }.verdict

    @Test
    fun `a healthy car passes all three`() {
        val t = BatteryTest(0)
        t.hold(12.7, 6_000)
        assertEquals(Stage.START_ENGINE, t.stage)
        t.hold(10.4, 1_000)
        t.hold(14.2, 11_000)
        assertEquals(Stage.DONE, t.stage)
        assertEquals(listOf(Verdict.GOOD, Verdict.GOOD, Verdict.GOOD), t.findings.map { it.verdict })
        assertEquals(10.4, t.lowestWhileStarting!!, 0.001)
    }

    @Test
    fun `a weak battery is caught by the dip, not only at rest`() {
        val t = BatteryTest(0)
        t.hold(12.5, 6_000); t.hold(7.9, 1_000); t.hold(14.1, 11_000)
        assertEquals(Verdict.GOOD, t.verdict("Resting"))
        assertEquals(Verdict.POOR, t.verdict("Starting"))
    }

    @Test
    fun `cranking with no charge afterwards asks rather than blames the alternator`() {
        val t = BatteryTest(0)
        t.hold(12.4, 6_000); t.hold(9.9, 1_000)
        t.hold(12.2, BatteryTest.START_TIMEOUT_MS + 1_000)
        // It dipped and never rose. Only the driver knows whether the engine caught.
        assertEquals(Stage.DID_IT_START, t.stage)
        assertTrue(t.findings.none { it.name == "Charging" })
    }

    @Test
    fun `glow plugs are not mistaken for the starter`() {
        val t = BatteryTest(0)
        t.hold(12.6, 6_000); t.hold(11.7, 5_000); t.hold(14.0, 11_000)
        assertNull(t.lowestWhileStarting)
    }

    @Test
    fun `nobody turning the key is not a fault`() {
        val t = BatteryTest(0)
        t.hold(12.6, 6_000); t.hold(12.6, BatteryTest.START_TIMEOUT_MS + 1_000)
        assertEquals(Stage.TIMED_OUT, t.stage)
        assertTrue(t.findings.none { it.name == "Charging" })
    }

    @Test
    fun `starting with the engine running is noticed`() {
        val t = BatteryTest(0)
        t.hold(14.1, 6_000)
        assertEquals(Stage.ENGINE_ALREADY_RUNNING, t.stage)
        assertTrue(t.findings.isEmpty())
    }

    @Test
    fun `a dip too quick for the adapter to see is left out, not called good`() {
        val t = BatteryTest(0)
        t.hold(12.6, 6_000); t.hold(14.0, 11_000)
        assertEquals(Stage.DONE, t.stage)
        assertTrue(t.findings.none { it.name == "Starting" })
    }

    @Test
    fun `overcharging is not called good`() {
        val t = BatteryTest(0)
        t.hold(12.6, 6_000); t.hold(10.2, 500); t.hold(15.6, 11_000)
        assertEquals(Verdict.POOR, t.verdict("Charging"))
    }

    @Test
    fun `the adapter's reply is read whatever a clone wraps round it`() {
        assertEquals(12.6, BatteryTest.parseVolts("ATRV\r12.6V\r\r>")!!, 0.001)
        assertNull(BatteryTest.parseVolts("0.0V"))
        assertNull(BatteryTest.parseVolts("?"))
    }
}
