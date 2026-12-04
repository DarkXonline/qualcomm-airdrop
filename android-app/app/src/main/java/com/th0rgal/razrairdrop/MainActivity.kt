package com.th0rgal.razrairdrop

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.th0rgal.razrairdrop.ui.theme.LocalOrbPalette
import com.th0rgal.razrairdrop.ui.theme.RazrAirDropTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val showHistory = mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(AirDropIsland.EXTRA_OPEN_HISTORY, false)) showHistory.value = true
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.BLUETOOTH_ADVERTISE] == true) {
            AirDropController.readCachedState()?.let { state ->
                AirDropBleWake.setDiscoverableActive(applicationContext, state.discoverable)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AirDropController.attach(applicationContext)
        HistoryStore.load(applicationContext)
        if (intent?.getBooleanExtra(AirDropIsland.EXTRA_OPEN_HISTORY, false) == true) showHistory.value = true

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val missingPermissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }

        AirDropIsland.ensureChannels(applicationContext)

        setContent {
            val useDark = isSystemInDarkTheme()
            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                )
            }

            RazrAirDropTheme(darkTheme = useDark) {
                if (showHistory.value) {
                    val dir = AirDropController.stateFlow.collectAsState().value?.downloadDir
                        ?: AirDropController.readCachedState(Long.MAX_VALUE)?.downloadDir
                        ?: "/sdcard/Download/AirDrop"
                    HistoryScreen(downloadDir = dir, onBack = { showHistory.value = false })
                } else {
                    AirDropSettingsScreen(
                        onRequestAddTile = { requestAddQuickSettingsTile() },
                        onOpenHistory = { showHistory.value = true },
                    )
                }
            }
        }
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, "Edit Quick Settings shade to add AirDrop tile", Toast.LENGTH_LONG).show()
            return
        }
        val sbm = getSystemService(StatusBarManager::class.java) ?: return
        sbm.requestAddTileService(
            ComponentName(this, AirDropTileService::class.java),
            getString(R.string.tile_label),
            Icon.createWithResource(this, R.drawable.ic_qs_airdrop),
            mainExecutor,
        ) { resultCode ->
            val msg = when (resultCode) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "AirDrop tile added to Quick Settings"
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "AirDrop tile is already in Quick Settings"
                else -> "Tile request dismissed"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AirDropSettingsScreen(
    onRequestAddTile: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val initialCached = remember { AirDropController.readCachedState(Long.MAX_VALUE) }
    var state by remember { mutableStateOf(initialCached ?: AirDropState()) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scannedPeers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var feedback by remember { mutableStateOf<String?>(null) }

    var nameInput by remember { mutableStateOf(state.deviceName) }
    var dirInput by remember { mutableStateOf(state.downloadDir) }
    var dirDisplayInput by remember { mutableStateOf(formatFriendlyStoragePath(state.downloadDir)) }
    var channelInput by remember { mutableIntStateOf(state.channel) }
    var speedInput by remember { mutableStateOf(state.speedProfile) }
    var autoStartInput by remember { mutableStateOf(state.autoStart) }
    var restoreOnOffInput by remember { mutableStateOf(state.restoreOnOff) }
    var convertLivePhotosInput by remember { mutableStateOf(MotionPhotoConverter.isEnabled(context)) }
    var sendLivePhotosInput by remember { mutableStateOf(LivePhotoEncoder.isEnabled(context)) }
    var configDirty by remember { mutableStateOf(false) }

    var showLogsSheet by remember { mutableStateOf(false) }
    var logsText by remember { mutableStateOf("") }

    fun syncInputsFrom(s: AirDropState) {
        if (!configDirty) {
            nameInput = s.deviceName
            dirInput = s.downloadDir
            dirDisplayInput = formatFriendlyStoragePath(s.downloadDir)
            channelInput = s.channel
            speedInput = s.speedProfile
            autoStartInput = s.autoStart
            restoreOnOffInput = s.restoreOnOff
        }
    }

    fun applyState(s: AirDropState, syncInputs: Boolean = true) {
        state = s
        if (syncInputs) {
            syncInputsFrom(s)
        }
        AirDropBleWake.setDiscoverableActive(context, s.discoverable)
    }

    // Initial live fetch + gentle periodic refresh while screen is visible
    LaunchedEffect(Unit) {
        initialCached?.let { AirDropBleWake.setDiscoverableActive(context, it.discoverable) }
        val initial = AirDropController.getStatus()
        applyState(initial)
        while (true) {
            delay(4000)
            if (!busy && !scanning) {
                val fresh = AirDropController.readCachedState() ?: AirDropController.getStatus()
                applyState(fresh)
            }
        }
    }

    // Instant updates pushed by airdropd (state broadcasts) and other screens/tile.
    LaunchedEffect(Unit) {
        AirDropController.stateFlow.collect { s ->
            if (s != null && !busy) applyState(s)
        }
    }

    val effectivePeers = remember(state.peers, scannedPeers) {
        val byKey = linkedMapOf<String, AirDropPeer>()
        scannedPeers.forEach { byKey[it.mac ?: it.id] = it }
        state.peers.forEach { p ->
            val key = p.mac ?: p.id
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = p
            } else {
                byKey[key] = existing.copy(
                    name = existing.name.ifBlank { p.name },
                    rssi = p.rssi ?: existing.rssi,
                )
            }
        }
        byKey.values.toList()
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
    ) {
        val cutoutPadding = WindowInsets.displayCutout.asPaddingValues()
        val cutoutBottom = cutoutPadding.calculateBottomPadding()
        val isWideScreen = maxWidth >= 640.dp
        val isCoverScreen = !isWideScreen &&
            (maxHeight < 620.dp || maxWidth < 380.dp || cutoutBottom > 0.dp)
        val horizontalPad = if (isCoverScreen) 14.dp else 18.dp
        val bottomSafePad = if (isCoverScreen) 92.dp else 28.dp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPad)
                .padding(top = if (isCoverScreen) 8.dp else 14.dp, bottom = bottomSafePad),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    busy || scanning -> palette.amber
                                    !state.moduleInstalled || !state.rootAvailable -> palette.red
                                    state.discoverable -> palette.green
                                    else -> palette.fgSubtle
                                }
                            ),
                    )
                    Text(
                        text = "AirDrop",
                        style = MaterialTheme.typography.headlineSmall,
                        color = palette.fgStrong,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IconButton(onClick = onOpenHistory) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = "Transfer history",
                            tint = palette.fgMuted,
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                applyState(AirDropController.getStatus())
                                busy = false
                            }
                        },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh status",
                            tint = palette.fgMuted,
                        )
                    }
                    IconButton(
                        onClick = {
                            showLogsSheet = true
                            scope.launch {
                                logsText = "Loading logs…"
                                logsText = AirDropController.readLogs()
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = "Daemon logs",
                            tint = palette.fgMuted,
                        )
                    }
                }
            }

            // Hero status card + primary CTA
            OrbCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    !state.rootAvailable -> "Root Required"
                                    !state.moduleInstalled -> "Module Not Installed"
                                    busy -> "Updating Radio…"
                                    state.discoverable -> "Discoverable"
                                    else -> "Off"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.fgStrong,
                            )
                            Text(
                                text = when {
                                    !state.rootAvailable -> "Grant su permission in Magisk / KernelSU"
                                    !state.moduleInstalled -> "Flash xiaomi15-dada-airdrop-magisk zip and reboot"
                                    state.discoverable -> "${state.deviceName} · ${state.mode.label}"
                                    else -> "AWDL radio idle · Wi-Fi unaffected"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.fgMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = palette.fgStrong,
                            )
                        }
                    }

                    // Telemetry chips
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusChip(
                            text = if (state.driverLoaded) "AWDL KO" else "Stock KO",
                            dotColor = if (state.driverLoaded) palette.green else palette.amber,
                        )
                        StatusChip(
                            text = "Ch ${state.channel} · ${state.freq} MHz",
                            dotColor = if (state.awdlEnabled) palette.blue else palette.fgSubtle,
                        )
                        StatusChip(
                            text = "${effectivePeers.size} peers",
                            dotColor = if (effectivePeers.isNotEmpty()) palette.green else palette.fgSubtle,
                        )
                    }

                    // Primary Monochrome CTA
                    Button(
                        onClick = {
                            scope.launch {
                                busy = true
                                feedback = null
                                applyState(AirDropController.toggle(context))
                                busy = false
                            }
                        },
                        enabled = !busy && state.moduleInstalled && state.rootAvailable,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.fgStrong,
                            contentColor = palette.bg,
                        ),
                    ) {
                        Icon(
                            imageVector = if (state.discoverable) Icons.Rounded.WifiTetheringOff else Icons.Rounded.WifiTethering,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (state.discoverable) "Turn Off AirDrop" else "Enable AirDrop",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    // Error / feedback line
                    val banner = feedback ?: state.lastError.takeIf { it.isNotBlank() }
                    if (banner != null) {
                        Text(
                            text = banner,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.lastError.isNotBlank() && feedback == null) palette.red else palette.fgMuted,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // Pending incoming Ask-mode request card
            if (state.pendingRequest.isNotBlank()) {
                OrbCard(borderColor = palette.blue) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionHeader("INCOMING TRANSFER")
                        Text(
                            text = state.pendingRequest,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgStrong,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.declineIncoming(context)
                                        applyState(AirDropController.getStatus(), syncInputs = false)
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, palette.red),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.red),
                            ) {
                                Text("Decline")
                            }
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.acceptIncoming(context)
                                        applyState(AirDropController.getStatus(), syncInputs = false)
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.green,
                                    contentColor = Color.White,
                                ),
                            ) {
                                Text("Accept")
                            }
                        }
                    }
                }
            }

            // Receiving Mode Segmented Selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("RECEIVING MODE")
                OrbCard(padding = 4.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        ReceiveMode.entries.forEach { mode ->
                            val selected = state.mode == mode
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) palette.surfaceHover else Color.Transparent)
                                    .border(
                                        width = if (selected) 1.dp else 0.dp,
                                        color = if (selected) palette.border else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                    .clickable(enabled = !busy && state.moduleInstalled) {
                                        scope.launch {
                                            busy = true
                                            feedback = null
                                            applyState(AirDropController.setMode(mode, context))
                                            busy = false
                                        }
                                    }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) palette.fgStrong else palette.fgMuted,
                                )
                            }
                        }
                    }
                }
            }

            // Nearby Peers
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SectionHeader("NEARBY PEERS")
                    TextButton(
                        onClick = {
                            scope.launch {
                                scanning = true
                                feedback = null
                                val (found, err) = AirDropController.browse(5)
                                scannedPeers = found
                                if (err != null) feedback = err
                                applyState(AirDropController.getStatus(), syncInputs = false)
                                scanning = false
                            }
                        },
                        enabled = !scanning && !busy && state.moduleInstalled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.8.dp,
                                color = palette.blue,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Scanning…", color = palette.blue, fontSize = 12.sp)
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Radar,
                                contentDescription = null,
                                tint = palette.blue,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Scan", color = palette.blue, fontSize = 12.sp)
                        }
                    }
                }

                OrbCard {
                    if (effectivePeers.isEmpty()) {
                        Text(
                            text = if (state.discoverable) {
                                "Listening on AWDL ch ${state.channel} (${state.freq} MHz). Tap Scan to query AirDrop receivers."
                            } else {
                                "Enable AirDrop or tap Scan to discover nearby Apple / omdrop devices."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgMuted,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            effectivePeers.forEachIndexed { idx, peer ->
                                if (idx > 0) HorizontalDivider(color = palette.border, thickness = 1.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = when (peer.kind) {
                                                DeviceKind.PHONE -> Icons.Rounded.Smartphone
                                                DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
                                                DeviceKind.TABLET -> Icons.Rounded.TabletMac
                                                DeviceKind.OTHER -> Icons.Rounded.Devices
                                            },
                                            contentDescription = null,
                                            tint = if (peer.discoveredViaAirDrop) palette.green else palette.fgMuted,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Column {
                                            Text(
                                                text = peer.displayTitle,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = palette.fgStrong,
                                            )
                                            peer.mac?.let { mac ->
                                                Text(
                                                    text = mac,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    color = palette.fgSubtle,
                                                )
                                            }
                                        }
                                    }
                                    peer.rssi?.let { rssi ->
                                        Text(
                                            text = "$rssi dBm",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            color = palette.fgMuted,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Configuration Card
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("CONFIGURATION")
                OrbCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it; configDirty = true },
                            label = { Text("Device Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        )

                        val internalStorageHint = formatInternalStoragePath(dirInput)
                        OutlinedTextField(
                            value = dirDisplayInput,
                            onValueChange = { typed ->
                                dirDisplayInput = typed
                                dirInput = resolveRealStoragePath(typed)
                                configDirty = true
                            },
                            label = { Text("Download Directory") },
                            supportingText = {
                                Text(
                                    text = internalStorageHint,
                                    fontSize = 11.sp,
                                    color = palette.fgSubtle,
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val normalizedDir = dirInput
                                .replace(Regex("^/storage/emulated/0"), "/sdcard")
                                .trimEnd('/')
                            listOf(
                                "/sdcard/Download/AirDrop" to "Downloads/AirDrop",
                                "/sdcard/Download" to "Downloads",
                            ).forEach { (preset, label) ->
                                FilterChip(
                                    selected = normalizedDir == preset,
                                    onClick = {
                                        dirInput = preset
                                        dirDisplayInput = label
                                        configDirty = true
                                    },
                                    label = { Text(label, fontSize = 12.sp) },
                                )
                            }
                        }

                        // AWDL Channel picker
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "AWDL Social Channel",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.fgMuted,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(
                                    44 to "Ch 44 (5 GHz · Fast · Europe/Global)",
                                    6 to "Ch 6 (2.4 GHz · Best Wi-Fi coexist)",
                                    149 to "Ch 149 (5 GHz · US/FCC only)",
                                ).forEach { (ch, label) ->
                                    FilterChip(
                                        selected = channelInput == ch,
                                        onClick = { channelInput = ch; configDirty = true },
                                        label = { Text(label, fontSize = 12.sp) },
                                    )
                                }
                            }
                        }

                        // AWDL transfer speed profile
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Transfer Speed",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.fgMuted,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(
                                    "max" to "Max (65 Mbps)",
                                    "fast" to "Long range (39 Mbps)",
                                    "compatible" to "Compatible (6 Mbps, slow)",
                                ).forEach { (id, label) ->
                                    FilterChip(
                                        selected = speedInput == id,
                                        onClick = { speedInput = id; configDirty = true },
                                        label = { Text(label, fontSize = 12.sp) },
                                    )
                                }
                            }
                        }

                        // Auto-start on boot
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Start on boot",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Restore receiving mode after reboot",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = autoStartInput,
                                onCheckedChange = { autoStartInput = it; configDirty = true },
                            )
                        }

                        // Auto-restore stock driver when AirDrop turns Off
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Auto-restore stock driver",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Swap back to stock Wi-Fi KO when Off (~3s reconnect)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = restoreOnOffInput,
                                onCheckedChange = { restoreOnOffInput = it; configDirty = true },
                            )
                        }

                        // Convert received iPhone Live Photos -> Xiaomi Motion Photos
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Convert iPhone Live Photos",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Pack Live Photo pairs into Xiaomi Motion Photos (MVIMG)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = convertLivePhotosInput,
                                onCheckedChange = { enabled ->
                                    convertLivePhotosInput = enabled
                                    MotionPhotoConverter.setEnabled(context, enabled)
                                    feedback = if (enabled) {
                                        "Live Photos will convert to Motion Photos"
                                    } else {
                                        "Live Photo conversion disabled"
                                    }
                                },
                            )
                        }

                        // Convert outgoing Xiaomi Motion Photos -> Apple Live Photos (.pvt)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Send Motion Photos as Live Photos",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Convert Xiaomi MVIMG files to Apple Live Photo (.pvt) on send",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = sendLivePhotosInput,
                                onCheckedChange = { enabled ->
                                    sendLivePhotosInput = enabled
                                    LivePhotoEncoder.setEnabled(context, enabled)
                                    feedback = if (enabled) {
                                        "Motion Photos will send as Apple Live Photos"
                                    } else {
                                        "Motion Photos will send as plain JPEG"
                                    }
                                },
                            )
                        }

                        if (configDirty) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        applyState(
                                            AirDropController.setConfig(
                                                deviceName = nameInput,
                                                downloadDir = dirInput,
                                                channel = channelInput,
                                                speedProfile = speedInput,
                                                autoStart = autoStartInput,
                                                restoreOnOff = restoreOnOffInput,
                                                context = context,
                                            ),
                                            syncInputs = false,
                                        )
                                        configDirty = false
                                        feedback = "Configuration saved"
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.fgStrong,
                                    contentColor = palette.bg,
                                ),
                            ) {
                                Text("Save Settings")
                            }
                        }
                    }
                }
            }

            // Quick Actions & Driver Swap (no reboot needed)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.driverLoaded) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                feedback = "Restoring stock Wi-Fi driver (no reboot)…"
                                val s = AirDropController.unloadDriver()
                                applyState(s, syncInputs = false)
                                feedback = if (!s.driverLoaded) "Stock Wi-Fi driver restored in RAM" else s.lastError
                                busy = false
                            }
                        },
                        enabled = !busy && state.moduleInstalled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, palette.border),
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Restore Stock KO", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                feedback = "Reloading AWDL driver in RAM…"
                                val s = AirDropController.loadDriver(force = true)
                                applyState(s, syncInputs = false)
                                feedback = if (s.driverLoaded) "AWDL driver reloaded in RAM" else s.lastError
                                busy = false
                            }
                        },
                        enabled = !busy && state.moduleInstalled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, palette.border),
                    ) {
                        Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reload AWDL", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                feedback = "Loading AWDL driver in RAM…"
                                val s = AirDropController.loadDriver(force = false)
                                applyState(s, syncInputs = false)
                                feedback = if (s.driverLoaded) "AWDL driver loaded in RAM" else s.lastError
                                busy = false
                            }
                        },
                        enabled = !busy && state.moduleInstalled,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, palette.border),
                    ) {
                        Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Load AWDL KO", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onRequestAddTile,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, palette.border),
                    ) {
                        Icon(Icons.Rounded.GridView, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add QS Tile", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (state.driverLoaded) {
                OutlinedButton(
                    onClick = onRequestAddTile,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, palette.border),
                ) {
                    Icon(Icons.Rounded.GridView, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add QS Tile", fontSize = 13.sp)
                }
            }

            // HyperOS Super Island (focus notification) status row
            val focus = remember { AirDropIsland.focusStatus(context) }
            OrbCard {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "HyperOS Super Island",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.fgStrong,
                    )
                    Text(
                        text = focus.second,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (focus.first) palette.green else palette.amber,
                    )
                }
            }
        }

        if (showLogsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showLogsSheet = false },
                containerColor = palette.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 8.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SectionHeader("DAEMON & RADIO LOGS")
                        TextButton(
                            onClick = {
                                scope.launch { logsText = AirDropController.readLogs() }
                            }
                        ) {
                            Text("Refresh")
                        }
                    }
                    if (state.awdlStatus.isNotBlank()) {
                        Text(
                            text = state.awdlStatus,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = palette.green,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 380.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.bg)
                            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        Text(
                            text = logsText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = palette.fgMuted,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

private fun formatFriendlyStoragePath(realPath: String): String {
    val normalized = realPath.trim().trimEnd('/')
    val rel = when {
        normalized == "/sdcard" || normalized == "/storage/emulated/0" -> ""
        normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
        normalized.startsWith("/storage/emulated/0/") -> normalized.removePrefix("/storage/emulated/0/")
        else -> return normalized
    }
    return when {
        rel.isEmpty() -> "Internal storage"
        rel == "Download" -> "Downloads"
        rel.startsWith("Download/") -> "Downloads/${rel.removePrefix("Download/")}"
        else -> "Internal storage/$rel"
    }
}

private fun formatInternalStoragePath(realPath: String): String {
    val normalized = realPath.trim().trimEnd('/')
    val rel = when {
        normalized == "/sdcard" || normalized == "/storage/emulated/0" -> ""
        normalized.startsWith("/sdcard/") -> normalized.removePrefix("/sdcard/")
        normalized.startsWith("/storage/emulated/0/") -> normalized.removePrefix("/storage/emulated/0/")
        else -> return normalized
    }
    return if (rel.isEmpty()) "Internal storage" else "Internal storage/$rel"
}

private fun resolveRealStoragePath(displayOrRealPath: String): String {
    val trimmed = displayOrRealPath.trim().trimEnd('/')
    return when {
        trimmed.isEmpty() -> "/sdcard/Download/AirDrop"
        trimmed.startsWith("/") -> trimmed
        trimmed.equals("Internal storage", ignoreCase = true) -> "/sdcard"
        trimmed.startsWith("Internal storage/", ignoreCase = true) ->
            "/sdcard/${trimmed.substring("Internal storage/".length)}"
        trimmed.equals("Downloads", ignoreCase = true) -> "/sdcard/Download"
        trimmed.startsWith("Downloads/", ignoreCase = true) ->
            "/sdcard/Download/${trimmed.substring("Downloads/".length)}"
        else -> "/sdcard/$trimmed"
    }
}

@Composable
private fun SectionHeader(text: String) {
    val palette = LocalOrbPalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = palette.fgSubtle,
    )
}

@Composable
private fun OrbCard(
    borderColor: Color? = null,
    padding: androidx.compose.ui.unit.Dp = 16.dp,
    content: @Composable () -> Unit,
) {
    val palette = LocalOrbPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.surface,
        border = BorderStroke(1.dp, borderColor ?: palette.border),
    ) {
        Box(modifier = Modifier.padding(padding)) {
            content()
        }
    }
}

@Composable
private fun StatusChip(text: String, dotColor: Color) {
    val palette = LocalOrbPalette.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(palette.surfaceHover)
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = palette.fgMuted,
        )
    }
}
