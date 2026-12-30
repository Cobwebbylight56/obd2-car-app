package com.rhys.obd2

import com.rhys.obd2.obd.Readiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Older cars have several control units answering the same question. The engine light has to
 * come from all of them: keeping one reply let a healthy gearbox hide a lit engine light.
 */
class EngineLightTest {

    private val engineWithLight = intArrayOf(0x82, 0x0F, 0x03, 0x00)
    private val healthyGearbox = intArrayOf(0x00, 0x04, 0x00, 0x00)

    @Test
    fun `a healthy gearbox does not hide the engine light, whichever answers first`() {
        listOf(
            listOf(engineWithLight, healthyGearbox),
            listOf(healthyGearbox, engineWithLight),
        ).forEach { replies ->
            val r = Readiness.decode(Readiness.combine(replies)!!)!!
            assertTrue(r.milOn)
            assertEquals(2, r.dtcCount)
            assertTrue("the self-tests must be the engine's own", r.compressionIgnition)
        }
    }

    @Test
    fun `faults in two units are added up`() {
        val r = Readiness.combine(listOf(engineWithLight, intArrayOf(0x01, 0x04, 0x00, 0x00)))!!
        assertEquals(0x83, r[0])
    }

    @Test
    fun `no replies is not the same as no light`() {
        assertNull(Readiness.combine(emptyList()))
    }
}
