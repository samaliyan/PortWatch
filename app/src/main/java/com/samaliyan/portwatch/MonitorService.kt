package com.samaliyan.portwatch

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps checking all servers at the chosen interval until stopped.
 *
 * A partial wake lock is held while monitoring is on. That is deliberate: without it the CPU sleeps
 * with the screen off and checks run minutes late or not at all, and Android limits alarms to about
 * one per 9 minutes in Doze. The user chooses the interval; the cost is shown in Settings.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Wakes the loop early: "Check now", or the interval changed. */
    private val kick = Channel<Unit>(Channel.CONFLATED)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every start must call startForeground, even a stop request, or Android kills the app.
        if (!goForeground()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // The "Stop" button in the notification. A stop from the app has already saved the choice.
        if (intent?.action == ACTION_STOP_USER) Store.setMonitoring(this, false)
        if (intent?.action == ACTION_KICK) kick.trySend(Unit)
        if (intent?.action == ACTION_STOP || intent?.action == ACTION_STOP_USER || !Store.monitoring(this)) {
            // stopSelf(startId): a start that is already queued after this stop still wins.
            stopLoop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PortWatch:monitor").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        if (loop?.isActive != true) {
            loop = scope.launch {
                while (isActive) {
                    try {
                        Engine.check(this@MonitorService)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                    // Wait for the interval, or less if "Check now" is tapped or the interval changes.
                    withTimeoutOrNull(Store.settings().intervalSec * 1000L) { kick.receive() }
                }
            }
        }
        return START_STICKY
    }

    private fun goForeground(): Boolean = try {
        Notifier.ensureChannels(this)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, Notifier.MONITOR_ID, Notifier.monitorNotification(this), type)
        running = true
        true
    } catch (_: Exception) {
        // Android 12+ refuses foreground starts from the background in some cases.
        // Monitoring stays "on"; it resumes the next time the app is opened.
        false
    }

    private fun stopLoop() {
        running = false
        loop?.cancel()
        loop = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        stopLoop()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.samaliyan.portwatch.STOP"
        const val ACTION_STOP_USER = "com.samaliyan.portwatch.STOP_USER"

        /** True while the service is in the foreground and checking. */
        @Volatile
        var running = false
            private set
        const val ACTION_KICK = "com.samaliyan.portwatch.KICK"

        fun start(ctx: Context) {
            Store.setMonitoring(ctx, true)
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java))
            } catch (_: Exception) {
            }
        }

        /** Runs a round now and re-reads the interval. Does nothing if monitoring is off. */
        fun kick(ctx: Context) {
            if (!Live.monitoring.value) return
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java).setAction(ACTION_KICK))
            } catch (_: Exception) {
            }
        }

        /**
         * Stops through the service itself, so a stop right after a start cannot crash
         * ("startForegroundService() did not then call startForeground()").
         */
        fun stop(ctx: Context) {
            Store.setMonitoring(ctx, false)
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP))
            } catch (_: Exception) {
                ctx.stopService(Intent(ctx, MonitorService::class.java))
            }
        }
    }
}

/** Restarts monitoring after a reboot or an app update, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ok = intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (ok && Store.monitoring(context)) MonitorService.start(context)
    }
}
