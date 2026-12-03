package com.arbdnet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.arbdnet.app.data.*

@Composable
fun ServerManagerScreen(initial: List<TunnelConfig>, selectedId: String?, onSave: (List<TunnelConfig>) -> Unit, onSelect: (TunnelConfig) -> Unit) {
    val profiles = remember { mutableStateListOf<TunnelConfig>().apply { addAll(initial) } }
    var editing by remember { mutableStateOf<TunnelConfig?>(null) }
    var creating by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Server Profiles", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Button(onClick = { editing = TunnelConfig(); creating = true }) { Text("+ Add") }
        }
        Text("DNSTT and standard SlowDNS profiles are listed separately. Standard profiles need a matching provider protocol adapter.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        if (profiles.isEmpty()) Text("No server added yet. Tap Add to create a provider profile.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(profiles, key = { it.id }) { p ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text(p.profileName, fontWeight = FontWeight.Bold)
                        val protocolLabel = if (p.protocol == SlowDnsProtocol.DNSTT) "DNSTT" else "Standard SlowDNS"
                        Text("$protocolLabel • ${p.sshHost}:${p.sshPort}", style = MaterialTheme.typography.bodySmall)
                        Text("Nameserver: ${p.nameserver}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { onSelect(p) }) { Text(if (selectedId == p.id) "Selected" else "Select") }
                            TextButton(onClick = { editing = p; creating = false }) { Text("Edit") }
                            TextButton(onClick = { profiles.remove(p); onSave(profiles.toList()) }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
    editing?.let { current -> ProfileEditor(current, creating, onDismiss = { editing = null }) { updated ->
        if (creating) profiles.add(updated) else { val i = profiles.indexOfFirst { it.id == updated.id }; if (i >= 0) profiles[i] = updated }
        onSave(profiles.toList()); editing = null
    } }
}

@Composable
private fun ProfileEditor(value: TunnelConfig, creating: Boolean, onDismiss: () -> Unit, onConfirm: (TunnelConfig) -> Unit) {
    var name by remember(value.id) { mutableStateOf(value.profileName) }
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
    AlertDialog(onDismissRequest=onDismiss, title={ Text(if (creating) "Add Provider" else "Edit Provider") },
        text={ Column(Modifier.heightIn(max=540.dp).verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(7.dp)) {
            OutlinedTextField(name,{name=it},label={Text("Provider name")},singleLine=true)
            Text("Protocol type")
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(selected=protocol==SlowDnsProtocol.DNSTT,onClick={protocol=SlowDnsProtocol.DNSTT},label={Text("DNSTT")})
                FilterChip(selected=protocol==SlowDnsProtocol.STANDARD_SLOWDNS,onClick={protocol=SlowDnsProtocol.STANDARD_SLOWDNS},label={Text("Standard SlowDNS")})
            }
            OutlinedTextField(resolver,{resolver=it},label={Text("DNS Resolver")},singleLine=true)
            OutlinedTextField(ns,{ns=it},label={Text("Nameserver")},singleLine=true)
            OutlinedTextField(
                key, { key = it },
                label = { Text(if (protocol == SlowDnsProtocol.DNSTT) "DNSTT Public Key" else "SlowDNS Public Key (provider value)") },
                minLines = 1
            )
            if (protocol == SlowDnsProtocol.DNSTT) {
                OutlinedTextField(domain,{domain=it},label={Text("DNSTT Tunnel Zone (provider value)")},singleLine=true)
                Text("For SlowDNS providers the tunnel zone is normally the same as the Nameserver. Change it only if your provider gives a different zone.", style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.error)
            } else {
                Text("Standard SlowDNS needs the provider's matching protocol adapter. Saving a key here does not make it DNSTT-compatible.", style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.error)
            }
            OutlinedTextField(host,{host=it},label={Text("SSH Host")},singleLine=true)
            OutlinedTextField(port,{port=it},label={Text("SSH Port")},singleLine=true)
            OutlinedTextField(username,{username=it},label={Text("SSH Username")},singleLine=true)
            OutlinedTextField(password,{password=it},label={Text("SSH Password")},singleLine=true,visualTransformation=PasswordVisualTransformation())
            if (error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
        } },
        confirmButton={ TextButton(onClick={
            val c=value.copy(profileName=name.trim(),protocol=protocol,dnsResolver=resolver.trim(),nameserver=ns.trim(),dnsPublicKey=key.trim(),tunnelDomain=domain.trim(),sshHost=host.trim(),sshPort=port.toIntOrNull()?:0,sshUsername=username.trim(),sshPassword=password)
            val problems=c.validate(); if(problems.isNotEmpty()) error=problems.first() else onConfirm(c)
        }) { Text("Save") } }, dismissButton={ TextButton(onClick=onDismiss){Text("Cancel")} })
}
