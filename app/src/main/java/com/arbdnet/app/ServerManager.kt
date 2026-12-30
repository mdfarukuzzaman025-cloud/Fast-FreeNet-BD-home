package com.arbdnet.app

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arbdnet.app.data.*
import com.arbdnet.app.vpn.ResolverScanner
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * .arbdnet file = JSON: {"format":"arbdnet","version":1|2,"profile":{...}}.
 * Version 1 = SSH + SlowDNS, version 2 adds "kind":"V2RAY" profiles. Files without "kind" are SSH + SlowDNS.
 * [includeSecret]: SSH password, or the V2Ray UUID, is written as plain text only when ticked.
 */
private fun exportJson(c: TunnelConfig, includeSecret: Boolean): String {
    val p = JSONObject().apply {
        put("name", c.profileName)
        put("kind", c.kind.name)
        if (c.note.isNotBlank()) put("note", c.note)
        if (c.kind == ProfileKind.V2RAY) {
            put("v2protocol", c.v2Protocol.name)
            put("network", c.v2Network.name)
            put("v2host", c.v2Host)
            put("v2port", c.v2Port)
            put("tls", c.v2Tls)
            put("sni", c.v2Sni)
            put("path", c.v2WsPath)
            put("bypassLan", c.v2BypassLan)
            put("vpnDns", c.vpnDns)
            put("viaDns", c.v2ViaDns)
            put("mux", c.v2Mux)
            if (c.v2ViaDns) {
                put("resolvers", c.dnsResolvers)
                put("tunnels", c.dnsTunnels)
                put("resolver", c.dnsResolver)
                put("nameserver", c.nameserver)
                put("key", c.dnsPublicKey)
                put("domain", c.tunnelDomain)
            }
            if (includeSecret) put("uuid", c.v2Uuid)
        } else {
            put("protocol", c.protocol.name)
            put("resolver", c.dnsResolver)
            put("nameserver", c.nameserver)
            put("key", c.dnsPublicKey)
            put("domain", c.tunnelDomain)
            put("host", c.sshHost)
            put("port", c.sshPort)
            put("username", c.sshUsername)
            if (c.dnsRecordType != DnsRecordType.AUTOMATIC) put("recordType", c.dnsRecordType.name)
            if (includeSecret) put("password", c.sshPassword)
        }
    }
    c.putExtras(p)
    val version = if (c.kind == ProfileKind.V2RAY) 2 else 1
    return JSONObject().put("format", "arbdnet").put("version", version).put("profile", p).toString(2)
}

internal fun parseImport(text: String): TunnelConfig? = try {
    // Some editors and chat apps add a byte-order mark or spaces in front; JSONObject rejects them.
    val root = JSONObject(Vault.open(text.trim().removePrefix("\uFEFF").trim()))
    if (root.optString("format") != "arbdnet") {
        null
    } else {
        val o = root.getJSONObject("profile")
        val kind = enumOr(o.optString("kind"), ProfileKind.SLOWDNS_SSH)
        val cfg = if (kind == ProfileKind.V2RAY) {
            TunnelConfig(
                profileName = o.optString("name").ifBlank { "Imported V2Ray" },
                kind = ProfileKind.V2RAY,
                v2Protocol = enumOr(o.optString("v2protocol"), V2Protocol.VLESS),
                v2Network = enumOr(o.optString("network"), V2Network.TCP),
                v2Host = o.optString("v2host"),
                v2Port = o.optInt("v2port", 443),
                v2Tls = o.optBoolean("tls", true),
                v2Sni = o.optString("sni"),
                v2WsPath = o.optString("path", "/").ifBlank { "/" },
                v2BypassLan = o.optBoolean("bypassLan", true),
                vpnDns = o.optString("vpnDns"),
                v2Uuid = o.optString("uuid"),
                v2ViaDns = o.optBoolean("viaDns", false),
                v2Mux = o.optBoolean("mux", false),
                dnsResolvers = o.optString("resolvers"),
                dnsTunnels = o.optInt("tunnels", 2).coerceIn(1, 16),
                note = o.optString("note"),
                dnsResolver = o.optString("resolver").ifBlank { "8.8.8.8" },
                nameserver = o.optString("nameserver"),
                dnsPublicKey = o.optString("key"),
                tunnelDomain = o.optString("domain")
            )
        } else {
            TunnelConfig(
                profileName = o.optString("name").ifBlank { "Imported" },
                note = o.optString("note"),
                protocol = enumOr(o.optString("protocol"), SlowDnsProtocol.DNSTT),
                dnsResolver = o.optString("resolver").ifBlank { "8.8.8.8" },
                nameserver = o.optString("nameserver"),
                dnsPublicKey = o.optString("key"),
                tunnelDomain = o.optString("domain"),
                sshHost = o.optString("host"),
                sshPort = o.optInt("port", 22),
                sshUsername = o.optString("username"),
                sshPassword = o.optString("password"),
                dnsRecordType = enumOr(o.optString("recordType"), DnsRecordType.AUTOMATIC)
            )
        }
        cfg.withExtras(o).copy(draft = cfg.validate().isNotEmpty())
    }
} catch (_: Exception) {
    null
}

