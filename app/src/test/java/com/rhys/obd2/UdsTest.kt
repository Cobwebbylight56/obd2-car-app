package com.rhys.obd2

import com.rhys.obd2.obd.CarModule
import com.rhys.obd2.obd.ModuleAddress
import com.rhys.obd2.obd.ModuleSearch
import com.rhys.obd2.obd.Uds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UdsTest {

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16) }.toIntArray()

    @Test
    fun `a short reply is read with its sender`() {
        val m = Uds.reassemble("768027E00AAAAAAAAAA\r\r", 3).single()
        assertEquals(0x768, m.from)
        assertTrue(m.accepts(0x3E))
    }

    @Test
    fun `spaces and the adapter's chatter are ignored`() {
        val m = Uds.reassemble("SEARCHING...\r768 02 7E 00 00 00 00 00 00\r>", 3).single()
        assertTrue(m.accepts(0x3E))
    }

    @Test
    fun `two long replies arriving mixed together are kept apart`() {
        val raw = listOf(
            "768100B5902FF400011", // eleven bytes from 768
            "76A100B5902FF500022",
            "7682109C1230109AAAA",
            "76A2109D1340209AAAA",
        ).joinToString("\r")
        val got = Uds.reassemble(raw, 3).associateBy { it.from }
        assertEquals(11, got.getValue(0x768).data.size)
        assertEquals(0x40, got.getValue(0x768).data[3])
        assertEquals(0x50, got.getValue(0x76A).data[3])
    }

    @Test
    fun `a reply with a missing part is dropped rather than half read`() {
        val raw = "76810145902FF400011\r7682209C1230109AAAA"
        assertTrue(Uds.reassemble(raw, 3).isEmpty())
    }

    @Test
    fun `29-bit senders are read too`() {
        val m = Uds.reassemble("18DAF128037F3E11", 8).single()
        assertEquals(0x18DAF128, m.from)
        assertEquals(0x11, m.negativeCode)
        assertTrue("a refusal still proves something is there", m.answers(0x3E))
    }

    @Test
    fun `ordinary bus traffic is not mistaken for an answer`() {
        val m = Uds.reassemble("7010211220000000000", 3).single()
        assertFalse(m.answers(0x3E))
    }

    @Test
    fun `still working on it is skipped in favour of the real answer`() {
        val messages = Uds.reassemble("768037F1978\r768035902FF", 3)
        assertEquals(0x59, Uds.answerTo(0x19, messages)!!.data[0])
        assertNull(Uds.answerTo(0x19, messages.take(1)))
    }

    @Test
    fun `faults carry how they failed and whether they are failing now`() {
        // C0035 (wheel speed sensor), type 11, failing now and lighting a lamp.
        val dtc = Uds.decodeDtcs(bytes("5902FF" + "40351189")).single()
        assertEquals("C0035-11", dtc.code)
        assertEquals(true, dtc.failingNow)
        assertTrue(dtc.warningLamp)
    }

    @Test
    fun `checks that simply have not run yet are not faults`() {
        // 0x50 = not completed since clear, not completed this cycle.
        assertTrue(Uds.decodeDtcs(bytes("5902FF" + "40351150" + "D1000050")).isEmpty())
    }

    @Test
    fun `a stored fault that is not present now says so`() {
        assertEquals(false, Uds.decodeDtcs(bytes("5902FF" + "40350008")).single().failingNow)
    }

    @Test
    fun `the older service claims nothing about whether it is failing now`() {
        val dtc = Uds.decodeDtcsKwp(bytes("5801" + "403562")).single()
        assertEquals("C0035", dtc.code)
        assertNull(dtc.failingNow)
    }

    @Test
    fun `a name is read as text and binary is refused`() {
        assertEquals("ABS", Uds.decodeText(bytes("62F197" + "41425320" + "0000"), 0xF197))
        assertNull(Uds.decodeText(bytes("62F197" + "0102"), 0xF197))
        assertNull("an answer to a different question", Uds.decodeText(bytes("62F187" + "414253"), 0xF197))
    }

    @Test
    fun `an unnamed unit is not given a guessed name`() {
        val m = CarModule(ModuleAddress(0x760, 0x768, extended = false))
        assertEquals("Control unit 760", m.title)
    }

    @Test
    fun `the search never transmits as another unit or to everyone at once`() {
        assertFalse(0x7DF in ModuleSearch.ELEVEN_BIT)
        assertFalse(0x700 in ModuleSearch.ELEVEN_BIT)
        assertTrue(ModuleSearch.ELEVEN_BIT.none { it in 0x7E8..0x7EF })
        assertTrue(0x7E0 in ModuleSearch.ELEVEN_BIT)
        assertEquals(0x18DAF128, ModuleSearch.extendedResponse(0x18DA28F1))
    }
}
