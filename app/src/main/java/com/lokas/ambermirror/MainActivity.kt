package com.lokas.ambermirror

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.lokas.ambermirror.net.DiscoveredPeer
import com.lokas.ambermirror.net.StreamPreset
import com.lokas.ambermirror.net.StreamStats
import com.lokas.ambermirror.service.MirrorRole
import com.lokas.ambermirror.service.MirrorService
import com.lokas.ambermirror.service.MirrorTouchService
import com.lokas.ambermirror.ui.AmberCircleNavButton
import com.lokas.ambermirror.ui.AmberColors
import com.lokas.ambermirror.ui.AmberNeonCard
import com.lokas.ambermirror.ui.AmberParticleField
import com.lokas.ambermirror.ui.AmberSoundFx
import com.lokas.ambermirror.ui.AmberStatusPill
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue

class MainActivity : ComponentActivity() {

    private var mirrorService by mutableStateOf<MirrorService?>(null)
    private var serviceBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? MirrorService.LocalBinder ?: return
            val svc = binder.getService()
            mirrorService = svc
            serviceBound = true
            if (hasRequiredPermissions()) {
                svc.startDiscovery()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mirrorService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val attrs = window.attributes
        attrs.preferredRefreshRate = 120f
        window.attributes = attrs

        val svcIntent = Intent(this, MirrorService::class.java)
        startService(svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        setContent {
            AmberMirrorApp(
                service = mirrorService,
                onPermissionsGranted = {
                    ensureBluetoothEnabled()
                    mirrorService?.startDiscovery()
                },
                getDisplayMetrics = {
                    val metrics = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    windowManager.defaultDisplay.getRealMetrics(metrics)
                    metrics
                }
            )
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            unbindService(connection)
            serviceBound = false
        }
        super.onDestroy()
    }

    private fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureBluetoothEnabled() {
        val btMgr = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        if (adapter != null && !adapter.isEnabled) {
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        fun requiredPermissions(): Array<String> {
            val list = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.RECORD_AUDIO
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                list += Manifest.permission.BLUETOOTH_SCAN
                list += Manifest.permission.BLUETOOTH_ADVERTISE
                list += Manifest.permission.BLUETOOTH_CONNECT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                list += Manifest.permission.NEARBY_WIFI_DEVICES
                list += Manifest.permission.POST_NOTIFICATIONS
            }
            return list.toTypedArray()
        }
    }
}

private sealed interface CarouselItem {
    data object BroadcastLocal : CarouselItem
    data class RemotePeer(val peer: DiscoveredPeer) : CarouselItem
}

@Composable
fun AmberMirrorApp(
    service: MirrorService?,
    onPermissionsGranted: () -> Unit,
    getDisplayMetrics: () -> DisplayMetrics
) {
    val context = LocalContext.current
    var selectedPreset by remember { mutableStateOf(StreamPreset.ULTRA_120) }
    var sfxEnabled by remember { mutableStateOf(true) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        onPermissionsGranted()
    }

    LaunchedEffect(Unit) {
        permLauncher.launch(MainActivity.requiredPermissions())
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val dm = getDisplayMetrics()
            service?.startHosting(
                resultCode = res.resultCode,
                resultData = res.data!!,
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                screenDpi = dm.densityDpi,
                preset = selectedPreset
            )
        }
    }

