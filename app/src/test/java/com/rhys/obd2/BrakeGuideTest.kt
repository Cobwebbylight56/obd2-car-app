package com.rhys.obd2

import com.rhys.obd2.obd.BrakeGuide
import org.junit.Assert.assertTrue
import org.junit.Test

class BrakeGuideTest {

    @Test
    fun `every guide says where it came from`() {
        BrakeGuide.ALL.forEach { assertTrue(it.car, it.source.contains("handbook")) }
    }

    @Test
    fun `every way of leaving the car unheld carries a caution`() {
        BrakeGuide.DACIA_JOGGER.sections
            .filter { it.title.contains("parked") || it.title.contains("towed") }
            .also { assertTrue(it.size == 2) }
            .forEach { assertTrue(it.title, it.caution && it.note != null) }
    }

    @Test
    fun `brake work gives no steps while there is no confirmed procedure`() {
        val work = BrakeGuide.DACIA_JOGGER.sections.single { it.title.contains("rear brakes") }
        assertTrue(work.steps.isEmpty() && work.caution)
    }
}
