package com.rhys.obd2.data

import com.rhys.obd2.obd.Dtc
import com.rhys.obd2.obd.Pid
import com.rhys.obd2.obd.Reading
import com.rhys.obd2.transport.AdapterKind

// What the screens are shown. Plain values, with nothing here that talks to a car.

/**
 * Whether readings are actually arriving, tracked separately from the connection.
 *
 * An open socket is not the same as a working link, and conflating them is what let the
 * dashboard sit frozen: Bluetooth holds a connection to an adapter that has stopped
 * answering, so every read times out while the connection still reports itself as up.
 */
sealed interface LinkState {
    data object Idle : LinkState

    /** Data is arriving. */
    data object Live : LinkState

    /** Nothing has come back for a while. Not yet given up on. */
    data class Stalled(val since: Long, val lastReadingAt: Long) : LinkState

    /** Actively trying to get it back. */
    data class Recovering(val attempt: Int, val step: String) : LinkState

    /** The car isn't there. The app will look again shortly without being asked. */
    data class Waiting(val nextTryAt: Long) : LinkState

    /** Recovery failed and the app has stopped trying by itself. */
    data class Lost(val reason: String, val at: Long = System.currentTimeMillis()) : LinkState
}

/**
 * The warning lights and fault counters the ECU is reporting, as a snapshot to compare.
 *
 * The engine management light is not something the app has to be asked to look for — it is
 * a bit in service 01 PID 01, alongside the number of stored faults, and reading it costs
 * one request. Polling it is the difference between noticing a light came on while the app
 * was running and only finding out when somebody presses "read codes".
 */
data class WarningState(
    val milOn: Boolean,
    val storedCount: Int,
    val at: Long = System.currentTimeMillis(),
)

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Connecting(val step: String) : ConnectionState
    data class Connected(
        val deviceName: String,
        val kind: AdapterKind,
        val adapter: String?,
        val protocol: String?,
    ) : ConnectionState
    data class Failed(val message: String, val deviceName: String?) : ConnectionState
}

/** One PID's current value plus enough history to draw a sparkline. */
data class LiveValue(
    val pid: Int,
    val readings: List<Reading>,
    val timestamp: Long,
    val history: List<Float> = emptyList(),
) {
    val primary: Reading? get() = readings.firstOrNull()
}

data class DtcSnapshot(
    val stored: List<Dtc>,
    val pending: List<Dtc>,
    val permanent: List<Dtc>,
    val milOn: Boolean,
    val readAt: Long = System.currentTimeMillis(),
) {
    val total: Int get() = stored.size + pending.size + permanent.size
    val all: List<Dtc> get() = stored + pending + permanent
}

/** A snapshot of engine conditions captured by the ECU at the moment a fault was stored. */
data class FreezeFrame(
    val triggerCode: String?,
    val values: List<Pair<Pid, List<Reading>>>,
)
