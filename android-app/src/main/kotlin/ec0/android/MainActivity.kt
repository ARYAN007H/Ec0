package ec0.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val BlueprintDark = darkColorScheme(
    background = Color(0xFF0B213B),
    surface = Color(0xFF112B4A),
    surfaceVariant = Color(0xFF17365A),
    primary = Color(0xFFE66B4C),
    onPrimary = Color.White,
    secondary = Color(0xFF34D399),
    onBackground = Color(0xFFEDF5FF),
    onSurface = Color(0xFFEDF5FF),
    outline = Color(0xFF264B75),
)

private val DaylightLight = lightColorScheme(
    background = Color(0xFFF3EEE2),
    surface = Color(0xFFFAF7F0),
    surfaceVariant = Color(0xFFEBE4D4),
    primary = Color(0xFFB84A2D),
    onPrimary = Color.White,
    secondary = Color(0xFF059669),
    onBackground = Color(0xFF172E22),
    onSurface = Color(0xFF172E22),
    outline = Color(0xFFD4CBB8),
)

/**
 * Thin native Jetpack Compose Android UI powered 100% by the Rust `ec0-runtime` engine
 * via `Ec0NativeBridge` (`libec0_core.so`).
 */
class MainActivity : ComponentActivity() {
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ec0CompanionService.ensureStarted(this)
        requestRuntimePermissionsIfNeeded()
        setContent {
            var darkTheme by remember { mutableStateOf(true) }
            MaterialTheme(colorScheme = if (darkTheme) BlueprintDark else DaylightLight) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Ec0AndroidApp(
                        darkTheme = darkTheme,
                        onToggleTheme = { darkTheme = !darkTheme },
                    )
                }
            }
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            add(Manifest.permission.CAMERA)
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (wanted.isNotEmpty()) {
            permLauncher.launch(wanted.toTypedArray())
        }
    }
}

@Composable
private fun Ec0AndroidApp(
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
) {
    val state by Ec0NativeBridge.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }

    fun send(action: org.json.JSONObject) {
        scope.launch(Dispatchers.IO) { Ec0NativeBridge.dispatch(action) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("ec0", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .background(
                            if (state.connected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                            CircleShape,
                        ),
                )
                Text(
                    text = state.peerAlias ?: "${state.lanIp}:${state.tcpPort}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.72f),
                )
            }
            OutlinedButton(onClick = onToggleTheme) {
                Text(if (darkTheme) "Daylight" else "Blueprint", fontSize = 12.sp)
            }
        }

        // 3 clean tabs
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Control", "Clipboard", "Pair").forEachIndexed { idx, label ->
                val active = selectedTab == idx
                Button(
                    onClick = { selectedTab = idx },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (selectedTab) {
                0 -> ControlTab(state, context, ::send)
                1 -> ClipboardTab(state, context, ::send)
                else -> PairTab(state, context, ::send)
            }
        }

        Text(
            text = "${state.statusBanner} · Rust ${if (state.nativeLoaded) "Active" else "Fallback"}",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f),
        )
    }
}

