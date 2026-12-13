package com.samaliyan.portwatch

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the home screen widget and the quick settings tile in step with the latest results. */
object Widgets {
    private val rows = listOf(
        Triple(R.id.w_row1, R.id.w_dot1, R.id.w_name1) to R.id.w_info1,
        Triple(R.id.w_row2, R.id.w_dot2, R.id.w_name2) to R.id.w_info2,
        Triple(R.id.w_row3, R.id.w_dot3, R.id.w_name3) to R.id.w_info3,
        Triple(R.id.w_row4, R.id.w_dot4, R.id.w_name4) to R.id.w_info4,
        Triple(R.id.w_row5, R.id.w_dot5, R.id.w_name5) to R.id.w_info5,
    )

    fun update(ctx: Context) {
        try {
            val app = ctx.applicationContext
            MonitorTile.requestUpdate(app)
            val wm = AppWidgetManager.getInstance(app) ?: return
            val ids = wm.getAppWidgetIds(ComponentName(app, StatusWidget::class.java))
            if (ids.isEmpty()) return
            wm.updateAppWidget(ids, views(app))
        } catch (_: Throwable) {
            // No widget host (tests, some launchers): nothing to update.
        }
    }

    private fun dot(h: Health) = when (h) {
        Health.Up -> R.drawable.dot_up
        Health.Down -> R.drawable.dot_down
        Health.Warn -> R.drawable.dot_warn
        else -> R.drawable.dot_muted
    }

    private fun views(ctx: Context): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_status)
        val servers = Store.servers()
        val results = Live.results.value
        val now = System.currentTimeMillis()
        val s = Summary.of(servers, results, Live.net.value)
        v.setImageViewResource(R.id.w_icon, dot(s.health))
        v.setTextViewText(R.id.w_title, s.headline)
        val last = Live.lastRun.value
        v.setTextViewText(
            R.id.w_sub,
            when {
                Live.checking.value.isNotEmpty() -> t("Checking…")
                last > 0 -> t("Checked %s", Format.clock(last))
                else -> t("Tap ↻ to check now")
            }
        )
        val shown = sortForDisplay(servers, results).take(rows.size)
        rows.forEachIndexed { i, (ids, info) ->
            val srv = shown.getOrNull(i)
            if (srv == null) {
                v.setViewVisibility(ids.first, View.GONE)
                return@forEachIndexed
            }
            val h = Health.of(srv, results)
            v.setViewVisibility(ids.first, View.VISIBLE)
            v.setImageViewResource(ids.second, dot(h))
            v.setTextViewText(ids.third, srv.name)
            val down = srv.targets().mapNotNull { results[CheckResult.key(srv.id, it)] }.filter { !it.ok && !it.skipped }
            v.setTextViewText(
                info,
                when {
                    srv.isMuted(now) -> t("Muted")
                    down.isNotEmpty() -> Tr.iso(Tr.label(down.first().target.label)) + ": " + Tr.detail(down.first().detail)
                    else -> h.label
                }
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 10, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        v.setOnClickPendingIntent(R.id.w_root, open)
        val refresh = PendingIntent.getBroadcast(
            ctx, 11, Intent(ctx, StatusWidget::class.java).setAction(StatusWidget.ACTION_REFRESH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        v.setOnClickPendingIntent(R.id.w_refresh, refresh)
        v.setContentDescription(R.id.w_refresh, t("Check now"))
        return v
    }
}

/** Headline for the whole list: the same words in the app, the widget and the tile. Pure, unit tested. */
data class Summary(val health: Health, val headline: String) {
    companion object {
        fun of(servers: List<Server>, results: Map<String, CheckResult>, net: NetState): Summary {
            val o = Overview.of(servers, results)
            return when {
                servers.isEmpty() -> Summary(Health.Unknown, t("No servers yet"))
                net == NetState.Offline -> Summary(Health.Paused, t("No network · checks paused"))
                net == NetState.Blocked -> Summary(Health.Paused, t("Checks paused · VPN on"))
                o.down > 0 -> Summary(Health.Down, if (o.total == 1) t("Server down") else t("%d of %d servers down", o.down, o.total))
                net == NetState.NoInternet -> Summary(Health.Paused, t("No internet connection"))
                o.warn > 0 -> Summary(Health.Warn, if (o.warn == 1) t("1 server needs attention") else t("%d servers need attention", o.warn))
                o.up == o.total -> Summary(Health.Up, if (o.total == 1) t("Server is up") else t("All %d servers up", o.total))
                else -> Summary(Health.Unknown, t("Not checked yet"))
            }
        }
    }
}

class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Widgets.update(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action != ACTION_REFRESH) return
        val pending = goAsync()
        val job = Engine.checkNow(context)
        AppScope.launch {
            try {
                delay(300)
                Widgets.update(context) // shows "Checking…"
                // A broadcast may only run for a few seconds; the check itself goes on.
                withTimeoutOrNull(8_000) { job.join() }
                Widgets.update(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.samaliyan.portwatch.WIDGET_REFRESH"
    }
}

/** Quick settings tile: turns background monitoring on or off. */
class MonitorTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        if (Store.monitoring(this)) {
            MonitorService.stop(this)
            refresh()
            return
        }
        if (Store.servers().isEmpty()) {
            openApp()
            return
        }
        MonitorService.start(this)
        // Android may refuse a background start from here. Opening the app resumes monitoring.
        Handler(Looper.getMainLooper()).postDelayed({
            if (!MonitorService.running) openApp()
            refresh()
        }, 800)
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 12, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val on = Store.monitoring(this)
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "PortWatch"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (on) Summary.of(Store.servers(), Live.results.value, Live.net.value).headline else t("Off")
        }
        tile.updateTile()
    }

    companion object {
        fun requestUpdate(ctx: Context) {
            try {
                requestListeningState(ctx, ComponentName(ctx, MonitorTile::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
