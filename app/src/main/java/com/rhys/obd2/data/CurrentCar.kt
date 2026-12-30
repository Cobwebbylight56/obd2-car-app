package com.rhys.obd2.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Which car is plugged in, and the way into its history. */
class CurrentCar(
    private val garage: Garage,
    /** True from the moment a connection is asked for until it is let go. */
    val isExpected: () -> Boolean,
) {

    /** The car currently plugged in, once it has been identified. */
    private val _vehicle = MutableStateFlow<Vehicle?>(null)
    val vehicle: StateFlow<Vehicle?> = _vehicle.asStateFlow()

    /** Things that happened before the car was identified, waiting to be filed under it. */
    private val unfiled = mutableListOf<VehicleHistoryEvent>()

    /** Makes [vehicle] the current one. Follow with [fileWaiting]. */
    fun become(vehicle: Vehicle) {
        _vehicle.value = vehicle
    }

    /** Files anything that was waiting to know whose it was. */
    fun fileWaiting() {
        val vehicle = _vehicle.value ?: return
        synchronized(unfiled) {
            unfiled.forEach { garage.record(vehicle.key, it) }
            unfiled.clear()
        }
    }

    /** Picks up changes to the car's own record. Null if it has been deleted meanwhile. */
    fun reload(key: String) {
        _vehicle.value = garage.vehicle(key)
    }

    fun forget() {
        _vehicle.value = null
        synchronized(unfiled) { unfiled.clear() }
    }

    /** Writes to the current car's history, or holds it until the car is known. */
    fun file(type: EventType, title: String, detail: String, at: Long = System.currentTimeMillis()) {
        val event = VehicleHistoryEvent(at, type, title, detail)
        val vehicle = _vehicle.value
        if (vehicle != null) {
            garage.record(vehicle.key, event)
        } else if (isExpected()) {
            synchronized(unfiled) { if (unfiled.size < MAX_UNFILED) unfiled += event }
        }
    }

    /** Which declared part accounts for a fault code, in words, or null when none does. */
    fun explain(code: String): String? {
        val mods = garage.modificationsFor(_vehicle.value?.key)
        val (mod, component) = mods.explains(code) ?: return null
        return mods.describe(mod, component)
    }

    private companion object {
        const val MAX_UNFILED = 50
    }
}
