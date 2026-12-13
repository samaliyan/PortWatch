package com.samaliyan.portwatch

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
    var query by rememberSaveable { mutableStateOf("") }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    val groups = remember(servers) { servers.map { it.group }.filter { it.isNotBlank() }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER) }
    if (group != null && group !in groups) group = null
    // The field hides below SEARCH_FROM servers: its text must not keep filtering unseen.
    if (servers.size < SEARCH_FROM && query.isNotEmpty()) query = ""
    val shown = remember(servers, results, query, group) {
        sortForDisplay(servers, results).filter { s ->
            (group == null || s.group == group) && (query.isBlank() || ServerFilter.matches(s, query))
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text("PortWatch", fontWeight = FontWeight.SemiBold) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (servers.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = onAdd,
                    icon = { Icon(Icons.Default.Add, null) },
                    text = { Text(t("Add server")) },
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
                            t("Alerts are turned off for PortWatch, so you will not hear when a server goes down."),
                            s.warnContainer, s.onWarnContainer,
                            title = t("Alerts are off"),
                            action = t("Turn on"), onAction = { safeStart(ctx, notificationSettingsIntent(ctx)) },
                        )
                    }
                    if (monitoring && !batteryOk) item(key = "battery") {
                        val s = LocalStatus.current
                        NoticeCard(
                            t("Battery optimization can delay or stop checks while the screen is off."),
                            s.warnContainer, s.onWarnContainer,
                            title = t("Background checks may be delayed"),
                            action = t("Allow"), onAction = { safeStart(ctx, ignoreBatteryIntent(ctx)) },
                        )
                    }
                    update?.let { u ->
                        item(key = "update") {
                            NoticeCard(
                                t("Version %s is available. You have %s.", u.version, Updater.currentVersion),
                                MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer,
                                action = t("View"), onAction = onShowUpdate,
                            )
                        }
                    }
                    if (servers.size >= SEARCH_FROM || groups.isNotEmpty()) item(key = "filter") {
                        FilterBar(query, { query = it }, groups, group, { group = it }, showSearch = servers.size >= SEARCH_FROM)
                    }
                    if (shown.isEmpty()) item(key = "nomatch") {
                        Text(
                            t("No servers match."),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                    items(shown, key = { "s:" + it.id }) { s ->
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
        Text(t("Watch your servers"), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(
            t("Add a server to check ping, ports, websites, certificates, DNS and mail. PortWatch alerts you when something goes down."),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Button(onClick = onAdd) {
            Icon(Icons.Default.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(t("Add server"))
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
    val status = LocalStatus.current
    val cs = MaterialTheme.colorScheme
    val (health, headline) = Summary.of(servers, results, net)
    val (bg, fg) = when (health) {
        Health.Down -> cs.errorContainer to cs.onErrorContainer
        Health.Warn -> status.warnContainer to status.onWarnContainer
        Health.Up -> status.upContainer to status.onUpContainer
        else -> cs.surfaceContainerHigh to cs.onSurface
    }
    val sub = when {
        checking -> t("Checking…")
        lastRun > 0 -> t("Checked %s", Format.ago(lastRun, now))
        else -> t("Pull down to check now")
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
                    t("The VPN does not let PortWatch check around it, so results would show the VPN, not your servers. Turn the VPN off, or exclude PortWatch in the VPN app (per-app or split tunneling)."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(end = 8.dp),
                )
                TextButton(onClick = { safeStart(ctx, Intent(Settings.ACTION_VPN_SETTINGS)) }) { Text(t("Open VPN settings")) }
            }
            NetState.NoInternet -> Text(
                t("None of the reference servers answered, so the problem is probably your connection. Failures are not counted or alerted until the internet is back."),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            )
            NetState.Direct -> Text(
                t("VPN on: checks go directly over Wi-Fi or mobile data, around the VPN. Ping is skipped."),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            )
            else -> {}
        }
        SwitchRow(
            title = t("Background monitoring"),
            subtitle = if (monitoring) t("On · every %s", Format.interval(intervalSec)) else t("Off · alerts only while on"),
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
        Health.Down -> t("Down: %d of %d checks failing", failing, targets.size)
        else -> health.label
    }.let { if (server.isMuted(now)) it + ", " + t("Muted") else it }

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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            server.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (server.isMuted(now)) {
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                AppIcons.Muted, t("Muted"), Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        Tr.join(server.host, server.group, newest?.let { Format.ago(it, now) }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else IconButton(onClick = onCheck) { Icon(Icons.Default.Refresh, t("Check %s now", server.name)) }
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
    val label = Tr.label(t.label)
    val text = when {
        r == null -> label
        h == Health.Up && r.ms != null -> Tr.join(label, t("%d ms", r.ms))
        h == Health.Up -> label
        else -> Tr.join(label, Tr.detail(r.detail))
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

/** The search field appears once the list is long enough to need it. */
private const val SEARCH_FROM = 6

object ServerFilter {
    /** Every word must appear in the name, host or group (case and order ignored). */
    fun matches(s: Server, query: String): Boolean {
        val hay = (s.name + " " + s.host + " " + s.group).lowercase()
        return Input.digits(query).trim().lowercase().split(Regex("\\s+")).all { it in hay }
    }
}

@Composable
private fun FilterBar(
    query: String,
    onQuery: (String) -> Unit,
    groups: List<String>,
    group: String?,
    onGroup: (String?) -> Unit,
    showSearch: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showSearch) {
            OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(t("Search servers")) },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Clear, t("Clear search")) }
                },
                shape = MaterialTheme.shapes.extraLarge,
            )
        }
        if (groups.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(selected = group == null, onClick = { onGroup(null) }, label = { Text(t("All")) })
                groups.forEach { g ->
                    FilterChip(selected = group == g, onClick = { onGroup(if (group == g) null else g) }, label = { Text(g) })
                }
            }
        }
    }
}
