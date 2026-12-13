package com.samaliyan.portwatch

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen() {
    val ctx = LocalContext.current
    val version by Live.historyVersion.collectAsState()
    val servers by Live.servers.collectAsState()
    var outagesOnly by rememberSaveable { mutableStateOf(true) }
    var serverFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var serverMenu by remember { mutableStateOf(false) }
    val now = rememberNow(10_000)

    // Read on a background thread; null while loading.
    val events by produceState<List<Event>?>(null, version, serverFilter) {
        value = withContext(Dispatchers.IO) { runCatching { HistoryDb.get(ctx).list(2000, serverFilter) }.getOrDefault(emptyList()) }
    }
    val outages = remember(events, servers) {
        events?.let { ev -> Outages.from(ev) { id, t -> servers.any { s -> s.id == id && s.targets().any { it.label == t } } } }
    }

    // Names for the filter: current servers plus any server that only exists in history.
    val names = remember(servers, events) {
        val m = LinkedHashMap<String, String>()
        servers.forEach { m[it.id] = it.name }
        events?.forEach { if (it.serverId !in m) m[it.serverId] = it.serverName }
        m
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text("History") }) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(selected = outagesOnly, onClick = { outagesOnly = true }, label = { Text("Outages") })
                FilterChip(selected = !outagesOnly, onClick = { outagesOnly = false }, label = { Text("All changes") })
                Box {
                    FilterChip(
                        selected = serverFilter != null,
                        onClick = { serverMenu = true },
                        label = {
                            Text(
                                serverFilter?.let { names[it] } ?: "All servers",
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp),
                            )
                        },
                        trailingIcon = { Icon(Icons.Default.ArrowDropDown, null) },
                    )
                    DropdownMenu(expanded = serverMenu, onDismissRequest = { serverMenu = false }) {
                        DropdownMenuItem(text = { Text("All servers") }, onClick = { serverFilter = null; serverMenu = false })
                        names.forEach { (id, n) ->
                            DropdownMenuItem(text = { Text(n) }, onClick = { serverFilter = id; serverMenu = false })
                        }
                    }
                }
            }

            val list = events
            when {
                list == null -> Box(Modifier.fillMaxWidth().padding(32.dp)) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                outagesOnly -> {
                    val o = outages.orEmpty()
                    if (o.isEmpty()) Empty("No outages recorded. When a check goes down and comes back, it shows here.")
                    else LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                        o.groupBy { Format.day(it.start, now) }.forEach { (day, rows) ->
                            stickyHeader(key = "h$day") { DayHeader(day) }
                            items(rows) { OutageRow(it, now, showServer = true) }
                        }
                    }
                }
                else -> {
                    if (list.isEmpty()) Empty("No changes yet. Every switch between up and down is recorded here.")
                    else LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                        list.groupBy { Format.day(it.time, now) }.forEach { (day, rows) ->
                            stickyHeader(key = "h$day") { DayHeader(day) }
                            items(rows) { e ->
                                val h = if (e.ok) Health.Up else Health.Down
                                ListItem(
                                    leadingContent = { StatusIcon(h, 22.dp) },
                                    headlineContent = { Text("${e.serverName} · ${e.target}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    supportingContent = {
                                        Text(
                                            if (e.ok) "Up · ${e.detail}" else "Down · ${e.detail}",
                                            color = if (e.ok) MaterialTheme.colorScheme.onSurfaceVariant else healthColor(Health.Down),
                                        )
                                    },
                                    trailingContent = {
                                        Text(Format.clockSec(e.time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayHeader(day: String) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Text(
            day, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun Empty(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(24.dp),
    )
}
