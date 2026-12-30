package com.rhys.obd2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.rhys.obd2.data.ConnectionState
import com.rhys.obd2.data.EventType
import com.rhys.obd2.data.LinkState
import com.rhys.obd2.data.ObdRepository
import com.rhys.obd2.data.Settings
import com.rhys.obd2.elm.Elm327
import com.rhys.obd2.elm.ObdTimeoutException
import com.rhys.obd2.obd.PidRegistry
import com.rhys.obd2.transport.AdapterDevice
import com.rhys.obd2.transport.AdapterKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real connection code, against an adapter and a car that misbehave on request.
 *
 * Everything here has gone wrong on an actual car, or was described as working when nothing
 * had ever run it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val car = FakeCar()
    private var plugged = car
    private val repo = ObdRepository(
        context, Settings(context),
        ObdRepository.LinkTiming(
            stallMs = 500, checkEveryMs = 40, firstRetryMs = 100, maxRetryMs = 200,
            giveUpAfterMs = 1_500, backgroundPauseMs = 20,
        ),
        openTransport = { _, _ -> plugged.open() },
    )
    private val adapter = AdapterDevice("OBDII", "00:11", AdapterKind.CLASSIC_BLUETOOTH)

    @After fun close() = repo.disconnect()

    private suspend fun eventually(what: String, ms: Long = 8_000, check: () -> Boolean) {
        withTimeoutOrNull(ms) { while (!check()) delay(10) } ?: throw AssertionError("never happened: $what")
    }

    private suspend fun connect() {
        repo.connect(adapter)
        repo.startPolling(listOf(0x0C, 0x0D, 0x05, 0x04))
        eventually("car identified") { repo.currentVehicle.value != null }
    }

    private fun history() = repo.garage.events(repo.currentVehicle.value!!.key)
    private fun reading(pid: Int) = repo.liveData.value[pid]?.primary?.value

    // ---- Warning lights ------------------------------------------------------------

    @Test
    fun `the engine light is seen even when the gearbox answers first`() = runBlocking {
        car.replies["0101"] = listOf("410100040000", "4101820F0300")
        connect()
        eventually("light seen") { repo.warnings.value?.milOn == true }
        assertEquals(2, repo.warnings.value!!.storedCount)
        eventually("light filed") { history().any { it.type == EventType.WARNING } }
    }

    @Test
    fun `every unit's readings count as supported, not only one unit's`() = runBlocking {
        car.replies["0100"] = listOf("410000180000", "410018180000")
        connect()
        assertTrue(0x04 in repo.supportedPids.value)
        assertTrue(0x0C in repo.supportedPids.value)
    }

    // ---- Staying connected ---------------------------------------------------------

    @Test
    fun `a dropped connection is reopened and readings carry on`() = runBlocking {
        connect()
        eventually("first reading") { reading(0x0C) == 800.0 }
        val key = repo.currentVehicle.value!!.key
        car.replies["010C"] = listOf("410C1900")
        car.current.drop()
        eventually("reopened") { car.adapters.size >= 2 && repo.link.value is LinkState.Live }
        eventually("new readings") { reading(0x0C) == 1600.0 }
        assertTrue(repo.connectionState.value is ConnectionState.Connected)
        assertEquals("still the same car", key, repo.currentVehicle.value!!.key)
        eventually("filed") { history().any { it.title == "Connection restored" } }
    }

    @Test
    fun `a car that goes quiet and comes back is picked up without reopening`() = runBlocking {
        connect()
        eventually("first reading") { reading(0x0C) != null }
        car.asleep = true
        eventually("noticed") { repo.link.value !is LinkState.Live }
        car.asleep = false
        eventually("back") { repo.link.value is LinkState.Live && reading(0x0C) == 800.0 }
    }

    @Test
    fun `walking away and coming back later works, and so does the button`() = runBlocking {
        connect()
        car.outOfRange = true
        car.current.drop()
        eventually("looks again by itself") { repo.link.value is LinkState.Waiting }
        eventually("stops eventually") { repo.link.value is LinkState.Lost }
        assertTrue("the dashboard stays put", repo.connectionState.value is ConnectionState.Connected)
        car.outOfRange = false
        repo.reconnect()
        eventually("reconnected") { repo.link.value is LinkState.Live && repo.isConnected }
        val before = car.sent.size
        eventually("polling again") { car.sent.drop(before).contains("010C") }
    }

    @Test
    fun `monitoring carries on when no gauges are on screen`() = runBlocking {
        connect()
        repo.watchInBackground()
        delay(100)
        val before = car.sent.size
        eventually("still reading") { car.sent.drop(before).count { it == "010C" } >= 3 }
        assertTrue(repo.link.value is LinkState.Live)
    }

    @Test
    fun `a protocol found by hand is the one put back`() = runBlocking {
        val elm = Elm327(car.open().also { it.connect() }, CoroutineScope(Dispatchers.Default))
        elm.start()
        car.asleep = true
        // Answers only once protocol 3 has been selected by the walk.
        val waker = Thread {
            while ("ATTP3" !in car.sent) Thread.sleep(1)
            car.asleep = false
        }.apply { isDaemon = true; start() }
        assertTrue(elm.initialise().success)
        waker.join()
        car.sent.clear()
        assertTrue(elm.reselectProtocol())
        assertEquals("ATSP3", car.sent.first())
    }

    @Test
    fun `a late reply is not taken as the answer to the next question`() = runBlocking {
        val elm = Elm327(car.open().also { it.connect() }, CoroutineScope(Dispatchers.Default))
        elm.start()
        car.slow["010C"] = 400
        val timedOut = runCatching { elm.command("010C", timeoutMs = 50) }.exceptionOrNull()
        assertTrue(timedOut is ObdTimeoutException)
        repeat(3) {
            assertTrue(elm.command("0105").contains("41057C"))
            assertTrue(elm.command("010D").contains("410D00"))
        }
    }

    // ---- Telling the truth ---------------------------------------------------------

    @Test
    fun `the last car's faults do not follow you to the next one`() = runBlocking {
        car.replies["03"] = listOf("43030100000000")
        connect()
        assertEquals(1, repo.refreshDtcs()!!.stored.size)
        plugged = FakeCar()
        repo.connect(adapter)
        assertNull(repo.dtcs.value)
        assertNull(repo.freezeFrame.value)
    }

    @Test
    fun `a failed read of the codes is not reported as no codes`() = runBlocking {
        car.replies["03"] = listOf("43030100000000")
        connect()
        repo.refreshDtcs()
        car.replies["03"] = listOf("BUS ERROR")
        assertNull(repo.refreshDtcs())
        assertTrue(repo.codeReadFailed.value)
        assertEquals("what was known is kept", 1, repo.dtcs.value!!.stored.size)
    }

    @Test
    fun `a sleeping car is not given a clean bill of health`() = runBlocking {
        connect()
        car.asleep = true
        assertNull(repo.refreshDtcs())
        assertTrue(repo.codeReadFailed.value)
        assertNull(repo.dtcs.value)
        val cleared = repo.clearDtcs()
        assertFalse(cleared.message, cleared.success)
        assertTrue(history().any { it.title == "Clear sent, result unknown" })
    }

    @Test
    fun `losing the link while reading codes is not reported as no codes`() = runBlocking {
        connect()
        car.slow["03"] = 2_000
        car.onCommand = { if (it == "03") car.current.drop() }
        assertNull(repo.refreshDtcs())
        assertNull(repo.dtcs.value)
    }

    @Test
    fun `an empty list the car stands by is reported as no codes`() = runBlocking {
        connect()
        assertEquals(0, repo.refreshDtcs()!!.total)
        assertFalse(repo.codeReadFailed.value)
    }

    @Test
    fun `turning the key off is not a dead alternator`() = runBlocking {
        connect()
        eventually("running") { reading(0x0C) == 800.0 }
        car.asleep = true
        car.volts = "12.5V"
        delay(2_500)
        assertTrue(repo.findings.value.toString(), repo.findings.value.isEmpty())
    }

    @Test
    fun `a temperature that turns to padding is not an overheating engine`() = runBlocking {
        connect()
        eventually("normal") { reading(0x05) == 84.0 }
        car.replies["0105"] = listOf("4105FF")
        val before = car.sent.size
        eventually("asked again") { car.sent.drop(before).count { it == "0105" } >= 4 }
        assertEquals(84.0, reading(0x05)!!, 0.0)
        assertTrue(repo.findings.value.isEmpty())
    }

    @Test
    fun `a unit with nothing to say does not switch the engine light on`() = runBlocking {
        car.replies["0101"] = listOf("4101FFFFFFFF", "410100070000")
        connect()
        eventually("checked") { repo.warnings.value != null }
        assertFalse(repo.warnings.value!!.milOn)
        assertEquals(0, repo.warnings.value!!.storedCount)
    }

    @Test
    fun `the engine's speed is shown, not the gearbox's zero`() = runBlocking {
        car.replies["010C"] = listOf("410C0000", "410C0C80")
        connect()
        eventually("engine speed") { reading(0x0C) == 800.0 }
    }

    @Test
    fun `a car that won't give its VIN after reconnecting is still the same car`() = runBlocking {
        connect()
        val key = repo.currentVehicle.value!!.key
        car.replies.remove("0902")
        car.current.drop()
        eventually("reopened") { car.adapters.size >= 2 && repo.link.value is LinkState.Live }
        delay(400)
        assertEquals(key, repo.currentVehicle.value!!.key)
        assertEquals(1, repo.garage.vehicles.value.size)
    }

    @Test
    fun `a different car on the same adapter is noticed`() = runBlocking {
        connect()
        val key = repo.currentVehicle.value!!.key
        car.replies["0902"] = listOf("490201" + "SALLNABB13A123456".map { "%02X".format(it.code) }.joinToString(""))
        car.current.drop()
        eventually("new car") { repo.currentVehicle.value?.key?.let { it != key } == true }
    }

    @Test
    fun `giving up while connecting lets go of the adapter`() = runBlocking {
        car.slow["0100"] = 1_500
        val attempt = CoroutineScope(Dispatchers.Default).launch { repo.connect(adapter) }
        eventually("setting up") { "0100" in car.sent }
        attempt.cancel()
        repo.disconnect()
        attempt.join()
        delay(200)
        assertFalse(car.current.isConnected)
        assertFalse(repo.isConnected)
        assertEquals(ConnectionState.Disconnected, repo.connectionState.value)
    }

    @Test
    fun `padding is never shown or judged as a reading`() = runBlocking {
        // 5C, oil temperature, answering FF: 215 degrees if you believe it.
        car.replies["0100"] = listOf("410018180001")
        car.replies["0120"] = listOf("412000000001")
        car.replies["0140"] = listOf("414000000010")
        car.replies["015C"] = listOf("415CFF")
        connect()
        eventually("oil asked for") { car.sent.count { it == "015C" } > 5 }
        assertNull(reading(0x5C))
        assertTrue(repo.findings.value.isEmpty())
    }

    @Test
    fun `a dead alternator is noticed from the adapter's own meter`() = runBlocking {
        car.volts = "12.1V"
        connect()
        eventually("flagged") { repo.findings.value.any { it.pid == PidRegistry.ADAPTER_VOLTAGE } }
        eventually("filed") { history().any { it.type == EventType.ABNORMAL } }
    }

    @Test
    fun `load is worked out from airflow on a car that has no load reading`() = runBlocking {
        car.replies["0100"] = listOf("410008190000") // 05, 0C, 0D, 10
        car.replies["0110"] = listOf("411002E4") // 7.4 g/s
        connect()
        repo.watchInBackground()
        repo.startPolling(listOf(0x0C, 0x0D, 0x05, 0x04))
        eventually("estimate") { repo.loadEstimate.value != null }
        assertEquals("airflow and engine speed", repo.loadEstimate.value!!.basis)
    }

    // ---- Service jobs ---------------------------------------------------------------

    private fun canCar() {
        car.can = true
        car.modules[0x760] = 0x768 to mapOf(
            "3E00" to "7E00", "22F197" to "62F197414253", "19028D" to "5902FF40351189", "14FFFFFF" to "54",
        )
    }

    @Test
    fun `other control units are never spoken to with the engine running`() = runBlocking {
        canCar()
        connect()
        repo.service.startScan()
        eventually("refused") { repo.service.scan.value.problem != null }
        assertTrue(repo.service.scan.value.problem!!.contains("engine off"))
        assertFalse(car.sent.any { it.startsWith("ATSH") })
    }

    @Test
    fun `one unit reporting nothing does not prove the engine is off`() = runBlocking {
        canCar()
        car.replies["010C"] = listOf("410C0000", "410C0C80")
        connect()
        repo.service.startScan()
        eventually("refused") { repo.service.scan.value.problem?.contains("engine off") == true }
        assertFalse(car.sent.any { it.startsWith("ATSH") })
    }

    @Test
    fun `not knowing the speed is not the same as being parked`() = runBlocking {
        canCar()
        car.replies["010C"] = listOf("410C0000")
        car.replies.remove("010D")
        connect()
        repo.service.startScan()
        eventually("refused") { repo.service.scan.value.problem != null }
        assertFalse(car.sent.any { it.startsWith("ATSH") })
    }

    @Test
    fun `a parked car is scanned, and the gauges work afterwards`() = runBlocking {
        canCar()
        car.replies["010C"] = listOf("410C0000")
        connect()
        repo.service.startScan()
        eventually("finished", 20_000) { repo.service.scan.value.finishedAt != null }
        val abs = repo.service.scan.value.modules.single()
        assertEquals("ABS", abs.title)
        assertEquals("C0035-11", abs.faults.single().code)

        // The scan changes who requests go to. Left like that, every gauge would go dead.
        car.replies["010C"] = listOf("410C0C80")
        eventually("gauges back") { reading(0x0C) == 800.0 }
        assertTrue(repo.link.value is LinkState.Live)
        assertNotNull(history().firstOrNull { it.title.startsWith("Full scan: 1 fault") })
        Unit
    }

    @Test
    fun `clearing a unit that keeps its fault says so`() = runBlocking {
        canCar()
        car.replies["010C"] = listOf("410C0000")
        connect()
        repo.service.startScan()
        eventually("finished", 20_000) { repo.service.scan.value.finishedAt != null }
        repo.service.clear(repo.service.scan.value.modules.single())
        eventually("reported") { repo.service.scan.value.problem?.contains("came straight back") == true }
        assertEquals("sent once only", 1, car.sent.count { it == "14FFFFFF" })
    }

    private suspend fun scanned() {
        canCar()
        car.replies["010C"] = listOf("410C0000")
        connect()
        repo.service.startScan()
        eventually("finished", 20_000) { repo.service.scan.value.finishedAt != null }
    }

    @Test
    fun `an address several units share is never listed, so it can't be cleared`() = runBlocking {
        car.groups[0x710] = listOf(0x77A, 0x77B, 0x77C)
        scanned()
        assertEquals(listOf(0x760), repo.service.scan.value.modules.map { it.address.request })
    }

    @Test
    fun `stopping a scan half way leaves the gauges working`() = runBlocking {
        canCar()
        car.replies["010C"] = listOf("410C0000")
        connect()
        repo.service.startScan()
        eventually("under way", 10_000) { car.sent.any { it == "ATSH720" } }
        repo.service.cancel()
        assertFalse(repo.service.scan.value.running)
        car.replies["010C"] = listOf("410C0C80")
        eventually("gauges back") { reading(0x0C) == 800.0 }
    }

    @Test
    fun `starting the engine stops the scan`() = runBlocking {
        canCar()
        car.volts = "12.4V"
        car.replies["010C"] = listOf("410C0000")
        connect()
        repo.service.startScan()
        eventually("under way", 10_000) { car.sent.any { it == "ATSH720" } }
        car.volts = "14.2V"
        eventually("stopped") { repo.service.scan.value.problem?.contains("started") == true }
        assertNull(repo.service.scan.value.finishedAt)
    }

    @Test
    fun `losing the connection mid clear says the result is unknown`() = runBlocking {
        scanned()
        car.onCommand = { if (it == "14FFFFFF") { car.onCommand = {}; car.current.drop() } }
        repo.service.clear(repo.service.scan.value.modules.single())
        eventually("told", 20_000) { repo.service.scan.value.problem?.contains("may or may not") == true }
        assertEquals("never sent again", 1, car.sent.count { it == "14FFFFFF" })
        eventually("filed") { history().any { it.title.contains("result unknown") } }
    }

    @Test
    fun `a cleared unit is not called fault free until it has been driven`() = runBlocking {
        scanned()
        val (reply, answers) = car.modules.getValue(0x760)
        car.onCommand = { if (it == "14FFFFFF") car.modules[0x760] = reply to (answers + ("19028D" to "5902FF")) }
        repo.service.clear(repo.service.scan.value.modules.single())
        eventually("cleared") { repo.service.scan.value.modules.single().awaitingRetest }
        assertNull(repo.service.scan.value.problem)
    }

    @Test
    fun `a different unit at the same address is not cleared`() = runBlocking {
        scanned()
        val (reply, answers) = car.modules.getValue(0x760)
        car.modules[0x760] = reply to (answers + ("22F187" to "62F187414243"))
        repo.service.clear(repo.service.scan.value.modules.single())
        eventually("refused") { repo.service.scan.value.problem?.contains("nothing was cleared") == true }
        assertFalse("14FFFFFF" in car.sent)
    }

    @Test
    fun `older wiring is told plainly that a full scan can't be done`() = runBlocking {
        car.replies["010C"] = listOf("410C0000")
        connect()
        repo.service.startScan()
        eventually("explained") { repo.service.scan.value.problem?.contains("older") == true }
    }
}
