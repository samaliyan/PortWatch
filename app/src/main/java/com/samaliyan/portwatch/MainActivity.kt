package com.samaliyan.portwatch

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        Updater.autoCheck(this)
        setContent {
            // A new language rebuilds every screen, so all texts change at once.
            val lang by Lang.setting.collectAsState()
            key(lang) { AppTheme { App() } }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(Notifier.EXTRA_SERVER)?.let { Live.openServer.value = it }
        // A shared server list (QR code or link). Never added without the user's confirmation.
        val data = intent?.dataString
        if (intent?.action == Intent.ACTION_VIEW && data != null && data.startsWith("portwatch:", ignoreCase = true)) {
            val list = Share.decode(data)
            if (list != null) Live.pendingImport.value = list else Live.notice.value = t("This link does not contain a server list.")
        }
    }

    override fun onStart() {
        super.onStart()
        // Resumes monitoring if Android refused to start it in the background earlier.
        if (Store.monitoring(this)) MonitorService.start(this)
    }

    override fun onResume() {
        super.onResume()
        Live.net.value = Net.state(this)
        Resumed.tick.value++
    }
}

/** Bumped on every resume, so screens re-read system state (notification and battery settings). */
object Resumed {
    val tick = MutableStateFlow(0)
}

enum class Tab {
    Servers, History, Settings;

    val title: String
        get() = when (this) {
            Servers -> t("Servers")
            History -> t("History")
            Settings -> t("Settings")
        }
}

/** Simple saved back stack: "detail/<id>", "edit/<id>", "edit/new". Survives rotation and process death. */
private fun push(stack: String, route: String) = if (stack.isEmpty()) route else "$stack\n$route"
private fun pop(stack: String) = stack.substringBeforeLast('\n', "")
private fun top(stack: String) = stack.substringAfterLast('\n').ifEmpty { null }

@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableStateOf(Tab.Servers) }
    var stack by rememberSaveable { mutableStateOf("") }
    var showUpdate by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val openServer by Live.openServer.collectAsState()
    val notice by Live.notice.collectAsState()
    val pendingImport by Live.pendingImport.collectAsState()

    LaunchedEffect(notice) {
        val n = notice ?: return@LaunchedEffect
        Live.notice.value = null
        snackbar.showSnackbar(n)
    }

    LaunchedEffect(openServer) {
        val id = openServer ?: return@LaunchedEffect
        if (Store.servers().any { it.id == id }) {
            tab = Tab.Servers
            stack = "detail/$id"
        }
        Live.openServer.value = null
    }

    BackHandler(enabled = stack.isNotEmpty() || tab != Tab.Servers) {
        if (stack.isNotEmpty()) stack = pop(stack) else tab = Tab.Servers
    }

    fun deleteServer(s: Server) {
        val before = Store.servers()
        val index = before.indexOfFirst { it.id == s.id }
        if (index < 0) return
        val after = before.filter { it.id != s.id }
        val wasMonitoring = Live.monitoring.value
        // Clean up right away; Undo simply adds the server back and checks it again.
        Store.saveServers(ctx, after)
        Engine.serverDeleted(ctx, s)
        if (after.isEmpty() && wasMonitoring) MonitorService.stop(ctx)
        scope.launch {
            val r = snackbar.showSnackbar(t("Deleted %s", s.name), actionLabel = t("Undo"), duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed && Store.servers().none { it.id == s.id }) {
                val list = Store.servers().toMutableList()
                list.add(index.coerceAtMost(list.size), s)
                Store.saveServers(ctx, list)
                if (wasMonitoring && !Live.monitoring.value) MonitorService.start(ctx)
                Engine.checkNow(ctx, s.id)
            }
        }
    }

    val route = top(stack)
    when {
        route?.startsWith("detail/") == true -> {
            val id = route.removePrefix("detail/")
            DetailScreen(
                serverId = id,
                onBack = { stack = pop(stack) },
                onEdit = { stack = push(stack, "edit/$id") },
                onDelete = { s -> stack = ""; deleteServer(s) },
            )
        }
        route?.startsWith("edit/") == true -> {
            val id = route.removePrefix("edit/").takeIf { it != "new" }
            EditorScreen(
                serverId = id,
                onClose = { stack = pop(stack) },
                onSaved = { s ->
                    stack = pop(stack)
                    Engine.checkNow(ctx, s.id)
                },
            )
        }
        else -> Scaffold(
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = {
                                Icon(
                                    when (t) {
                                        Tab.Servers -> Icons.Default.Home
                                        Tab.History -> Icons.AutoMirrored.Filled.List
                                        Tab.Settings -> Icons.Default.Settings
                                    }, null
                                )
                            },
                            label = { Text(t.title) },
                        )
                    }
                }
            },
        ) { pad ->
            Box(Modifier.padding(pad)) {
                when (tab) {
                    Tab.Servers -> ServersScreen(
                        snackbar = snackbar,
                        onOpen = { stack = push(stack, "detail/$it") },
                        onAdd = { stack = push(stack, "edit/new") },
                        onShowUpdate = { showUpdate = true },
                    )
                    Tab.History -> HistoryScreen()
                    Tab.Settings -> SettingsScreen(onShowUpdate = { showUpdate = true })
                }
            }
        }
    }

    val update by Live.update.collectAsState()
    val u = update
    if (showUpdate && u != null) UpdateDialog(u, onDismiss = { showUpdate = false })
    pendingImport?.let { list -> ImportDialog(list) }
}

