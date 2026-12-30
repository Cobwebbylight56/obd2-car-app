package com.rhys.obd2

import android.app.Application
import com.rhys.obd2.data.ConnectionState
import com.rhys.obd2.data.LinkState
import com.rhys.obd2.data.ObdForegroundService
import com.rhys.obd2.data.ObdRepository
import com.rhys.obd2.data.Settings
import com.rhys.obd2.transport.AdapterKind
import com.rhys.obd2.transport.DeviceScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Holds the single connection to the car.
 *
 * The adapter is one physical resource that can serve one request at a time, so the
 * repository is deliberately application-scoped rather than tied to any screen — it has
 * to survive rotation and navigation without dropping the link.
 */
class Obd2App : Application() {

    val settings: Settings by lazy { Settings(this) }
    val repository: ObdRepository by lazy { ObdRepository(this, settings) }
    val scanner: DeviceScanner by lazy { DeviceScanner(this) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        // Android may only be asked for this while the app is on screen, which it is at the
        // moment a connection is made. A refusal is survivable, so it is only ignored.
        scope.launch {
            combine(repository.connectionState, repository.link, ::wantsService)
                .distinctUntilChanged()
                .collect { matchService(it) }
        }
    }

    /** Called when the app comes on screen, in case Android refused the service earlier. */
    fun onVisible() {
        repository.onAppVisible()
        if (!ObdForegroundService.running) {
            matchService(wantsService(repository.connectionState.value, repository.link.value))
        }
    }

    private fun wantsService(connection: ConnectionState, link: LinkState): Boolean =
        connection is ConnectionState.Connected && connection.kind != AdapterKind.DEMO && link !is LinkState.Lost

    private fun matchService(wanted: Boolean) {
        runCatching {
            if (wanted) ObdForegroundService.start(this) else ObdForegroundService.stop(this)
        }
    }
}
