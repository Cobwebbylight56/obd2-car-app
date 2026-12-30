package com.rhys.obd2

import com.rhys.obd2.transport.ObdConnectionException
import com.rhys.obd2.transport.ObdTransport
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/** A car that can be made to misbehave. Shared by every connection opened to it. */
class FakeCar(
    /** Replies by request, one entry per control unit that answers. */
    val replies: MutableMap<String, List<String>> = Collections.synchronizedMap(
        mutableMapOf(
            "0100" to listOf("410018180001"), // 04, 05, 0C, 0D, and another block to come
            "0120" to listOf("412000000000"),
            "010C" to listOf("410C0C80"), // 800 rpm
            "010D" to listOf("410D00"),
            "0105" to listOf("41057C"), // 84 C
            "0101" to listOf("410100000000"),
            "0902" to listOf("490201" + "WVWZZZ1KZAW123456".map { "%02X".format(it.code) }.joinToString("")),
        ),
    ),
) {
    @Volatile var volts = "14.1V"
    /** Ignition off or asleep: the adapter is fine and the car says nothing. */
    @Volatile var asleep = false
    /** Out of range: opening a connection fails. */
    @Volatile var outOfRange = false
    @Volatile var can = false
    /** Replies held back this long, for the ones in [slow]. */
    val slow: MutableMap<String, Long> = Collections.synchronizedMap(mutableMapOf())
    /** Control units by the address they listen on: reply address, then answers. */
    val modules: MutableMap<Int, Pair<Int, Map<String, String>>> = Collections.synchronizedMap(mutableMapOf())

    /** Addresses several units answer at once, by who else replies. */
    val groups: MutableMap<Int, List<Int>> = Collections.synchronizedMap(mutableMapOf())
    /** Called as each command arrives, to pull the plug at exactly the wrong moment. */
    @Volatile var onCommand: (String) -> Unit = {}

    val sent: MutableList<String> = CopyOnWriteArrayList()
    val adapters: MutableList<FakeAdapter> = CopyOnWriteArrayList()
    val current: FakeAdapter get() = adapters.last()

    fun open(): ObdTransport = FakeAdapter(this).also { adapters += it }
}

class FakeAdapter(private val car: FakeCar) : ObdTransport {
    override val name = "Fake"
    @Volatile private var up = false
    override val isConnected get() = up
    private val flow = MutableSharedFlow<String>(extraBufferCapacity = 256)
    override val incoming: SharedFlow<String> = flow
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var header: Int? = null
    private var headersOn = false

    override suspend fun connect() {
        if (car.outOfRange) throw ObdConnectionException("out of range")
        up = true
    }

    fun drop() { up = false }

    override suspend fun write(data: String) {
        if (!up) throw ObdConnectionException("gone")
        val command = data.trim().uppercase()
        car.sent += command
        val body = answer(command)
        car.onCommand(command)
        val wait = car.slow[command] ?: 1L
        scope.launch {
            delay(wait)
            if (up) flow.emit("$body\r\r>")
        }
    }

    private fun answer(command: String): String = when {
        command == "ATZ" -> { header = null; headersOn = false; "ELM327 v1.5" }
        command == "ATI" -> "ELM327 v1.5"
        command == "ATRV" -> car.volts
        command == "ATDP" -> if (car.can) "ISO 15765-4 (CAN 11/500)" else "ISO 9141-2"
        command == "ATDPN" -> if (car.can) "A6" else "3"
        command.startsWith("ATSH") -> { header = command.drop(4).toInt(16); "OK" }
        command.startsWith("ATH") -> { headersOn = command.endsWith("1"); "OK" }
        command.startsWith("AT") -> "OK"
        car.asleep -> "NO DATA"
        header != null -> module(command)
        else -> {
            val key = if (car.can && command.length == 5) command.dropLast(1) else command
            car.replies[key]?.joinToString("\r") ?: "NO DATA"
        }
    }

    private fun module(command: String): String {
        car.groups[header!!]?.let { all -> return all.joinToString("\r") { "%03X027E00".format(it) } }
        val (replyFrom, answers) = car.modules[header!!] ?: return "NO DATA"
        val reply = answers[command] ?: return "%03X037F%s31".format(replyFrom, command.take(2))
        return "%03X%02X%s".format(replyFrom, reply.length / 2, reply)
    }

    override fun close() { up = false; scope.cancel() }
}