@Composable
private fun KindBadge(p: TunnelConfig) {
    val v2 = p.kind == ProfileKind.V2RAY
    Box(
        Modifier.clip(RoundedCornerShape(8.dp))
            .background(if (v2) Color(0xFFEDE9FE) else Color(0xFFDBEAFE))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            p.typeLabel(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            color = if (v2) Color(0xFF6D28D9) else Color(0xFF1D4ED8)
        )
    }
}

@Composable
fun ServerManagerScreen(
    initial: List<TunnelConfig>,
    selectedId: String?,
    onSave: (List<TunnelConfig>) -> Unit,
    onSelect: (TunnelConfig) -> Unit,
    onPick: (TunnelConfig) -> Unit = {}
) {
    val context = LocalContext.current
    val profiles = remember { mutableStateListOf<TunnelConfig>().apply { addAll(initial) } }
    var editing by remember { mutableStateOf<TunnelConfig?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TunnelConfig?>(null) }
    var exporting by remember { mutableStateOf<TunnelConfig?>(null) }
    var exportSecret by remember { mutableStateOf(false) }
    var lock by remember { mutableStateOf(false) }
    var days by remember { mutableStateOf("") }
    var bind by remember { mutableStateOf("") }
    var exportPayload by remember { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val cfg = parseImport(text)
                if (cfg == null) {
                    Toast.makeText(context, "Not a valid .arbdnet file", Toast.LENGTH_LONG).show()
                } else {
                    profiles.add(cfg)
                    onSave(profiles.toList())
                    Toast.makeText(
                        context,
                        if (cfg.draft) "Imported as draft: complete the missing fields" else "Imported ${cfg.profileName}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-arbdnet")) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(exportPayload.toByteArray(Charsets.UTF_8)) }
                Toast.makeText(context, "Configuration exported", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        exportPayload = ""
    }

    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Text("Servers", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("SlowDNS + SSH, SlowDNS + VLESS/VMess and Direct V2Ray configs. They stay saved after you disconnect.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0B57D0))
            ) { Text("Import Config") }
            OutlinedButton(
                onClick = { editing = TunnelConfig(draft = true, kind = ProfileKind.V2RAY, v2ViaDns = true, v2Tls = false, v2Port = 0); creating = true },
                modifier = Modifier.weight(1f)
            ) { Text("Create / Draft") }
        }
        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val clip = context.getSystemService(android.content.ClipboardManager::class.java)
                val cfg = parseLink(clip.primaryClip?.getItemAt(0)?.text?.toString().orEmpty())
                if (cfg != null) { profiles.add(cfg); onSave(profiles.toList()) }
                Toast.makeText(context, if (cfg != null) "Imported ${cfg.profileName}" else "No supported vless/vmess link in clipboard", Toast.LENGTH_LONG).show()
            }
        ) { Text("Import link from clipboard") }
        Spacer(Modifier.height(14.dp))
        if (profiles.isEmpty()) Text("No server added yet. Tap Create / Draft or Import Config.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(profiles, key = { it.id }) { p ->
                val v2 = p.kind == ProfileKind.V2RAY
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(52.dp).clip(CircleShape).background(if (v2) Color(0xFFEDE9FE) else Color(0xFFE0E7FF)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (v2) Text(if (p.v2ViaDns) "DNS" else "V2", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF6D28D9))
                                else Text("▤", fontSize = 22.sp, color = Color(0xFF1D4ED8))
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.profileName, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                Spacer(Modifier.height(3.dp))
                                KindBadge(p)
                                Spacer(Modifier.height(3.dp))
                                if (p.locked) {
                                    Text("🔒 Locked config", style = MaterialTheme.typography.bodySmall)
                                } else if (v2 && !p.v2ViaDns) {
                                    Text("${p.v2Host}:${p.v2Port}", style = MaterialTheme.typography.bodySmall)
                                } else {
                                    Text("Nameserver: ${p.nameserver} • via ${p.dnsResolver}", style = MaterialTheme.typography.bodySmall)
                                }
                                if (p.note.isNotBlank()) {
                                    Text(p.note.lineSequence().first().take(60), style = MaterialTheme.typography.bodySmall, color = Color(0xFF596273))
                                }
                                if (p.draft) {
                                    Text("DRAFT — incomplete, cannot connect yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                            Box {
                                IconButton(onClick = { menuFor = p.id }) { Text("⋮", fontSize = 22.sp) }
                                DropdownMenu(expanded = menuFor == p.id, onDismissRequest = { menuFor = null }) {
                                    DropdownMenuItem(
                                        text = { Text("Export (.arbdnet)") },
                                        enabled = !p.locked,
                                        onClick = { menuFor = null; exportSecret = false; exporting = p }
                                    )
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            TextButton(onClick = { onSelect(p) }, enabled = !p.draft) {
                                Text(if (selectedId == p.id) "✔ Selected" else "Select")
                            }
                            TextButton(enabled = !p.locked, onClick = { editing = p; creating = false }) { Text("Edit") }
                            TextButton(onClick = { deleting = p }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }

    editing?.let { current ->
        ProfileEditor(current, creating, onDismiss = { editing = null }) { updated, exportAfter ->
            if (creating) {
                profiles.add(updated)
            } else {
                val i = profiles.indexOfFirst { it.id == updated.id }
                if (i >= 0) profiles[i] = updated
            }
            onSave(profiles.toList())
            // A saved, complete server becomes the selected one (no need to export just to select it).
            if (!updated.draft) onPick(updated)
            editing = null
            if (exportAfter) { exportSecret = true; exporting = updated }
        }
    }

    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete server?") },
            text = { Text("\"${target.profileName}\" will be removed from this phone. Export it first if you want a backup.") },
            confirmButton = {
                TextButton(onClick = {
                    profiles.removeAll { it.id == target.id }
                    onSave(profiles.toList())
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } }
        )
    }

    exporting?.let { target ->
        AlertDialog(
            onDismissRequest = { exporting = null },
            title = { Text("Export configuration") },
            text = {
                Column {
                    Text("Saves \"${target.profileName}\" as a .arbdnet file you can import later or on another phone.")
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.clickable { exportSecret = !exportSecret }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = exportSecret, onCheckedChange = { exportSecret = it })
                        Text(
                            if (target.kind == ProfileKind.V2RAY) "Include UUID / ID so the config works after import (plain text in the file; keep the file private)"
                            else "Include SSH password so the config works after import (plain text in the file; keep the file private)"
                        )
                    }
                    SwitchRow("Lock config (cannot view or edit)", lock) { lock = it }
                    if (lock) {
                        Field("Expire after days (blank = never)", days) { days = it }
                        Field("Only this Device ID (blank = any)", bind) { bind = it }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val d = days.trim().toLongOrNull() ?: 0L
                    exportPayload = if (lock) Vault.seal(exportJson(target.copy(locked = true,
                        expiresAt = if (d > 0) System.currentTimeMillis() + d * 86_400_000L else 0L,
                        deviceId = bind.trim()), true)) else exportJson(target, exportSecret)
                    val safe = target.profileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    exporting = null
                    exportLauncher.launch("$safe.arbdnet")
                }) { Text("Export") }
            },
            dismissButton = { TextButton(onClick = { exporting = null }) { Text("Cancel") } }
        )
    }
}