/** Confirms servers from a QR code or link before they are added. */
@Composable
fun ImportDialog(list: List<Server>) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = { Live.pendingImport.value = null },
        title = { Text(if (list.size == 1) t("Add this server?") else t("Add %d servers?", list.size)) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                list.forEach { s ->
                    Column {
                        Text(s.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            s.host + " · " + s.targets().joinToString(t(", ")) { Tr.label(it.label) },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val added = Store.merge(ctx, list)
                Live.pendingImport.value = null
                Live.notice.value = if (added == list.size) t("Added %d server(s)", added)
                else t("Added %d server(s), %d already here", added, list.size - added)
                if (added > 0) Engine.checkNow(ctx)
            }) { Text(t("Add")) }
        },
        dismissButton = { TextButton(onClick = { Live.pendingImport.value = null }) { Text(t("Cancel")) } },
    )
}

// ───────────────────────── Monitoring switch with permission onboarding ─────────────────────────

/**
 * Turning monitoring on asks, in order and only when needed: notification permission (so alerts can
 * arrive), then a short explanation of battery optimization. Returns the function to call.
 */
@Composable
fun rememberMonitorToggle(): (Boolean) -> Unit {
    val ctx = LocalContext.current
    var askBattery by remember { mutableStateOf(false) }

    fun afterPermission() {
        MonitorService.start(ctx)
        if (!isIgnoringBattery(ctx) && !Store.batteryAsked(ctx)) {
            Store.setBatteryAsked(ctx)
            askBattery = true
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission() }

    if (askBattery) {
        AlertDialog(
            onDismissRequest = { askBattery = false },
            title = { Text(t("Keep monitoring reliable")) },
            text = {
                Text(
                    t("Android may pause apps in the background to save battery, which can delay or stop checks. Allow PortWatch to run without battery restrictions for on-time alerts.")
                )
            },
            confirmButton = {
                TextButton(onClick = { askBattery = false; safeStart(ctx, ignoreBatteryIntent(ctx)) }) { Text(t("Allow")) }
            },
            dismissButton = { TextButton(onClick = { askBattery = false }) { Text(t("Not now")) } },
        )
    }

    return { on ->
        if (!on) MonitorService.stop(ctx)
        else if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else afterPermission()
    }
}

// ───────────────────────── Update ─────────────────────────

@Composable
fun UpdateDialog(info: UpdateInfo, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val state by Updater.download.collectAsState()
    var installTried by rememberSaveable { mutableStateOf(false) }

    // After the user allows installs from PortWatch, come back and install right away.
    val allowLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val s = Updater.download.value
        if (s is DownloadState.Done && Updater.canInstall(ctx)) Updater.install(ctx, s.file)
    }

    fun install(f: java.io.File) {
        installTried = true
        if (Updater.canInstall(ctx)) Updater.install(ctx, f)
        else allowLauncher.launch(Updater.allowInstallIntent(ctx))
    }

    // Open the installer as soon as the download finishes (once).
    LaunchedEffect(state) {
        val s = state
        if (s is DownloadState.Done && !installTried) install(s.file)
    }

    val running = state is DownloadState.Running
    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(t("Update to %s", info.version)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(t("You have version %s.", Updater.currentVersion), style = MaterialTheme.typography.bodyMedium)
                if (info.notes.isNotBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.heightIn(max = 220.dp),
                    ) {
                        Text(
                            plainNotes(info.notes),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.verticalScroll(rememberScrollState()).padding(12.dp),
                        )
                    }
                }
                when (val s = state) {
                    is DownloadState.Running -> {
                        if (s.progress < 0f) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                        Text(
                            if (s.progress < 0f) t("Downloading…") else t("Downloading… %d%%", (s.progress * 100).toInt()),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    is DownloadState.Done -> Text(
                        t("Downloaded and verified."), style = MaterialTheme.typography.bodySmall, color = LocalStatus.current.up,
                    )
                    is DownloadState.Failed -> Text(Tr.detail(s.message), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    DownloadState.Idle -> {}
                }
            }
        },
        confirmButton = {
            val s = state
            TextButton(
                enabled = !running,
                onClick = {
                    if (s is DownloadState.Done) install(s.file) else Updater.startDownload(ctx, info)
                },
            ) {
                Text(
                    when (s) {
                        is DownloadState.Done -> t("Install")
                        is DownloadState.Failed -> t("Retry")
                        else -> t("Update")
                    }
                )
            }
        },
        dismissButton = {
            Row {
                if (!running && state !is DownloadState.Done) {
                    TextButton(onClick = {
                        Store.setSkippedVersion(ctx, info.version)
                        Live.update.value = null
                        onDismiss()
                    }) { Text(t("Skip")) }
                }
                TextButton(enabled = !running, onClick = onDismiss) { Text(t("Later")) }
            }
        },
    )
}

/** Release notes are Markdown; show them as plain text. */
private fun plainNotes(md: String): String = md.lines().joinToString("\n") { line ->
    line.trimStart().removePrefix("#").removePrefix("#").removePrefix("#").trimStart()
        .replace("**", "").replace("`", "")
        .let { if (it.startsWith("- ") || it.startsWith("* ")) "• " + it.substring(2) else it }
}.trim()
