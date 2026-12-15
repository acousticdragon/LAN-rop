package com.landrop.app.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WifiDirectState(
    val isSupported: Boolean = true,
    val isDiscovering: Boolean = false,
    val peers: List<WifiP2pDevice> = emptyList(),
    val connectedGroupOwnerIp: String? = null,
    val isGroupOwner: Boolean = false,
    val statusMessage: String = "Listo para buscar dispositivos sin Wi-Fi"
)

/**
 * Gestor de Wi-Fi Direct para transferencias P2P directas sin router ni internet.
 */
class WifiDirectManager(private val context: Context) {

    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null

    private val _state = MutableStateFlow(WifiDirectState(isSupported = manager != null))
    val state: StateFlow<WifiDirectState> = _state.asStateFlow()

    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    manager?.requestPeers(ch) { peerList ->
                        _state.value = _state.value.copy(
                            peers = peerList.deviceList.toList(),
                            statusMessage = if (peerList.deviceList.isEmpty())
                                "Buscando dispositivos cercanos..."
                            else "${peerList.deviceList.size} dispositivo(s) encontrado(s)"
                        )
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val netInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
                    } else {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO)
                    }
                    if (netInfo?.isConnected == true) {
                        val ch = channel ?: return
                        manager?.requestConnectionInfo(ch) { info ->
                            val ownerIp = info.groupOwnerAddress?.hostAddress
                            _state.value = _state.value.copy(
                                connectedGroupOwnerIp = ownerIp,
                                isGroupOwner = info.isGroupOwner,
                                statusMessage = if (info.isGroupOwner)
                                    "Conectado como anfitrión (muestra el QR)"
                                else
                                    "Conectado directo a $ownerIp"
                            )
                        }
                    } else {
                        _state.value = _state.value.copy(
                            connectedGroupOwnerIp = null,
                            isGroupOwner = false
                        )
                    }
                }
            }
        }
    }

    fun initialize() {
        if (manager == null) return
        if (channel == null) {
            channel = manager.initialize(context, context.mainLooper, null)
        }
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        initialize()
        val ch = channel ?: return
        manager?.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.value = _state.value.copy(
                    isDiscovering = true,
                    statusMessage = "Buscando dispositivos por Wi-Fi Direct..."
                )
            }
            override fun onFailure(reason: Int) {
                _state.value = _state.value.copy(
                    isDiscovering = false,
                    statusMessage = "Activa el Wi-Fi del teléfono (código $reason)"
                )
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(device: WifiP2pDevice) {
        val ch = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
        }
        manager?.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.value = _state.value.copy(
                    statusMessage = "Conectando con ${device.deviceName}..."
                )
            }
            override fun onFailure(reason: Int) {
                _state.value = _state.value.copy(
                    statusMessage = "No se pudo conectar (código $reason)"
                )
            }
        })
    }

    fun release() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
    }
}
