package com.arbdnet.app

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arbdnet.app.data.*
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
            if (includeSecret) put("password", c.sshPassword)
        }
    }
    val version = if (c.kind == ProfileKind.V2RAY) 2 else 1
    return JSONObject().put("format", "arbdnet").put("version", version).put("profile", p).toString(2)
}

private fun parseImport(text: String): TunnelConfig? = try {
    val root = JSONObject(text)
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
                v2Uuid = o.optString("uuid")
            )
        } else {
            TunnelConfig(
                profileName = o.optString("name").ifBlank { "Imported" },
                protocol = enumOr(o.optString("protocol"), SlowDnsProtocol.DNSTT),
                dnsResolver = o.optString("resolver").ifBlank { "8.8.8.8" },
                nameserver = o.optString("nameserver"),
                dnsPublicKey = o.optString("key"),
                tunnelDomain = o.optString("domain"),
                sshHost = o.optString("host"),
                sshPort = o.optInt("port", 22),
                sshUsername = o.optString("username"),
                sshPassword = o.optString("password")
            )
        }
        cfg.copy(draft = cfg.validate().isNotEmpty())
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
fun ServerManagerScreen(initial: List<TunnelConfig>, selectedId: String?, onSave: (List<TunnelConfig>) -> Unit, onSelect: (TunnelConfig) -> Unit) {
    val context = LocalContext.current
    val profiles = remember { mutableStateListOf<TunnelConfig>().apply { addAll(initial) } }
    var editing by remember { mutableStateOf<TunnelConfig?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TunnelConfig?>(null) }
    var exporting by remember { mutableStateOf<TunnelConfig?>(null) }
    var exportSecret by remember { mutableStateOf(false) }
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
        Text("SSH + SlowDNS (DNSTT) and V2Ray (VLESS / VMess) profiles. Your servers stay saved after you disconnect.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0B57D0))
            ) { Text("Import Config") }
            OutlinedButton(
                onClick = { editing = TunnelConfig(draft = true); creating = true },
                modifier = Modifier.weight(1f)
            ) { Text("Create / Draft") }
        }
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
                                if (v2) Text("V2", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFF6D28D9))
                                else Text("▤", fontSize = 22.sp, color = Color(0xFF1D4ED8))
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.profileName, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                Spacer(Modifier.height(3.dp))
                                KindBadge(p)
                                Spacer(Modifier.height(3.dp))
                                if (v2) {
                                    Text("${p.v2Host}:${p.v2Port}", style = MaterialTheme.typography.bodySmall)
                                } else {
                                    Text("Nameserver: ${p.nameserver} • via ${p.dnsResolver}", style = MaterialTheme.typography.bodySmall)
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
                                        onClick = { menuFor = null; exportSecret = false; exporting = p }
                                    )
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            TextButton(onClick = { onSelect(p) }, enabled = !p.draft) {
                                Text(if (selectedId == p.id) "✔ Selected" else "Select")
                            }
                            TextButton(onClick = { editing = p; creating = false }) { Text("Edit") }
                            TextButton(onClick = { deleting = p }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }

    editing?.let { current ->
        ProfileEditor(current, creating, onDismiss = { editing = null }) { updated ->
            if (creating) {
                profiles.add(updated)
            } else {
                val i = profiles.indexOfFirst { it.id == updated.id }
                if (i >= 0) profiles[i] = updated
            }
            onSave(profiles.toList())
            editing = null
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
                            if (target.kind == ProfileKind.V2RAY) "Include UUID / ID (written as plain text in the file)"
                            else "Include SSH password (written as plain text in the file)"
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    exportPayload = exportJson(target, exportSecret)
                    val safe = target.profileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    exporting = null
                    exportLauncher.launch("$safe.arbdnet")
                }) { Text("Export") }
            },
            dismissButton = { TextButton(onClick = { exporting = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ProfileEditor(value: TunnelConfig, creating: Boolean, onDismiss: () -> Unit, onConfirm: (TunnelConfig) -> Unit) {
    var name by remember(value.id) { mutableStateOf(value.profileName.takeIf { !(creating && it == "New Provider") } ?: "") }
    var kind by remember(value.id) { mutableStateOf(value.kind) }
    // SSH + SlowDNS
    var protocol by remember(value.id) { mutableStateOf(value.protocol) }
    var resolver by remember(value.id) { mutableStateOf(value.dnsResolver) }
    var ns by remember(value.id) { mutableStateOf(value.nameserver) }
    var key by remember(value.id) { mutableStateOf(value.dnsPublicKey) }
    var domain by remember(value.id) { mutableStateOf(value.tunnelDomain) }
    var host by remember(value.id) { mutableStateOf(value.sshHost) }
    var port by remember(value.id) { mutableStateOf(value.sshPort.toString()) }
    var username by remember(value.id) { mutableStateOf(value.sshUsername) }
    var password by remember(value.id) { mutableStateOf(value.sshPassword) }
    // V2Ray
    var v2Protocol by remember(value.id) { mutableStateOf(value.v2Protocol) }
    var v2Network by remember(value.id) { mutableStateOf(value.v2Network) }
    var v2Host by remember(value.id) { mutableStateOf(value.v2Host) }
    var v2Port by remember(value.id) { mutableStateOf(value.v2Port.toString()) }
    var v2Uuid by remember(value.id) { mutableStateOf(value.v2Uuid) }
    var v2Sni by remember(value.id) { mutableStateOf(value.v2Sni) }
    var v2Tls by remember(value.id) { mutableStateOf(value.v2Tls) }
    var v2Path by remember(value.id) { mutableStateOf(value.v2WsPath) }
    var v2Lan by remember(value.id) { mutableStateOf(value.v2BypassLan) }
    var vpnDns by remember(value.id) { mutableStateOf(value.vpnDns) }
    var error by remember(value.id) { mutableStateOf("") }

    fun normalizedPath(): String {
        val t = v2Path.trim().ifBlank { "/" }
        return if (t.startsWith("/")) t else "/$t"
    }

    fun build(draft: Boolean) = value.copy(
        profileName = name.trim().ifBlank { "Draft" },
        kind = kind,
        protocol = protocol,
        dnsResolver = resolver.trim(),
        nameserver = ns.trim(),
        dnsPublicKey = key.trim(),
        tunnelDomain = domain.trim(),
        sshHost = host.trim(),
        sshPort = port.toIntOrNull() ?: 0,
        sshUsername = username.trim(),
        sshPassword = password,
        v2Protocol = v2Protocol,
        v2Network = v2Network,
        v2Host = v2Host.trim(),
        v2Port = v2Port.toIntOrNull() ?: 0,
        v2Uuid = v2Uuid.trim(),
        v2Sni = v2Sni.trim(),
        v2Tls = v2Tls,
        v2WsPath = normalizedPath(),
        v2BypassLan = v2Lan,
        vpnDns = vpnDns.trim(),
        draft = draft
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (creating) "Create Server" else "Edit Server") },
        text = {
            Column(Modifier.heightIn(max = 540.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Config name") }, singleLine = true)
                Text("Connection type")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = kind == ProfileKind.SLOWDNS_SSH, onClick = { kind = ProfileKind.SLOWDNS_SSH }, label = { Text("SSH + SlowDNS") })
                    FilterChip(selected = kind == ProfileKind.V2RAY, onClick = { kind = ProfileKind.V2RAY }, label = { Text("V2Ray") })
                }
                if (kind == ProfileKind.V2RAY) {
                    Text("Protocol")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = v2Protocol == V2Protocol.VLESS, onClick = { v2Protocol = V2Protocol.VLESS }, label = { Text("VLESS") })
                        FilterChip(selected = v2Protocol == V2Protocol.VMESS, onClick = { v2Protocol = V2Protocol.VMESS }, label = { Text("VMess") })
                    }
                    Text("Transport")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = v2Network == V2Network.TCP, onClick = { v2Network = V2Network.TCP }, label = { Text("TCP") })
                        FilterChip(selected = v2Network == V2Network.WS, onClick = { v2Network = V2Network.WS }, label = { Text("WS") })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(v2Host, { v2Host = it }, label = { Text("Server Host") }, singleLine = true, modifier = Modifier.weight(2f))
                        OutlinedTextField(v2Port, { v2Port = it }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                    OutlinedTextField(v2Uuid, { v2Uuid = it }, label = { Text("UUID / ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(v2Sni, { v2Sni = it }, label = { Text("SNI / Host (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    SwitchRow("TLS", v2Tls) { v2Tls = it }
                    if (v2Network == V2Network.WS) {
                        OutlinedTextField(v2Path, { v2Path = it }, label = { Text("WebSocket path") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(
                        vpnDns, { vpnDns = it }, label = { Text("VPN DNS (optional, IPv4)") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    Text("Blank = fast built-in DNS (names are resolved by your server). Or enter e.g. 8.8.8.8 to use a real DNS server through the tunnel.", style = MaterialTheme.typography.bodySmall)
                    SwitchRow("Bypass LAN / private IPs", v2Lan) { v2Lan = it }
                } else {
                    Text("Protocol type")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = protocol == SlowDnsProtocol.DNSTT, onClick = { protocol = SlowDnsProtocol.DNSTT }, label = { Text("DNSTT") })
                        FilterChip(selected = protocol == SlowDnsProtocol.STANDARD_SLOWDNS, onClick = { protocol = SlowDnsProtocol.STANDARD_SLOWDNS }, label = { Text("Standard SlowDNS") })
                    }
                    OutlinedTextField(resolver, { resolver = it }, label = { Text("DNS Resolver") }, singleLine = true)
                    OutlinedTextField(ns, { ns = it }, label = { Text("Nameserver") }, singleLine = true)
                    OutlinedTextField(
                        key, { key = it },
                        label = { Text(if (protocol == SlowDnsProtocol.DNSTT) "DNSTT Public Key" else "SlowDNS Public Key (provider value)") },
                        minLines = 1
                    )
                    if (protocol == SlowDnsProtocol.DNSTT) {
                        OutlinedTextField(domain, { domain = it }, label = { Text("DNSTT Tunnel Zone (provider value)") }, singleLine = true)
                        Text("For SlowDNS providers the tunnel zone is normally the same as the Nameserver. Change it only if your provider gives a different zone.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    } else {
                        Text("Standard SlowDNS needs the provider's matching protocol adapter. Saving a key here does not make it DNSTT-compatible.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    OutlinedTextField(host, { host = it }, label = { Text("SSH Host") }, singleLine = true)
                    OutlinedTextField(port, { port = it }, label = { Text("SSH Port") }, singleLine = true)
                    OutlinedTextField(username, { username = it }, label = { Text("SSH Username") }, singleLine = true)
                    OutlinedTextField(password, { password = it }, label = { Text("SSH Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = { onConfirm(build(draft = true)) }) { Text("Draft") }
                TextButton(onClick = {
                    val c = build(draft = false)
                    val problems = c.validate()
                    if (problems.isNotEmpty()) error = problems.first() else onConfirm(c)
                }) { Text("Save") }
            }
        }
    )
}
