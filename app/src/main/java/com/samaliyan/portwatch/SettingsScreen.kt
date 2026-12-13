package com.samaliyan.portwatch

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private val INTERVALS = listOf(30, 60, 300, 900, 3600)
private val TIMEOUTS = listOf(1000, 2000, 3000, 5000, 10000)
private val FAILURES = listOf(1, 2, 3, 5)
private val REPEATS = listOf(0, 15, 30, 60, 120)

/** Which settings dialog is open. Saved, so an open dialog survives rotation. */
private enum class Dialog { None, Interval, Clear, QuietFrom, QuietTo, Hosts, Telegram, Webhook, ShareQr, Scan }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onShowUpdate: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val settings by Live.settings.collectAsState()
    val remote by Live.remote.collectAsState()
    val monitoring by Live.monitoring.collectAsState()
    val servers by Live.servers.collectAsState()
    val update by Live.update.collectAsState()
    val lang = Lang.setting
    val tick by Resumed.tick.collectAsState()
    val toggle = rememberMonitorToggle()

    val alertsOn = remember(tick) { Notifier.alertsEnabled(ctx) }
    val batteryOk = remember(tick) { isIgnoringBattery(ctx) }
    var dialog by rememberSaveable { mutableStateOf(Dialog.None) }
    var updateStatus by rememberSaveable { mutableStateOf<String?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    // Where the camera writes; saveable, so the app being killed while the camera is open loses nothing.
    var photoPath by rememberSaveable { mutableStateOf<String?>(null) }

    fun apply(s: Settings) {
        val intervalChanged = s.intervalSec != settings.intervalSec
        Store.saveSettings(ctx, s)
        if (intervalChanged) MonitorService.kick(ctx) else if (monitoring) Notifier.refreshMonitor(ctx)
    }

    fun importScanned(text: String?) {
        val list = text?.let { Share.decode(it) }
        if (list != null) Live.pendingImport.value = list
        else scope.launch {
            snackbar.showSnackbar(if (text == null) t("No QR code found in the picture.") else t("This QR code is not from PortWatch."))
        }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    val bytes = Share.fileJson(Store.servers()).toByteArray()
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
            snackbar.showSnackbar(if (ok) t("Exported %d servers", Store.servers().size) else t("Could not save the file"))
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    val bytes = ctx.contentResolver.openInputStream(uri)?.use { s ->
                        // A server list is a few kB; a huge file is something else and would exhaust memory.
                        readAtMost(s, 5_000_000) ?: return@withContext t("This is not a PortWatch file")
                    } ?: return@withContext t("Could not read the file")
                    val text = bytes.toString(Charsets.UTF_8)
                    val arr = text.trim().let { s -> if (s.startsWith("{")) JSONObject(s).optJSONArray("servers")?.toString() else s }
                    val parsed = ServerJson.decode(arr)
                    if (parsed.broken || (parsed.servers.isEmpty() && parsed.lost == 0)) return@withContext t("No servers found in the file")
                    val usable = parsed.servers.filter { Share.sane(it) }
                    val added = withContext(Dispatchers.Main) { Store.merge(ctx, usable) }
                    val skipped = usable.size - added
                    listOfNotNull(
                        t("Imported %d server(s)", added),
                        if (skipped > 0) t("%d already here", skipped) else null,
                        (parsed.lost + parsed.servers.size - usable.size).takeIf { it > 0 }?.let { t("%d unreadable", it) },
                    ).joinToString(t(", "))
                } catch (_: Exception) {
                    t("This is not a PortWatch file")
                }
            }
            snackbar.showSnackbar(msg)
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val path = photoPath ?: return@rememberLauncherForActivityResult
        photoPath = null
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                val f = File(path)
                try {
                    if (taken) Qr.read(f) else null
                } finally {
                    f.delete()
                }
            }
            if (taken) importScanned(text)
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.use { s -> Qr.read(s.readBytes()) } }.getOrNull()
            }
            importScanned(text)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = { TopAppBar(title = { Text(t("Settings")) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SectionTitle(t("Monitoring"))
            SwitchRow(
                t("Background monitoring"),
                if (servers.isEmpty() && !monitoring) t("Add a server first") else t("Checks run and alerts arrive while this is on"),
                monitoring, toggle, enabled = monitoring || servers.isNotEmpty(),
            )
            Label(t("Check every"))
            Chips {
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
                    onClick = { dialog = Dialog.Interval },
                    label = { Text(if (custom) t("Custom: %s", Format.interval(settings.intervalSec)) else t("Custom…")) },
                )
            }
            Label(t("Timeout per check"))
            Chips {
                TIMEOUTS.forEach { v ->
                    FilterChip(
                        selected = settings.timeoutMs == v,
                        onClick = { apply(settings.copy(timeoutMs = v)) },
                        label = { Text(t("%ds", v / 1000)) },
                    )
                }
            }
            Hint(t("Longer timeouts suit slow or far-away servers. A failed check is retried once before it counts as down."))
            SwitchRow(
                t("Check the internet first"),
                t("When something fails, test a few well-known servers. If none answers, the problem is your connection and nothing is alerted."),
                settings.internetCheck, { apply(settings.copy(internetCheck = it)) },
            )
            if (settings.internetCheck) {
                ActionRow(t("Reference servers"), Tr.iso(settings.internetHosts)) { dialog = Dialog.Hosts }
            }

            SectionTitle(t("Alerts"))
            Label(t("Alert after"))
            Chips {
                FAILURES.forEach { n ->
                    FilterChip(
                        selected = settings.failuresToAlert == n,
                        onClick = { apply(settings.copy(failuresToAlert = n)) },
                        label = { Text(if (n == 1) t("First failure") else t("%d failures in a row", n)) },
                    )
                }
            }
            Hint(t("Waiting for more failures avoids alerts for short hiccups, but a real outage is reported later."))
            Label(t("Remind while down"))
            Chips {
                REPEATS.forEach { m ->
                    FilterChip(
                        selected = settings.repeatMin == m,
                        onClick = { apply(settings.copy(repeatMin = m)) },
                        label = { Text(if (m == 0) t("Never") else t("Every %s", Format.interval(m * 60))) },
                    )
                }
            }
            SwitchRow(
                t("Recovery alerts"), t("Also notify when a server is back up"),
                settings.notifyRecovery, { apply(settings.copy(notifyRecovery = it)) },
            )
            SwitchRow(
                t("Quiet hours"),
                if (settings.quiet && settings.quietFrom == settings.quietTo) t("Start and end are the same, so alerts are never silenced")
                else if (settings.quiet) t("Alerts arrive without sound from %s to %s", Format.minutes(settings.quietFrom), Format.minutes(settings.quietTo))
                else t("Alerts arrive without sound at night"),
                settings.quiet, { apply(settings.copy(quiet = it)) },
            )
            if (settings.quiet) {
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { dialog = Dialog.QuietFrom }) { Text(t("From %s", Format.minutes(settings.quietFrom))) }
                    OutlinedButton(onClick = { dialog = Dialog.QuietTo }) { Text(t("To %s", Format.minutes(settings.quietTo))) }
                }
            }

            SectionTitle(t("Alerts elsewhere"))
            StatusRow(
                t("Telegram"),
                if (remote.telegramOn) t("On · chat %s", remote.telegramChat) else t("Off · get alerts in a Telegram chat"),
                ok = remote.telegramOn, neutral = !remote.telegramOn,
                action = if (remote.telegramOn) t("Change") else t("Set up"),
                onAction = { dialog = Dialog.Telegram },
            )
            StatusRow(
                t("Webhook"),
                if (remote.webhookOn) t("On · %s", Uri.parse(remote.webhookUrl).host ?: remote.webhookUrl)
                else t("Off · send alerts to your own server as JSON"),
                ok = remote.webhookOn, neutral = !remote.webhookOn,
                action = if (remote.webhookOn) t("Change") else t("Set up"),
                onAction = { dialog = Dialog.Webhook },
            )
            Hint(t("Sent over the normal connection, also while a VPN is on. Muted servers send nothing."))

            SectionTitle(t("Reliability"))
            StatusRow(
                t("Alerts"),
                if (alertsOn) t("On") else t("Off: you will not be told when a server goes down"),
                ok = alertsOn,
                action = if (alertsOn) t("Settings") else t("Turn on"),
                onAction = { safeStart(ctx, notificationSettingsIntent(ctx)) },
            )
            StatusRow(
                t("Battery"),
                if (batteryOk) t("Unrestricted: checks run on time") else t("Optimized: Android may delay or stop checks"),
                ok = batteryOk,
                action = if (batteryOk) null else t("Allow"),
                onAction = { safeStart(ctx, ignoreBatteryIntent(ctx)) },
            )
            Hint(t("While monitoring is on, PortWatch keeps the phone's processor awake so checks run on time even with the screen off. A longer interval uses less battery."))

            SectionTitle(t("Language"))
            Chips {
                Language.entries.forEach { l ->
                    FilterChip(
                        selected = lang == l,
                        onClick = { if (lang != l) Store.setLanguage(ctx, l) },
                        label = {
                            Text(
                                when (l) {
                                    Language.System -> t("Phone language")
                                    Language.English -> "English"
                                    Language.Persian -> "فارسی"
                                }
                            )
                        },
                    )
                }
            }

            SectionTitle(t("Data"))
            ActionRow(t("Share servers by QR code"), t("Copy your server list to another phone")) {
                if (Store.servers().isEmpty()) scope.launch { snackbar.showSnackbar(t("Add a server first")) } else dialog = Dialog.ShareQr
            }
            ActionRow(t("Scan QR code"), t("Add servers shared from another phone")) { dialog = Dialog.Scan }
            ActionRow(t("Export servers"), t("Save your server list to a file")) { exporter.launch("portwatch-servers.json") }
            ActionRow(t("Import servers"), t("Add servers from an exported file")) { importer.launch(arrayOf("application/json", "text/*", "*/*")) }
            ActionRow(t("Clear history"), t("Delete recorded up/down changes, response times and uptime")) { dialog = Dialog.Clear }

            SectionTitle(t("About"))
            ActionRow(
                t("Version %s", Updater.currentVersion),
                when {
                    update != null -> t("Version %s is available. Tap to update.", update!!.version)
                    checkingUpdate -> t("Checking for updates…")
                    updateStatus != null -> updateStatus!!
                    else -> t("Tap to check for updates")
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
                            } else updateStatus = t("You have the latest version")
                        } catch (_: Updater.RateLimited) {
                            updateStatus = t("GitHub is busy. Try again in an hour.")
                        } catch (_: Exception) {
                            updateStatus = t("Could not reach GitHub. Check the connection.")
                        } finally {
                            checkingUpdate = false
                        }
                    }
                }
            }
        }
    }

    val close = { dialog = Dialog.None }
    when (dialog) {
        Dialog.None -> {}
        Dialog.Interval -> IntervalDialog(settings.intervalSec, close) { apply(settings.copy(intervalSec = it)); close() }
        Dialog.QuietFrom -> TimeDialog(t("Quiet from"), settings.quietFrom, close) { apply(settings.copy(quietFrom = it)); close() }
        Dialog.QuietTo -> TimeDialog(t("Quiet until"), settings.quietTo, close) { apply(settings.copy(quietTo = it)); close() }
        Dialog.Hosts -> HostsDialog(settings.internetHosts, close) { apply(settings.copy(internetHosts = it)); close() }
        Dialog.Telegram -> TelegramDialog(remote, close) { Store.saveRemote(ctx, it); close() }
        Dialog.Webhook -> WebhookDialog(remote, close) { Store.saveRemote(ctx, it); close() }
        Dialog.ShareQr -> QrDialog(Store.servers(), close)
        Dialog.Scan -> AlertDialog(
            onDismissRequest = close,
            title = { Text(t("Scan QR code")) },
            text = { Text(t("Take a photo of the QR code on the other phone, or choose a screenshot of it.")) },
            confirmButton = {
                TextButton(onClick = {
                    close()
                    val dir = File(ctx.cacheDir, "qr").apply { mkdirs() }
                    val f = File(dir, "scan.jpg")
                    photoPath = f.path
                    try {
                        camera.launch(FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f))
                    } catch (_: Exception) {
                        photoPath = null
                        scope.launch { snackbar.showSnackbar(t("No camera app found. Choose a picture instead.")) }
                    }
                }) { Text(t("Take photo")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    close()
                    try {
                        picker.launch("image/*")
                    } catch (_: Exception) {
                        scope.launch { snackbar.showSnackbar(t("No app found to choose a picture.")) }
                    }
                }) { Text(t("Choose picture")) }
            },
        )
        Dialog.Clear -> AlertDialog(
            onDismissRequest = close,
            title = { Text(t("Clear history?")) },
            text = { Text(t("All recorded up/down changes, response times and uptime will be deleted. Current status is kept.")) },
            confirmButton = {
                TextButton(onClick = {
                    close()
                    scope.launch {
                        withContext(Dispatchers.IO) { HistoryDb.get(ctx).clear() }
                        Live.historyVersion.value++
                        snackbar.showSnackbar(t("History cleared"))
                    }
                }) { Text(t("Clear"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = close) { Text(t("Cancel")) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun IntervalDialog(current: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current.toString()) }
    val v = Input.digits(text).trim().toIntOrNull()
    val bad = v == null || v !in Store.MIN_INTERVAL..Store.MAX_INTERVAL
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Check every")) },
        text = {
            OutlinedTextField(
                text, { text = it }, label = { Text(t("Seconds")) }, singleLine = true, textStyle = ltrText, isError = bad,
                supportingText = { Text(t("From %d seconds to 24 hours (%d)", Store.MIN_INTERVAL, Store.MAX_INTERVAL)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = { TextButton(enabled = !bad, onClick = { onSave(v!!) }) { Text(t("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(title: String, minutes: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    val state = rememberTimePickerState(initialHour = minutes / 60, initialMinute = minutes % 60, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { TimePicker(state) },
        confirmButton = { TextButton(onClick = { onSave(state.hour * 60 + state.minute) }) { Text(t("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } },
    )
}

@Composable
private fun HostsDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Reference servers")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(t("Well-known servers that are almost never down. The internet counts as working when any of them answers."))
                OutlinedTextField(
                    text, { text = it; error = null }, label = { Text(t("host:port, separated by commas")) }, textStyle = ltrText,
                    isError = error != null, supportingText = error?.let { e -> { Text(e) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { text = Settings.DEFAULT_INTERNET_HOSTS; error = null }, contentPadding = PaddingValues(0.dp)) {
                    Text(t("Use defaults"))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when (val r = Input.hostPorts(text)) {
                    is Input.Parsed.Ok -> onSave(r.value.joinToString(", ") { (h, p) -> if (':' in h) "[$h]:$p" else "$h:$p" })
                    is Input.Parsed.Error -> error = r.message
                }
            }) { Text(t("Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } },
    )
}

/** Shared by the Telegram and webhook dialogs: Save, Remove and a Test that reports its result in place. */
@Composable
private fun RemoteDialog(
    title: String,
    on: Boolean,
    build: () -> RemoteSettings?,
    onDismiss: () -> Unit,
    onSave: (RemoteSettings) -> Unit,
    onRemove: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        enabled = !testing,
                        onClick = {
                            val r = build() ?: return@OutlinedButton
                            testing = true
                            result = null
                            scope.launch {
                                val err = Remote.test(r)
                                result = if (err == null) true to t("Test message sent.") else false to err
                                testing = false
                            }
                        },
                    ) { Text(t("Send test")) }
                    if (testing) {
                        Spacer(Modifier.width(12.dp))
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                result?.let { (ok, msg) ->
                    Text(
                        msg, style = MaterialTheme.typography.bodySmall,
                        color = if (ok) healthColor(Health.Up) else MaterialTheme.colorScheme.error,
                    )
                }
                if (on) TextButton(onClick = onRemove, contentPadding = PaddingValues(0.dp)) {
                    Text(t("Turn off and remove"), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = { build()?.let(onSave) }) { Text(t("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } },
    )
}

@Composable
private fun TelegramDialog(current: RemoteSettings, onDismiss: () -> Unit, onSave: (RemoteSettings) -> Unit) {
    val tokenState = rememberTextFieldState(current.telegramToken)
    var chat by rememberSaveable { mutableStateOf(current.telegramChat) }
    var show by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    RemoteDialog(
        title = t("Telegram alerts"),
        on = current.telegramOn,
        build = {
            val tk = tokenState.text.toString().trim()
            val ch = Input.digits(chat).trim()
            when {
                !TELEGRAM_TOKEN.matches(tk) -> { error = t("The token looks like 123456789:AAE… (from @BotFather)."); null }
                !TELEGRAM_CHAT.matches(ch) -> { error = t("The chat id is a number, or @name for a public channel."); null }
                else -> { error = null; current.copy(telegramToken = tk, telegramChat = ch) }
            }
        },
        onDismiss = onDismiss,
        onSave = onSave,
        onRemove = { onSave(current.copy(telegramToken = "", telegramChat = "")) },
    ) {
        Text(
            t("1. In Telegram, create a bot with @BotFather and copy its token.\n2. Send any message to your bot.\n3. Find your chat id, for example with @userinfobot.\nThe token stays on this phone and is never exported."),
            style = MaterialTheme.typography.bodyMedium,
        )
        LaunchedEffect(tokenState.text) { error = null }
        OutlinedSecureTextField(
            tokenState, label = { Text(t("Bot token")) }, textStyle = ltrText,
            textObfuscationMode = if (show) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
            trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) t("Hide") else t("Show")) } },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            chat, { chat = it; error = null }, label = { Text(t("Chat id")) }, singleLine = true, textStyle = ltrText,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth(),
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

val TELEGRAM_TOKEN = Regex("^\\d+:[A-Za-z0-9_-]{30,}$")
val TELEGRAM_CHAT = Regex("^(-?\\d+|@[A-Za-z][A-Za-z0-9_]{3,})$")

@Composable
private fun WebhookDialog(current: RemoteSettings, onDismiss: () -> Unit, onSave: (RemoteSettings) -> Unit) {
    var url by rememberSaveable { mutableStateOf(current.webhookUrl) }
    var error by remember { mutableStateOf<String?>(null) }
    RemoteDialog(
        title = t("Webhook"),
        on = current.webhookOn,
        build = {
            val u = url.trim()
            val parsed = runCatching { java.net.URI(u) }.getOrNull()
            if (parsed == null || parsed.scheme?.lowercase() !in setOf("http", "https") || parsed.host.isNullOrEmpty()) {
                error = t("Enter a full address that starts with https://")
                null
            } else {
                error = null
                current.copy(webhookUrl = u)
            }
        },
        onDismiss = onDismiss,
        onSave = onSave,
        onRemove = { onSave(current.copy(webhookUrl = "")) },
    ) {
        Text(
            t("Each alert is sent as a JSON POST with the event, server, checks and a ready-made text field. Works with Slack, Discord (add /slack to the URL), Home Assistant and your own scripts."),
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            url, { url = it; error = null }, label = { Text(t("URL")) }, textStyle = ltrText, placeholder = { Text("https://") }, singleLine = true,
            isError = error != null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth(),
        )
        if (url.trim().startsWith("http://", ignoreCase = true)) {
            Text(t("Without https, alerts travel unencrypted."), style = MaterialTheme.typography.bodySmall, color = healthColor(Health.Warn))
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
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
private fun StatusRow(title: String, text: String, ok: Boolean, action: String?, onAction: () -> Unit, neutral: Boolean = false) {
    ListItem(
        leadingContent = { StatusIcon(if (neutral) Health.Unknown else if (ok) Health.Up else Health.Warn, 22.dp) },
        supportingContent = { Text(text) },
        trailingContent = { if (action != null) TextButton(onClick = onAction) { Text(action) } },
    ) { Text(title) }
}

@Composable
private fun ActionRow(title: String, text: String, onClick: () -> Unit) {
    ListItem(
        supportingContent = { Text(text) },
        modifier = Modifier.clickable(onClick = onClick),
    ) { Text(title) }
}

/** The whole stream, or null if it is longer than [limit] bytes. (InputStream.readNBytes needs Android 13.) */
fun readAtMost(input: java.io.InputStream, limit: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        out.write(buf, 0, n)
        if (out.size() > limit) return null
    }
}
