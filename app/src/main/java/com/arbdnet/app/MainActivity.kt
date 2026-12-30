package com.arbdnet.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arbdnet.app.data.SecureProfileStore
import com.arbdnet.app.data.SettingsStore
import com.arbdnet.app.data.TunnelConfig
import com.arbdnet.app.data.vpnJantitIndia10Template
import com.arbdnet.app.vpn.CrashReporter
import com.arbdnet.app.vpn.DnsTransport
import com.arbdnet.app.vpn.LatencyTest
import com.arbdnet.app.vpn.TrafficCounter
import com.arbdnet.app.vpn.TunnelVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import java.util.Locale

private val BrandBlue = Color(0xFFDDF2FF)
private val BrandRed = Color(0xFFE9154D)
private val BrandGreen = Color(0xFF16A34A)
private val BrandBlueStrong = Color(0xFF2563EB)
private val PageBg = Color(0xFFF4F6FB)
private val Ink = Color(0xFF111827)
private val Muted = Color(0xFF596273)

class MainActivity : ComponentActivity() {
    private var pendingAfterPermission: (() -> Unit)? = null

    /** A .arbdnet file the person opened from a file manager or chat app; the screen turns it into an import prompt. */
    val incomingFile = mutableStateOf<Uri?>(null)

    private fun handleIncoming(i: Intent?) {
        if (i?.action == Intent.ACTION_VIEW) i.data?.let { incomingFile.value = it }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) {
            pendingAfterPermission?.invoke()
        } else {
            Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
        pendingAfterPermission = null
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun requestVpn(then: () -> Unit) {
        val intent = VpnService.prepare(this)
        if (intent == null) {
            then()
        } else {
            pendingAfterPermission = then
            vpnPermission.launch(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        TrafficCounter.visible.value = true
        if (QuickTile.wantConnect) {
            QuickTile.wantConnect = false
            val id = SettingsStore(this).selectedProfileId
            val cfg = SecureProfileStore(this).load().firstOrNull { it.id == id }
            if (cfg != null && !cfg.draft && cfg.validate().isEmpty()) requestVpn {
                startService(Intent(this, TunnelVpnService::class.java)
                    .setAction(TunnelVpnService.ACTION_START).putExtra(TunnelVpnService.EXTRA_PROFILE_ID, cfg.id))
            }
        }
    }

    override fun onStop() {
        TrafficCounter.visible.value = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReporter.init(applicationContext)
        val previous = CrashReporter.collectPrevious(applicationContext)
        if (previous.isNotBlank()) {
            TunnelVpnService.appendLog("=== Report from previous run ===\n$previous", persist = false)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Only on a fresh start: after a rotation the same intent comes back and must not import twice.
        if (savedInstanceState == null) handleIncoming(intent)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF164E73),
                background = PageBg,
                surface = Color.White,
                onSurface = Ink
            )) {
                ARBDNetApp(activity = this)
            }
        }
    }
}

private fun speedText(bytesPerSec: Long): String = when {
    bytesPerSec >= 1_048_576 -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1_048_576.0)
    bytesPerSec >= 1024 -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
    else -> "$bytesPerSec B/s"
}

private fun bytesText(b: Long): String = when {
    b >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
    b >= 1_048_576L -> String.format(Locale.US, "%.1f MB", b / 1_048_576.0)
    b >= 1024L -> String.format(Locale.US, "%.0f KB", b / 1024.0)
    else -> "$b B"
}

/** Reads a small text file (config files are a few KB); anything over 256 KB is refused. */
private fun readSmallText(ctx: Context, uri: Uri): String? = try {
    ctx.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        var tooBig = false
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > 262_144) { tooBig = true; break }
            out.write(buf, 0, n)
        }
        if (tooBig) null else String(out.toByteArray(), Charsets.UTF_8)
    }
} catch (_: Exception) {
    null
}

private fun elapsedText(sec: Long): String =
    String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)