@Composable
private fun ControlTab(
    state: Ec0State,
    context: Context,
    send: (org.json.JSONObject) -> Unit,
) {
    if (state.activeOtp != null) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("2FA OTP (${state.activeOtpSource ?: "Code"})", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
                    Text(state.activeOtp, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                }
                Button(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("ec0-otp", state.activeOtp))
                }) { Text("Copy") }
            }
        }
    }

    FeatureCard(
        title = "Extend Display (Sidecar)",
        subtitle = if (state.sidecarActive) "Active · 2nd display receiver" else "Use phone as 2nd Linux display",
        active = state.sidecarActive,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                send(Ec0NativeBridge.cmdSimple("toggle_sidecar"))
                if (!state.sidecarActive) {
                    context.startActivity(Intent(context, SidecarDisplayActivity::class.java))
                }
            }) { Text(if (state.sidecarActive) "Stop Sidecar" else "Extend Display") }
            OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSimple("toggle_mirror")) }) {
                Text(if (state.mirrorActive) "Stop Mirror" else "Screen Mirror")
            }
        }
    }

    FeatureCard(
        title = "Universal Control (Opposite-Edge)",
        subtitle = when (state.ucEdge) {
            "right" -> "Laptop RIGHT → Phone LEFT"
            "left" -> "Laptop LEFT → Phone RIGHT"
            else -> "Off"
        },
        active = state.ucEdge != "off",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("off" to "Off", "left" to "Left", "right" to "Right").forEach { (id, label) ->
                val sel = state.ucEdge == id
                Button(
                    onClick = { send(Ec0NativeBridge.cmdSetUcEdge(id)) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) { Text(label, fontSize = 12.sp) }
            }
        }
    }

    FeatureCard(
        title = "Continuity Phone Webcam & Audio",
        subtitle = if (state.cameraActive) "Streaming (${if (state.cameraFront) "Front" else "Rear"})" else "Off",
        active = state.cameraActive,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { send(Ec0NativeBridge.cmdSimple("toggle_camera")) }) {
                Text(if (state.cameraActive) "Stop" else "Start")
            }
            OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSimple("flip_camera")) }) { Text("Flip") }
            OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSimple("toggle_audio")) }) {
                Text(if (state.audioActive) "Audio On" else "Audio")
            }
        }
    }

    FeatureCard(
        title = "Focus & Quick Actions",
        subtitle = "Focus: ${state.focusMode.uppercase()} · Channel: ${BuildConfig.DISTRIBUTION_CHANNEL}",
        active = state.focusMode != "off",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("off" to "Off", "work" to "Work", "dnd" to "DND").forEach { (id, label) ->
                OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSetFocus(id)) }) { Text(label, fontSize = 12.sp) }
            }
            OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSimple("toggle_ring")) }) {
                Text(if (state.ringing) "Stop" else "Ring", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ClipboardTab(
    state: Ec0State,
    context: Context,
    send: (org.json.JSONObject) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            modifier = Modifier.weight(1f),
            placeholder = { Text("Paste text, link, or 2FA SMS") },
            singleLine = true,
        )
        Button(onClick = {
            if (draft.isNotBlank()) {
                send(Ec0NativeBridge.cmdPushClipboard(draft.trim()))
                draft = ""
            }
        }) { Text("Sync") }
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Encrypted Shelf (${state.shelf.size}/20 · 30s sensitive scrub)", fontSize = 12.sp)
        OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSimple("clear_clipboard_shelf")) }) { Text("Clear", fontSize = 12.sp) }
    }
    state.shelf.forEach { item ->
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("ec0", item.text))
            },
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(item.text, fontSize = 13.sp, maxLines = 2)
                Text(
                    if (item.sensitive) "${item.origin} · auto-scrubs in 30s" else item.origin,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                )
            }
        }
    }
}

@Composable
private fun PairTab(
    state: Ec0State,
    context: Context,
    send: (org.json.JSONObject) -> Unit,
) {
    var showScanner by remember { mutableStateOf(false) }
    var manualUri by remember { mutableStateOf("") }
    val hasCamPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    FeatureCard(
        title = "Scan Linux Desktop QR (FIPS 203 ML-KEM-768)",
        subtitle = state.safetyNumber?.let { "Verified SAS: $it · Epoch ${state.epoch}" } ?: "Zero TOFU · 120s single-use QR nonce",
        active = state.connected,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { showScanner = !showScanner }) {
                Text(if (showScanner) "Close Camera" else "Scan QR Code")
            }
            if (state.connected) {
                OutlinedButton(onClick = { send(Ec0NativeBridge.cmdSimple("rekey_session")) }) { Text("Rekey") }
            }
        }
        if (showScanner && hasCamPerm) {
            Spacer(Modifier.height(8.dp))
            QrScannerView(onQrScanned = { uri ->
                showScanner = false
                send(Ec0NativeBridge.cmdPairQr(uri))
            })
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = manualUri,
                onValueChange = { manualUri = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Paste ec0://pair?v=2&...") },
                singleLine = true,
            )
            Button(onClick = {
                if (manualUri.isNotBlank()) {
                    send(Ec0NativeBridge.cmdPairQr(manualUri.trim()))
                    manualUri = ""
                }
            }) { Text("Pair") }
        }
    }

    if (state.pairedPeers.isNotEmpty()) {
        Text("Paired Devices", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        state.pairedPeers.forEach { p ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(p.alias, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(p.safetyNumber, fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = { send(Ec0NativeBridge.cmdConnectPeer(p.host, p.port)) }) { Text("Connect", fontSize = 12.sp) }
                        OutlinedButton(onClick = { send(Ec0NativeBridge.cmdRevokePeer(p.deviceId)) }) { Text("Revoke", fontSize = 12.sp) }
                    }
                }
            }
        }
    }

    if (state.discoveredPeers.isNotEmpty()) {
        Text("Discovered on Local Wi-Fi", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        state.discoveredPeers.forEach { d ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(d.alias, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("${d.host}:${d.port} · ${d.platform}", fontSize = 11.sp)
                    }
                    OutlinedButton(onClick = { send(Ec0NativeBridge.cmdConnectPeer(d.host, d.port)) }) {
                        Text("Connect", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun FeatureCard(
    title: String,
    subtitle: String,
    active: Boolean,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, if (active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(
                subtitle,
                fontSize = 12.sp,
                color = if (active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
            content()
        }
    }
}
