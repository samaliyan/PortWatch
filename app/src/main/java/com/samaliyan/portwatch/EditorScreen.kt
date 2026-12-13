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
    var group by rememberSaveable { mutableStateOf(initial?.group ?: "") }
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

    val groups = remember { Store.servers().map { it.group }.filter { it.isNotBlank() }.distinct().sorted() }
    val changed = name != (initial?.name ?: "") || group.trim() != (initial?.group ?: "") || host != (initial?.host ?: "") || ping != (initial?.ping ?: true) ||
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
            formError = t("Turn on Ping, add a port or add a check.")
            return
        }
        formError = null
        val n = name.trim().ifEmpty { h.value.host }
        val g = group.trim().take(40)
        val list = Store.servers()
        // Keep a mute set from the detail screen while this editor was open.
        val fresh = initial?.let { i -> list.firstOrNull { it.id == i.id } } ?: initial
        val s = fresh?.copy(name = n, host = h.value.host, ports = p.value, ping = ping, checks = checks, group = g)
            ?: Server(name = n, host = h.value.host, ports = p.value, ping = ping, checks = checks, group = g)
        // Read the list fresh: a double tap or a parallel delete must not duplicate or resurrect.
        val updated = if (list.any { it.id == s.id }) list.map { if (it.id == s.id) s else it }
        else if (initial == null) list + s
        else { onClose(); return }
        Store.saveServers(ctx, updated)
        if (initial != null) Engine.serverEdited(ctx, initial, s)
        onSaved(s)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (initial == null) t("Add server") else t("Edit server")) },
                navigationIcon = { IconButton(onClick = { close() }) { Icon(Icons.Default.Close, t("Close")) } },
                actions = { TextButton(onClick = { save() }) { Text(t("Save")) } },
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
                    label = { Text(t("IP address or hostname")) },
                    textStyle = ltrText,
                    isError = hostError != null,
                    supportingText = { Text(hostError ?: t("Example: 203.0.113.10 or example.com. A pasted URL also works.")) },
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
                                    label = { Text(t("Add %s check", Tr.label(suggested.label))) },
                                    leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(18.dp)) },
                                )
                            } else if (ph.port != null && suggested == null && ph.port !in currentPorts) {
                                AssistChip(
                                    onClick = { portsText = (currentPorts + ph.port).joinToString(", ") },
                                    label = { Text(t("Add port %d", ph.port)) },
                                    leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(18.dp)) },
                                )
                            }
                            AssistChip(onClick = { host = ph.host }, label = { Text(t("Use %s", ph.host)) })
                        }
                    }
                }
                OutlinedTextField(
                    name,
                    { name = it },
                    label = { Text(t("Name (optional)")) },
                    supportingText = { Text(t("Shown in the list and in alerts. Defaults to the host.")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    group,
                    { group = it },
                    label = { Text(t("Group (optional)")) },
                    supportingText = { Text(t("For example Work or Home. The list can be filtered by group.")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                val suggestions = groups.filter { it != group.trim() }
                if (suggestions.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        suggestions.forEach { g -> SuggestionChip(onClick = { group = g }, label = { Text(g) }) }
                    }
                }
            }

            SectionTitle(t("Basic checks"))
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(value = ping, role = Role.Switch, onValueChange = { ping = it; formError = null })
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(t("Ping"), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        t("Is the machine online? Skipped while a VPN is on."),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = ping, onCheckedChange = null)
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    portsText,
                    { portsText = it; portsError = null; formError = null },
                    label = { Text(t("TCP ports")) },
                    textStyle = ltrText,
                    placeholder = { Text("22, 443") },
                    isError = portsError != null,
                    supportingText = { Text(portsError ?: t("Is the port open? Like \"telnet host port\". Separate with commas.")) },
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
                            label = { Text(Tr.num(port) + " " + label) },
                        )
                    }
                }
            }

            SectionTitle(t("Protocol checks"))
            Text(
                t("Check that a service really answers: websites, certificates, DNS, mail, SSH."),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            checks.forEachIndexed { i, c ->
                ListItem(
                    supportingContent = { Text(protoSummary(c), maxLines = 2) },
                    trailingContent = {
                        IconButton(onClick = { checksJson = encodeChecks(checks.filterIndexed { j, _ -> j != i }) }) {
                            Icon(Icons.Default.Delete, t("Remove %s", Tr.label(c.label)))
                        }
                    },
                    modifier = Modifier.clickable { editingCheck = i },
                ) { Text(Tr.label(c.label)) }
            }
            OutlinedButton(
                onClick = { editingCheck = -1; formError = null },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(t("Add check"))
            }
            formError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
    }

    editingCheck?.let { idx ->
        CheckDialog(
            initial = checks.getOrNull(idx),
            existing = checks.filterIndexed { j, _ -> j != idx }.map { it.label }.toSet(),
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
            title = { Text(t("Discard changes?")) },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text(t("Discard")) } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(t("Keep editing")) } },
        )
    }
}