private val Crimson = Color(0xFFE9154D)
private val ChipBlue = Color(0xFFDDF2FF)
private val ChipInk = Color(0xFF15516F)
private val FieldShape = RoundedCornerShape(6.dp)

@Composable
private fun Chip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label, fontSize = 15.sp) },
        shape = RoundedCornerShape(10.dp),
        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ChipBlue, selectedLabelColor = ChipInk)
    )
}

@Composable
private fun Field(
    label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(),
    singleLine: Boolean = true, minLines: Int = 1, password: Boolean = false, onChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, modifier = modifier,
        singleLine = singleLine, minLines = minLines, shape = FieldShape,
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None
    )
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    var open by remember { mutableStateOf(true) }
    OutlinedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold)
                Text(if (open) "︿" else "﹀")
            }
            if (open) content()
        }
    }
}

@Composable
private fun Drop(label: String, current: String, options: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth(), shape = FieldShape) {
            Text("$label: $current", Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(o) }, onClick = { open = false; onPick(o) }) }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Initial text-field values for the editor. Plain data so Reset can reload them. */
private class EditorInit(
    val name: String, val note: String, val viaDns: Boolean, val payload: String,
    val protocol: SlowDnsProtocol, val resolver: String, val ns: String, val key: String, val domain: String,
    val showZone: Boolean, val sshHost: String, val sshPort: String, val sshUser: String, val sshPass: String,
    val network: V2Network, val v2Host: String, val v2Port: String, val uuid: String, val sni: String,
    val tls: Boolean, val path: String, val lan: Boolean, val vpnDns: String, val mux: Boolean,
    val extraResolvers: String, val tunnels: String, val recordType: DnsRecordType
)

