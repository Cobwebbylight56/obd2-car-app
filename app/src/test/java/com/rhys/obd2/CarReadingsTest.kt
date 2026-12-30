package com.rhys.obd2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rhys.obd2.data.CarReadings
import com.rhys.obd2.data.CurrentCar
import com.rhys.obd2.data.Garage
import com.rhys.obd2.data.TripLogger
import com.rhys.obd2.elm.ObdError
import com.rhys.obd2.elm.ObdResult
import com.rhys.obd2.obd.PidRegistry
import com.rhys.obd2.obd.VehicleInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the app makes of each answer, with no car, adapter or waiting involved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarReadingsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val garage = Garage(context)
    private val supported = MutableStateFlow<Set<Int>>(emptySet())
    private val car = CurrentCar(garage, isExpected = { true })
    private val readings = CarReadings(supported, garage, car, TripLogger(context))

    private fun answer(pid: Int, vararg bytes: Int) {
        val raw = "41%02X".format(pid) + bytes.joinToString("") { "%02X".format(it) }
        readings.accept(pid, ObdResult(raw, bytes))
    }
    private fun silence(pid: Int, error: ObdError = ObdError.NO_DATA) =
        readings.accept(pid, ObdResult("", error = error))
    private fun shown(pid: Int) = readings.liveData.value[pid]?.primary?.value
    private fun idling() { answer(0x0C, 0x0C, 0x80); answer(0x0D, 0x00) }

    @Test
    fun `padding is never shown as a reading, and is given up on`() {
        repeat(19) { answer(0x04, 0xFF) }
        assertNull(shown(0x04))
        assertTrue(readings.isUsable(0x04))
        answer(0x04, 0xFF)
        assertFalse(readings.isUsable(0x04))
    }

    @Test
    fun `full scale is believed once a reading has proved real, except for a temperature`() {
        answer(0x11, 0x80); answer(0x11, 0xFF)
        assertEquals(100.0, shown(0x11)!!, 0.01)
        answer(0x05, 130); answer(0x05, 0xFF)
        assertEquals(90.0, shown(0x05)!!, 0.01)
    }

    @Test
    fun `a reading that stops answering leaves the screen, and can come back`() {
        answer(0x05, 130)
        repeat(20) { silence(0x05) }
        assertNull(shown(0x05))
        assertFalse(readings.isUsable(0x05))
        readings.forgiveSilence()
        assertTrue(readings.isUsable(0x05))
    }

    @Test
    fun `a lost connection is not held against a reading`() {
        answer(0x05, 130)
        repeat(50) { silence(0x05, ObdError.NOT_CONNECTED) }
        assertNotNull(shown(0x05))
        assertTrue(readings.isUsable(0x05))
    }

    @Test
    fun `full load at idle is ruled out and worked out from airflow instead`() {
        idling()
        repeat(6) { answer(0x04, 0xFE) }
        assertNull(shown(0x04))
        assertNotNull(readings.loadUnusableReason.value)
        assertTrue(0x10 in readings.withLoadInputs(listOf(0x04)))
        answer(0x10, 0x03, 0xE8)
        assertNotNull(shown(PidRegistry.ESTIMATED_LOAD))
    }

    @Test
    fun `a load the engine could be producing is left alone`() {
        idling()
        repeat(20) { answer(0x04, 156) }
        assertEquals(61.2, shown(0x04)!!, 0.1)
        assertNull(readings.loadUnusableReason.value)
    }

    @Test
    fun `battery voltage is read whatever the adapter wraps it in`() {
        readings.acceptVoltage("ATRV\r12.6V\r")
        assertEquals(12.6, shown(PidRegistry.ADAPTER_VOLTAGE)!!, 0.001)
        readings.acceptVoltage("?")
        assertEquals(12.6, shown(PidRegistry.ADAPTER_VOLTAGE)!!, 0.001)
    }

    @Test
    fun `an odometer that goes backwards is written in the car's history`() {
        val mine = garage.identify(VehicleInfo(vin = "SALLNABE13A000001"), "00:11")
        car.become(mine)
        answer(0xA6, 0x00, 0x1E, 0x84, 0x80)
        readings.forget()
        answer(0xA6, 0x00, 0x0F, 0x42, 0x40)
        assertTrue(garage.events(mine.key).any { it.title == "Odometer went backwards" })
    }

    @Test
    fun `nothing about one car is left for the next`() {
        idling(); repeat(6) { answer(0x04, 0xFE) }; repeat(20) { silence(0x05) }
        readings.forget()
        assertTrue(readings.liveData.value.isEmpty())
        assertTrue(readings.findings.value.isEmpty())
        assertEquals(0, readings.checkedCount.value)
        assertNull(readings.loadUnusableReason.value)
        assertTrue(readings.isUsable(0x04) && readings.isUsable(0x05))
    }
}