    fun launchScreenShare() {
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    val role by (service?.role?.collectAsState() ?: remember { mutableStateOf(MirrorRole.IDLE) })
    val stats by (service?.stats?.collectAsState() ?: remember { mutableStateOf(StreamStats()) })
    val statusMsg by (service?.statusMessage?.collectAsState()
        ?: remember { mutableStateOf("Inicializace...") })
    val peers by (service?.bleDiscovery?.peers?.collectAsState()
        ?: remember { mutableStateOf(emptyList()) })
    val isBtReady by (service?.bleDiscovery?.isBluetoothReady?.collectAsState()
        ?: remember { mutableStateOf(false) })
    val remoteAspect by (service?.remoteAspectRatio?.collectAsState()
        ?: remember { mutableStateOf(16f / 9f) })
    val isAudioMuted by (service?.isAudioMuted?.collectAsState()
        ?: remember { mutableStateOf(false) })

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AmberColors.OledBlack)
    ) {
        if (role == MirrorRole.VIEWING) {
            ViewerScreen(
                aspectRatio = remoteAspect,
                stats = stats,
                statusMsg = statusMsg,
                isAudioMuted = isAudioMuted,
                onToggleMute = { service?.toggleAudioMute() },
                onTouch = { action, nx, ny -> service?.sendTouchEvent(action, nx, ny) },
                onSurfaceReady = { service?.attachViewerSurface(it) },
                onSwapToHost = {
                    AmberSoundFx.playConnect()
                    service?.stopAllStreaming()
                    launchScreenShare()
                },
                onStop = {
                    AmberSoundFx.playTick()
                    service?.stopAllStreaming()
                }
            )
        } else {
            AmberParticleField()

            val usbIp = remember(peers, statusMsg) { service?.bleDiscovery?.getUsbIpv4Address() }

            DashboardScreen(
                deviceName = Build.MODEL ?: "Android",
                role = role,
                stats = stats,
                statusMsg = statusMsg,
                peers = peers,
                isBtReady = isBtReady,
                usbIp = usbIp,
                selectedPreset = selectedPreset,
                sfxEnabled = sfxEnabled,
                onSelectPreset = {
                    AmberSoundFx.playTick()
                    selectedPreset = it
                },
                onToggleSfx = {
                    sfxEnabled = !sfxEnabled
                    AmberSoundFx.enabled = sfxEnabled
                },
                onRefreshDiscovery = {
                    AmberSoundFx.playTick()
                    service?.startDiscovery()
                },
                onStartHost = {
                    AmberSoundFx.playConnect()
                    launchScreenShare()
                },
                onStopHost = {
                    AmberSoundFx.playTick()
                    service?.stopAllStreaming()
                },
                onConnectPeer = { peer ->
                    AmberSoundFx.playConnect()
                    service?.connectAsViewer(peer)
                },
                onConnectUsb = {
                    AmberSoundFx.playConnect()
                    service?.connectAsViewerToIp("127.0.0.1", "USB Přímé")
                }
            )
        }
    }
}

