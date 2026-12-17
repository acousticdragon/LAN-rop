package com.landrop.app

import android.Manifest
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.landrop.app.network.ApprovalResult
import com.landrop.app.network.DeviceTrustManager
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicBoolean
import com.landrop.app.network.LanDiscoveryManager
import com.landrop.app.network.LocalHttpServer
import com.landrop.app.network.RemoteBrowseListing
import com.landrop.app.network.SaveFolderOption
import com.landrop.app.network.SendResult
import com.landrop.app.network.WifiDirectManager
import com.landrop.app.screen.ScreenCaptureService
import com.landrop.app.ui.DropTab
import com.landrop.app.ui.LanDropScreen
import com.landrop.app.ui.QrScannerScreen
import com.landrop.app.ui.ScreenViewerScreen
import com.landrop.app.ui.theme.LanDropTheme
import com.landrop.app.util.NetworkUtils
import com.landrop.app.util.SharedFileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : ComponentActivity() {

    private val trustManager by lazy { DeviceTrustManager(applicationContext) }
    private val httpServer by lazy { LocalHttpServer(applicationContext, lifecycleScope, trustManager) }
    private val nsdManager by lazy { LanDiscoveryManager(applicationContext) }
    private val wifiDirectManager by lazy { WifiDirectManager(applicationContext) }

    private fun checkAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        val isTvDevice = uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageName.endsWith(".tv")

        setContent {
            LanDropTheme {
                var activeTab by remember { mutableStateOf(if (isTvDevice) DropTab.SCREEN else DropTab.SEND) }
                var showQrScanner by remember { mutableStateOf(false) }
                var viewingScreenTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
                var manualIp by remember { mutableStateOf("") }
                var localIp by remember { mutableStateOf(NetworkUtils.getBestLocalIpAddress()) }
                var connectionLabel by remember { mutableStateOf(NetworkUtils.getConnectionLabel()) }
                var transferStatus by remember { mutableStateOf<String?>(null) }
                var transferProgress by remember { mutableStateOf<Float?>(null) }
                var transferIsError by remember { mutableStateOf(false) }
                var isTransferActive by remember { mutableStateOf(false) }
                var transferJob by remember { mutableStateOf<Job?>(null) }
                val transferCancelled = remember { AtomicBoolean(false) }
                var hasAllFilesAccess by remember { mutableStateOf(checkAllFilesAccess()) }

                // Estado del explorador remoto (token en memoria por sesión)
                val remoteBrowseTokens = remember { mutableStateMapOf<String, String>() }
                var browseTarget by remember { mutableStateOf<Triple<String, Int, String>?>(null) }
                var browseListing by remember { mutableStateOf<RemoteBrowseListing?>(null) }
                var browseLoading by remember { mutableStateOf(false) }
                var browseError by remember { mutableStateOf<String?>(null) }
                var browseSaveFolder by remember { mutableStateOf(SaveFolderOption.DOWNLOADS) }
                var selectedRemotePaths by remember { mutableStateOf<Set<String>>(emptySet()) }
                val thumbnailCache = remember { mutableStateMapOf<String, ImageBitmap>() }
                val thumbnailInFlight = remember { mutableSetOf<String>() }

                val sharedFiles by httpServer.sharedFiles.collectAsStateWithLifecycle()
                val receivedFiles by httpServer.receivedFiles.collectAsStateWithLifecycle()
                val receiveProgress by httpServer.receiveProgress.collectAsStateWithLifecycle()
                val pendingRequest by httpServer.pendingRequest.collectAsStateWithLifecycle()
                val pendingBrowseRequest by httpServer.pendingBrowseRequest.collectAsStateWithLifecycle()
                val activeBrowsePeersCount by httpServer.activeBrowsePeersCount.collectAsStateWithLifecycle()
                val lanPeers by nsdManager.peers.collectAsStateWithLifecycle()
                val wifiDirectState by wifiDirectManager.state.collectAsStateWithLifecycle()
                val isSharingScreen by ScreenCaptureService.isSharing.collectAsStateWithLifecycle()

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
                        transferStatus = null
                        transferProgress = null
                        transferIsError = false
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

                val readStoragePermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) {
                    hasAllFilesAccess = checkAllFilesAccess()
                }

                val screenCaptureLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { res ->
                    if (res.resultCode == RESULT_OK && res.data != null) {
                        val intent = Intent(this, ScreenCaptureService::class.java).apply {
                            action = ScreenCaptureService.ACTION_START
                            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, res.resultCode)
                            putExtra(ScreenCaptureService.EXTRA_DATA, res.data)
                        }
                        ContextCompat.startForegroundService(this, intent)
                    }
                }

                LaunchedEffect(Unit) {
                    httpServer.start()
                    nsdManager.start(LocalHttpServer.PORT)
                    while (true) {
                        localIp = NetworkUtils.getBestLocalIpAddress()
                        connectionLabel = NetworkUtils.getConnectionLabel()
                        hasAllFilesAccess = checkAllFilesAccess()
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

                fun connectAndBrowse(host: String, port: Int, label: String, path: String? = null) {
                    val key = "$host:$port"
                    browseLoading = true
                    browseError = null
                    lifecycleScope.launch(Dispatchers.IO) {
                        val existingToken = remoteBrowseTokens[key]
                        val activeToken = if (existingToken != null) {
                            existingToken
                        } else {
                            withContext(Dispatchers.Main) {
                                transferIsError = false
                                transferStatus = "Esperando autorización en $label..."
                                transferProgress = null
                            }
                            val requested = httpServer.requestBrowseAccess(host, port)
                            if (requested == null) {
                                withContext(Dispatchers.Main) {
                                    browseLoading = false
                                    browseError = "Acceso rechazado o sin respuesta en $label"
                                    transferIsError = true
                                    transferStatus = "Acceso rechazado por $label"
                                }
                                return@launch
                            }
                            withContext(Dispatchers.Main) {
                                remoteBrowseTokens[key] = requested
                            }
                            requested
                        }

                        var listing = httpServer.fetchRemoteDirectory(host, port, activeToken, path)
                        if (listing == null) {
                            // El otro dispositivo pudo haberse reiniciado: pedir permiso nuevamente
                            withContext(Dispatchers.Main) {
                                remoteBrowseTokens.remove(key)
                                transferIsError = false
                                transferStatus = "Sesión expirada. Solicitando permiso en $label..."
                                transferProgress = null
                            }
                            val freshToken = httpServer.requestBrowseAccess(host, port)
                            if (freshToken != null) {
                                withContext(Dispatchers.Main) {
                                    remoteBrowseTokens[key] = freshToken
                                }
                                listing = httpServer.fetchRemoteDirectory(host, port, freshToken, path)
                            }
                        }

                        withContext(Dispatchers.Main) {
                            browseLoading = false
                            if (listing != null) {
                                browseTarget = Triple(host, port, label)
                                browseListing = listing
                                selectedRemotePaths = emptySet()
                                transferStatus = null
                                transferProgress = null
                            } else {
                                browseError = "No se pudo listar carpetas de $label"
                                transferIsError = true
                                transferStatus = "No se pudo acceder a los archivos de $label"
                            }
                        }
                    }
                }

                fun copySelectedRemoteFiles() {
                    val target = browseTarget ?: return
                    val listing = browseListing ?: return
                    val token = remoteBrowseTokens["${target.first}:${target.second}"] ?: return
                    val toCopy = listing.entries.filter { !it.isDir && selectedRemotePaths.contains(it.path) }
                    if (toCopy.isEmpty()) return

                    lifecycleScope.launch(Dispatchers.IO) {
                        var allOk = true
                        for ((idx, entry) in toCopy.withIndex()) {
                            withContext(Dispatchers.Main) {
                                transferIsError = false
                                transferStatus = "Copiando (${idx + 1}/${toCopy.size}): ${entry.name}"
                                transferProgress = 0f
                            }
                            val ok = httpServer.downloadRemoteFile(
                                host = target.first,
                                port = target.second,
                                token = token,
                                remotePath = entry.path,
                                fileName = entry.name,
                                fileSize = entry.sizeBytes,
                                folder = browseSaveFolder
                            ) { p ->
                                lifecycleScope.launch(Dispatchers.Main) {
                                    transferProgress = p
                                }
                            }
                            if (!ok) allOk = false
                        }
                        withContext(Dispatchers.Main) {
                            selectedRemotePaths = emptySet()
                            if (allOk) {
                                transferIsError = false
                                transferProgress = 1f
                                transferStatus = "✓ ${toCopy.size} archivo(s) copiados a ${browseSaveFolder.label}"
                            } else {
                                transferIsError = true
                                transferProgress = null
                                transferStatus = "Algunos archivos no se pudieron copiar"
                            }
                        }
                    }
                }

                fun sendFilesToHost(host: String, port: Int, label: String) {
                    if (sharedFiles.isEmpty()) return
                    transferJob?.cancel()
                    transferCancelled.set(false)
                    isTransferActive = true
                    transferJob = lifecycleScope.launch(Dispatchers.IO) {
                        val wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LanDrop:TransferWifiLock")
                        val wakeLock = (applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanDrop:TransferWakeLock")
                        runCatching { wifiLock?.acquire() }
                        runCatching { wakeLock?.acquire(30 * 60 * 1000L) }
                        var allOk = true
                        var rejected = false
                        try {
                        for ((idx, file) in sharedFiles.withIndex()) {
                            if (transferCancelled.get()) {
                                allOk = false
                                break
                            }
                            withContext(Dispatchers.Main) {
                                transferIsError = false
                                transferStatus = "Preparando ${file.name}..."
                                transferProgress = null
                            }
                            val exactSize = httpServer.resolveExactSize(file)
                            var fileSent = false
                            var attempt = 0
                            while (!transferCancelled.get() && !fileSent) {
                                attempt++
                                withContext(Dispatchers.Main) {
                                    transferIsError = false
                                    transferStatus = if (attempt == 1) {
                                        "Esperando confirmación en $label (${file.name})..."
                                    } else {
                                        "Reconectando con $label (intento $attempt): ${file.name}"
                                    }
                                    transferProgress = null
                                }
                                when (val approval = httpServer.requestApprovalFromPeer(host, port, file, exactSize)) {
                                    is ApprovalResult.Rejected -> {
                                        rejected = true
                                        allOk = false
                                        break
                                    }
                                    is ApprovalResult.NetworkError -> {
                                        if (transferCancelled.get()) break
                                        withContext(Dispatchers.Main) {
                                            transferIsError = false
                                            transferStatus = "Sin conexión con $label. Reintentando ${file.name}..."
                                            transferProgress = null
                                        }
                                        delay(2500)
                                    }
                                    is ApprovalResult.Approved -> {
                                        withContext(Dispatchers.Main) {
                                            transferIsError = false
                                            transferStatus = "Enviando (${idx + 1}/${sharedFiles.size}): ${file.name}"
                                            transferProgress = 0f
                                        }
                                        when (val sendRes = httpServer.sendFileToPeer(
                                            host = host,
                                            port = port,
                                            file = file,
                                            exactSize = exactSize,
                                            transferToken = approval.token,
                                            shouldCancel = { transferCancelled.get() }
                                        ) { p ->
                                            lifecycleScope.launch(Dispatchers.Main) {
                                                transferProgress = p
                                            }
                                        }) {
                                            is SendResult.Success -> {
                                                fileSent = true
                                            }
                                            is SendResult.Rejected -> {
                                                rejected = true
                                                allOk = false
                                                break
                                            }
                                            is SendResult.Cancelled -> {
                                                allOk = false
                                                break
                                            }
                                            is SendResult.Error -> {
                                                if (!transferCancelled.get()) {
                                                    withContext(Dispatchers.Main) {
                                                        transferIsError = false
                                                        transferStatus = "Reconectando ${file.name} (${sendRes.reason})..."
                                                        transferProgress = null
                                                    }
                                                    delay(2500)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (rejected || transferCancelled.get() || !fileSent) {
                                allOk = false
                                break
                            }
                        }
                        } finally {
                            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
                            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                        }
                        withContext(Dispatchers.Main) {
                            isTransferActive = false
                            when {
                                transferCancelled.get() -> {
                                    transferIsError = true
                                    transferProgress = null
                                    transferStatus = "Envío cancelado"
                                }
                                allOk -> {
                                    transferIsError = false
                                    transferProgress = 1f
                                    transferStatus = "✓ Enviado (100%) a $label"
                                }
                                rejected -> {
                                    transferIsError = true
                                    transferProgress = null
                                    transferStatus = "Envío rechazado por $label"
                                }
                                else -> {
                                    transferIsError = true
                                    transferProgress = null
                                    transferStatus = "No se pudo completar el envío a $label"
                                }
                            }
                        }
                    }
                }

                val target = viewingScreenTarget
                if (target != null) {
                    ScreenViewerScreen(
                        targetHost = target.first,
                        targetPort = target.second,
                        isTvDevice = isTvDevice,
                        onClose = { viewingScreenTarget = null }
                    )
                } else if (showQrScanner) {
                    QrScannerScreen(
                        onQrScanned = { scanned ->
                            showQrScanner = false
                            val parsed = parseHostAndPort(scanned)
                            if (parsed != null) {
                                manualIp = if (parsed.second == LocalHttpServer.PORT) parsed.first else "${parsed.first}:${parsed.second}"
                                if (activeTab == DropTab.SCREEN) {
                                    viewingScreenTarget = parsed
                                } else if (activeTab == DropTab.BROWSE) {
                                    connectAndBrowse(parsed.first, parsed.second, parsed.first)
                                } else if (sharedFiles.isNotEmpty()) {
                                    sendFilesToHost(parsed.first, parsed.second, parsed.first)
                                } else {
                                    transferIsError = false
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
                        isTvDevice = isTvDevice,
                        connectionLabel = connectionLabel,
                        localIp = localIp,
                        manualIp = manualIp,
                        onManualIpChange = { manualIp = it },
                        sharedFiles = sharedFiles,
                        receivedFiles = receivedFiles,
                        lanPeers = lanPeers,
                        wifiDirectState = wifiDirectState,
                        isSharingScreen = isSharingScreen,
                        transferStatus = transferStatus,
                        transferProgress = transferProgress,
                        transferIsError = transferIsError,
                        isTransferActive = isTransferActive,
                        onCancelTransfer = {
                            transferCancelled.set(true)
                            transferJob?.cancel()
                            isTransferActive = false
                            transferIsError = true
                            transferProgress = null
                            transferStatus = "Envío cancelado"
                        },
                        receiveProgress = receiveProgress,
                        pendingRequest = pendingRequest,
                        pendingBrowseRequest = pendingBrowseRequest,
                        activeBrowsePeersCount = activeBrowsePeersCount,
                        hasAllFilesAccess = hasAllFilesAccess,
                        onRequestAllFilesAccess = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                    data = Uri.parse("package:$packageName")
                                }
                                startActivity(intent)
                            } else {
                                readStoragePermLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                            }
                        },
                        onRespondToRequest = { reqId, accepted, folder, policy ->
                            httpServer.respondToPendingRequest(reqId, accepted, folder, policy)
                        },
                        onRespondToBrowseRequest = { reqId, accepted ->
                            httpServer.respondToPendingBrowseRequest(reqId, accepted)
                        },
                        onRevokeBrowseSessions = {
                            httpServer.revokeAllBrowseSessions()
                            transferIsError = false
                            transferStatus = "Acceso de exploración revocado"
                            transferProgress = null
                        },
                        onClearTrustedDevices = {
                            trustManager.clearAllPolicies()
                            transferIsError = false
                            transferStatus = "Lista de dispositivos confiables restablecida"
                            transferProgress = null
                        },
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
                        },
                        onToggleScreenShare = {
                            if (isSharingScreen) {
                                startService(Intent(this, ScreenCaptureService::class.java).apply {
                                    action = ScreenCaptureService.ACTION_STOP
                                })
                            } else {
                                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
                            }
                        },
                        onWatchScreenHost = { host, port ->
                            viewingScreenTarget = host to port
                        },
                        browseTargetLabel = browseTarget?.third,
                        browseListing = browseListing,
                        browseLoading = browseLoading,
                        browseError = browseError,
                        browseSaveFolder = browseSaveFolder,
                        selectedRemotePaths = selectedRemotePaths,
                        onBrowseSaveFolderChange = { browseSaveFolder = it },
                        onBrowseConnectHost = { host, port, label ->
                            connectAndBrowse(host, port, label)
                        },
                        onBrowseNavigatePath = { newPath ->
                            val t = browseTarget
                            if (t != null) {
                                connectAndBrowse(t.first, t.second, t.third, newPath)
                            }
                        },
                        thumbnailCache = thumbnailCache,
                        onRequestThumbnail = { remotePath ->
                            val t = browseTarget
                            val tok = t?.let { remoteBrowseTokens["${it.first}:${it.second}"] }
                            if (t != null && tok != null && !thumbnailCache.containsKey(remotePath) && thumbnailInFlight.add(remotePath)) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val img = httpServer.fetchRemoteThumbnail(t.first, t.second, tok, remotePath)
                                    withContext(Dispatchers.Main) {
                                        thumbnailInFlight.remove(remotePath)
                                        if (img != null) {
                                            thumbnailCache[remotePath] = img
                                        }
                                    }
                                }
                            }
                        },
                        onToggleRemoteSelection = { path ->
                            selectedRemotePaths = if (selectedRemotePaths.contains(path)) {
                                selectedRemotePaths - path
                            } else {
                                selectedRemotePaths + path
                            }
                        },
                        onCopySelectedRemoteFiles = { copySelectedRemoteFiles() },
                        onCloseRemoteBrowser = {
                            browseTarget = null
                            browseListing = null
                            selectedRemotePaths = emptySet()
                            browseError = null
                        }
                    )
                }
            }
        }
    }
}
