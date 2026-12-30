package com.rhys.obd2.data

import com.rhys.obd2.elm.Elm327
import com.rhys.obd2.transport.ObdTransport
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one adapter, and whose turn it is to use it.
 *
 * It answers one question at a time. Everything that talks to the car goes through [turn],
 * so two parts of the app can never have their questions and answers mixed up.
 */
class AdapterAccess {

    @Volatile
    var transport: ObdTransport? = null
        private set

    /** The driver, or null when nothing is connected. */
    @Volatile
    var elm: Elm327? = null
        private set

    val isConnected: Boolean get() = transport?.isConnected == true

    /**
     * Guards the adapter against interleaved use. The polling loop takes this for each
     * request, so a one-off action like reading codes simply waits its turn rather than
     * corrupting the stream.
     */
    private val lock = Mutex()

    /** Waits for the adapter to be free, then runs [block] with sole use of it. */
    suspend fun <T> turn(block: suspend () -> T): T = lock.withLock { block() }

    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    /**
     * Non-zero while a one-off read (fault codes, freeze frame, service 06) is running.
     *
     * Without this, a foreground read merely competes with the dashboard's polling loop
     * for the adapter and ends up interleaved one-for-one with it. The mutex keeps that
     * correct but not fast: a freeze frame is twenty requests, so interleaving doubles it
     * to forty round trips, and on a BLE adapter managing five a second that is the
     * difference between four seconds and eight. Pausing the loop for the duration costs
     * a moment of stale gauges and halves the wait.
     *
     * Counted rather than boolean because these operations nest — clearing codes re-reads
     * them afterwards — and a plain flag would be cleared by the inner call while the
     * outer one was still going.
     */
    private val exclusiveDepth = AtomicInteger(0)

    /** True while something in the foreground wants the adapter, so polling should step aside. */
    val isWanted: Boolean get() = exclusiveDepth.get() > 0

    /**
     * Runs [block] with the polling loop held off, publishing [label] as the busy state.
     */
    suspend fun <T> exclusive(label: String, block: suspend () -> T): T {
        exclusiveDepth.incrementAndGet()
        _busy.value = label
        try {
            return block()
        } finally {
            if (exclusiveDepth.decrementAndGet() == 0) _busy.value = null
        }
    }

    /** Only once it is set up, so nothing else can use it half configured. */
    fun publish(transport: ObdTransport, elm: Elm327) {
        this.transport = transport
        this.elm = elm
    }

    /** Lets go of the adapter and nothing else. */
    fun close() {
        elm?.stop()
        elm = null
        transport?.close()
        transport = null
    }
}
