package com.landrop.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.landrop.app.network.LanDiscoveryManager
import com.landrop.app.network.LocalHttpServer
import com.landrop.app.network.WifiDirectManager
import com.landrop.app.ui.DropTab
import com.landrop.app.ui.LanDropScreen
import com.landrop.app.ui.QrScannerScreen
import com.landrop.app.ui.theme.LanDropTheme
import com.landrop.app.util.NetworkUtils
import com.landrop.app.util.SharedFileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : ComponentActivity() {

    private val httpServer by lazy { LocalHttpServer(applicationContext, lifecycleScope) }
    private val nsdManager by lazy { LanDiscoveryManager(applicationContext) }
    private val wifiDirectManager by lazy { WifiDirectManager(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            LanDropTheme {
                var activeTab by remember { mutableStateOf(DropTab.SEND) }
                var showQrScanner by remember { mutableStateOf(false) }
                var manualIp by remember { mutableStateOf("") }
                var localIp by remember { mutableStateOf(NetworkUtils.getBestLocalIpAddress()) }
                var connectionLabel by remember { mutableStateOf(NetworkUtils.getConnectionLabel()) }
                var transferStatus by remember { mutableStateOf<String?>(null) }
                var transferProgress by remember { mutableStateOf<Float?>(null) }

                val sharedFiles by httpServer.sharedFiles.collectAsStateWithLifecycle()
                val receivedFiles by httpServer.receivedFiles.collectAsStateWithLifecycle()
                val receiveProgress by httpServer.receiveProgress.collectAsStateWithLifecycle()
                val lanPeers by nsdManager.peers.collectAsStateWithLifecycle()
                val wifiDirectState by wifiDirectManager.state.collectAsStateWithLifecycle()

                val filePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        val items = uris.map { uri ->
                            val (name, size) = NetworkUtils.resolveFileMeta(this, uri)
                            SharedFileItem(
                                id = UUID.randomUUID().toString().take(8),
                                uri = uri,
                                name = name,
                                sizeBytes = size
                            )
                        }
                        httpServer.setSharedFiles(items)
                    }
                }

                val wifiPermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    wifiDirectManager.discoverPeers()
                }

                val cameraPermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    if (granted) showQrScanner = true
                }

                LaunchedEffect(Unit) {
                    httpServer.start()
                    nsdManager.start(LocalHttpServer.PORT)
                    while (true) {
                        localIp = NetworkUtils.getBestLocalIpAddress()
                        connectionLabel = NetworkUtils.getConnectionLabel()
                        delay(2500)
                    }
                }

                DisposableEffect(Unit) {
                    onDispose {
                        nsdManager.stop()
                        httpServer.stop()
                        wifiDirectManager.release()
                    }
                }

                fun parseHostAndPort(raw: String): Pair<String, Int>? {
                    val cleaned = raw.trim()
                        .removePrefix("http://")
                        .removePrefix("https://")
                        .substringBefore("/")
                    if (cleaned.isBlank()) return null
                    val parts = cleaned.split(":")
                    val host = parts[0].trim()
                    val port = parts.getOrNull(1)?.toIntOrNull() ?: LocalHttpServer.PORT
                    return if (host.isNotBlank()) host to port else null
                }

                fun sendFilesToHost(host: String, port: Int, label: String) {
                    if (sharedFiles.isEmpty()) return
                    lifecycleScope.launch(Dispatchers.IO) {
                        var allOk = true
                        for ((idx, file) in sharedFiles.withIndex()) {
                            withContext(Dispatchers.Main) {
                                transferStatus = "Enviando (${idx + 1}/${sharedFiles.size}): ${file.name}"
                                transferProgress = 0f
                            }
                            val ok = httpServer.sendFileToPeer(host, port, file) { p ->
                                transferProgress = p
                            }
                            if (!ok) allOk = false
                        }
                        withContext(Dispatchers.Main) {
                            transferProgress = if (allOk) 1f else null
                            transferStatus = if (allOk) "✓ Completado (100%) hacia $label" else "Error al enviar a $label"
                        }
                    }
                }

                if (showQrScanner) {
                    QrScannerScreen(
                        onQrScanned = { scanned ->
                            showQrScanner = false
                            val parsed = parseHostAndPort(scanned)
                            if (parsed != null) {
                                manualIp = if (parsed.second == LocalHttpServer.PORT) parsed.first else "${parsed.first}:${parsed.second}"
                                if (sharedFiles.isNotEmpty()) {
                                    sendFilesToHost(parsed.first, parsed.second, parsed.first)
                                } else {
                                    transferStatus = "IP cargada desde QR: $manualIp"
                                    transferProgress = null
                                }
                            }
                        },
                        onClose = { showQrScanner = false }
                    )
                } else {
                    LanDropScreen(
                        activeTab = activeTab,
                        onTabChange = { activeTab = it },
                        connectionLabel = connectionLabel,
                        localIp = localIp,
                        manualIp = manualIp,
                        onManualIpChange = { manualIp = it },
                        sharedFiles = sharedFiles,
                        receivedFiles = receivedFiles,
                        lanPeers = lanPeers,
                        wifiDirectState = wifiDirectState,
                        transferStatus = transferStatus,
                        transferProgress = transferProgress,
                        receiveProgress = receiveProgress,
                        onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                        onScanQr = {
                            val hasCam = ContextCompat.checkSelfPermission(
                                this, Manifest.permission.CAMERA
                            ) == PackageManager.PERMISSION_GRANTED
                            if (hasCam) showQrScanner = true
                            else cameraPermLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onSendToManualIp = {
                            val parsed = parseHostAndPort(manualIp)
                            if (parsed != null) {
                                sendFilesToHost(parsed.first, parsed.second, parsed.first)
                            }
                        },
                        onSendToLanPeer = { peer ->
                            sendFilesToHost(peer.host, peer.port, peer.serviceName)
                        },
                        onDiscoverWifiDirect = {
                            val perms = buildList {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    add(Manifest.permission.NEARBY_WIFI_DEVICES)
                                } else {
                                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                                }
                            }
                            wifiPermLauncher.launch(perms.toTypedArray())
                        },
                        onConnectWifiDirect = { device ->
                            wifiDirectManager.connectToPeer(device)
                        },
                        onSendToWifiDirectOwner = { ownerIp ->
                            sendFilesToHost(ownerIp, LocalHttpServer.PORT, "Wi-Fi Direct")
                        }
                    )
                }
            }
        }
    }
}
