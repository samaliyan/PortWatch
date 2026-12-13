package com.samaliyan.portwatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.text.BidiFormatter

object Notifier {
    const val CH_MONITOR = "monitor"
    const val CH_ALERTS = "alerts"
    const val CH_WARNINGS = "warnings"
    const val MONITOR_ID = 1
    private const val PAUSED_ID = 2
    const val EXTRA_SERVER = "server"

    private val bidi: BidiFormatter get() = BidiFormatter.getInstance()

    /** User text (server names) may be Persian: isolate it so mixed-direction text stays in order. */
    private fun iso(s: String) = bidi.unicodeWrap(s)

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_MONITOR, "Monitoring status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while background monitoring is on"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERTS, "Server alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A server goes down or comes back"
                enableVibration(true)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_WARNINGS, "Warnings", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Certificates that expire soon, paused checks"
            }
        )
    }

    /** True if server alerts can actually reach the user (app notifications and the alert channel are on). */
    fun alertsEnabled(ctx: Context): Boolean = try {
        val nmc = NotificationManagerCompat.from(ctx)
        val ch = ctx.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CH_ALERTS)
        nmc.areNotificationsEnabled() && (ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE)
    } catch (_: Throwable) {
        true // Unknown: do not show a false warning.
    }

    private fun openApp(ctx: Context, serverId: String? = null): PendingIntent = PendingIntent.getActivity(
        ctx, serverId?.hashCode() ?: 0,
        Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .apply { if (serverId != null) putExtra(EXTRA_SERVER, serverId) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun serviceAction(ctx: Context, code: Int, action: String) = PendingIntent.getService(
        ctx, code,
        Intent(ctx, MonitorService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Ongoing notification: a short live summary of all servers. */
    fun monitorNotification(ctx: Context): Notification {
        val servers = Store.servers()
        val results = Live.results.value
        val down = servers.filter { s ->
            s.targets().any { t -> results[CheckResult.key(s.id, t)]?.let { !it.ok && !it.skipped } == true }
        }
        val every = "every " + Format.interval(Store.settings().intervalSec)
        val title = when {
            servers.isEmpty() -> "Monitoring on · no servers"
            Live.net.value == NetState.Blocked -> "Checks paused · VPN on"
            Live.net.value == NetState.Offline -> "Checks paused · no network"
            down.isEmpty() -> if (servers.size == 1) "Server up" else "All ${servers.size} servers up"
            else -> "${down.size} of ${servers.size} down: " + down.joinToString(", ") { iso(it.name) }
        }
        val last = Live.lastRun.value
        val text = if (last > 0) "Checked ${Format.clock(last)} · $every" else every
        return NotificationCompat.Builder(ctx, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp(ctx))
            .addAction(0, "Check now", serviceAction(ctx, 2, MonitorService.ACTION_KICK))
            .addAction(0, "Stop", serviceAction(ctx, 1, MonitorService.ACTION_STOP_USER))
            .build()
    }

    @SuppressLint("MissingPermission")
    fun refreshMonitor(ctx: Context) {
        if (!MonitorService.running || !canPost(ctx)) return
        try {
            NotificationManagerCompat.from(ctx).notify(MONITOR_ID, monitorNotification(ctx))
        } catch (_: Exception) {
        }
    }

    private fun serverNotifId(serverId: String) = ("server|$serverId").hashCode()

    /** One alert per server, listing every check that is down. */
    fun down(ctx: Context, s: Server, downs: List<CheckResult>) {
        val text = downs.joinToString("\n") { "${it.target.label}: ${it.detail}" }
        post(
            ctx, serverNotifId(s.id), CH_ALERTS, "${iso(s.name)} is down", text,
            NotificationCompat.PRIORITY_HIGH, s.id,
        )
    }

    fun up(ctx: Context, s: Server, ups: List<CheckResult>) {
        val text = if (ups.size == 1) "${ups[0].target.label} is working again" else "All checks are working again"
        post(ctx, serverNotifId(s.id), CH_ALERTS, "${iso(s.name)} is back", text, NotificationCompat.PRIORITY_DEFAULT, s.id)
    }

    fun warning(ctx: Context, r: CheckResult) = post(
        ctx, ("warn|" + r.key).hashCode(), CH_WARNINGS,
        "${iso(r.serverName)}: ${r.target.label}", r.detail, NotificationCompat.PRIORITY_DEFAULT, r.serverId,
    )

    fun paused(ctx: Context) = post(
        ctx, PAUSED_ID, CH_WARNINGS, "Checks paused",
        "A VPN is on and blocks direct checks. Turn it off or exclude PortWatch in the VPN app.",
        NotificationCompat.PRIORITY_DEFAULT, null,
    )

    fun cancelPaused(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(PAUSED_ID)

    fun cancelServer(ctx: Context, serverId: String) = NotificationManagerCompat.from(ctx).cancel(serverNotifId(serverId))

    private fun canPost(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun post(ctx: Context, id: Int, channel: String, title: String, text: String, priority: Int, serverId: String?) {
        if (!canPost(ctx)) return
        val n = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(priority)
            .setCategory(if (channel == CH_ALERTS) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx, serverId))
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (_: SecurityException) {
        }
    }
}