@Composable
private fun ARBDNetApp(activity: MainActivity) {
    val context = LocalContext.current
    val status by TunnelVpnService.status.collectAsState()
    val logText by TunnelVpnService.logText.collectAsState()
    val connectedAt by TunnelVpnService.connectedAt.collectAsState()
    val settings = remember { SettingsStore(context) }
    val profileStore = remember { SecureProfileStore(context) }
    val initialProfiles = remember {
        if (profileStore.hasData()) profileStore.load() else listOf(vpnJantitIndia10Template())
    }
    var profiles by remember { mutableStateOf(initialProfiles) }
    var selectedProfileId by remember {
        mutableStateOf(
            settings.selectedProfileId?.takeIf { id -> initialProfiles.any { it.id == id } }
                ?: initialProfiles.firstOrNull()?.id
        )
    }
    var tab by remember { mutableStateOf("Home") }

    // ---- A .arbdnet file opened from outside the app (file manager, Telegram, WhatsApp ...)
    val incoming by activity.incomingFile
    var importCandidate by remember { mutableStateOf<TunnelConfig?>(null) }
    var importVersion by remember { mutableStateOf(0) }
    LaunchedEffect(incoming) {
        val uri = incoming ?: return@LaunchedEffect
        val text = withContext(Dispatchers.IO) { readSmallText(context, uri) }
        activity.incomingFile.value = null
        val cfg = text?.let { parseImport(it) }
        if (cfg == null) {
            Toast.makeText(context, "Not a valid .arbdnet file", Toast.LENGTH_LONG).show()
        } else {
            importCandidate = cfg
        }
    }
    var selectedServer by remember {
        mutableStateOf(initialProfiles.firstOrNull { it.id == selectedProfileId }?.profileName ?: "Select Server")
    }
    LaunchedEffect(Unit) {
        if (!profileStore.hasData()) profileStore.save(initialProfiles)
    }
    var showServerPicker by remember { mutableStateOf(false) }
    val running = status == "Connected" || status == "Connecting…" || status == "Disconnecting…"

    // Live speed (bytes relayed through the SSH tunnel per second) and connection timer.
    var rxSpeed by remember { mutableStateOf(0L) }
    var txSpeed by remember { mutableStateOf(0L) }
    // Data used: this connection and the saved lifetime total.
    var sessionUsage by remember { mutableStateOf(0L to 0L) }
    var totalUsage by remember { mutableStateOf(settings.totalRx to settings.totalTx) }
    var usageVersion by remember { mutableStateOf(0) }
    var pingText by remember { mutableStateOf("") }
    var pinging by remember { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    LaunchedEffect(status) { if (status != "Connected") pingText = "" }
    fun refreshUsage() {
        val (ur, ut) = TrafficCounter.unsaved()
        totalUsage = (settings.totalRx + ur.coerceAtLeast(0)) to (settings.totalTx + ut.coerceAtLeast(0))
        sessionUsage = TrafficCounter.rx.get() to TrafficCounter.tx.get()
    }
    LaunchedEffect(status) {
        if (status == "Connected") {
            while (true) {
                // Sleep (no wake-ups) while the app is in the background.
                TrafficCounter.visible.first { it }
                var lastRx = TrafficCounter.rx.get()
                var lastTx = TrafficCounter.tx.get()
                while (TrafficCounter.visible.value) {
                    delay(1000)
                    if (!TrafficCounter.visible.value) break
                    val r = TrafficCounter.rx.get()
                    val t = TrafficCounter.tx.get()
                    rxSpeed = r - lastRx
                    txSpeed = t - lastTx
                    refreshUsage()
                    lastRx = r
                    lastTx = t
                }
            }
        } else {
            rxSpeed = 0L
            txSpeed = 0L
            sessionUsage = 0L to 0L
            totalUsage = settings.totalRx to settings.totalTx
        }
    }
    LaunchedEffect(usageVersion, tab) { totalUsage = settings.totalRx to settings.totalTx }
    var elapsedSec by remember { mutableStateOf(0L) }
    LaunchedEffect(connectedAt) {
        if (connectedAt == 0L) {
            elapsedSec = 0L
        } else {
            while (true) {
                TrafficCounter.visible.first { it }
                elapsedSec = (SystemClock.elapsedRealtime() - connectedAt) / 1000
                delay(1000)
            }
        }
    }

    fun startVpn(id: String) {
        val i = Intent(context, TunnelVpnService::class.java)
            .setAction(TunnelVpnService.ACTION_START)
            .putExtra(TunnelVpnService.EXTRA_PROFILE_ID, id)
        context.startService(i)
    }

    fun stopVpn() {
        context.startService(Intent(context, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
    }

    fun choose(p: TunnelConfig) {
        selectedProfileId = p.id
        selectedServer = p.profileName
        settings.selectedProfileId = p.id
    }

    Scaffold(
        containerColor = PageBg,
        topBar = {
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painterResource(R.drawable.logo_header),
                        contentDescription = "ARBDNEt VPN logo",
                        modifier = Modifier.size(42.dp).clip(RoundedCornerShape(10.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Text("ARBDNEt VPN", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
                }
                IconButton(onClick = { tab = "Logs" }) {
                    Text("≡", color = Muted, fontSize = 22.sp)
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White, tonalElevation = 0.dp) {
                val items = listOf(
                    Triple("Home", "⌂", "Home"), Triple("Profiles", "▤", "Servers"),
                    Triple("Settings", "⚙", "Settings"), Triple("Guide", "?", "Guide")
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
                rxSpeed = rxSpeed,
                txSpeed = txSpeed,
                sessionUsage = sessionUsage,
                totalUsage = totalUsage,
                pingText = pingText,
                pinging = pinging,
                onPing = {
                    pinging = true
                    pingText = ""
                    uiScope.launch {
                        pingText = LatencyTest.run()
                        pinging = false
                    }
                },
                elapsedSec = elapsedSec,
                onStart = {
                    val cfg = profiles.firstOrNull { it.id == selectedProfileId }
                    if (cfg == null) {
                        TunnelVpnService.appendLog("No server selected")
                    } else {
                        val problems = cfg.validate()
                        if (cfg.draft || problems.isNotEmpty()) {
                            TunnelVpnService.appendLog("Server incomplete: ${problems.firstOrNull() ?: "draft"}. Open Servers > Edit and complete it.")
                            Toast.makeText(context, "Complete the server details first", Toast.LENGTH_LONG).show()
                        } else {
                            activity.requestVpn { startVpn(cfg.id) }
                        }
                    }
                },
                onStop = { stopVpn() },
                onChooseServer = { showServerPicker = true }
            )
            // key(importVersion): a freshly imported server shows up even if this tab was already open.
            "Servers" -> key(importVersion) { ServerManagerScreen(
                profiles,
                selectedProfileId,
                onSave = { updated ->
                    profiles = updated
                    profileStore.save(updated)
                    val current = updated.firstOrNull { it.id == selectedProfileId }
                    if (current == null) {
                        val first = updated.firstOrNull()
                        selectedProfileId = first?.id
                        selectedServer = first?.profileName ?: "Select Server"
                        settings.selectedProfileId = first?.id
                    } else {
                        selectedServer = current.profileName
                    }
                },
                onSelect = { chosen -> choose(chosen); tab = "Home" },
                onPick = { chosen -> choose(chosen) }
            ) }
            "Logs" -> {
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
                                TunnelVpnService.clearLog()
                                Toast.makeText(context, "Logs cleared", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("CLEAR") }
                    }
                    Spacer(Modifier.height(12.dp))
                    var errorsOnly by remember { mutableStateOf(false) }
                    FilterChip(selected = errorsOnly, onClick = { errorsOnly = !errorsOnly }, label = { Text("Errors and warnings only") })
                    val shown = if (!errorsOnly) logText else logText.lineSequence()
                        .filter { l -> listOf("error", "fail", "warn").any { l.contains(it, true) } }.joinToString("\n")
                    Card(Modifier.fillMaxWidth().weight(1f)) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text(shown.ifBlank { "No logs yet" }, Modifier.fillMaxWidth().padding(16.dp), color = Muted)
                        }
                    }
                }
            }
            "Settings" -> SettingsScreen(settings, Modifier.padding(padding))
            else -> Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
                Text("Guide", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("1. Profiles: create a config, import a .arbdnet file, or import a vless/vmess link.\n\n2. SlowDNS needs the NS domain and public key from your server.\n\n3. Select the profile and tap START on Home.\n\n4. Problem? Open Logs (top right).", color = Muted)
            }
        }
    }

    if (showServerPicker) {
        AlertDialog(onDismissRequest = { showServerPicker = false }, title = { Text("Select Server") },
            text = { Column { profiles.forEach { profile ->
                Text(profile.profileName + " • " + profile.typeLabel() + if (profile.draft) " (draft)" else "",
                    Modifier.fillMaxWidth().clickable {
                        choose(profile); showServerPicker = false
                    }.padding(vertical = 12.dp))
            }; if (profiles.isEmpty()) Text("Add a server from the Servers tab") } },
            confirmButton = { TextButton(onClick = { showServerPicker = false }) { Text("Close") } })
    }
    importCandidate?.let { cfg ->
        AlertDialog(
            onDismissRequest = { importCandidate = null },
            title = { Text("Import this server?") },
            text = {
                Text(
                    cfg.profileName + "\n" + cfg.typeLabel() +
                        (if (cfg.draft) "\n\nSome fields are missing, so it is saved as a draft." else "") +
                        "\n\nImport only files from someone you trust: a config decides where your traffic goes."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val updated = profiles + cfg
                    profiles = updated
                    profileStore.save(updated)
                    importVersion++
                    tab = "Servers"
                    importCandidate = null
                    Toast.makeText(context, "Imported ${cfg.profileName}", Toast.LENGTH_LONG).show()
                }) { Text("Import") }
            },
            dismissButton = { TextButton(onClick = { importCandidate = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SettingsScreen(settings: SettingsStore, modifier: Modifier) {
    var smart by remember { mutableStateOf(settings.smartRecord) }
    var hideLogs by remember { mutableStateOf(settings.hideInLogs) }
    var auto by remember { mutableStateOf(settings.autoReconnect) }
    var boost by remember { mutableStateOf(settings.autoServerBoost) }
    var notif by remember { mutableStateOf(settings.notifications) }
    var timeout by remember { mutableStateOf(settings.connectTimeoutSec) }
    var keep by remember { mutableStateOf(settings.keepAliveSec) }
    var awake by remember { mutableStateOf(settings.keepAwake) }
    var relay by remember { mutableStateOf(settings.resolverRelay) }
    var transport by remember { mutableStateOf(settings.dnsTransport) }
    var opDns by remember { mutableStateOf(settings.useOperatorDns) }
    var rotC by remember { mutableStateOf(settings.rotateOnCollapse) }
    var cap by remember { mutableStateOf(settings.queryCap) }
    var rotR by remember { mutableStateOf(settings.rotateRegular) }
    val ctx = LocalContext.current
    val power = remember { ctx.getSystemService(PowerManager::class.java) }
    var batteryOff by remember { mutableStateOf(power?.isIgnoringBatteryOptimizations(ctx.packageName) == true) }
    // The system dialog is outside this window, so look again while the dialog is open.
    LaunchedEffect(Unit) {
        while (true) {
            batteryOff = power?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            delay(1500)
        }
    }
    Box(modifier.padding(20.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto reconnect")
                    Switch(checked = auto, onCheckedChange = { auto = it; settings.autoReconnect = it })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Notifications")
                    Switch(checked = notif, onCheckedChange = { notif = it; settings.notifications = it })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("AUTO SERVER BOOST", Modifier.weight(1f))
                    Switch(checked = boost, onCheckedChange = { boost = it; settings.autoServerBoost = it })
                }
                Text(
                    "Watches your real traffic (no test download, no extra data). When apps are sending but almost nothing comes back " +
                        "for about 8 seconds, it gives the resolver relay new UDP ports (first try at once, then at most every 45 seconds) " +
                        "and writes to the log whether the speed came back. If there is no recovery for 10 minutes it reconnects once " +
                        "(V2Ray, needs Auto reconnect). It cannot exceed the server or mobile-network capacity.",
                    color = Muted, fontSize = 12.sp
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Keep speed up with screen off", Modifier.weight(1f))
                    Switch(checked = awake, onCheckedChange = { awake = it; settings.keepAwake = it })
                }
                Text(
                    "Holds the CPU awake while connected. Faster in your pocket, but uses more battery. " +
                        "The VPN also runs as a foreground service, so its notification stays while connected.",
                    color = Muted, fontSize = 12.sp
                )
                OutlinedButton(onClick = {
                    transport = DnsTransport.next(transport)
                    settings.dnsTransport = transport
                }) { Text("DNS transport: ${DnsTransport.label(transport)} (tap to change)") }
                Text(
                    "UDP is the old way (uses your resolver list and the resolver relay). DoT and DoH carry the DNS queries inside one " +
                        "TLS/HTTPS connection per tunnel to Google / Cloudflare, so UDP throttling or UDP loss on your network does not " +
                        "hit them. They ignore the resolver list and the relay. Try DoT first, then DoH. Applies from the next connect.",
                    color = Muted, fontSize = 12.sp
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Resolver relay (faster, steadier)", Modifier.weight(1f))
                    Switch(checked = relay, onCheckedChange = { relay = it; settings.resolverRelay = it })
                }
                Text(
                    "SlowDNS sends its DNS queries through a small local relay that shares them over ALL your resolvers " +
                        "(add several in the server editor) and stops using a resolver that slows down or stops answering, " +
                        "so one download can use every resolver at once. Works with any SlowDNS server. Takes effect on the next connect.",
                    color = Muted, fontSize = 12.sp
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Use my operator's DNS too (Robi / Airtel)", Modifier.weight(1f))
                    Switch(checked = opDns, onCheckedChange = { opDns = it; settings.useOperatorDns = it })
                }
                Text(
                    "Adds the DNS servers of your mobile network to the resolver list on every connect (the profile is not changed). " +
                        "They are close and usually rate-limit less than 8.8.8.8. Only works with the resolver relay on.",
                    color = Muted, fontSize = 12.sp
                )
                OutlinedButton(onClick = {
                    cap = when (cap) { 250 -> 400; 400 -> 150; 150 -> 0; else -> 250 }
                    settings.queryCap = cap
                }) { Text(if (cap == 0) "Stable speed mode: OFF (tap to change)" else "Stable speed mode: max $cap queries/s (tap to change)") }
                Text(
                    "Limits how many DNS queries per second the resolver relay sends. The speed comes in bursts and then collapses for minutes; " +
                        "a limit may keep it steadier (lower peak, fewer collapses). Order when tapping: 250, 400, 150, off. The log shows the " +
                        "queries/s of every minute. Applies from the next connection; with the resolver relay only.",
                    color = Muted, fontSize = 12.sp
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("New UDP ports every 90 s (test)", Modifier.weight(1f))
                    Switch(checked = rotR, onCheckedChange = { rotR = it; settings.rotateRegular = it })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("New UDP ports when speed collapses (test)", Modifier.weight(1f))
                    Switch(checked = rotC, onCheckedChange = { rotC = it; settings.rotateOnCollapse = it })
                }
                Text(
                    "Test for a mobile operator that slows one UDP flow down after a minute or two: the resolver relay then uses " +
                        "new local UDP ports (a new flow). The VPN stays connected. SlowDNS + V2Ray with the resolver relay only.",
                    color = Muted, fontSize = 12.sp
                )
                OutlinedButton(
                    enabled = !batteryOff,
                    onClick = {
                        try {
                            ctx.startActivity(
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                            )
                        } catch (_: Exception) {
                            try { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { }
                        }
                    }
                ) { Text(if (batteryOff) "Battery optimization is off" else "Turn off battery optimization") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Smart AUTO record type (vaydns-server only)", Modifier.weight(1f))
                    Switch(checked = smart, onCheckedChange = { smart = it; settings.smartRecord = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Hide IP / UUID / key in logs", Modifier.weight(1f))
                    Switch(checked = hideLogs, onCheckedChange = { hideLogs = it; settings.hideInLogs = it })
                }
                OutlinedButton(onClick = {
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Device ID", Vault.phoneId(ctx)))
                }) { Text("Copy Device ID: ${Vault.phoneId(ctx)}") }
                Text("Connection timeout (seconds)", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(20, 40, 60, 90).forEach { v ->
                        FilterChip(selected = timeout == v, onClick = { timeout = v; settings.connectTimeoutSec = v }, label = { Text("$v") })
                    }
                }
                Text("Keep alive interval (seconds)", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(10, 15, 30, 60).forEach { v ->
                        FilterChip(selected = keep == v, onClick = { keep = v; settings.keepAliveSec = v }, label = { Text("$v") })
                    }
                }
                var usageReset by remember { mutableStateOf(0) }
                key(usageReset) {
                    Text("Data used: ${bytesText(settings.totalRx + settings.totalTx)} (↓ ${bytesText(settings.totalRx)}  ↑ ${bytesText(settings.totalTx)})", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(onClick = { settings.resetUsage(); usageReset++ }) { Text("Reset data counter") }
                Text("Changes apply from the next connection.", color = Muted, fontSize = 12.sp)
                Text("ARBDNEt VPN • Version 2.0.3", color = Muted, fontSize = 12.sp)
            }
    }
}

@Composable
private fun HomeScreen(
    modifier: Modifier,
    status: String,
    selectedServer: String,
    running: Boolean,
    rxSpeed: Long,
    txSpeed: Long,
    sessionUsage: Pair<Long, Long>,
    totalUsage: Pair<Long, Long>,
    pingText: String,
    pinging: Boolean,
    onPing: () -> Unit,
    elapsedSec: Long,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onChooseServer: () -> Unit
) {
    val connected = status == "Connected"
    val busy = status == "Connecting…" || status == "Disconnecting…"
    val buttonColor = when {
        connected -> BrandRed
        busy -> BrandBlueStrong
        else -> BrandGreen
    }
    val label = when {
        connected -> "STOP"
        status == "Connecting…" -> "CANCEL"
        status == "Disconnecting…" -> "WAIT"
        else -> "START"
    }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp).padding(top = 20.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(Modifier.size(226.dp), contentAlignment = Alignment.Center) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.fillMaxSize(), color = BrandBlueStrong, strokeWidth = 6.dp)
                    }
                    Box(
                        Modifier.size(200.dp).clip(CircleShape).background(buttonColor)
                            .clickable(enabled = status != "Disconnecting…") {
                                if (running) onStop() else onStart()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                painterResource(R.drawable.ic_power),
                                contentDescription = if (connected) "Stop" else "Start",
                                tint = Color.White,
                                modifier = Modifier.size(64.dp)
                            )
                            Text(label, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Spacer(Modifier.height(22.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(buttonColor))
                    Spacer(Modifier.width(10.dp))
                    Text(status, fontSize = 27.sp, fontWeight = FontWeight.Bold, color = Ink)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (selectedServer == "Select Server") "Add a server to begin" else selectedServer,
                    fontSize = 17.sp, color = Muted
                )
                if (connected) {
                    Spacer(Modifier.height(6.dp))
                    Text(elapsedText(elapsedSec), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
                }
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    SpeedBox("↓ Download", speedText(rxSpeed))
                    SpeedBox("↑ Upload", speedText(txSpeed))
                }
                if (connected) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "This session: ↓ ${bytesText(sessionUsage.first)}  ↑ ${bytesText(sessionUsage.second)}",
                        fontSize = 13.sp, color = Muted
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "Total used: ${bytesText(totalUsage.first + totalUsage.second)}  (↓ ${bytesText(totalUsage.first)}  ↑ ${bytesText(totalUsage.second)})",
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onPing, enabled = connected && !pinging) {
            Text(if (pinging) "Testing..." else "Test latency")
        }
        if (pingText.isNotBlank()) {
            Text(pingText, fontSize = 13.sp, color = Muted)
        }
        Spacer(Modifier.height(18.dp))
        Card(
            Modifier.fillMaxWidth().clickable(onClick = onChooseServer),
            shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 17.dp)) {
                Text("SERVER", fontSize = 13.sp, color = Muted, fontWeight = FontWeight.Bold)
                Text(selectedServer, fontSize = 21.sp, fontWeight = FontWeight.Bold, color = Ink)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text("The first START asks for VPN permission", color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun SpeedBox(title: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, fontSize = 13.sp, color = Muted, fontWeight = FontWeight.SemiBold)
        Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
}
