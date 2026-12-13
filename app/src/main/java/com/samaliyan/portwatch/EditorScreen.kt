package com.samaliyan.portwatch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray

private val PORT_SUGGESTIONS = listOf(
    22 to "SSH", 80 to "HTTP", 443 to "HTTPS", 3389 to "RDP", 3306 to "MySQL", 5432 to "PostgreSQL", 8080 to "Alt HTTP",
)

private fun encodeChecks(list: List<Probe>) = JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
private fun decodeChecks(s: String): List<Probe> = try {
    val a = JSONArray(s)
    (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let { o -> Probe.fromJson(o) } }
} catch (_: Exception) {
    emptyList()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EditorScreen(serverId: String?, onClose: () -> Unit, onSaved: (Server) -> Unit) {
    val ctx = LocalContext.current
    val initial = remember(serverId) { serverId?.let { id -> Store.servers().firstOrNull { it.id == id } } }
    if (serverId != null && initial == null) {
        LaunchedEffect(Unit) { onClose() }
        return
    }

    // rememberSaveable: input survives rotation and the app being killed in the background.
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var host by rememberSaveable { mutableStateOf(initial?.host ?: "") }
    var ping by rememberSaveable { mutableStateOf(initial?.ping ?: true) }
    var portsText by rememberSaveable { mutableStateOf(initial?.ports?.joinToString(", ") ?: "") }
    var checksJson by rememberSaveable { mutableStateOf(encodeChecks(initial?.checks ?: emptyList())) }
    var hostError by rememberSaveable { mutableStateOf<String?>(null) }
    var portsError by rememberSaveable { mutableStateOf<String?>(null) }
    var formError by rememberSaveable { mutableStateOf<String?>(null) }
    var editingCheck by rememberSaveable { mutableStateOf<Int?>(null) } // -1 = new
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    val checks = remember(checksJson) { decodeChecks(checksJson) }

    val parsedHost = (Input.host(host) as? Input.Parsed.Ok)?.value
    val currentPorts = (Input.ports(portsText) as? Input.Parsed.Ok)?.value ?: emptyList()

    val changed = name != (initial?.name ?: "") || host != (initial?.host ?: "") || ping != (initial?.ping ?: true) ||
        currentPorts != (initial?.ports ?: emptyList<Int>()) || checks != (initial?.checks ?: emptyList<Probe>())

    fun close() {
        if (changed) confirmDiscard = true else onClose()
    }
    BackHandler { close() }

    fun save() {
        val h = Input.host(host)
        val p = Input.ports(portsText)
        hostError = (h as? Input.Parsed.Error)?.message
        portsError = (p as? Input.Parsed.Error)?.message
        if (h !is Input.Parsed.Ok || p !is Input.Parsed.Ok) return
        if (!ping && p.value.isEmpty() && checks.isEmpty()) {
            formError = "Turn on Ping, add a port or add a check."
            return
        }
        formError = null
        val n = name.trim().ifEmpty { h.value.host }
        val s = initial?.copy(name = n, host = h.value.host, ports = p.value, ping = ping, checks = checks)
            ?: Server(name = n, host = h.value.host, ports = p.value, ping = ping, checks = checks)
        val list = Store.servers()
        // Read the list fresh: a double tap or a parallel delete must not duplicate or resurrect.
        val updated = if (list.any { it.id == s.id }) list.map { if (it.id == s.id) s else it }
        else if (initial == null) list + s
        else { onClose(); return }
        if (initial != null) Engine.serverEdited(ctx, initial, s)
        Store.saveServers(ctx, updated)
        onSaved(s)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (initial == null) "Add server" else "Edit server") },
                navigationIcon = { IconButton(onClick = { close() }) { Icon(Icons.Default.Close, "Close") } },
                actions = { TextButton(onClick = { save() }) { Text("Save") } },
            )
        },
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    host,
                    { host = it; hostError = null },
                    label = { Text("IP address or hostname") },
                    isError = hostError != null,
                    supportingText = { Text(hostError ?: "Example: 203.0.113.10 or example.com. A pasted URL also works.") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next, autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                // A pasted URL ("https://example.com:8443/health"): offer the matching check.
                parsedHost?.let { ph ->
                    val suggested: Probe? = when (ph.scheme) {
                        "http", "https" -> {
                            val proto = if (ph.scheme == "https") Proto.HTTPS else Proto.HTTP
                            Probe(proto, ph.port ?: proto.defaultPort, (Input.path(ph.path ?: "") as? Input.Parsed.Ok)?.value ?: "")
                        }
                        else -> null
                    }
                    if (ph.host != host.trim().lowercase() || suggested != null) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (suggested != null && checks.none { it.code == suggested.code }) {
                                AssistChip(
                                    onClick = { checksJson = encodeChecks(checks + suggested) },
                                    label = { Text("Add ${suggested.label} check") },
                                    leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(18.dp)) },
                                )
                            } else if (ph.port != null && suggested == null && ph.port !in currentPorts) {
                                AssistChip(
                                    onClick = { portsText = (currentPorts + ph.port).joinToString(", ") },
                                    label = { Text("Add port ${ph.port}") },
                                    leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(18.dp)) },
                                )
                            }
                            AssistChip(onClick = { host = ph.host }, label = { Text("Use ${ph.host}") })
                        }
                    }
                }
                OutlinedTextField(
                    name,
                    { name = it },
                    label = { Text("Name (optional)") },
                    supportingText = { Text("Shown in the list and in alerts. Defaults to the host.") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            SectionTitle("Basic checks")
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(value = ping, role = Role.Switch, onValueChange = { ping = it; formError = null })
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Ping", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Is the machine online? Skipped while a VPN is on.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = ping, onCheckedChange = null)
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    portsText,
                    { portsText = it; portsError = null; formError = null },
                    label = { Text("TCP ports") },
                    placeholder = { Text("22, 443") },
                    isError = portsError != null,
                    supportingText = { Text(portsError ?: "Is the port open? Like \"telnet host port\". Separate with commas.") },
                    singleLine = true,
                    // Phone pad has digits plus "," on most keyboards, including Persian ones.
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PORT_SUGGESTIONS.forEach { (port, label) ->
                        val on = port in currentPorts
                        FilterChip(
                            selected = on,
                            onClick = {
                                val list = if (on) currentPorts - port else currentPorts + port
                                portsText = list.joinToString(", ")
                                portsError = null
                                formError = null
                            },
                            label = { Text("$port $label") },
                        )
                    }
                }
            }

            SectionTitle("Protocol checks")
            Text(
                "Check that a service really answers: websites, certificates, DNS, mail, SSH.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            checks.forEachIndexed { i, c ->
                ListItem(
                    headlineContent = { Text(c.label) },
                    supportingContent = { Text(protoSummary(c), maxLines = 2) },
                    trailingContent = {
                        IconButton(onClick = { checksJson = encodeChecks(checks.filterIndexed { j, _ -> j != i }) }) {
                            Icon(Icons.Default.Delete, "Remove ${c.label}")
                        }
                    },
                    modifier = Modifier.clickable { editingCheck = i },
                )
            }
            OutlinedButton(
                onClick = { editingCheck = -1; formError = null },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add check")
            }
            formError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
    }

    editingCheck?.let { idx ->
        CheckDialog(
            initial = checks.getOrNull(idx),
            existing = checks.filterIndexed { j, _ -> j != idx }.map { it.code }.toSet(),
            onDismiss = { editingCheck = null },
            onSave = { c ->
                checksJson = encodeChecks(if (idx in checks.indices) checks.mapIndexed { j, o -> if (j == idx) c else o } else checks + c)
                editingCheck = null
            },
        )
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

/** Plain explanation of what a check does and when it counts as down. */
fun protoSummary(p: Probe): String = when (p.proto) {
    Proto.UDP -> if (p.expectReply) "Down when the server does not reply."
    else "Down only when the server says the port is closed. Silence counts as up."
    Proto.HTTP -> "Up for status 100–399 or 401. Redirects are not followed."
    Proto.HTTPS -> "Up for status 100–399 or 401" + if (p.insecure) ", any certificate accepted." else " with a valid certificate."
    Proto.TLS -> "TLS handshake" + if (p.insecure) ", any certificate accepted." else " with a valid certificate."
    Proto.DNS -> "Looks up ${p.arg.ifEmpty { Checker.DEFAULT_DNS_NAME }}. Any answer counts as up."
    Proto.SSH, Proto.FTP, Proto.SMTP, Proto.POP3, Proto.IMAP -> "Checks the ${p.proto.title} greeting" +
        if (p.port in setOf(465, 990, 993, 995)) " over TLS." else "."
    else -> ""
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CheckDialog(initial: Probe?, existing: Set<String>, onDismiss: () -> Unit, onSave: (Probe) -> Unit) {
    var protoId by rememberSaveable { mutableStateOf((initial?.proto ?: Proto.HTTPS).id) }
    val proto = Proto.of(protoId) ?: Proto.HTTPS
    var port by rememberSaveable { mutableStateOf((initial?.port ?: proto.defaultPort)?.toString() ?: "") }
    var arg by rememberSaveable { mutableStateOf(initial?.arg ?: "") }
    var insecure by rememberSaveable { mutableStateOf(initial?.insecure ?: false) }
    var expectReply by rememberSaveable { mutableStateOf(initial?.expectReply ?: false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    fun build(): Probe? {
        val p = Input.port(port) ?: run { error = "Port must be a number from 1 to 65535."; return null }
        val a = when {
            proto.hasPath -> when (val r = Input.path(arg)) {
                is Input.Parsed.Ok -> r.value
                is Input.Parsed.Error -> { error = r.message; return null }
            }
            proto.hasName -> when (val r = Input.dnsName(arg)) {
                is Input.Parsed.Ok -> r.value
                is Input.Parsed.Error -> { error = r.message; return null }
            }
            else -> ""
        }
        val probe = Probe(proto, p, a, insecure = proto.hasCert && insecure, expectReply = proto == Proto.UDP && expectReply)
        if (probe.code in existing) { error = "This check is already added."; return null }
        return probe
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add check" else "Edit check") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Proto.extras.forEach { p ->
                        FilterChip(
                            selected = p == proto,
                            onClick = {
                                if (p != proto) {
                                    protoId = p.id
                                    port = p.defaultPort?.toString() ?: ""
                                    arg = ""
                                    error = null
                                }
                            },
                            label = { Text(p.title) },
                        )
                    }
                }
                Text(
                    protoSummary(Probe(proto, Input.port(port), arg, insecure, expectReply)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    port, { port = it; error = null }, label = { Text("Port") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto.hasPath) OutlinedTextField(
                    arg, { arg = it; error = null }, label = { Text("Path") }, placeholder = { Text("/") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto.hasName) OutlinedTextField(
                    arg, { arg = it; error = null }, label = { Text("Name to look up") },
                    placeholder = { Text(Checker.DEFAULT_DNS_NAME) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto.hasCert) CheckRow("Accept self-signed certificates", insecure) { insecure = it }
                if (proto == Proto.UDP) CheckRow("Server must reply", expectReply) { expectReply = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { build()?.let(onSave) }) { Text(if (initial == null) "Add" else "Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
