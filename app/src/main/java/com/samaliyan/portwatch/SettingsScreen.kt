package com.samaliyan.portwatch

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val INTERVALS = listOf(30, 60, 300, 900, 3600)
private val TIMEOUTS = listOf(1000, 2000, 3000, 5000, 10000)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onShowUpdate: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val settings by Live.settings.collectAsState()
    val monitoring by Live.monitoring.collectAsState()
    val servers by Live.servers.collectAsState()
    val update by Live.update.collectAsState()
    val tick by Resumed.tick.collectAsState()
    val toggle = rememberMonitorToggle()

    val alertsOn = remember(tick) { Notifier.alertsEnabled(ctx) }
    val batteryOk = remember(tick) { isIgnoringBattery(ctx) }
    var customInterval by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var updateStatus by rememberSaveable { mutableStateOf<String?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }

    fun apply(s: Settings) {
        val intervalChanged = s.intervalSec != settings.intervalSec
        Store.saveSettings(ctx, s)
        if (intervalChanged) MonitorService.kick(ctx) else if (monitoring) Notifier.refreshMonitor(ctx)
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val json = JSONObject().put("app", "PortWatch").put("format", 1)
                        .put("servers", org.json.JSONArray(ServerJson.encode(Store.servers())))
                    val bytes = json.toString(2).toByteArray()
                    // "wt" truncates an existing file; some providers (Drive) only accept "w".
                    val out = try {
                        ctx.contentResolver.openOutputStream(uri, "wt")
                    } catch (_: Exception) {
                        ctx.contentResolver.openOutputStream(uri, "w")
                    }
                    out?.use { it.write(bytes) } != null
                } catch (_: Exception) {
                    false
                }
            }
            snackbar.showSnackbar(if (ok) "Exported ${Store.servers().size} servers" else "Could not save the file")
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                        ?: return@withContext "Could not read the file"
                    val arr = text.trim().let { t -> if (t.startsWith("{")) JSONObject(t).optJSONArray("servers")?.toString() else t }
                    val parsed = ServerJson.decode(arr)
                    if (parsed.broken || (parsed.servers.isEmpty() && parsed.lost == 0)) return@withContext "No servers found in the file"
                    val current = Store.servers()
                    val sameTargets = { a: Server, b: Server -> a.host == b.host && a.targets().map { it.code } == b.targets().map { it.code } }
                    val added = parsed.servers
                        .filter { n -> current.none { sameTargets(it, n) } }
                        .map { n -> if (current.any { it.id == n.id }) n.copy(id = java.util.UUID.randomUUID().toString()) else n }
                    withContext(Dispatchers.Main) { Store.saveServers(ctx, current + added) }
                    buildString {
                        append("Imported ${added.size} server(s)")
                        val skipped = parsed.servers.size - added.size
                        if (skipped > 0) append(", $skipped already here")
                        if (parsed.lost > 0) append(", ${parsed.lost} unreadable")
                    }
                } catch (_: Exception) {
                    "This is not a PortWatch file"
                }
            }
            snackbar.showSnackbar(msg)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text("Settings") }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SectionTitle("Monitoring")
            SwitchRow(
                "Background monitoring",
                if (servers.isEmpty() && !monitoring) "Add a server first" else "Checks run and alerts arrive while this is on",
                monitoring, toggle, enabled = monitoring || servers.isNotEmpty(),
            )
            Label("Check every")
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                INTERVALS.forEach { v ->
                    FilterChip(
                        selected = settings.intervalSec == v,
                        onClick = { apply(settings.copy(intervalSec = v)) },
                        label = { Text(Format.interval(v)) },
                    )
                }
                val custom = settings.intervalSec !in INTERVALS
                FilterChip(
                    selected = custom,
                    onClick = { customInterval = true },
                    label = { Text(if (custom) "Custom: ${Format.interval(settings.intervalSec)}" else "Custom…") },
                )
            }
            Label("Timeout per check")
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TIMEOUTS.forEach { v ->
                    FilterChip(
                        selected = settings.timeoutMs == v,
                        onClick = { apply(settings.copy(timeoutMs = v)) },
                        label = { Text("${v / 1000}s") },
                    )
                }
            }
            Hint("Longer timeouts suit slow or far-away servers. A failed check is retried once before it counts as down.")
            SwitchRow(
                "Recovery alerts", "Also notify when a server is back up",
                settings.notifyRecovery, { apply(settings.copy(notifyRecovery = it)) },
            )

            SectionTitle("Reliability")
            StatusRow(
                "Alerts",
                if (alertsOn) "On" else "Off: you will not be told when a server goes down",
                ok = alertsOn,
                action = if (alertsOn) "Settings" else "Turn on",
                onAction = { safeStart(ctx, notificationSettingsIntent(ctx)) },
            )
            StatusRow(
                "Battery",
                if (batteryOk) "Unrestricted: checks run on time" else "Optimized: Android may delay or stop checks",
                ok = batteryOk,
                action = if (batteryOk) null else "Allow",
                onAction = { safeStart(ctx, ignoreBatteryIntent(ctx)) },
            )
            Hint(
                "While monitoring is on, PortWatch keeps the phone's processor awake so checks run on time even " +
                    "with the screen off. A longer interval uses less battery."
            )

            SectionTitle("Data")
            ActionRow("Export servers", "Save your server list to a file") { exporter.launch("portwatch-servers.json") }
            ActionRow("Import servers", "Add servers from an exported file") { importer.launch(arrayOf("application/json", "text/*", "*/*")) }
            ActionRow("Clear history", "Delete all recorded up/down changes") { confirmClear = true }

            SectionTitle("About")
            ActionRow(
                "Version ${Updater.currentVersion}",
                when {
                    update != null -> "Version ${update!!.version} is available. Tap to update."
                    checkingUpdate -> "Checking for updates…"
                    updateStatus != null -> updateStatus!!
                    else -> "Tap to check for updates"
                },
            ) {
                if (update != null) onShowUpdate()
                else if (!checkingUpdate) {
                    checkingUpdate = true
                    updateStatus = null
                    scope.launch {
                        try {
                            val u = Updater.findUpdate()
                            Store.setLastUpdateCheck(ctx, System.currentTimeMillis())
                            if (u != null) {
                                Store.setSkippedVersion(ctx, null)
                                Live.update.value = u
                                onShowUpdate()
                            } else updateStatus = "You have the latest version"
                        } catch (_: Updater.RateLimited) {
                            updateStatus = "GitHub is busy. Try again in an hour."
                        } catch (_: Exception) {
                            updateStatus = "Could not reach GitHub. Check the connection."
                        } finally {
                            checkingUpdate = false
                        }
                    }
                }
            }
        }
    }

    if (customInterval) {
        var text by rememberSaveable { mutableStateOf(settings.intervalSec.toString()) }
        val v = Input.digits(text).trim().toIntOrNull()
        val bad = v == null || v !in Store.MIN_INTERVAL..Store.MAX_INTERVAL
        AlertDialog(
            onDismissRequest = { customInterval = false },
            title = { Text("Check every") },
            text = {
                OutlinedTextField(
                    text, { text = it }, label = { Text("Seconds") }, singleLine = true, isError = bad,
                    supportingText = { Text("From ${Store.MIN_INTERVAL} seconds to 24 hours (86400)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                TextButton(enabled = !bad, onClick = { apply(settings.copy(intervalSec = v!!)); customInterval = false }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { customInterval = false }) { Text("Cancel") } },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear history?") },
            text = { Text("All recorded up/down changes will be deleted. Current status is kept.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) { HistoryDb.get(ctx).clear() }
                        Live.historyVersion.value++
                        snackbar.showSnackbar("History cleared")
                    }
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp))
}

@Composable
private fun Hint(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun StatusRow(title: String, text: String, ok: Boolean, action: String?, onAction: () -> Unit) {
    ListItem(
        leadingContent = { StatusIcon(if (ok) Health.Up else Health.Warn, 22.dp) },
        headlineContent = { Text(title) },
        supportingContent = { Text(text) },
        trailingContent = { if (action != null) TextButton(onClick = onAction) { Text(action) } },
    )
}

@Composable
private fun ActionRow(title: String, text: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(text) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
