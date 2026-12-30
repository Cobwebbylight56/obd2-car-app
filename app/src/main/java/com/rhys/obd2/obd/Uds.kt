package com.rhys.obd2.obd

/**
 * Talking to control units other than the engine, on cars that use CAN.
 *
 * Standard OBD-II asks one shared question that only emissions-related units answer, which
 * is why the rest of this app cannot see an ABS or airbag fault. Every other unit has its
 * own address, and since roughly 2008 almost all of them speak ISO 14229 (UDS) there.
 *
 * Only the parts of UDS that are the same on every make are here: are you there, who are
 * you, what faults do you hold, clear them. The interesting extras (winding a parking brake
 * motor back, coding a key) use numbers each manufacturer chooses and does not publish, so
 * they are not here and must not be guessed at.
 */
object Uds {

    const val TESTER_PRESENT = "3E00"
    const val READ_DTCS = "19028D"
    const val READ_DTCS_KWP = "1800FF00"
    const val CLEAR_DTCS = "14FFFFFF"

    /** Identity records whose numbers ISO 14229 fixes for every make. */
    const val DID_SYSTEM_NAME = 0xF197
    const val DID_PART_NUMBER = 0xF187
    const val DID_SOFTWARE = 0xF195

    /**
     * Which fault status bits count as a fault worth showing.
     *
     * Failed now, pending, confirmed, or lighting a warning lamp. Units also list every
     * check that has merely *not run yet*, and showing those would report dozens of faults
     * on a healthy car.
     */
    const val DTC_MASK = 0x8D

    /** One unit's complete reply, with the CAN identifier it came from. */
    data class Message(val from: Int, val data: IntArray) {
        val isNegative: Boolean get() = data.firstOrNull() == 0x7F
        val negativeCode: Int? get() = if (isNegative) data.getOrNull(2) else null

        /** True for an answer, good or bad, to the given service. Anything else is chatter. */
        fun answers(service: Int): Boolean =
            data.firstOrNull() == service + 0x40 ||
                (isNegative && data.getOrNull(1) == service)

        fun accepts(service: Int): Boolean = data.firstOrNull() == service + 0x40

        override fun equals(other: Any?) =
            other is Message && from == other.from && data.contentEquals(other.data)
        override fun hashCode() = from * 31 + data.contentHashCode()
    }

    /**
     * Rebuilds complete messages from what the adapter prints with headers on.
     *
     * Each line is an identifier, a length or sequence byte, then up to seven bytes of data.
     * Long replies are split over several lines and lines from different units can be
     * interleaved, so they are gathered by sender. A message with a missing part is dropped:
     * half a fault list read as a whole one is worse than none.
     *
     * @param idDigits 3 for 11-bit identifiers, 8 for 29-bit.
     */
    fun reassemble(raw: String, idDigits: Int): List<Message> {
        class Partial(val length: Int, val bytes: MutableList<Int>, var next: Int)

        val done = mutableListOf<Message>()
        val open = mutableMapOf<Int, Partial>()

        for (line in raw.split('\r', '\n')) {
            val hex = line.filterNot { it.isWhitespace() || it == '>' }.uppercase()
            if (hex.length < idDigits + 2 || hex.any { it !in '0'..'9' && it !in 'A'..'F' }) continue
            val body = hex.drop(idDigits)
            if (body.length % 2 != 0) continue
            val from = hex.take(idDigits).toLong(16).toInt()
            val frame = body.chunked(2).map { it.toInt(16) }

            when (frame[0] shr 4) {
                0 -> {
                    val length = frame[0] and 0x0F
                    if (length in 1..7 && frame.size > length) {
                        done += Message(from, frame.subList(1, 1 + length).toIntArray())
                    }
                }
                1 -> if (frame.size >= 3) {
                    val length = ((frame[0] and 0x0F) shl 8) or frame[1]
                    open[from] = Partial(length, frame.drop(2).toMutableList(), next = 1)
                }
                2 -> {
                    val partial = open[from] ?: continue
                    if (frame[0] and 0x0F != partial.next) {
                        open.remove(from)
                        continue
                    }
                    partial.bytes += frame.drop(1)
                    partial.next = (partial.next + 1) and 0x0F
                    if (partial.bytes.size >= partial.length) {
                        done += Message(from, partial.bytes.take(partial.length).toIntArray())
                        open.remove(from)
                    }
                }
            }
        }
        return done
    }

    /** The real answer to [service], skipping "still working on it" (negative code 78). */
    fun answerTo(service: Int, messages: List<Message>): Message? =
        messages.lastOrNull { it.answers(service) && it.negativeCode != 0x78 }

