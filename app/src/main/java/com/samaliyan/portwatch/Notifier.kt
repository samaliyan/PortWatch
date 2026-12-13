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
            NotificationChannel(CH_MONITOR, t("Monitoring status"), NotificationManager.IMPORTANCE_LOW).apply {
                description = t("Shown while background monitoring is on")
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERTS, t("Server alerts"), NotificationManager.IMPORTANCE_HIGH).apply {
                description = t("A server goes down or comes back")
                enableVibration(true)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_WARNINGS, t("Warnings"), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = t("Certificates that expire soon, slow responses, paused checks")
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
        val every = t("every %s", Format.interval(Store.settings().intervalSec))
        val title = when {
            servers.isEmpty() -> t("Monitoring on · no servers")
            Live.net.value == NetState.Blocked -> t("Checks paused · VPN on")
            Live.net.value == NetState.Offline -> t("Checks paused · no network")
            Live.net.value == NetState.NoInternet -> t("No internet · failures not counted")
            down.isEmpty() -> if (servers.size == 1) t("Server up") else t("All %d servers up", servers.size)
            else -> t("%d of %d down: %s", down.size, servers.size, down.joinToString(t(", ")) { iso(it.name) })
        }
        val last = Live.lastRun.value
        val text = if (last > 0) t("Checked %s · %s", Format.clock(last), every) else every
        return NotificationCompat.Builder(ctx, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp(ctx))
            .addAction(0, t("Check now"), serviceAction(ctx, 2, MonitorService.ACTION_KICK))
            .addAction(0, t("Stop"), serviceAction(ctx, 1, MonitorService.ACTION_STOP_USER))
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

    /**
     * One alert per server, listing every check that is down. [downFor] is set for a reminder that it is
     * still down. [silent]: quiet hours, no sound or vibration.
     */
    fun down(ctx: Context, s: Server, downs: List<CheckResult>, silent: Boolean = false, downFor: Long? = null) {
        val text = downs.joinToString("\n") { "${Tr.label(it.target.label)}: ${Tr.detail(it.detail)}" }
        val title = if (downFor != null) t("%s is still down (%s)", iso(s.name), Format.duration(downFor))
        else t("%s is down", iso(s.name))
        post(ctx, serverNotifId(s.id), CH_ALERTS, title, text, NotificationCompat.PRIORITY_HIGH, s.id, silent)
    }

    fun up(ctx: Context, s: Server, ups: List<CheckResult>, silent: Boolean = false) {
        val text = if (ups.size == 1) t("%s is working again", Tr.label(ups[0].target.label)) else t("All checks are working again")
        post(ctx, serverNotifId(s.id), CH_ALERTS, t("%s is back", iso(s.name)), text, NotificationCompat.PRIORITY_DEFAULT, s.id, silent)
    }

    fun warning(ctx: Context, r: CheckResult, silent: Boolean = false) = post(
        ctx, ("warn|" + r.key).hashCode(), CH_WARNINGS,
        "${iso(r.serverName)}: ${Tr.label(r.target.label)}", Tr.detail(r.detail), NotificationCompat.PRIORITY_DEFAULT, r.serverId, silent,
    )

    fun paused(ctx: Context) = post(
        ctx, PAUSED_ID, CH_WARNINGS, t("Checks paused"),
        t("A VPN is on and blocks direct checks. Turn it off or exclude PortWatch in the VPN app."),
        NotificationCompat.PRIORITY_DEFAULT, null,
    )

    fun cancelPaused(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(PAUSED_ID)

    fun cancelServer(ctx: Context, serverId: String) = NotificationManagerCompat.from(ctx).cancel(serverNotifId(serverId))

    private fun canPost(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun post(
        ctx: Context, id: Int, channel: String, title: String, text: String, priority: Int, serverId: String?,
        silent: Boolean = false,
    ) {
        if (!canPost(ctx)) return
        val n = NotificationCompat.Builder(ctx, channel)
            .setSilent(silent)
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
