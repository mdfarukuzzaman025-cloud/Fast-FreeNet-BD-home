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

/** .arbdnet file = JSON: {"format":"arbdnet","version":1,"profile":{...}}. */
private fun exportJson(c: TunnelConfig, includePassword: Boolean): String {
    val p = JSONObject().apply {
        put("name", c.profileName)
        put("protocol", c.protocol.name)
        put("resolver", c.dnsResolver)
        put("nameserver", c.nameserver)
        put("key", c.dnsPublicKey)
        put("domain", c.tunnelDomain)
        put("host", c.sshHost)
        put("port", c.sshPort)
        put("username", c.sshUsername)
        if (includePassword) put("password", c.sshPassword)
    }
    return JSONObject().put("format", "arbdnet").put("version", 1).put("profile", p).toString(2)
}

private fun parseImport(text: String): TunnelConfig? = try {
    val root = JSONObject(text)
    if (root.optString("format") != "arbdnet") {
        null
    } else {
        val o = root.getJSONObject("profile")
        val cfg = TunnelConfig(
            profileName = o.optString("name").ifBlank { "Imported" },
            protocol = try { SlowDnsProtocol.valueOf(o.optString("protocol")) } catch (_: Exception) { SlowDnsProtocol.DNSTT },
            dnsResolver = o.optString("resolver").ifBlank { "8.8.8.8" },
            nameserver = o.optString("nameserver"),
            dnsPublicKey = o.optString("key"),
            tunnelDomain = o.optString("domain"),
            sshHost = o.optString("host"),
            sshPort = o.optInt("port", 22),
            sshUsername = o.optString("username"),
            sshPassword = o.optString("password")
        )
        cfg.copy(draft = cfg.validate().isNotEmpty())
    }
} catch (_: Exception) {
    null
}

@Composable
fun ServerManagerScreen(initial: List<TunnelConfig>, selectedId: String?, onSave: (List<TunnelConfig>) -> Unit, onSelect: (TunnelConfig) -> Unit) {
    val context = LocalContext.current
    val profiles = remember { mutableStateListOf<TunnelConfig>().apply { addAll(initial) } }
    var editing by remember { mutableStateOf<TunnelConfig?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TunnelConfig?>(null) }
    var exporting by remember { mutableStateOf<TunnelConfig?>(null) }
    var exportPassword by remember { mutableStateOf(false) }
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
        Text("SSH + SlowDNS (DNSTT) profiles. Your servers stay saved after you disconnect.", style = MaterialTheme.typography.bodySmall)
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
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(52.dp).clip(CircleShape).background(Color(0xFFE0E7FF)),
                                contentAlignment = Alignment.Center
                            ) { Text("▤", fontSize = 22.sp, color = Color(0xFF1D4ED8)) }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.profileName, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                val protocolLabel = if (p.protocol == SlowDnsProtocol.DNSTT) "DNSTT" else "Standard SlowDNS"
                                Text("$protocolLabel • ${p.nameserver}:53", style = MaterialTheme.typography.bodySmall)
                                Text("Nameserver: ${p.nameserver}", style = MaterialTheme.typography.bodySmall)
                                if (p.draft) {
                                    Text("DRAFT — incomplete, cannot connect yet", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                            Box {
                                IconButton(onClick = { menuFor = p.id }) { Text("⋮", fontSize = 22.sp) }
                                DropdownMenu(expanded = menuFor == p.id, onDismissRequest = { menuFor = null }) {
                                    DropdownMenuItem(
                                        text = { Text("Export (.arbdnet)") },
                                        onClick = { menuFor = null; exportPassword = false; exporting = p }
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
                    Row(Modifier.clickable { exportPassword = !exportPassword }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = exportPassword, onCheckedChange = { exportPassword = it })
                        Text("Include SSH password (written as plain text in the file)")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    exportPayload = exportJson(target, exportPassword)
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
private fun ProfileEditor(value: TunnelConfig, creating: Boolean, onDismiss: () -> Unit, onConfirm: (TunnelConfig) -> Unit) {
    var name by remember(value.id) { mutableStateOf(value.profileName.takeIf { !(creating && it == "New Provider") } ?: "") }
    var protocol by remember(value.id) { mutableStateOf(value.protocol) }
    var resolver by remember(value.id) { mutableStateOf(value.dnsResolver) }
    var ns by remember(value.id) { mutableStateOf(value.nameserver) }
    var key by remember(value.id) { mutableStateOf(value.dnsPublicKey) }
    var domain by remember(value.id) { mutableStateOf(value.tunnelDomain) }
    var host by remember(value.id) { mutableStateOf(value.sshHost) }
    var port by remember(value.id) { mutableStateOf(value.sshPort.toString()) }
    var username by remember(value.id) { mutableStateOf(value.sshUsername) }
    var password by remember(value.id) { mutableStateOf(value.sshPassword) }
    var error by remember(value.id) { mutableStateOf("") }

    fun build(draft: Boolean) = value.copy(
        profileName = name.trim().ifBlank { "Draft" },
        protocol = protocol,
        dnsResolver = resolver.trim(),
        nameserver = ns.trim(),
        dnsPublicKey = key.trim(),
        tunnelDomain = domain.trim(),
        sshHost = host.trim(),
        sshPort = port.toIntOrNull() ?: 0,
        sshUsername = username.trim(),
        sshPassword = password,
        draft = draft
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (creating) "Create Server" else "Edit Server") },
        text = {
            Column(Modifier.heightIn(max = 540.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Provider name") }, singleLine = true)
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
