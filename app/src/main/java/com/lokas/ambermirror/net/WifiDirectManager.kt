package com.lokas.ambermirror.net

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class P2pGroupCredentials(
    val ssid: String,
    val passphrase: String
)

@SuppressLint("MissingPermission")
class WifiDirectManager(private val context: Context) {

    companion object {
        private const val TAG = "WifiDirectManager"
    }

    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null

    private val _p2pPeers = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val p2pPeers: StateFlow<List<WifiP2pDevice>> = _p2pPeers.asStateFlow()

    private val _connectionInfo = MutableStateFlow<WifiP2pInfo?>(null)
    val connectionInfo: StateFlow<WifiP2pInfo?> = _connectionInfo.asStateFlow()

    private val _groupCredentials = MutableStateFlow<P2pGroupCredentials?>(null)
    val groupCredentials: StateFlow<P2pGroupCredentials?> = _groupCredentials.asStateFlow()

    private val _p2pStatus = MutableStateFlow("Připraveno")
    val p2pStatus: StateFlow<String> = _p2pStatus.asStateFlow()

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    requestPeers()
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val netInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    if (netInfo?.isConnected == true) {
                        requestConnectionInfo()
                        requestGroupInfo()
                    } else {
                        _connectionInfo.value = null
                        _groupCredentials.value = null
                    }
                }
            }
        }
    }

    fun start() {
        val mgr = manager ?: return
        if (channel == null) {
            channel = mgr.initialize(context, Looper.getMainLooper(), null)
        }
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            registered = true
        }
        discoverPeers()
        requestConnectionInfo()
        requestGroupInfo()
    }

    fun stop() {
        if (registered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
            registered = false
        }
    }

    fun discoverPeers() {
        val ch = channel ?: return
        manager?.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _p2pStatus.value = "Wi-Fi P2P vyhledávání aktivní"
            }

            override fun onFailure(reason: Int) {
                _p2pStatus.value = "Wi-Fi P2P čeká ($reason)"
            }
        })
    }

    fun createGroup() {
        val ch = channel ?: return
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "createGroup success")
                _p2pStatus.value = "Wi-Fi Direct Group aktivní"
                requestConnectionInfo()
                requestGroupInfo()
            }

            override fun onFailure(reason: Int) {
                Log.w(TAG, "createGroup failed: $reason")
                requestConnectionInfo()
                requestGroupInfo()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val cfg = WifiP2pConfig.Builder()
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
                manager?.createGroup(ch, cfg, listener)
                return
            } catch (_: Throwable) {
            }
        }
        manager?.createGroup(ch, listener)
    }

    fun connectWithCredentials(ssid: String, passphrase: String) {
        val ch = channel ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .enablePersistentMode(false)
                .build()
            manager?.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "connectWithCredentials($ssid) initiated")
                    _p2pStatus.value = "Připojuji Wi-Fi Direct ($ssid)..."
                }

                override fun onFailure(reason: Int) {
                    Log.e(TAG, "connectWithCredentials failed: $reason")
                    _p2pStatus.value = "P2P chyba ($reason)"
                }
            })
        }
    }

    fun connectToPeer(device: WifiP2pDevice) {
        val ch = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
        }
        manager?.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "connectToPeer(${device.deviceName}) initiated")
                _p2pStatus.value = "P2P připojování k ${device.deviceName}"
            }

            override fun onFailure(reason: Int) {
                Log.e(TAG, "connectToPeer failed: $reason")
                _p2pStatus.value = "P2P chyba připojení ($reason)"
            }
        })
    }

    fun disconnectGroup() {
        val ch = channel ?: return
        manager?.removeGroup(ch, null)
        _connectionInfo.value = null
        _groupCredentials.value = null
    }

    private fun requestPeers() {
        val ch = channel ?: return
        manager?.requestPeers(ch) { list ->
            _p2pPeers.value = list.deviceList.toList()
        }
    }

    private fun requestConnectionInfo() {
        val ch = channel ?: return
        manager?.requestConnectionInfo(ch) { info ->
            _connectionInfo.value = info
            if (info?.groupFormed == true) {
                _p2pStatus.value = if (info.isGroupOwner) {
                    "P2P Host (192.168.49.1)"
                } else {
                    "P2P Klient -> ${info.groupOwnerAddress?.hostAddress}"
                }
            }
        }
    }

    private fun requestGroupInfo() {
        val ch = channel ?: return
        manager?.requestGroupInfo(ch) { group ->
            if (group != null && !group.networkName.isNullOrBlank() && !group.passphrase.isNullOrBlank()) {
                Log.d(TAG, "P2P Group ready: ssid=${group.networkName}")
                _groupCredentials.value = P2pGroupCredentials(
                    ssid = group.networkName,
                    passphrase = group.passphrase
                )
            }
        }
    }
}