/** Plain explanation of what a check does and when it counts as down. */
fun protoSummary(p: Probe): String {
    val base = when (p.proto) {
        Proto.UDP -> if (p.expectReply) t("Down when the server does not reply.")
        else t("Down only when the server says the port is closed. Silence counts as up.")
        Proto.HTTP, Proto.HTTPS -> {
            val status = p.expectStatus?.let { t("Up only for status %s.", Tr.num(it)) }
                ?: t("Up for status 100–399 or 401. Redirects are not followed.")
            val cert = when {
                p.proto != Proto.HTTPS -> null
                p.insecure -> t("Any certificate accepted.")
                else -> t("The certificate must be valid.")
            }
            listOfNotNull(
                status,
                cert,
                p.keyword.takeIf { it.isNotEmpty() }?.let { t("The page must contain “%s”.", it) },
                p.slowMs?.let { t("Warns above %s ms.", Tr.num(it)) },
            ).joinToString(" ")
        }
        Proto.TLS -> if (p.insecure) t("TLS handshake, any certificate accepted.") else t("TLS handshake with a valid certificate.")
        Proto.DNS -> t("Looks up %s. Any answer counts as up.", p.arg.ifEmpty { Checker.DEFAULT_DNS_NAME })
        Proto.SSH, Proto.FTP, Proto.SMTP, Proto.POP3, Proto.IMAP ->
            if (p.port in setOf(465, 990, 993, 995)) t("Checks the %s greeting over TLS.", p.proto.title)
            else t("Checks the %s greeting.", p.proto.title)
        else -> ""
    }
    return base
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
    var keyword by rememberSaveable { mutableStateOf(initial?.keyword ?: "") }
    var status by rememberSaveable { mutableStateOf(initial?.expectStatus?.toString() ?: "") }
    var header by rememberSaveable { mutableStateOf(initial?.header ?: "") }
    var slow by rememberSaveable { mutableStateOf(initial?.slowMs?.toString() ?: "") }
    var advanced by rememberSaveable {
        mutableStateOf(initial != null && (initial.keyword.isNotEmpty() || initial.expectStatus != null || initial.header.isNotEmpty() || initial.slowMs != null))
    }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    fun build(): Probe? {
        val p = Input.port(port) ?: run { error = t("Port must be a number from 1 to 65535."); return null }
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
        var probe = Probe(proto, p, a, insecure = proto.hasCert && insecure, expectReply = proto == Proto.UDP && expectReply)
        if (proto.hasPath) {
            val st = when (val r = Input.status(status)) {
                is Input.Parsed.Ok -> r.value
                is Input.Parsed.Error -> { error = r.message; return null }
            }
            val hd = when (val r = Input.headers(header)) {
                is Input.Parsed.Ok -> r.value
                is Input.Parsed.Error -> { error = r.message; return null }
            }
            val sl = when (val r = Input.millis(slow)) {
                is Input.Parsed.Ok -> r.value
                is Input.Parsed.Error -> { error = r.message; return null }
            }
            probe = probe.copy(keyword = keyword.trim().take(200), expectStatus = st, header = hd, slowMs = sl)
        }
        // By label: two checks that differ only in advanced options would look the same in lists and history.
        if (probe.label in existing) { error = t("This check is already added."); return null }
        return probe
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) t("Add check") else t("Edit check")) },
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
                                    keyword = ""; status = ""; header = ""; slow = ""
                                }
                            },
                            label = { Text(p.title) },
                        )
                    }
                }
                Text(
                    protoSummary(
                        Probe(
                            proto, Input.port(port), arg, insecure, expectReply, keyword.trim(),
                            (Input.status(status) as? Input.Parsed.Ok)?.value, "",
                            (Input.millis(slow) as? Input.Parsed.Ok)?.value,
                        )
                    ),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    port, { port = it; error = null }, label = { Text(t("Port")) }, singleLine = true, textStyle = ltrText,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto.hasPath) OutlinedTextField(
                    arg, { arg = it; error = null }, label = { Text(t("Path")) }, textStyle = ltrText, placeholder = { Text("/") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto.hasName) OutlinedTextField(
                    arg, { arg = it; error = null }, label = { Text(t("Name to look up")) }, textStyle = ltrText,
                    placeholder = { Text(Checker.DEFAULT_DNS_NAME) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (proto.hasCert) CheckRow(t("Accept self-signed certificates"), insecure) { insecure = it }
                if (proto == Proto.UDP) CheckRow(t("Server must reply"), expectReply) { expectReply = it }
                if (proto.hasPath) {
                    TextButton(onClick = { advanced = !advanced }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (advanced) t("Hide advanced options") else t("Advanced options"))
                    }
                    if (advanced) {
                        OutlinedTextField(
                            keyword, { keyword = it; error = null }, label = { Text(t("Page must contain")) },
                            placeholder = { Text(t("Optional text")) }, singleLine = true,
                            supportingText = { Text(t("Down when this text is missing. Case is ignored.")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            status, { status = it; error = null }, label = { Text(t("Expected status")) }, textStyle = ltrText,
                            placeholder = { Text("200") }, singleLine = true,
                            supportingText = { Text(t("Empty: any normal answer.")) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            slow, { slow = it; error = null }, label = { Text(t("Warn when slower than (ms)")) }, textStyle = ltrText,
                            placeholder = { Text("2000") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            header, { header = it; error = null }, label = { Text(t("Request headers")) }, textStyle = ltrText,
                            placeholder = { Text("Authorization: Bearer …") }, minLines = 2,
                            supportingText = { Text(t("One per line, Name: value. Not included in QR codes; included in exported files.")) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { build()?.let(onSave) }) { Text(if (initial == null) t("Add") else t("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } },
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