private fun editorInit(c: TunnelConfig, isNew: Boolean) = EditorInit(
    name = c.profileName.takeIf { !(isNew && it == "New Provider") } ?: "",
    note = c.note,
    viaDns = c.kind == ProfileKind.SLOWDNS_SSH || c.v2ViaDns,
    payload = if (c.kind == ProfileKind.SLOWDNS_SSH) "SSH" else c.v2Protocol.name,
    protocol = c.protocol,
    resolver = c.dnsResolver.ifBlank { "8.8.8.8" },
    ns = c.nameserver,
    key = c.dnsPublicKey,
    domain = c.tunnelDomain,
    // An existing profile whose zone differs from its NS domain keeps showing it, so it is never lost.
    showZone = c.tunnelDomain.isNotBlank() && c.tunnelDomain != c.nameserver,
    sshHost = c.sshHost,
    sshPort = c.sshPort.toString(),
    sshUser = c.sshUsername,
    sshPass = c.sshPassword,
    network = c.v2Network,
    v2Host = c.v2Host,
    v2Port = if (c.v2Port in 1..65535) c.v2Port.toString() else "",
    uuid = c.v2Uuid,
    sni = c.v2Sni,
    tls = c.v2Tls,
    path = c.v2WsPath,
    lan = c.v2BypassLan,
    vpnDns = c.vpnDns,
    mux = c.v2Mux,
    extraResolvers = c.dnsResolvers,
    tunnels = c.dnsTunnels.toString(),
    recordType = c.dnsRecordType
)

