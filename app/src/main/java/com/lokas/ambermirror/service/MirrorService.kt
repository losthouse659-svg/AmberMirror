package com.lokas.ambermirror.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.lokas.ambermirror.MainActivity
import com.lokas.ambermirror.net.BleDiscoveryManager
import com.lokas.ambermirror.net.DiscoveredPeer
import com.lokas.ambermirror.net.MirrorProtocol
import com.lokas.ambermirror.net.StreamPreset
import com.lokas.ambermirror.net.StreamStats
import com.lokas.ambermirror.net.WifiDirectManager
import com.lokas.ambermirror.stream.AudioStreamCapture
import com.lokas.ambermirror.stream.AudioStreamPlayer
import com.lokas.ambermirror.stream.ScreenCaptureEncoder
import com.lokas.ambermirror.stream.ScreenStreamDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.math.roundToInt

enum class MirrorRole {
    IDLE,
    HOSTING,
    VIEWING
}

class MirrorService : Service() {

    companion object {
        private const val TAG = "MirrorService"
        private const val CHANNEL_ID = "amber_mirror_channel"
        private const val NOTIF_ID = 4872
    }

    inner class LocalBinder : Binder() {
        fun getService(): MirrorService = this@MirrorService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var bleDiscovery: BleDiscoveryManager
        private set
    lateinit var wifiDirect: WifiDirectManager
        private set

    private val _role = MutableStateFlow(MirrorRole.IDLE)
    val role: StateFlow<MirrorRole> = _role.asStateFlow()

    private val _stats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = _stats.asStateFlow()

    private val _statusMessage = MutableStateFlow("Připraveno k párování přes Bluetooth")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _remoteAspectRatio = MutableStateFlow(16f / 9f)
    val remoteAspectRatio: StateFlow<Float> = _remoteAspectRatio.asStateFlow()

    private val _connectedPeerIp = MutableStateFlow<String?>(null)
    val connectedPeerIp: StateFlow<String?> = _connectedPeerIp.asStateFlow()

    private val _isAudioMuted = MutableStateFlow(false)
    val isAudioMuted: StateFlow<Boolean> = _isAudioMuted.asStateFlow()

    private var mediaProjection: MediaProjection? = null
    private var encoder: ScreenCaptureEncoder? = null
    private var audioCapture: AudioStreamCapture? = null
    private var decoder: ScreenStreamDecoder? = null
    private var audioPlayer: AudioStreamPlayer? = null
    private var viewerSurface: Surface? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private data class QueuedFrame(
        val type: Byte,
        val width: Int,
        val height: Int,
        val ptsUs: Long,
        val data: ByteArray
    )

    private class ClientSession(
        val socket: Socket,
        val out: DataOutputStream,
        val queue: ArrayBlockingQueue<QueuedFrame> = ArrayBlockingQueue(6)
    ) {
        @Volatile
        var alive: Boolean = true
    }

    private data class TouchPacket(
        val action: Int,
        val normX: Float,
        val normY: Float
    )

    private var serverSocket: ServerSocket? = null
    private var controlServerSocket: ServerSocket? = null
    private var serverAcceptJob: Job? = null
    private var controlAcceptJob: Job? = null
    private var viewerJob: Job? = null
    private var touchSenderJob: Job? = null
    private val touchQueue = ArrayBlockingQueue<TouchPacket>(64)
    private val clientSessions = CopyOnWriteArrayList<ClientSession>()
    @Volatile
    private var pendingP2pViewLabel: String? = null
    @Volatile
    private var lastKeyFrameRequestMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        bleDiscovery = BleDiscoveryManager(this, serviceScope)
        wifiDirect = WifiDirectManager(this)

        serviceScope.launch {
            wifiDirect.groupCredentials.collect { creds ->
                bleDiscovery.p2pSsid = creds?.ssid
                bleDiscovery.p2pPass = creds?.passphrase
            }
        }

        serviceScope.launch {
            wifiDirect.connectionInfo.collect { info ->
                if (info?.groupFormed == true) {
                    val myIp = if (info.isGroupOwner) "192.168.49.1" else bleDiscovery.getLocalIpv4Address()
                    bleDiscovery.p2pIpOverride = myIp
                    val pending = pendingP2pViewLabel
                    if (pending != null && !info.isGroupOwner) {
                        val ownerIp = info.groupOwnerAddress?.hostAddress
                        if (!ownerIp.isNullOrBlank()) {
                            pendingP2pViewLabel = null
                            connectAsViewerToIp(ownerIp, pending)
                        }
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopAllStreaming()
        bleDiscovery.stop()
        wifiDirect.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun startDiscovery() {
        bleDiscovery.start()
        wifiDirect.start()
    }

    fun startHosting(
        resultCode: Int,
        resultData: Intent,
        screenWidth: Int,
        screenHeight: Int,
        screenDpi: Int,
        preset: StreamPreset
    ) {
        stopAllStreaming()
        promoteForeground(isProjection = true)

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData)
        mediaProjection = projection

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopAllStreaming()
            }
        }, null)

        _role.value = MirrorRole.HOSTING
        bleDiscovery.isHostingLocal = true
        acquireLowLatencyWifiLock()
        bleDiscovery.pauseForStream()
        wifiDirect.createGroup()
        _statusMessage.value = "Vysílání aktivní (${preset.shortLabel}) • čekám na připojení"

        val enc = ScreenCaptureEncoder(
            mediaProjection = projection,
            rawScreenWidth = screenWidth,
            rawScreenHeight = screenHeight,
            screenDpi = screenDpi,
            preset = preset,
            onPacket = { type, w, h, ptsUs, data ->
                broadcastPacket(type, w, h, ptsUs, data)
            },
            onStatsUpdate = { fps, mbps ->
                _stats.value = _stats.value.copy(
                    fps = fps,
                    bitrateMbps = mbps,
                    width = encoder?.encodedWidth ?: 0,
                    height = encoder?.encodedHeight ?: 0,
                    transport = if (bleDiscovery.p2pIpOverride?.startsWith("192.168.49.") == true) "Wi-Fi P2P" else "LAN / P2P"
                )
            }
        )
        encoder = enc
        enc.start()

        val audCap = AudioStreamCapture(projection) { ptsUs, pcm ->
            broadcastPacket(MirrorProtocol.PACKET_AUDIO_PCM, 0, 0, ptsUs, pcm)
        }
        audioCapture = audCap
        audCap.start()

        startTcpServer()
    }

    fun connectAsViewer(peer: DiscoveredPeer) {
        val localIp = bleDiscovery.getLocalIpv4Address()
        val targetIp = peer.bestIp
        if (targetIp != null && isSameSubnet(localIp, targetIp)) {
            pendingP2pViewLabel = null
            connectAsViewerToIp(targetIp, peer.displayName)
            return
        }

        // Different Wi-Fi subnets or no LAN IP: use Wi-Fi Direct 5 GHz P2P!
        pendingP2pViewLabel = peer.displayName
        val info = wifiDirect.connectionInfo.value
        if (info?.groupFormed == true && !info.isGroupOwner) {
            val ownerIp = info.groupOwnerAddress?.hostAddress
            if (!ownerIp.isNullOrBlank()) {
                pendingP2pViewLabel = null
                connectAsViewerToIp(ownerIp, peer.displayName)
                return
            }
        }

        if (!peer.p2pSsid.isNullOrBlank() && !peer.p2pPass.isNullOrBlank()) {
            _statusMessage.value = "Připojuji Wi-Fi Direct k ${peer.displayName}..."
            wifiDirect.connectWithCredentials(peer.p2pSsid, peer.p2pPass)
            return
        }

        _statusMessage.value = "Hledám Wi-Fi Direct skupinu (${peer.displayName})..."
        val p2pList = wifiDirect.p2pPeers.value
        val p2pMatch = p2pList.firstOrNull {
            it.deviceName.equals(peer.displayName, ignoreCase = true) ||
                peer.displayName.contains(it.deviceName, ignoreCase = true) ||
                it.deviceName.contains("S24", ignoreCase = true) ||
                it.deviceName.contains("Tab", ignoreCase = true)
        } ?: p2pList.singleOrNull()

        if (p2pMatch != null) {
            wifiDirect.connectToPeer(p2pMatch)
        } else {
            wifiDirect.discoverPeers()
        }
    }

    private fun isSameSubnet(ipA: String?, ipB: String?): Boolean {
        if (ipA.isNullOrBlank() || ipB.isNullOrBlank()) return false
        if (ipB.startsWith("192.168.49.") && ipA.startsWith("192.168.49.")) return true
        val a = ipA.split(".")
        val b = ipB.split(".")
        if (a.size != 4 || b.size != 4) return false
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
    }

    fun connectAsViewerToIp(hostIp: String, label: String = hostIp) {
        stopAllStreaming()
        promoteForeground(isProjection = false)

        _role.value = MirrorRole.VIEWING
        _connectedPeerIp.value = hostIp
        _statusMessage.value = "Připojování k $label ($hostIp)..."
        acquireLowLatencyWifiLock()
        bleDiscovery.pauseForStream()
        startTouchSender(hostIp)

        viewerJob = serviceScope.launch {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.trafficClass = 0x10
                socket.receiveBufferSize = 1024 * 1024
                socket.connect(InetSocketAddress(hostIp, MirrorProtocol.STREAM_PORT), 4000)
                _statusMessage.value = "Živý přenos • $label"

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
                var frames = 0
                var bytesAccum = 0L
                var lastVideoW = 0
                var lastVideoH = 0
                var lastStatsTime = System.currentTimeMillis()

                while (isActive && _role.value == MirrorRole.VIEWING) {
                    val m0 = input.readByte()
                    val m1 = input.readByte()
                    if (m0 != MirrorProtocol.MAGIC_0 || m1 != MirrorProtocol.MAGIC_1) {
                        continue
                    }
                    val type = input.readByte()
                    input.readByte() // flags
                    val w = input.readUnsignedShort()
                    val h = input.readUnsignedShort()
                    val ptsUs = input.readLong()
                    val len = input.readInt()

                    if (len < 0 || len > 8 * 1024 * 1024) break
                    val payload = ByteArray(len)
                    input.readFully(payload)

                    if (type == MirrorProtocol.PACKET_AUDIO_PCM) {
                        val player = audioPlayer ?: AudioStreamPlayer().also {
                            it.setMuted(_isAudioMuted.value)
                            audioPlayer = it
                        }
                        player.feedPcm(payload)
                        bytesAccum += len
                    } else {
                        if (w > 0 && h > 0) {
                            lastVideoW = w
                            lastVideoH = h
                            _remoteAspectRatio.value = w.toFloat() / h.toFloat()
                        }

                        val surf = viewerSurface
                        if (surf != null && surf.isValid) {
                            val dec = decoder ?: ScreenStreamDecoder(surf).also { decoder = it }
                            dec.feedPacket(type, w, h, ptsUs, payload)
                        }

                        if (type != MirrorProtocol.PACKET_VIDEO_CONFIG) {
                            frames++
                            bytesAccum += len
                        }
                    }

                    val now = System.currentTimeMillis()
                    val elapsed = now - lastStatsTime
                    if (elapsed >= 1000L) {
                        val fps = ((frames * 1000f) / elapsed).roundToInt()
                        val mbps = (bytesAccum * 8f) / (elapsed * 1000f)
                        _stats.value = StreamStats(
                            fps = fps,
                            bitrateMbps = mbps,
                            width = lastVideoW,
                            height = lastVideoH,
                            transport = if (hostIp.startsWith("192.168.49.")) "Wi-Fi P2P" else "Direct TCP"
                        )
                        frames = 0
                        bytesAccum = 0L
                        lastStatsTime = now
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Viewer connection ended", t)
                _statusMessage.value = "Spojení ukončeno (${t.localizedMessage ?: "odpojeno"})"
            } finally {
                try {
                    socket?.close()
                } catch (_: Throwable) {
                }
                if (_role.value == MirrorRole.VIEWING) {
                    _role.value = MirrorRole.IDLE
                }
            }
        }
    }

    fun sendTouchEvent(action: Int, normX: Float, normY: Float) {
        if (_role.value != MirrorRole.VIEWING) return
        touchQueue.offer(TouchPacket(action, normX, normY))
    }

    private fun startTouchSender(hostIp: String) {
        touchSenderJob?.cancel()
        touchQueue.clear()
        touchSenderJob = serviceScope.launch {
            var ctrlSocket: Socket? = null
            try {
                ctrlSocket = Socket()
                ctrlSocket.tcpNoDelay = true
                ctrlSocket.trafficClass = 0x10
                ctrlSocket.connect(InetSocketAddress(hostIp, MirrorProtocol.CONTROL_PORT), 4000)
                val out = DataOutputStream(BufferedOutputStream(ctrlSocket.getOutputStream(), 1024))
                while (isActive && _role.value == MirrorRole.VIEWING) {
                    val tp = touchQueue.take()
                    out.writeByte(MirrorProtocol.PACKET_TOUCH_EVENT.toInt())
                    out.writeByte(tp.action)
                    out.writeFloat(tp.normX)
                    out.writeFloat(tp.normY)
                    out.flush()
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    ctrlSocket?.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun toggleAudioMute() {
        val next = !_isAudioMuted.value
        _isAudioMuted.value = next
        audioPlayer?.setMuted(next)
    }

    fun attachViewerSurface(surface: Surface?) {
        if (viewerSurface === surface) return
        decoder?.release()
        decoder = null
        viewerSurface = surface
    }

    fun stopAllStreaming() {
        _role.value = MirrorRole.IDLE
        bleDiscovery.isHostingLocal = false
        _connectedPeerIp.value = null

        viewerJob?.cancel()
        viewerJob = null

        touchSenderJob?.cancel()
        touchSenderJob = null
        touchQueue.clear()

        controlAcceptJob?.cancel()
        controlAcceptJob = serviceScope.launch {
            try {
                val cSrv = ServerSocket()
                cSrv.reuseAddress = true
                cSrv.bind(InetSocketAddress(MirrorProtocol.CONTROL_PORT))
                controlServerSocket = cSrv

                while (isActive && _role.value == MirrorRole.HOSTING) {
                    val client = cSrv.accept()
                    client.tcpNoDelay = true
                    launch {
                        try {
                            val inp = DataInputStream(BufferedInputStream(client.getInputStream(), 1024))
                            while (isActive && _role.value == MirrorRole.HOSTING) {
                                val type = inp.readByte()
                                if (type == MirrorProtocol.PACKET_TOUCH_EVENT) {
                                    val action = inp.readByte().toInt()
                                    val nx = inp.readFloat()
                                    val ny = inp.readFloat()
                                    MirrorTouchService.instance?.injectTouch(action, nx, ny)
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            try {
                                client.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        serverAcceptJob?.cancel()
        serverAcceptJob = null

        controlAcceptJob?.cancel()
        controlAcceptJob = null

        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null

        try {
            controlServerSocket?.close()
        } catch (_: Throwable) {
        }
        controlServerSocket = null

        clientSessions.forEach {
            it.alive = false
            try {
                it.socket.close()
            } catch (_: Throwable) {
            }
        }
        clientSessions.clear()

        encoder?.stop()
        encoder = null

        audioCapture?.stop()
        audioCapture = null

        decoder?.release()
        decoder = null

        audioPlayer?.release()
        audioPlayer = null

        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        _stats.value = StreamStats()
        _statusMessage.value = "Připraveno • Bluetooth & P2P aktivní"
        releaseWifiLock()
        bleDiscovery.resumeAfterStream()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun acquireLowLatencyWifiLock() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "AmberMirror:LowLatency")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun startTcpServer() {
        controlAcceptJob?.cancel()
        controlAcceptJob = serviceScope.launch {
            try {
                val cSrv = ServerSocket()
                cSrv.reuseAddress = true
                cSrv.bind(InetSocketAddress(MirrorProtocol.CONTROL_PORT))
                controlServerSocket = cSrv

                while (isActive && _role.value == MirrorRole.HOSTING) {
                    val client = cSrv.accept()
                    client.tcpNoDelay = true
                    launch {
                        try {
                            val inp = DataInputStream(BufferedInputStream(client.getInputStream(), 1024))
                            while (isActive && _role.value == MirrorRole.HOSTING) {
                                val type = inp.readByte()
                                if (type == MirrorProtocol.PACKET_TOUCH_EVENT) {
                                    val action = inp.readByte().toInt()
                                    val nx = inp.readFloat()
                                    val ny = inp.readFloat()
                                    MirrorTouchService.instance?.injectTouch(action, nx, ny)
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            try {
                                client.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        serverAcceptJob?.cancel()
        serverAcceptJob = serviceScope.launch {
            try {
                val srv = ServerSocket()
                srv.reuseAddress = true
                srv.bind(InetSocketAddress(MirrorProtocol.STREAM_PORT))
                serverSocket = srv

                while (isActive && _role.value == MirrorRole.HOSTING) {
                    val client = srv.accept()
                    client.tcpNoDelay = true
                    client.trafficClass = 0x10
                    client.sendBufferSize = 1024 * 1024
                    val out = DataOutputStream(BufferedOutputStream(client.getOutputStream(), 256 * 1024))
                    val session = ClientSession(client, out)
                    clientSessions.add(session)
                    _statusMessage.value = "Připojen příjemce (${client.inetAddress.hostAddress})"

                    // Immediately enqueue SPS/PPS config + request fresh IDR keyframe
                    encoder?.cachedConfigPacket?.let { cfg ->
                        val w = encoder?.encodedWidth ?: 1280
                        val h = encoder?.encodedHeight ?: 720
                        session.queue.offer(
                            QueuedFrame(MirrorProtocol.PACKET_VIDEO_CONFIG, w, h, 0L, cfg)
                        )
                    }
                    encoder?.requestKeyFrame()

                    thread(isDaemon = true, name = "AmberNetSender") {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                        try {
                            while (session.alive && _role.value == MirrorRole.HOSTING) {
                                val frame = session.queue.take()
                                sendSinglePacket(session.out, frame.type, frame.width, frame.height, frame.ptsUs, frame.data)
                            }
                        } catch (_: Throwable) {
                        } finally {
                            session.alive = false
                            clientSessions.remove(session)
                            try {
                                session.socket.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (_role.value == MirrorRole.HOSTING) {
                    Log.e(TAG, "TCP server error", t)
                }
            }
        }
    }

    private fun broadcastPacket(type: Byte, w: Int, h: Int, ptsUs: Long, data: ByteArray) {
        if (clientSessions.isEmpty()) return
        val frame = QueuedFrame(type, w, h, ptsUs, data)
        for (session in clientSessions) {
            if (!session.queue.offer(frame)) {
                // Queue full: drop stale delta frames, rate-limit keyframe requests to avoid storm
                if (type != MirrorProtocol.PACKET_VIDEO_CONFIG) {
                    session.queue.removeIf { it.type == MirrorProtocol.PACKET_VIDEO_DELTA }
                    session.queue.offer(frame)
                    val now = System.currentTimeMillis()
                    if (now - lastKeyFrameRequestMs > 1500L) {
                        lastKeyFrameRequestMs = now
                        encoder?.requestKeyFrame()
                    }
                }
            }
        }
    }

    private fun sendSinglePacket(
        out: DataOutputStream,
        type: Byte,
        w: Int,
        h: Int,
        ptsUs: Long,
        data: ByteArray
    ) {
        out.writeByte(MirrorProtocol.MAGIC_0.toInt())
        out.writeByte(MirrorProtocol.MAGIC_1.toInt())
        out.writeByte(type.toInt())
        out.writeByte(0)
        out.writeShort(w)
        out.writeShort(h)
        out.writeLong(ptsUs)
        out.writeInt(data.size)
        out.write(data)
        out.flush()
    }

    private fun promoteForeground(isProjection: Boolean) {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AmberMirror 120 FPS")
            .setContentText(if (isProjection) "Sdílení obrazovky aktivní" else "Sledování vzdálené obrazovky")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (isProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(NOTIF_ID, notif, type)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "AmberMirror Přenos",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }
}
