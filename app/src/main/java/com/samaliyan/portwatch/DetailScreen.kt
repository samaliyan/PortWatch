package com.samaliyan.portwatch

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(serverId: String, onBack: () -> Unit, onEdit: () -> Unit, onDelete: (Server) -> Unit) {
    val ctx = LocalContext.current
    val servers by Live.servers.collectAsState()
    val results by Live.results.collectAsState()
    val checking by Live.checking.collectAsState()
    val historyVersion by Live.historyVersion.collectAsState()
    val now = rememberNow()
    var confirmDelete by rememberSaveable { mutableStateOf(false) }

    val server = servers.firstOrNull { it.id == serverId }
    if (server == null) {
        // Deleted elsewhere (or a stale notification).
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val outages by produceState(emptyList<Outage>(), server, historyVersion) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val labels = server.targets().map { it.label }.toSet()
                Outages.from(HistoryDb.get(ctx).list(500, serverId)) { _, t -> t in labels }
            }.getOrDefault(emptyList())
        }.take(20)
    }
    val health = Health.of(server, results)
    val busy = server.id in checking

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(server.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, "Edit server") }
                    IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Default.Delete, "Delete server") }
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
                            Text(server.host, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Button(
                    onClick = { Engine.checkNow(ctx, server.id) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(48.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Checking…")
                    } else {
                        Icon(Icons.Default.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Check now")
                    }
                }
                SectionTitle("Checks")
            }
            items(server.targets(), key = { it.code }) { t ->
                val r = results[CheckResult.key(server.id, t)]
                val h = Health.of(r)
                ListItem(
                    leadingContent = { StatusIcon(h, 22.dp) },
                    headlineContent = { Text(t.label) },
                    supportingContent = {
                        Text(
                            when {
                                r == null -> "Not checked yet"
                                else -> r.detail + " · " + Format.ago(r.time, now)
                            },
                            color = if (h == Health.Down || h == Health.Warn) healthColor(h) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailingContent = {
                        if (r != null && r.ok && r.ms != null) Text("${r.ms} ms", style = MaterialTheme.typography.labelLarge)
                    },
                )
            }
            item { SectionTitle("Recent outages") }
            if (outages.isEmpty()) {
                item {
                    Text(
                        "No outages recorded.",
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
            title = { Text("Delete ${server.name}?") },
            text = { Text("Its checks stop. Recorded history is kept. You can undo for a few seconds.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete(server) }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun OutageRow(o: Outage, now: Long, showServer: Boolean) {
    val ongoing = o.end == null
    ListItem(
        leadingContent = { StatusIcon(if (ongoing) Health.Down else Health.Up, 22.dp) },
        headlineContent = {
            Text(
                if (showServer) "${o.serverName} · ${o.target}" else o.target,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = {
            val text = if (ongoing) "Down since ${Format.clock(o.start)} · ${Format.duration(now - o.start)} · ${o.detail}"
            else "Down ${Format.clock(o.start)} → ${Format.clock(o.end!!)} · ${Format.duration(o.end - o.start)} · ${o.detail}"
            Text(text, color = if (ongoing) healthColor(Health.Down) else MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            Text(Format.day(o.start, now), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}