/**
 * New Config / Edit Config form, laid out like the reference app:
 * SlowDNS | Direct V2Ray, then VLESS | VMESS | SSH, TCP | WS, UUID, SNI + TLS, NS domain, public key,
 * DNS resolver. Server Host / Port only appear for Direct V2Ray (SlowDNS configs do not use them).
 * Buttons: Save Draft, Save & Export, Cancel. [onConfirm] gets (config, exportAfterSave).
 */
@Composable
private fun ProfileEditor(value: TunnelConfig, creating: Boolean, onDismiss: () -> Unit, onConfirm: (TunnelConfig, Boolean) -> Unit) {
    val init = remember(value.id) { editorInit(value, creating) }
    var name by remember(value.id) { mutableStateOf(init.name) }
    var note by remember(value.id) { mutableStateOf(init.note) }
    var viaDns by remember(value.id) { mutableStateOf(init.viaDns) }
    var payload by remember(value.id) { mutableStateOf(init.payload) }
    var protocol by remember(value.id) { mutableStateOf(init.protocol) }
    var resolver by remember(value.id) { mutableStateOf(init.resolver) }
    var ns by remember(value.id) { mutableStateOf(init.ns) }
    var key by remember(value.id) { mutableStateOf(init.key) }
    var domain by remember(value.id) { mutableStateOf(init.domain) }
    var showZone by remember(value.id) { mutableStateOf(init.showZone) }
    var host by remember(value.id) { mutableStateOf(init.sshHost) }
    var port by remember(value.id) { mutableStateOf(init.sshPort) }
    var username by remember(value.id) { mutableStateOf(init.sshUser) }
    var password by remember(value.id) { mutableStateOf(init.sshPass) }
    var v2Network by remember(value.id) { mutableStateOf(init.network) }
    var v2Host by remember(value.id) { mutableStateOf(init.v2Host) }
    var v2Port by remember(value.id) { mutableStateOf(init.v2Port) }
    var v2Uuid by remember(value.id) { mutableStateOf(init.uuid) }
    var v2Sni by remember(value.id) { mutableStateOf(init.sni) }
    var v2Tls by remember(value.id) { mutableStateOf(init.tls) }
    var v2Path by remember(value.id) { mutableStateOf(init.path) }
    var v2Lan by remember(value.id) { mutableStateOf(init.lan) }
    var vpnDns by remember(value.id) { mutableStateOf(init.vpnDns) }
    var v2Mux by remember(value.id) { mutableStateOf(init.mux) }
    var extraResolvers by remember(value.id) { mutableStateOf(init.extraResolvers) }
    var tunnels by remember(value.id) { mutableStateOf(init.tunnels) }
    var recordType by remember(value.id) { mutableStateOf(init.recordType) }
    var hostHeader by remember(value.id) { mutableStateOf(value.v2HostHeader) }
    var flow by remember(value.id) { mutableStateOf(value.v2Flow) }
    var httpPayload by remember(value.id) { mutableStateOf(value.payload) }
    var ads by remember(value.id) { mutableStateOf(value.blockAds) }
    fun joinHost(h: String, p: String) = if (p.isEmpty()) h else if (h.contains(':')) "[$h]:$p" else "$h:$p"
    var hostPort by remember(value.id) { mutableStateOf(joinHost(init.v2Host, init.v2Port)) }
    var showPayload by remember(value.id) { mutableStateOf(value.payload.isNotEmpty()) }
    var scanning by remember(value.id) { mutableStateOf(false) }
    var scanInfo by remember(value.id) { mutableStateOf("") }
    val scanCtx = LocalContext.current
    val scanScope = rememberCoroutineScope()
    var error by remember(value.id) { mutableStateOf("") }

    fun load(c: TunnelConfig, isNew: Boolean) {
        val i = editorInit(c, isNew)
        name = i.name; note = i.note; viaDns = i.viaDns; payload = i.payload; protocol = i.protocol
        resolver = i.resolver; ns = i.ns; key = i.key; domain = i.domain; showZone = i.showZone
        host = i.sshHost; port = i.sshPort; username = i.sshUser; password = i.sshPass
        v2Network = i.network; v2Host = i.v2Host; v2Port = i.v2Port; v2Uuid = i.uuid; v2Sni = i.sni
        v2Tls = i.tls; v2Path = i.path; v2Lan = i.lan; vpnDns = i.vpnDns; v2Mux = i.mux; extraResolvers = i.extraResolvers; tunnels = i.tunnels; recordType = i.recordType; error = ""
        hostHeader = c.v2HostHeader; flow = c.v2Flow; httpPayload = c.payload; ads = c.blockAds; hostPort = joinHost(i.v2Host, i.v2Port); showPayload = c.payload.isNotEmpty()
    }

    fun normalizedPath(): String {
        val t = v2Path.trim().ifBlank { "/" }
        return if (t.startsWith("/")) t else "/$t"
    }

    // Same mapping as before: SlowDNS + SSH = SLOWDNS_SSH, everything else is V2RAY (v2ViaDns tells which).
    fun build(draft: Boolean): TunnelConfig {
        val isSsh = viaDns && payload == "SSH"
        val nsTrim = ns.trim()
        return value.copy(
            profileName = name.trim().ifBlank { "Draft" },
            note = note.trim(),
            kind = if (isSsh) ProfileKind.SLOWDNS_SSH else ProfileKind.V2RAY,
            protocol = if (isSsh) protocol else SlowDnsProtocol.DNSTT,
            dnsResolver = resolver.trim(),
            nameserver = nsTrim,
            dnsPublicKey = key.trim(),
            // Tunnel zone defaults to the NS domain (what SlowDNS providers use).
            tunnelDomain = if (viaDns) domain.trim().ifBlank { nsTrim } else domain.trim(),
            sshHost = host.trim(),
            sshPort = port.toIntOrNull() ?: 0,
            sshUsername = username.trim(),
            sshPassword = password,
            v2Protocol = if (payload == "VMESS") V2Protocol.VMESS else V2Protocol.VLESS,
            v2Network = v2Network,
            v2Host = v2Host.trim(),
            v2Port = v2Port.toIntOrNull() ?: 0,
            v2Uuid = v2Uuid.trim(),
            v2Sni = v2Sni.trim(),
            v2Tls = v2Tls,
            v2WsPath = normalizedPath(),
            v2BypassLan = v2Lan,
            vpnDns = vpnDns.trim(),
            v2ViaDns = viaDns && !isSsh,
            v2Mux = v2Mux,
            dnsResolvers = extraResolvers.trim(),
            dnsTunnels = tunnels.trim().toIntOrNull() ?: 0,
            // Record type means something for the DNSTT wire protocol: SSH+SlowDNS(DNSTT) and
            // V2Ray+SlowDNS both run libdnstt.so underneath (see DnsttSshEngine.kt / V2RayEngine.kt).
            // Standard SlowDNS is a different protocol, so it stays AUTOMATIC (ignored either way).
            dnsRecordType = if (viaDns && (protocol == SlowDnsProtocol.DNSTT || !isSsh)) recordType else DnsRecordType.AUTOMATIC,
            v2HostHeader = hostHeader.trim(),
            v2Flow = if (payload == "VLESS" && v2Network == V2Network.TCP && v2Tls) flow else "",
            payload = if (viaDns) "" else httpPayload.trim(),
            blockAds = ads,
            draft = draft
        )
    }

    val isSsh = viaDns && payload == "SSH"

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.94f).heightIn(max = 680.dp),
            shape = RoundedCornerShape(28.dp),
            color = Color.White
        ) {
            Column(Modifier.fillMaxWidth()) {
                // ---- header
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_doc), contentDescription = null, tint = Crimson, modifier = Modifier.size(26.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (creating) "New Config" else "Edit Config", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Text("Save Draft to test & edit, or Save & Export final .arbdnet", fontSize = 12.sp, color = Color(0xFF374151))
                    }
                    TextButton(onClick = {
                        load(TunnelConfig(id = value.id, draft = true, kind = ProfileKind.V2RAY, v2ViaDns = true, v2Tls = false, v2Port = 0), true)
                    }) { Text("Reset", color = Crimson, fontWeight = FontWeight.SemiBold) }
                }
                HorizontalDivider()
                // ---- body
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Field("Config Name", name) { name = it }
                    Field("Note (optional)", note, singleLine = false) { note = it }
                    Section("Method") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Chip("Payload", showPayload && !viaDns, enabled = !viaDns) {
                                showPayload = !showPayload
                                if (!showPayload) httpPayload = ""
                            }
                            Chip("TLS", v2Tls && !isSsh, enabled = !isSsh) { v2Tls = !v2Tls }
                            Chip("SlowDNS", viaDns) { viaDns = !viaDns; if (!viaDns && payload == "SSH") payload = "VLESS" }
                        }
                        if (showPayload && !viaDns) {
                            Field("Payload: [crlf] [host] [port]", httpPayload, singleLine = false) { httpPayload = it }
                        }
                    }
                    if (viaDns) Section("SlowDNS") {
                        Drop("Type", if (recordType == DnsRecordType.AUTOMATIC) "Automatic" else recordType.name,
                            DnsRecordType.values().map { it.name }) { recordType = DnsRecordType.valueOf(it) }
                        if (recordType.needsVayDnsServer()) {
                            Text("Server must run vaydns-server with this record type.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                        Field("DNS (Domain Name System)", resolver) { resolver = it }
                        Text("Plain address for UDP, https:// for DoH, tls:// or dot:// for DoT. Example: 8.8.8.8 or tls://1.1.1.1", fontSize = 12.sp, color = Color(0xFF596273))
                        Field("NS (Nameserver)", ns) { ns = it }
                        Field("Public key", key) { key = it }
                        Field("Extra resolvers (optional)", extraResolvers, singleLine = false) { extraResolvers = it }
                        if (!isSsh) Field("Parallel tunnels (1-16)", tunnels) { tunnels = it }
                        OutlinedButton(
                            enabled = !scanning,
                            onClick = {
                                val dom = domain.trim().ifBlank { ns.trim() }
                                if (dom.isBlank()) {
                                    scanInfo = "Enter the SlowDNS NS domain first."
                                } else {
                                    scanning = true
                                    scanInfo = "Scanning resolvers, about 20 to 30 seconds..."
                                    val mine = listOf(resolver) + extraResolvers.split('\n', ',', ';', ' ', '\t')
                                    val relayOn = com.arbdnet.app.data.SettingsStore(scanCtx).resolverRelay
                                    // With the relay every resolver is used by every tunnel, so fill up to 8 good ones.
                                    val wanted = if (relayOn) 8 else if (isSsh) 1 else (tunnels.trim().toIntOrNull() ?: 1).coerceIn(1, 12)
                                    scanScope.launch {
                                        val res = ResolverScanner.scan(scanCtx, dom, mine, recordType)
                                        val good = res.filter { it.isGood }
                                        if (good.isEmpty()) {
                                            scanInfo = "No resolver answered for $dom. Check the NS domain and your internet connection."
                                        } else {
                                            val pick = good.take(wanted)
                                            resolver = pick[0].resolver
                                            if (!isSsh || relayOn) extraResolvers = pick.drop(1).joinToString("\n") { it.resolver }
                                            scanInfo = "Best resolvers (filled in above):\n" +
                                                good.take(8).joinToString("\n") { r ->
                                                    "${r.resolver}  ${r.medianMs} ms  (${r.ok}/${r.sent}, ${r.source})"
                                                }
                                        }
                                        scanning = false
                                    }
                                }
                            }
                        ) { Text(if (scanning) "Scanning..." else "Scan & pick best resolvers") }
                        if (scanInfo.isNotBlank()) {
                            Text(scanInfo, fontSize = 12.sp, color = Color(0xFF596273))
                        }
                        if (showZone) {
                            Field("Tunnel zone (default = NS)", domain) { domain = it }
                        } else {
                            TextButton(onClick = { showZone = true }) { Text("Tunnel zone (advanced)", color = ChipInk) }
                        }
                    }
                    Section("Server") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Chip("VLESS", payload == "VLESS") { payload = "VLESS" }
                            Chip("VMess", payload == "VMESS") { payload = "VMESS" }
                            if (viaDns) Chip("SSH", payload == "SSH") { payload = "SSH" }
                        }
                        if (isSsh) {
                            Field("SSH Host", host) { host = it }
                            Field("SSH Port", port) { port = it }
                        } else {
                            Field("Server host:port", hostPort) {
                                hostPort = it
                                val at = it.lastIndexOf(':')
                                v2Host = (if (at >= 0) it.substring(0, at) else it).trim().removePrefix("[").removeSuffix("]")
                                v2Port = if (at >= 0) it.substring(at + 1).trim() else ""
                            }
                            Text("Example: v2ray.example.com:443", fontSize = 12.sp, color = Color(0xFF596273))
                        }
                    }
                    Section("Account") {
                        if (isSsh) {
                            Field("SSH Username", username) { username = it }
                            Field("SSH Password", password, password = true) { password = it }
                        } else {
                            Field("UUID", v2Uuid) { v2Uuid = it }
                            if (payload == "VLESS") {
                                Drop("Flow", flow.ifEmpty { "Default" }, listOf("Default", "xtls-rprx-vision")) { flow = if (it == "Default") "" else it }
                                if (flow.isNotEmpty()) Text("Flow works only with TCP + TLS.", fontSize = 12.sp)
                            }
                        }
                    }
                    if (!isSsh) {
                        Section("Transport") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Chip("WebSocket", v2Network == V2Network.WS) { v2Network = V2Network.WS }
                                Chip("TCP", v2Network == V2Network.TCP) { v2Network = V2Network.TCP }
                            }
                            if (v2Network == V2Network.WS) {
                                Field("Path", v2Path) { v2Path = it }
                                Text("Empty = /", fontSize = 12.sp, color = Color(0xFF596273))
                                Field("Host header", hostHeader) { hostHeader = it }
                                Text("Empty = uses SNI or the server address", fontSize = 12.sp, color = Color(0xFF596273))
                            }
                        }
                        Section("Security") {
                            SwitchRow("Enable Security (TLS)", v2Tls) { v2Tls = it }
                            if (v2Tls) Field("SNI (optional)", v2Sni) { v2Sni = it }
                        }
                        Section("Mux") {
                            SwitchRow("Enable Mux: several connections over one", v2Mux) { v2Mux = it }
                        }
                        Section("Options") {
                            Field("VPN DNS (optional, IPv4)", vpnDns) { vpnDns = it }
                            SwitchRow("Block ads (basic list)", ads) { ads = it }
                            SwitchRow("Bypass LAN / private IPs", v2Lan) { v2Lan = it }
                        }
                    }
                }
                HorizontalDivider()
                // ---- footer
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
                    if (error.isNotBlank()) {
                        Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = {
                                // A complete config is saved as a normal (selectable) server; only an incomplete one stays a draft.
                                val c = build(draft = false)
                                onConfirm(c.copy(draft = c.validate().isNotEmpty()), false)
                            },
                            modifier = Modifier.weight(1f).height(48.dp)
                        ) { Text("Save Draft", color = Crimson, fontWeight = FontWeight.SemiBold) }
                        Button(
                            onClick = {
                                val c = build(draft = false)
                                val problems = c.validate()
                                if (problems.isNotEmpty()) error = problems.first() else onConfirm(c, true)
                            },
                            modifier = Modifier.weight(1f).height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Crimson)
                        ) { Text("Save & Export", color = Color.White, fontWeight = FontWeight.SemiBold) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss) { Text("Cancel", color = Crimson, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }
}
