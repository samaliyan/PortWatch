package com.samaliyan.portwatch

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersScreen(
    snackbar: SnackbarHostState,
    onOpen: (String) -> Unit,
    onAdd: () -> Unit,
    onShowUpdate: () -> Unit,
) {
    val ctx = LocalContext.current
    val servers by Live.servers.collectAsState()
    val results by Live.results.collectAsState()
    val checking by Live.checking.collectAsState()
    val monitoring by Live.monitoring.collectAsState()
    val settings by Live.settings.collectAsState()
    val net by Live.net.collectAsState()
    val lastRun by Live.lastRun.collectAsState()
    val update by Live.update.collectAsState()
    val problem by Live.loadProblem.collectAsState()
    val tick by Resumed.tick.collectAsState()
    val now = rememberNow()
    val toggle = rememberMonitorToggle()

    val alertsOn = remember(tick, monitoring) { Notifier.alertsEnabled(ctx) }
    val batteryOk = remember(tick, monitoring) { isIgnoringBattery(ctx) }
    val allChecking = servers.isNotEmpty() && servers.all { it.id in checking }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text("PortWatch", fontWeight = FontWeight.SemiBold) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (servers.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = onAdd,
                    icon = { Icon(Icons.Default.Add, null) },
                    text = { Text("Add server") },
                )
            }
        },
    ) { pad ->
        PullToRefreshBox(
            isRefreshing = allChecking,
            onRefresh = { Engine.checkNow(ctx) },
            modifier = Modifier.padding(pad).fillMaxSize(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                problem?.let { msg ->
                    item(key = "problem") {
                        NoticeCard(
                            msg, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer,
                            onDismiss = { Live.loadProblem.value = null },
                        )
                    }
                }
                if (servers.isEmpty()) {
                    item(key = "empty") { EmptyState(onAdd) }
                } else {
                    item(key = "overview") {
                        OverviewCard(
                            servers, results, net, lastRun, now, allChecking, monitoring, settings.intervalSec,
                            onToggle = toggle,
                        )
                    }
                    if (monitoring && !alertsOn) item(key = "alerts") {
                        val s = LocalStatus.current
                        NoticeCard(
                            "Alerts are turned off for PortWatch, so you will not hear when a server goes down.",
                            s.warnContainer, s.onWarnContainer,
                            title = "Alerts are off",
                            action = "Turn on", onAction = { safeStart(ctx, notificationSettingsIntent(ctx)) },
                        )
                    }
                    if (monitoring && !batteryOk) item(key = "battery") {
                        val s = LocalStatus.current
                        NoticeCard(
                            "Battery optimization can delay or stop checks while the screen is off.",
                            s.warnContainer, s.onWarnContainer,
                            title = "Background checks may be delayed",
                            action = "Allow", onAction = { safeStart(ctx, ignoreBatteryIntent(ctx)) },
                        )
                    }
                    update?.let { u ->
                        item(key = "update") {
                            NoticeCard(
                                "Version ${u.version} is available. You have ${Updater.currentVersion}.",
                                MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer,
                                action = "View", onAction = onShowUpdate,
                            )
                        }
                    }
                    items(sortForDisplay(servers, results), key = { "s:" + it.id }) { s ->
                        ServerCard(
                            server = s,
                            results = results,
                            busy = s.id in checking,
                            now = now,
                            onOpen = { onOpen(s.id) },
                            onCheck = { Engine.checkNow(ctx, s.id) },
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 72.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusIcon(Health.Up, 56.dp)
        Text("Watch your servers", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(
            "Add a server to check ping, ports, websites, certificates, DNS and mail. " +
                "PortWatch alerts you when something goes down.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Button(onClick = onAdd) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Add server")
        }
    }
}

@Composable
private fun OverviewCard(
    servers: List<Server>,
    results: Map<String, CheckResult>,
    net: NetState,
    lastRun: Long,
    now: Long,
    checking: Boolean,
    monitoring: Boolean,
    intervalSec: Int,
    onToggle: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val o = Overview.of(servers, results)
    val status = LocalStatus.current
    val cs = MaterialTheme.colorScheme

    val (health, headline) = when {
        net == NetState.Offline -> Health.Paused to "No network · checks paused"
        net == NetState.Blocked -> Health.Paused to "Checks paused · VPN on"
        o.down > 0 -> Health.Down to "${o.down} of ${o.total} ${if (o.total == 1) "server" else "servers"} down"
        o.warn > 0 -> Health.Warn to "${o.warn} ${if (o.warn == 1) "server needs" else "servers need"} attention"
        o.up == o.total -> Health.Up to if (o.total == 1) "Server is up" else "All ${o.total} servers up"
        else -> Health.Unknown to "Not checked yet"
    }
    val (bg, fg) = when (health) {
        Health.Down -> cs.errorContainer to cs.onErrorContainer
        Health.Warn -> status.warnContainer to status.onWarnContainer
        Health.Up -> status.upContainer to status.onUpContainer
        else -> cs.surfaceContainerHigh to cs.onSurface
    }
    val sub = when {
        checking -> "Checking…"
        lastRun > 0 -> "Checked ${Format.ago(lastRun, now)}"
        else -> "Pull down to check now"
    }

    ElevatedCard(Modifier.fillMaxWidth()) {
        Surface(color = bg, contentColor = fg, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(16.dp).semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusIcon(health, 36.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(headline, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(sub, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        when (net) {
            NetState.Blocked -> Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp)) {
                Text(
                    "The VPN does not let PortWatch check around it, so results would show the VPN, not your " +
                        "servers. Turn the VPN off, or exclude PortWatch in the VPN app (per-app or split tunneling).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(end = 8.dp),
                )
                TextButton(onClick = { safeStart(ctx, Intent(Settings.ACTION_VPN_SETTINGS)) }) { Text("Open VPN settings") }
            }
            NetState.Direct -> Text(
                "VPN on: checks go directly over Wi-Fi or mobile data, around the VPN. Ping is skipped.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            )
            else -> {}
        }
        SwitchRow(
            title = "Background monitoring",
            subtitle = if (monitoring) "On · every ${Format.interval(intervalSec)}" else "Off · alerts only while on",
            checked = monitoring,
            onChange = onToggle,
            enabled = monitoring || servers.isNotEmpty(),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerCard(
    server: Server,
    results: Map<String, CheckResult>,
    busy: Boolean,
    now: Long,
    onOpen: () -> Unit,
    onCheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val health = Health.of(server, results)
    val targets = server.targets().map { it to results[CheckResult.key(server.id, it)] }
    val failing = targets.count { Health.of(it.second) == Health.Down }
    val newest = targets.mapNotNull { it.second?.time }.maxOrNull()
    val state = when (health) {
        Health.Down -> "Down: $failing of ${targets.size} checks failing"
        else -> health.label
    }

    Card(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth().semantics { stateDescription = state },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 14.dp, end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusIcon(health, 28.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(server.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        server.host + (newest?.let { " · " + Format.ago(it, now) } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else IconButton(onClick = onCheck) { Icon(Icons.Default.Refresh, "Check ${server.name} now") }
                }
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(
                Modifier.padding(start = 40.dp, end = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                targets.forEach { (t, r) -> TargetChip(t, r) }
            }
        }
    }
}

@Composable
fun TargetChip(t: Probe, r: CheckResult?) {
    val h = Health.of(r)
    val text = when {
        r == null -> t.label
        h == Health.Up && r.ms != null -> "${t.label} · ${r.ms} ms"
        h == Health.Up -> t.label
        else -> "${t.label} · ${r.detail}"
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusIcon(h, 12.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                text, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (h == Health.Down) healthColor(h) else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.widthIn(max = 260.dp),
            )
        }
    }
}
