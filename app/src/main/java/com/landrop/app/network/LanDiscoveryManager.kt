package com.landrop.app.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.landrop.app.util.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

data class LanPeer(
    val serviceName: String,
    val host: String,
    val port: Int
)

/**
 * Descubrimiento automático en red local (Wi-Fi y Ethernet) mediante:
 * 1) NSD / mDNS con MulticastLock
 * 2) Beacon UDP en puerto 8081 para detectar PCs y Androids incluso si el router filtra mDNS
 */
class LanDiscoveryManager(context: Context) {

    companion object {
        const val SERVICE_TYPE = "_landrop._tcp."
        const val UDP_DISCOVERY_PORT = 8081
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val localServiceName = "LanDrop-${Build.MODEL.take(14)}"

    private val discoveredMap = ConcurrentHashMap<String, Pair<LanPeer, Long>>()
    private val _peers = MutableStateFlow<List<LanPeer>>(emptyList())
    val peers: StateFlow<List<LanPeer>> = _peers.asStateFlow()

    private var registeredName: String? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile
    private var isResolving = false

    private val scope = CoroutineScope(Dispatchers.IO)
    private var udpListenJob: Job? = null
    private var udpBroadcastJob: Job? = null
    private var udpSocket: DatagramSocket? = null

    fun start(port: Int) {
        acquireMulticastLock()
        registerService(port)
        startDiscovery()
        startUdpDiscovery(port)
    }

    fun stop() {
        runCatching { registrationListener?.let { nsdManager.unregisterService(it) } }
        runCatching { discoveryListener?.let { nsdManager.stopServiceDiscovery(it) } }
        registrationListener = null
        discoveryListener = null
        resolveQueue.clear()
        isResolving = false
        udpBroadcastJob?.cancel()
        udpListenJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        releaseMulticastLock()
        discoveredMap.clear()
        _peers.value = emptyList()
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("LanDropMdns")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }

    private fun publishPeers() {
        val now = System.currentTimeMillis()
        val myIps = NetworkUtils.getAllLocalIpv4Addresses()
        discoveredMap.entries.removeIf { (_, v) ->
            myIps.contains(v.first.host) || (now - v.second > 25000L)
        }
        _peers.value = discoveredMap.values
            .map { it.first }
            .distinctBy { "${it.host}:${it.port}" }
            .sortedBy { it.serviceName }
    }

    private fun upsertPeer(name: String, host: String, port: Int) {
        if (NetworkUtils.getAllLocalIpv4Addresses().contains(host)) return
        discoveredMap["$host:$port"] = LanPeer(name, host, port) to System.currentTimeMillis()
        publishPeers()
    }

    private fun startUdpDiscovery(httpPort: Int) {
        if (udpListenJob?.isActive == true) return
        udpListenJob = scope.launch {
            runCatching {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                }
                udpSocket = sock
                val buf = ByteArray(1024)
                while (isActive && !sock.isClosed) {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                    if (msg.startsWith("LANDROP_HELLO|")) {
                        val parts = msg.split("|")
                        val remoteName = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: packet.address.hostAddress ?: "Equipo"
                        val remotePort = parts.getOrNull(2)?.toIntOrNull() ?: httpPort
                        val remoteIp = packet.address.hostAddress ?: continue
                        upsertPeer(remoteName, remoteIp, remotePort)
                    }
                }
            }
        }

        udpBroadcastJob = scope.launch {
            val payload = "LANDROP_HELLO|$localServiceName|$httpPort".toByteArray(StandardCharsets.UTF_8)
            while (isActive) {
                runCatching {
                    val sock = udpSocket ?: DatagramSocket().apply { broadcast = true }
                    for (bcast in NetworkUtils.getBroadcastAddresses()) {
                        runCatching {
                            sock.send(DatagramPacket(payload, payload.size, bcast, UDP_DISCOVERY_PORT))
                        }
                    }
                    if (udpSocket == null) sock.close()
                }
                publishPeers()
                delay(3000L)
            }
        }
    }

    private fun registerService(port: Int) {
        if (registrationListener != null) return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = localServiceName
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredName = info.serviceName
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(arg0: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun startDiscovery() {
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                // En Android, service.serviceType puede venir sin el punto final ("_landrop._tcp")
                if (!service.serviceType.contains("_landrop._tcp")) return
                if (service.serviceName == registeredName || service.serviceName == localServiceName) return
                resolveQueue.add(service)
                processNextResolve()
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                discoveredMap.entries.removeIf { it.value.first.serviceName == service.serviceName }
                publishPeers()
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized
    private fun processNextResolve() {
        if (isResolving) return
        val next = resolveQueue.poll() ?: return
        isResolving = true
        runCatching {
            nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    isResolving = false
                    processNextResolve()
                }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.hostAddress
                    if (host != null) {
                        upsertPeer(serviceInfo.serviceName, host, serviceInfo.port)
                    }
                    isResolving = false
                    processNextResolve()
                }
            })
        }.onFailure {
            isResolving = false
        }
    }
}