    /**
     * Faults from a service 19 02 reply: a mask byte, then four bytes per fault.
     *
     * The third byte says *how* it failed (short to ground, no signal), so it is kept as a
     * suffix. It is what turns "wheel speed sensor" into something you can go and look at.
     */
    fun decodeDtcs(data: IntArray): List<ModuleDtc> {
        if (data.size < 3 || data[0] != 0x59) return emptyList()
        return data.drop(3).chunked(4).filter { it.size == 4 }.mapNotNull { (a, b, type, status) ->
            if (status and DTC_MASK == 0) return@mapNotNull null
            val code = Dtc.decodePair(a, b) ?: return@mapNotNull null
            ModuleDtc(
                code = if (type == 0) code else "%s-%02X".format(code, type),
                failingNow = status and 0x01 != 0,
                warningLamp = status and 0x80 != 0,
            )
        }.distinctBy { it.code }
    }

    /**
     * Faults from the older service 18 reply: a count, then three bytes per fault.
     *
     * The status byte is laid out differently on this service and between makes, so it is
     * not interpreted. The fault is stored; nothing more is claimed.
     */
    fun decodeDtcsKwp(data: IntArray): List<ModuleDtc> {
        if (data.size < 2 || data[0] != 0x58) return emptyList()
        return data.drop(2).chunked(3).filter { it.size == 3 }.mapNotNull { (a, b, _) ->
            Dtc.decodePair(a, b)?.let { ModuleDtc(it, failingNow = null, warningLamp = false) }
        }.distinctBy { it.code }
    }

    /** Printable text from an identity record, or null when it is binary or blank. */
    fun decodeText(data: IntArray, did: Int): String? {
        if (data.size < 4 || data[0] != 0x62) return null
        if ((data[1] shl 8 or data[2]) != did) return null
        val bytes = data.drop(3).dropLastWhile { it == 0 || it == 0xFF || it == 0x20 }
        if (bytes.isEmpty() || bytes.any { it !in 0x20..0x7E }) return null
        return String(CharArray(bytes.size) { bytes[it].toChar() }).trim().ifBlank { null }
    }
}

/** A fault held by a control unit other than the engine's. */
data class ModuleDtc(
    val code: String,
    /** Null when the unit doesn't say in a way that means the same on every make. */
    val failingNow: Boolean?,
    val warningLamp: Boolean,
) {
    val description: String
        get() = DtcDatabase.lookup(code.take(5))?.description
            ?: DtcDatabase.structuralDescription(code.take(5))
}

/** Where a control unit listens and where it answers. */
data class ModuleAddress(val request: Int, val response: Int, val extended: Boolean) {
    val label: String get() = if (extended) "%02X".format((request shr 8) and 0xFF) else "%03X".format(request)
}

/** One control unit, as far as it was willing to describe itself. */
data class CarModule(
    val address: ModuleAddress,
    val systemName: String? = null,
    val partNumber: String? = null,
    val software: String? = null,
    val faults: List<ModuleDtc> = emptyList(),
    /** False when the unit is there but would not list its faults. */
    val faultsRead: Boolean = false,
    /**
     * Cleared, and not driven since. An empty list then proves nothing: many checks, wheel
     * speed for one, only run once the car moves.
     */
    val awaitingRetest: Boolean = false,
) {
    /**
     * What to call it.
     *
     * Its own name for itself, or its address. Only the engine and gearbox have an address
     * the standard fixes; for the rest, which unit sits where is the manufacturer's choice,
     * and a guessed "ABS" on what is really the radio would send somebody to the wrong part.
     */
    val title: String
        get() = systemName ?: when {
            !address.extended && address.request == 0x7E0 -> "Engine"
            !address.extended && address.request == 0x7E1 -> "Gearbox"
            address.extended && (address.request shr 8) and 0xFF == 0x10 -> "Engine"
            else -> "Control unit ${address.label}"
        }
}

/** The requests to try when looking for control units, and how the adapter must be set up. */
object ModuleSearch {

    /**
     * 11-bit requests worth trying: the 0x700 block, which is where diagnostics live.
     *
     * Skips 7DF and 700, which address several units at once, and 7E8-7EF, which are the
     * engine units' *replies*: transmitting on another unit's identifier can collide with it.
     */
    val ELEVEN_BIT: List<Int> = (0x701..0x7F7).filter { it != 0x7DF && it !in 0x7E8..0x7EF }

    /** 29-bit requests: 18DAxxF1, where xx is the unit and F1 is the tester. */
    val TWENTY_NINE_BIT: List<Int> = (0x00..0xFF).filter { it != 0xF1 }.map { 0x18DA00F1 or (it shl 8) }

    /** The reply identifier a 29-bit request must come back on. The standard swaps the ends. */
    fun extendedResponse(request: Int): Int = 0x18DAF100 or ((request shr 8) and 0xFF)
}
