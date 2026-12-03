package com.arbdnet.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arbdnet.app.data.SecureProfileStore
import com.arbdnet.app.data.vpnJantitIndia10Template
import com.arbdnet.app.vpn.DnsttSshEngine
import kotlinx.coroutines.launch

private val BrandBlue = Color(0xFFDDF2FF)
private val BrandRed = Color(0xFFE9154D)
private val PageBg = Color(0xFFF4F6FB)
private val Ink = Color(0xFF111827)
private val Muted = Color(0xFF596273)

class MainActivity : ComponentActivity() {
    private var status by mutableStateOf("Disconnected")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF164E73),
                background = PageBg,
                surface = Color.White,
                onSurface = Ink
            )) {
                ARBDNetApp(status = status, onStatus = { status = it })
            }
        }
    }
}

@Composable
private fun ARBDNetApp(status: String, onStatus: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember { DnsttSshEngine(context.applicationContext) }
    var running by remember { mutableStateOf(false) }
    val profileStore = remember { SecureProfileStore(context) }
    val initialProfiles = remember {
        profileStore.load().ifEmpty { listOf(vpnJantitIndia10Template()) }
    }
    var profiles by remember { mutableStateOf(initialProfiles) }
    var selectedProfileId by remember { mutableStateOf<String?>(profiles.firstOrNull()?.id) }
    var tab by remember { mutableStateOf("Home") }
    var selectedServer by remember { mutableStateOf(profiles.firstOrNull()?.profileName ?: "Select Server") }
    LaunchedEffect(Unit) {
        if (profileStore.load().isEmpty()) profileStore.save(initialProfiles)
    }
    var showServerPicker by remember { mutableStateOf(false) }
    var logText by remember { mutableStateOf("Disconnected\nWaiting for connection") }
    var showSettings by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = PageBg,
        topBar = {
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 24.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("ARBDNEt", fontSize = 27.sp, fontWeight = FontWeight.Bold, color = Ink)
                IconButton(onClick = { showSettings = true }) {
                    Text("⚙", color = Muted, fontSize = 22.sp)
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White, tonalElevation = 0.dp) {
                val items = listOf(
                    Triple("Home", "⌂", "Home"),
                    Triple("Servers", "▤", "Servers"),
                    Triple("Logs", "≡", "Logs"),
                    Triple("Telegram", "✉", "Telegram")
                )
                items.forEach { (label, icon, key) ->
                    NavigationBarItem(
                        selected = tab == key,
                        onClick = { tab = key },
                        icon = { Text(icon, fontSize = 18.sp) },
                        label = { Text(label, fontWeight = FontWeight.SemiBold) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Color(0xFF15516F),
                            indicatorColor = BrandBlue,
                            selectedTextColor = Ink,
                            unselectedTextColor = Muted
                        )
                    )
                }
            }
        }
    ) { padding ->
        when (tab) {
            "Home" -> HomeScreen(
                modifier = Modifier.padding(padding),
                status = status,
                selectedServer = selectedServer,
                running = running,
                onStart = {
                    val cfg = profiles.firstOrNull { it.id == selectedProfileId }
                    if (cfg == null) {
                        logText += "\nNo server selected"
                    } else {
                        running = true
                        onStatus("Testing tunnel…")
                        logText += "\nStage 1 tunnel test for ${cfg.profileName} (no VPN yet)"
                        scope.launch {
                            val ok = engine.start(cfg) { m -> scope.launch { logText += "\n$m" } }
                            if (ok) {
                                onStatus("Tunnel test OK")
                            } else {
                                onStatus("Test failed — see Logs")
                                running = false
                            }
                        }
                    }
                },
                onStop = {
                    scope.launch { engine.stop { m -> scope.launch { logText += "\n$m" } } }
                    running = false
                    onStatus("Disconnected")
                },
                onChooseServer = { showServerPicker = true }
            )
            "Servers" -> ServerManagerScreen(profiles, selectedProfileId, onSave = { updated -> profiles = updated; profileStore.save(updated) }, onSelect = { chosen -> selectedProfileId = chosen.id; selectedServer = chosen.profileName; tab = "Home" })
            "Logs" -> {
                val context = LocalContext.current
                Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
                    Text("Connection Logs", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("ARBDNEt connection log", logText))
                                Toast.makeText(context, "Log copied", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("COPY LOG") }
                        OutlinedButton(
                            onClick = {
                                logText = "No logs yet"
                                Toast.makeText(context, "Logs cleared", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("CLEAR") }
                    }
                    Spacer(Modifier.height(12.dp))
                    Card(Modifier.fillMaxWidth()) {
                        Text(logText, Modifier.fillMaxWidth().padding(16.dp), color = Muted)
                    }
                }
            }
            else -> Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
                Text("Telegram", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("Add your official Telegram channel link in Settings when available.", color = Muted)
            }
        }
    }

    if (showServerPicker) {
        AlertDialog(onDismissRequest = { showServerPicker = false }, title = { Text("Select Server") },
            text = { Column { profiles.forEach { profile ->
                Text(profile.profileName + " • " + profile.protocol.name, Modifier.fillMaxWidth().clickable {
                    selectedProfileId = profile.id; selectedServer = profile.profileName; showServerPicker = false
                }.padding(vertical = 12.dp))
            }; if (profiles.isEmpty()) Text("Add a server from the Servers tab") } },
            confirmButton = { TextButton(onClick = { showServerPicker = false }) { Text("Close") } })
    }
    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Settings") },
            text = { Text("ARBDNEt • Version 1.3.6\nServer profiles and encrypted local storage are available. Stage 1 build: it tests the DNSTT tunnel and SSH login only. It does not route device traffic yet.") },
            confirmButton = { TextButton(onClick = { showSettings = false }) { Text("OK") } }
        )
    }
}

@Composable
private fun HomeScreen(
    modifier: Modifier,
    status: String,
    selectedServer: String,
    running: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onChooseServer: () -> Unit
) {
    Column(
        modifier.fillMaxSize().padding(horizontal = 28.dp).padding(top = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Card(
            Modifier.fillMaxWidth().height(390.dp),
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Box(
                    Modifier.size(202.dp).clip(CircleShape).background(BrandRed).clickable {
                        if (running) onStop() else onStart()
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("⏻", color = Color.White, fontSize = 58.sp)
                        Text(if (running) "STOP" else "TEST TUNNEL", color = Color.White,
                            fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(28.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(BrandRed))
                    Spacer(Modifier.width(10.dp))
                    Text(if (status == "Disconnected") "Disconnected" else status,
                        fontSize = 27.sp, fontWeight = FontWeight.Bold, color = Ink)
                }
                Spacer(Modifier.height(8.dp))
                Text(if (selectedServer == "Select Server") "Add a server to begin" else selectedServer,
                    fontSize = 17.sp, color = Muted)
            }
        }
        Spacer(Modifier.height(22.dp))
        Card(Modifier.fillMaxWidth().height(86.dp), shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("↓  0 B/s", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("0 B", color = Muted, fontWeight = FontWeight.SemiBold)
                }
                Box(Modifier.width(1.dp).height(50.dp).background(Color.LightGray))
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("↑  0 B/s", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("0 B", color = Muted, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(22.dp))
        Card(Modifier.fillMaxWidth().clickable(onClick = onChooseServer),
            shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 17.dp)) {
                Text("SERVER", fontSize = 13.sp, color = Muted, fontWeight = FontWeight.Bold)
                Text(selectedServer, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = Ink)
            }
        }
        Spacer(Modifier.height(18.dp))
        Text("STAGE 1 — tunnel test only, no VPN / device traffic yet", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
    }
}

