package com.rhys.obd2.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.rhys.obd2.MainActivity
import com.rhys.obd2.Obd2App
import com.rhys.obd2.R

/**
 * Keeps the app running for as long as it is connected to a car.
 *
 * Without this Android suspends it soon after the screen goes off or another app is opened.
 * That stops monitoring without a word, and from the driver's seat it looks exactly like
 * the app freezing. The notification says so honestly, with a button to let the car go.
 */
class ObdForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                letGo()
                return START_NOT_STICKY
            }
        }
        // Refused if a permission it relies on isn't granted. Carrying on without it beats
        // crashing; the app then only runs while it's on screen, as it did before.
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
            .onSuccess { running = true; stayAwake() }
            .onFailure { stopSelf() }
        // Not restarted by Android on its own: there would be no connection behind it.
        return START_NOT_STICKY
    }

    /**
     * Keeps the processor going with the screen off.
     *
     * Staying in memory is not enough: the phone still sleeps, and the readings stop until
     * it is next picked up. Time-limited, so a forgotten connection can't flatten it.
     */
    private fun stayAwake() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenOBD:connected")
            .apply { acquire(MAX_AWAKE_MS) }
    }

    override fun onDestroy() {
        running = false
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        super.onDestroy()
    }

    private var wakeLock: PowerManager.WakeLock? = null

    /** Swiped away. Unless a trip is being recorded, that means finished with the car. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!(application as Obd2App).repository.tripLogger.isLogging.value) letGo()
    }

    private fun letGo() {
        val repository = (application as Obd2App).repository
        repository.finishTrip()
        repository.disconnect()
        stopSelf()
    }

    private fun buildNotification(): Notification {
        createChannel()

        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Connected to your car")
            .setContentText("Watching for faults and warning lights.")
            .addAction(
                Notification.Action.Builder(
                    null as android.graphics.drawable.Icon?, "Disconnect",
                    PendingIntent.getService(
                        this, 1,
                        Intent(this, ObdForegroundService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE,
                    ),
                ).build(),
            )
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Connected to a car", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while OpenOBD is connected and watching the car"
                setShowBadge(false)
            }
        )
    }

    companion object {
        private const val CHANNEL_ID = "obd_recording"
        private const val NOTIFICATION_ID = 4711
        const val ACTION_STOP = "com.rhys.obd2.DISCONNECT"

        private const val MAX_AWAKE_MS = 6 * 60 * 60_000L

        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            // The plain call, which Android allows while the app is on screen. The other one
            // crashes the app if the connection happens to drop in the moment before the
            // notification is up.
            context.startService(Intent(context, ObdForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ObdForegroundService::class.java))
        }
    }
}