@Composable
private fun DashboardScreen(
    deviceName: String,
    role: MirrorRole,
    stats: StreamStats,
    statusMsg: String,
    peers: List<DiscoveredPeer>,
    isBtReady: Boolean,
    usbIp: String?,
    selectedPreset: StreamPreset,
    sfxEnabled: Boolean,
    onSelectPreset: (StreamPreset) -> Unit,
    onToggleSfx: () -> Unit,
    onRefreshDiscovery: () -> Unit,
    onStartHost: () -> Unit,
    onStopHost: () -> Unit,
    onConnectPeer: (DiscoveredPeer) -> Unit,
    onConnectUsb: () -> Unit
) {
    val items = remember(peers) {
        listOf(CarouselItem.BroadcastLocal) + peers.map { CarouselItem.RemotePeer(it) }
    }
    val pagerState = rememberPagerState(pageCount = { items.size })
    val scope = rememberCoroutineScope()

    LaunchedEffect(pagerState.currentPage) {
        AmberSoundFx.playTick()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "AMBER",
                        color = AmberColors.AmberNeon,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.sp
                    )
                    Text(
                        text = "MIRROR",
                        color = AmberColors.TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Light,
                        letterSpacing = 2.sp
                    )
                }
                Text(
                    text = deviceName,
                    color = AmberColors.TextMuted,
                    fontSize = 12.sp
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AmberStatusPill(
                    text = if (isBtReady) "BT AKTIVNÍ" else "ZAPNOUT BT",
                    color = if (isBtReady) AmberColors.EmeraldNeon else AmberColors.AmberOrange
                )
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AmberColors.GlassCard)
                        .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                        .clickable(onClick = onRefreshDiscovery),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = "Obnovit",
                        tint = AmberColors.AmberNeon,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AmberColors.GlassCard)
                        .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                        .clickable(onClick = onToggleSfx),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (sfxEnabled) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                        contentDescription = "Zvuk",
                        tint = if (sfxEnabled) AmberColors.AmberNeon else AmberColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Live Status Pill
        AmberStatusPill(
            text = if (role == MirrorRole.HOSTING && stats.fps > 0) {
                "VYSÍLÁM • ${stats.fps} FPS • ${"%.1f".format(stats.bitrateMbps)} Mbps"
            } else {
                statusMsg.uppercase()
            },
            color = if (role == MirrorRole.HOSTING) AmberColors.EmeraldNeon else AmberColors.AmberNeon
        )

        val touchEnabled = MirrorTouchService.instance != null
        val ctx = LocalContext.current
        Spacer(modifier = Modifier.height(6.dp))
        AmberStatusPill(
            text = if (touchEnabled) "DOTYKOVÉ OVLÁDÁNÍ AKTIVNÍ" else "POVOLIT DOTYKOVÉ OVLÁDÁNÍ ↗",
            color = if (touchEnabled) AmberColors.EmeraldNeon else AmberColors.AmberOrange,
            modifier = if (!touchEnabled) {
                Modifier.clickable {
                    ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            } else Modifier
        )

        Spacer(modifier = Modifier.weight(0.5f))

        // 3D Coverflow Carousel
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(330.dp),
            contentAlignment = Alignment.Center
        ) {
            HorizontalPager(
                state = pagerState,
                contentPadding = PaddingValues(horizontal = 54.dp),
                pageSpacing = 12.dp,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val pageOffset =
                    ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                val absOffset = pageOffset.absoluteValue.coerceIn(0f, 1.5f)
                val isCenter = absOffset < 0.25f

                val scale = 1.0f - (absOffset * 0.18f)
                val rotY = (pageOffset * -28f).coerceIn(-36f, 36f)
                val cardAlpha = (1f - absOffset * 0.42f).coerceIn(0.35f, 1f)

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            rotationY = rotY
                            alpha = cardAlpha
                            cameraDistance = 14f * density
                        }
                        .padding(vertical = 12.dp)
                ) {
                    when (val item = items[page]) {
                        is CarouselItem.BroadcastLocal -> {
                            BroadcastHeroCard(
                                isActive = isCenter,
                                isHosting = role == MirrorRole.HOSTING,
                                preset = selectedPreset,
                                stats = stats,
                                onToggleHost = {
                                    if (role == MirrorRole.HOSTING) onStopHost() else onStartHost()
                                }
                            )
                        }

                        is CarouselItem.RemotePeer -> {
                            PeerDeviceCard(
                                isActive = isCenter,
                                peer = item.peer,
                                onConnect = { onConnectPeer(item.peer) }
                            )
                        }
                    }
                }
            }

            // Left / Right Circular Amber Navigation Arrows
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AmberCircleNavButton(
                    symbol = "‹",
                    onClick = {
                        scope.launch {
                            val prev = if (pagerState.currentPage > 0) {
                                pagerState.currentPage - 1
                            } else {
                                items.lastIndex
                            }
                            pagerState.animateScrollToPage(prev)
                        }
                    }
                )
                AmberCircleNavButton(
                    symbol = "›",
                    onClick = {
                        scope.launch {
                            val next = (pagerState.currentPage + 1) % items.size
                            pagerState.animateScrollToPage(next)
                        }
                    }
                )
            }
        }

        Spacer(modifier = Modifier.weight(0.5f))

        // Stream Quality Preset Selector
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            StreamPreset.entries.forEach { preset ->
                val active = preset == selectedPreset
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (active) AmberColors.AmberNeon.copy(alpha = 0.16f)
                            else AmberColors.GlassCard
                        )
                        .border(
                            width = if (active) 1.5.dp else 1.dp,
                            color = if (active) AmberColors.AmberNeon else Color.White.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(14.dp)
                        )
                        .clickable { onSelectPreset(preset) }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = preset.shortLabel,
                        color = if (active) AmberColors.AmberNeon else AmberColors.TextMuted,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // USB-C direct cable (Tethering) status / 1-tap settings opener
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(
                    if (usbIp != null) AmberColors.EmeraldNeon.copy(alpha = 0.16f)
                    else AmberColors.GlassCard
                )
                .border(
                    1.2.dp,
                    if (usbIp != null) AmberColors.EmeraldNeon else AmberColors.AmberOrange.copy(alpha = 0.65f),
                    RoundedCornerShape(14.dp)
                )
                .clickable {
                    if (usbIp == null) {
                        try {
                            val intent = Intent().apply {
                                setClassName("com.android.settings", "com.android.settings.TetherSettings")
                            }
                            ctx.startActivity(intent)
                        } catch (_: Throwable) {
                            ctx.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                        }
                    } else {
                        onConnectUsb()
                    }
                }
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(
                text = if (usbIp != null) {
                    "🔌 USB KABEL AKTIVNÍ ($usbIp)"
                } else {
                    "🔌 USB-C KABEL • ZAPNOUT USB SDÍLENÍ ↗"
                },
                color = if (usbIp != null) AmberColors.EmeraldNeon else AmberColors.AmberOrange,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.4.sp
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = if (peers.isEmpty()) {
                "Hledám druhé zařízení přes Bluetooth LE... (Otevři AmberMirror i na druhém zařízení)"
            } else {
                "Nalezeno zařízení: ${peers.size} • Přejeď prstem pro přepnutí"
            },
            color = AmberColors.TextMuted,
            fontSize = 11.sp,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun BroadcastHeroCard(
    isActive: Boolean,
    isHosting: Boolean,
    preset: StreamPreset,
    stats: StreamStats,
    onToggleHost: () -> Unit
) {
    AmberNeonCard(
        isActive = isActive,
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onToggleHost)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AmberStatusPill(
                    text = if (isHosting) "VYSÍLÁ ŽIVĚ" else "PŘIPRAVENO",
                    color = if (isHosting) AmberColors.EmeraldNeon else AmberColors.AmberNeon
                )
                Text(
                    text = preset.label,
                    color = AmberColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(AmberColors.AmberNeon.copy(alpha = 0.14f))
                        .border(1.5.dp, AmberColors.AmberNeon.copy(alpha = 0.65f), RoundedCornerShape(20.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isHosting) Icons.Rounded.Close else Icons.Rounded.ScreenShare,
                        contentDescription = null,
                        tint = AmberColors.AmberNeon,
                        modifier = Modifier.size(36.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = if (isHosting) "ZASTAVIT VYSÍLÁNÍ" else "SDÍLET OBRAZOVKU",
                    color = AmberColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.sp,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = if (isHosting) {
                        "${stats.width}×${stats.height} • ${stats.fps} FPS"
                    } else {
                        "Druhé zařízení uvidí tuto obrazovku"
                    },
                    color = AmberColors.TextMuted,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (isHosting) Color(0x33FF4444) else AmberColors.AmberNeon
                    )
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isHosting) Icons.Rounded.Close else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = if (isHosting) Color(0xFFFF7777) else Color.Black,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isHosting) "UKONČIT PŘENOS" else "SPUSTIT 120 FPS",
                        color = if (isHosting) Color(0xFFFF7777) else Color.Black,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.8.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun PeerDeviceCard(
    isActive: Boolean,
    peer: DiscoveredPeer,
    onConnect: () -> Unit
) {
    AmberNeonCard(
        isActive = isActive,
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onConnect)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AmberStatusPill(
                    text = if (peer.isHosting) "VYSÍLÁ" else "ONLINE BLE",
                    color = if (peer.isHosting) AmberColors.EmeraldNeon else AmberColors.AmberOrange
                )
                Text(
                    text = "${peer.rssi} dBm",
                    color = AmberColors.TextMuted,
                    fontSize = 11.sp
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(AmberColors.EmeraldNeon.copy(alpha = 0.12f))
                        .border(1.5.dp, AmberColors.EmeraldNeon.copy(alpha = 0.55f), RoundedCornerShape(20.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (peer.isHosting) Icons.Rounded.Cast else Icons.Rounded.Bluetooth,
                        contentDescription = null,
                        tint = if (peer.isHosting) AmberColors.EmeraldNeon else AmberColors.AmberNeon,
                        modifier = Modifier.size(34.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = peer.displayName,
                    color = AmberColors.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = peer.bestIp ?: "Wi-Fi Direct P2P Ready",
                    color = AmberColors.TextMuted,
                    fontSize = 12.sp
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(AmberColors.EmeraldNeon)
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.Black,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "SLEDOVAT OBRAZOVKU",
                        color = Color.Black,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.8.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewerScreen(
    aspectRatio: Float,
    stats: StreamStats,
    statusMsg: String,
    isAudioMuted: Boolean,
    onToggleMute: () -> Unit,
    onTouch: (action: Int, normX: Float, normY: Float) -> Unit,
    onSurfaceReady: (android.view.Surface?) -> Unit,
    onSwapToHost: () -> Unit,
    onStop: () -> Unit
) {
    var showHud by remember { mutableStateOf(true) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onSurfaceReady(holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int
                        ) {
                            onSurfaceReady(holder.surface)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onSurfaceReady(null)
                        }
                    })
                    setOnTouchListener { v, event ->
                        val w = v.width.coerceAtLeast(1).toFloat()
                        val h = v.height.coerceAtLeast(1).toFloat()
                        val nx = (event.x / w).coerceIn(0f, 1f)
                        val ny = (event.y / h).coerceIn(0f, 1f)
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> onTouch(MirrorTouchService.ACTION_DOWN, nx, ny)
                            MotionEvent.ACTION_MOVE -> onTouch(MirrorTouchService.ACTION_MOVE, nx, ny)
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                                onTouch(MirrorTouchService.ACTION_UP, nx, ny)
                        }
                        true
                    }
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .aspectRatio(aspectRatio.coerceIn(0.4f, 2.5f), matchHeightConstraintsFirst = false)
        )

        // Small HUD toggle handle at top-left so video area stays 100% touchable
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .systemBarsPadding()
                .padding(12.dp)
                .clip(RoundedCornerShape(50))
                .background(Color(0x990A0B0F))
                .border(1.dp, AmberColors.AmberNeon.copy(alpha = 0.5f), RoundedCornerShape(50))
                .clickable { showHud = !showHud }
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(
                text = if (showHud) "Skrýt HUD" else "HUD",
                color = AmberColors.AmberNeon,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }

        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .systemBarsPadding()
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xCC0A0B0F))
                    .border(1.2.dp, AmberColors.AmberNeon.copy(alpha = 0.65f), RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (stats.fps > 0) {
                        "${stats.fps} FPS • ${"%.1f".format(stats.bitrateMbps)} Mbps • ${stats.width}×${stats.height}"
                    } else {
                        statusMsg
                    },
                    color = AmberColors.EmeraldNeon,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.1f))
                        .clickable(onClick = onToggleMute)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(
                        imageVector = if (isAudioMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                        contentDescription = "Zvuk",
                        tint = if (isAudioMuted) AmberColors.TextMuted else AmberColors.AmberNeon,
                        modifier = Modifier.size(16.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(AmberColors.AmberNeon.copy(alpha = 0.2f))
                        .clickable(onClick = onSwapToHost)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.SwapHoriz,
                            contentDescription = "Obrátit směr",
                            tint = AmberColors.AmberNeon,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Sdílet toto",
                            color = AmberColors.AmberNeon,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0x44FF4444))
                        .clickable(onClick = onStop)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Ukončit",
                        color = Color(0xFFFF8888),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}
