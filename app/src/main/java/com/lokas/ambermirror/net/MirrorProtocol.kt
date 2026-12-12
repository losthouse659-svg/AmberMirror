package com.lokas.ambermirror.net

import java.util.UUID

object MirrorProtocol {
    val BLE_SERVICE_UUID: UUID = UUID.fromString("0000AE01-0000-1000-8000-00805F9B34FB")
    val BLE_CHAR_INFO_UUID: UUID = UUID.fromString("0000AE02-0000-1000-8000-00805F9B34FB")

    const val STREAM_PORT = 48720
    const val CONTROL_PORT = 48721
    const val MAGIC_0: Byte = 0x41 // 'A'
    const val MAGIC_1: Byte = 0x4D // 'M'

    const val PACKET_VIDEO_CONFIG: Byte = 0
    const val PACKET_VIDEO_KEYFRAME: Byte = 1
    const val PACKET_VIDEO_DELTA: Byte = 2
    const val PACKET_HEARTBEAT: Byte = 3
    const val PACKET_SWAP_REQUEST: Byte = 4
    const val PACKET_AUDIO_PCM: Byte = 5
    const val PACKET_TOUCH_EVENT: Byte = 6

    const val AUDIO_SAMPLE_RATE = 48_000
}

enum class StreamPreset(
    val label: String,
    val shortLabel: String,
    val maxLongEdge: Int,
    val targetFps: Int,
    val bitrateMbps: Int
) {
    ULTRA_120("1080p • 120 FPS (16M)", "1080p 120Hz", 1920, 120, 16),
    PERFORMANCE_120("720p • 120 FPS (10M)", "720p 120Hz", 1280, 120, 10),
    CRISP_60("1440p • 60 FPS (20M)", "1440p 60Hz", 2560, 60, 20)
}

data class DiscoveredPeer(
    val bleAddress: String,
    val displayName: String,
    val rssi: Int,
    val lanIp: String? = null,
    val p2pSsid: String? = null,
    val p2pPass: String? = null,
    val isHosting: Boolean = false,
    val lastSeenMs: Long = System.currentTimeMillis()
) {
    val bestIp: String?
        get() = lanIp?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
}

data class StreamStats(
    val fps: Int = 0,
    val bitrateMbps: Float = 0f,
    val latencyMs: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val codec: String = "H.264",
    val transport: String = "Wi-Fi P2P"
)
