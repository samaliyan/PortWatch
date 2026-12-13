package com.samaliyan.portwatch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Time ranges of the stats and the chart. Buckets keep about 90 points on screen. */
enum class StatRange(val ms: Long, val bucket: Long) {
    Day(24 * HistoryDb.HOUR, 15 * 60_000L),
    Week(7 * 24 * HistoryDb.HOUR, 2 * HistoryDb.HOUR),
    Month(30 * 24 * HistoryDb.HOUR, 8 * HistoryDb.HOUR);

    val title: String
        get() = when (this) {
            Day -> t("24 hours")
            Week -> t("7 days")
            Month -> t("30 days")
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(serverId: String, onBack: () -> Unit, onEdit: () -> Unit, onDelete: (Server) -> Unit) {
    val ctx = LocalContext.current
    val servers by Live.servers.collectAsState()
    val results by Live.results.collectAsState()
    val checking by Live.checking.collectAsState()
    val historyVersion by Live.historyVersion.collectAsState()
    val lastRun by Live.lastRun.collectAsState()
    val now = rememberNow()
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var muteDialog by rememberSaveable { mutableStateOf(false) }
    var qr by rememberSaveable { mutableStateOf(false) }
    var range by rememberSaveable { mutableStateOf(StatRange.Day) }
    var chartCode by rememberSaveable { mutableStateOf<String?>(null) }

    val server = servers.firstOrNull { it.id == serverId }
    if (server == null) {
        // Deleted elsewhere (or a stale notification).
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val targets = server.targets()
    val chartTarget = targets.firstOrNull { it.code == chartCode } ?: targets.firstOrNull()
    val outages by produceState(emptyList<Outage>(), server, historyVersion) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val labels = targets.map { it.label }.toSet()
                Outages.from(HistoryDb.get(ctx).list(500, serverId)) { _, t -> t in labels }
            }.getOrDefault(emptyList())
        }.take(20)
    }
    // Stats change after each check of this server (a full round, or "Check now" here).
    val checkedAt = targets.maxOfOrNull { results[CheckResult.key(server.id, it)]?.time ?: 0L } ?: 0L
    val uptime by produceState<Map<StatRange, Pair<Int, Int>>?>(null, server, lastRun, checkedAt) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val codes = targets.map { it.code }.toSet()
                val t = System.currentTimeMillis()
                StatRange.entries.associateWith { r ->
                    HistoryDb.get(ctx).uptime(serverId, t - r.ms).filterKeys { it in codes }.values
                        .fold(0 to 0) { a, b -> (a.first + b.first) to (a.second + b.second) }
                }
            }.getOrNull()
        }
    }
    val series by produceState<List<Bucket>?>(null, server.id, chartTarget?.code, range, lastRun, checkedAt) {
        val code = chartTarget?.code ?: run { value = emptyList(); return@produceState }
        value = withContext(Dispatchers.IO) {
            runCatching {
                val t = System.currentTimeMillis()
                HistoryDb.get(ctx).series(serverId, code, t - range.ms, range.bucket)
            }.getOrDefault(emptyList())
        }
    }
    val health = Health.of(server, results)
    val busy = server.id in checking
    val muted = server.isMuted(now)

    fun setMute(until: Long) {
        Store.saveServers(ctx, Store.servers().map { if (it.id == serverId) it.copy(mutedUntil = until) else it })
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(server.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, t("Back")) } },
                actions = {
                    IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, t("Edit server")) }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, t("More options")) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(if (muted) t("Unmute alerts") else t("Mute alerts…")) },
                                leadingIcon = { Icon(AppIcons.Muted, null) },
                                onClick = { menu = false; if (muted) setMute(0) else muteDialog = true },
                            )
                            DropdownMenuItem(
                                text = { Text(t("Share by QR code")) },
                                leadingIcon = { Icon(AppIcons.Qr, null) },
                                onClick = { menu = false; qr = true },
                            )
                            DropdownMenuItem(
                                text = { Text(t("Delete")) },
                                leadingIcon = { Icon(Icons.Default.Delete, null) },
                                onClick = { menu = false; confirmDelete = true },
                            )
                        }
                    }
                },
            )
        },
    ) { pad ->
        LazyColumn(
            Modifier.padding(pad).fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp).semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusIcon(health, 44.dp)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(health.label, style = MaterialTheme.typography.headlineSmall, color = healthColor(health), fontWeight = FontWeight.SemiBold)
                        SelectionContainer {
                            Text(
                                Tr.join(server.host, server.group),
                                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (muted) {
                    NoticeCard(
                        if (server.mutedUntil == Server.MUTED_FOREVER) t("Alerts for this server are muted until you turn them back on. Checks still run.")
                        else t("Alerts for this server are muted until %s. Checks still run.", Format.at(server.mutedUntil, now)),
                        MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.onSurface,
                        action = t("Unmute"), onAction = { setMute(0) },
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    )
                }
                Button(
                    onClick = { Engine.checkNow(ctx, server.id) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(48.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(t("Checking…"))
                    } else {
                        Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(t("Check now"))
                    }
                }
                SectionTitle(t("Checks"))
            }
            items(targets, key = { it.code }) { p ->
                val r = results[CheckResult.key(server.id, p)]
                val h = Health.of(r)
                ListItem(
                    leadingContent = { StatusIcon(h, 22.dp) },
                    supportingContent = {
                        Text(
                            when {
                                r == null -> t("Not checked yet")
                                else -> Tr.join(
                                    Tr.detail(r.detail),
                                    r.jitter?.takeIf { r.ok }?.let { t("jitter %d ms", it) },
                                    Format.ago(r.time, now),
                                )
                            },
                            color = if (h == Health.Down || h == Health.Warn) healthColor(h) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailingContent = {
                        if (r != null && r.ok && r.ms != null) Text(t("%d ms", r.ms), style = MaterialTheme.typography.labelLarge)
                    },
                ) { Text(Tr.label(p.label)) }
            }
            item {
                SectionTitle(t("Uptime"))
                UptimeRow(uptime)
                SectionTitle(t("Response time"))
                ChipRow {
                    StatRange.entries.forEach { r ->
                        FilterChip(selected = r == range, onClick = { range = r }, label = { Text(r.title) })
                    }
                }
                if (targets.size > 1) {
                    ChipRow {
                        targets.forEach { p ->
                            FilterChip(
                                selected = p.code == chartTarget?.code,
                                onClick = { chartCode = p.code },
                                label = { Text(Tr.label(p.label)) },
                            )
                        }
                    }
                }
                ResponseChart(series, range, now)
                SectionTitle(t("Recent outages"))
            }
            if (outages.isEmpty()) {
                item {
                    Text(
                        t("No outages recorded."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            items(outages) { o -> OutageRow(o, now, showServer = false) }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(t("Delete %s?", server.name)) },
            text = { Text(t("Its checks stop. Recorded history is kept. You can undo for a few seconds.")) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete(server) }) {
                    Text(t("Delete"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(t("Cancel")) } },
        )
    }
    if (muteDialog) MuteDialog(onDismiss = { muteDialog = false }) { until -> muteDialog = false; setMute(until) }
    if (qr) QrDialog(listOf(server), onDismiss = { qr = false })
}

@Composable
private fun ChipRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun UptimeRow(uptime: Map<StatRange, Pair<Int, Int>>?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatRange.entries.forEach { r ->
            val (ups, n) = uptime?.get(r) ?: (0 to 0)
            val worst = n > 0 && ups < n
            Surface(
                Modifier.weight(1f).semantics(mergeDescendants = true) {},
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.medium,
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Text(
                        if (n > 0) Format.percent(ups, n) else "–",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (worst && ups * 100L < n * 99L) healthColor(Health.Down) else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(r.title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    Text(
        t("Share of checks that passed. Counted only while PortWatch was checking."),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
    )
}

/**
 * Average response time as a line; under it a strip with one cell per bucket:
 * red where a check failed, faint where nothing was checked.
 */
@Composable
internal fun ResponseChart(series: List<Bucket>?, range: StatRange, now: Long) {
    val cs = MaterialTheme.colorScheme
    val line = cs.primary
    val grid = cs.outlineVariant
    val down = healthColor(Health.Down)
    val up = healthColor(Health.Up)
    val label = cs.onSurfaceVariant
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = label)

    val data = series.orEmpty()
    val withMs = data.mapNotNull { it.avgMs }
    val maxMs = niceCeil(withMs.maxOrNull() ?: 0L)
    val avg = if (withMs.isEmpty()) null else withMs.average().toLong()
    val failures = data.sumOf { it.downs }

    val summary = when {
        series == null -> ""
        data.isEmpty() -> t("No data for this range yet.")
        else -> Tr.join(
            avg?.let { t("Average %d ms", it) },
            if (failures == 0) t("no failed checks") else t("%d failed checks", failures),
        )
    }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Canvas(
            Modifier.fillMaxWidth().height(180.dp).semantics { contentDescription = t("Response time chart. %s", summary) }
        ) {
            val start = now - range.ms
            val yLabels = listOf(0L, maxMs / 2, maxMs).distinct().map { it to measurer.measure(t("%d ms", it), labelStyle) }
            // As wide as the widest label ("1000 ms", or longer in Persian).
            val axisW = (yLabels.maxOf { it.second.size.width } + 8.dp.toPx()).coerceAtLeast(32.dp.toPx())
            val stripH = 8.dp.toPx()
            val labelH = 16.dp.toPx()
            val plotTop = 6.dp.toPx()
            val plotBottom = size.height - stripH - labelH - 6.dp.toPx()
            val plotW = size.width - axisW
            fun x(t: Long) = axisW + ((t - start).toFloat() / range.ms) * plotW
            fun y(ms: Long) = plotBottom - (if (maxMs > 0) ms.toFloat() / maxMs else 0f) * (plotBottom - plotTop)

            // Gridlines and y labels: 0, half, max.
            yLabels.forEach { (v, txt) ->
                val yy = y(v)
                drawLine(grid, Offset(axisW, yy), Offset(size.width, yy), strokeWidth = 1.dp.toPx())
                drawText(txt, topLeft = Offset(axisW - txt.size.width - 6.dp.toPx(), yy - txt.size.height / 2f))
            }

            // The line, broken where there was no successful check.
            val path = Path()
            var open = false
            data.forEach { b ->
                val ms = b.avgMs
                if (ms == null) { open = false; return@forEach }
                val px = x(b.start + range.bucket / 2)
                if (open) path.lineTo(px, y(ms)) else path.moveTo(px, y(ms))
                open = true
            }
            // The first bucket may begin before the range: keep it out of the axis labels.
            clipRect(left = axisW) {
                drawPath(path, line, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                // Lone points (a bucket between gaps) would be invisible as a line.
                data.forEachIndexed { i, b ->
                    val ms = b.avgMs ?: return@forEachIndexed
                    val prev = data.getOrNull(i - 1)?.takeIf { it.start == b.start - range.bucket }?.avgMs
                    val next = data.getOrNull(i + 1)?.takeIf { it.start == b.start + range.bucket }?.avgMs
                    if (prev == null && next == null) drawCircle(line, 2.5.dp.toPx(), Offset(x(b.start + range.bucket / 2), y(ms)))
                }
            }

            // Availability strip.
            val stripTop = plotBottom + 4.dp.toPx()
            drawRect(grid.copy(alpha = 0.35f), Offset(axisW, stripTop), Size(plotW, stripH))
            data.forEach { b ->
                val x0 = x(b.start).coerceAtLeast(axisW)
                val x1 = x(b.start + range.bucket).coerceAtMost(size.width)
                if (x1 <= x0) return@forEach
                drawRect(if (b.downs > 0) down else up.copy(alpha = 0.55f), Offset(x0, stripTop), Size(x1 - x0 - 0.5f, stripH))
            }

            // Time labels at both ends; drawn left to right in every language, like a clock.
            val left = measurer.measure(if (range == StatRange.Day) Format.clock(start) else Format.date(start), labelStyle)
            val right = measurer.measure(t("Now"), labelStyle)
            val ty = stripTop + stripH + 4.dp.toPx()
            drawText(left, topLeft = Offset(axisW, ty))
            drawText(right, topLeft = Offset(size.width - right.size.width, ty))
        }
        Text(summary, style = MaterialTheme.typography.bodySmall, color = label)
    }
}

/** 1, 2 or 5 times a power of ten, at least [v]; so gridlines have round labels. */
fun niceCeil(v: Long): Long {
    if (v <= 0) return 0
    var p = 1L
    while (p * 10 <= v) p *= 10
    return listOf(1L, 2L, 5L, 10L).map { it * p }.first { it >= v }
}

@Composable
private fun MuteDialog(onDismiss: () -> Unit, onMute: (Long) -> Unit) {
    val options = listOf(
        t("1 hour") to HistoryDb.HOUR,
        t("8 hours") to 8 * HistoryDb.HOUR,
        t("24 hours") to 24 * HistoryDb.HOUR,
        t("Until I turn it back on") to -1L,
    )
    var pick by rememberSaveable { mutableIntStateOf(0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Mute alerts")) },
        text = {
            Column(Modifier.selectableGroup()) {
                Text(
                    t("Checks keep running and history is recorded, but no notifications or messages are sent."),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                options.forEachIndexed { i, (name, _) ->
                    Row(
                        Modifier.fillMaxWidth().height(48.dp)
                            .selectable(selected = i == pick, onClick = { pick = i }, role = Role.RadioButton),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = i == pick, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(name)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val d = options[pick].second
                onMute(if (d < 0) Server.MUTED_FOREVER else System.currentTimeMillis() + d)
            }) { Text(t("Mute")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } },
    )
}

@Composable
fun OutageRow(o: Outage, now: Long, showServer: Boolean) {
    val ongoing = o.end == null
    ListItem(
        leadingContent = { StatusIcon(if (ongoing) Health.Down else Health.Up, 22.dp) },
        supportingContent = {
            val text = if (ongoing) t("Down since %s · %s · %s", Format.clock(o.start), Format.duration(now - o.start), Tr.detail(o.detail))
            else t("Down %s → %s · %s · %s", Format.clock(o.start), Format.clock(o.end), Format.duration(o.end - o.start), Tr.detail(o.detail))
            Text(text, color = if (ongoing) healthColor(Health.Down) else MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            Text(Format.day(o.start, now), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    ) {
        Text(
            if (showServer) Tr.join(o.serverName, Tr.label(o.target)) else Tr.label(o.target),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
