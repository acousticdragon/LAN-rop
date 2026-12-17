package com.landrop.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.landrop.app.network.LanPeer
import com.landrop.app.network.LocalHttpServer
import com.landrop.app.network.PendingBrowseRequest
import com.landrop.app.network.PendingTransferRequest
import com.landrop.app.network.RemoteBrowseListing
import com.landrop.app.network.RemoteFileEntry
import com.landrop.app.network.SaveFolderOption
import com.landrop.app.network.TransferProgressState
import com.landrop.app.network.TrustPolicy
import com.landrop.app.network.WifiDirectState
import com.landrop.app.ui.theme.AccentBlue
import com.landrop.app.ui.theme.BgDark
import com.landrop.app.ui.theme.SuccessGreen
import com.landrop.app.ui.theme.SurfaceDark
import com.landrop.app.ui.theme.TextMuted
import com.landrop.app.ui.theme.TextPrimary
import com.landrop.app.ui.theme.WarningAmber
import com.landrop.app.util.NetworkUtils
import com.landrop.app.util.ReceivedFileItem
import com.landrop.app.util.SharedFileItem

enum class DropTab(val label: String) {
    SEND("Enviar"),
    BROWSE("Explorar"),
    SCREEN("Pantalla"),
    RECEIVE("Recibir / QR")
}

@Composable
fun LanDropScreen(
    activeTab: DropTab,
    onTabChange: (DropTab) -> Unit,
    isTvDevice: Boolean,
    connectionLabel: String,
    localIp: String?,
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    sharedFiles: List<SharedFileItem>,
    receivedFiles: List<ReceivedFileItem>,
    lanPeers: List<LanPeer>,
    wifiDirectState: WifiDirectState,
    isSharingScreen: Boolean,
    transferStatus: String?,
    transferProgress: Float?,
    transferIsError: Boolean,
    isTransferActive: Boolean,
    onCancelTransfer: () -> Unit,
    receiveProgress: TransferProgressState?,
    pendingRequest: PendingTransferRequest?,
    pendingBrowseRequest: PendingBrowseRequest?,
    activeBrowsePeersCount: Int,
    hasAllFilesAccess: Boolean,
    onRequestAllFilesAccess: () -> Unit,
    onRespondToRequest: (String, Boolean, SaveFolderOption, TrustPolicy) -> Unit,
    onRespondToBrowseRequest: (String, Boolean) -> Unit,
    onRevokeBrowseSessions: () -> Unit,
    onClearTrustedDevices: () -> Unit,
    onPickFiles: () -> Unit,
    onScanQr: () -> Unit,
    onSendToManualIp: () -> Unit,
    onSendToLanPeer: (LanPeer) -> Unit,
    onDiscoverWifiDirect: () -> Unit,
    onConnectWifiDirect: (android.net.wifi.p2p.WifiP2pDevice) -> Unit,
    onSendToWifiDirectOwner: (String) -> Unit,
    onToggleScreenShare: () -> Unit,
    onWatchScreenHost: (String, Int) -> Unit,
    browseTargetLabel: String?,
    browseListing: RemoteBrowseListing?,
    browseLoading: Boolean,
    browseError: String?,
    browseSaveFolder: SaveFolderOption,
    selectedRemotePaths: Set<String>,
    onBrowseSaveFolderChange: (SaveFolderOption) -> Unit,
    onBrowseConnectHost: (String, Int, String) -> Unit,
    onBrowseNavigatePath: (String) -> Unit,
    thumbnailCache: Map<String, ImageBitmap>,
    onRequestThumbnail: (String) -> Unit,
    onToggleRemoteSelection: (String) -> Unit,
    onCopySelectedRemoteFiles: () -> Unit,
    onCloseRemoteBrowser: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .safeDrawingPadding()
            .padding(
                horizontal = if (isTvDevice) 44.dp else 20.dp,
                vertical = if (isTvDevice) 28.dp else 16.dp
            )
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = if (isTvDevice) "LANDROP TV · 4K" else "LANDROP",
                color = TextPrimary,
                fontSize = if (isTvDevice) 24.sp else 18.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "$connectionLabel · ${localIp ?: "Sin IP local"}",
                color = if (localIp != null) AccentBlue else WarningAmber,
                fontSize = 12.sp
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(SurfaceDark)
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(50))
                    .horizontalScroll(rememberScrollState())
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DropTab.entries.forEach { tab ->
                    val selected = tab == activeTab
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (selected) Color.White.copy(alpha = 0.12f) else Color.Transparent)
                            .clickable { onTabChange(tab) }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = tab.label,
                            color = if (selected) TextPrimary else TextMuted,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (transferStatus != null) {
                ProgressBanner(
                    title = transferStatus,
                    progress = transferProgress,
                    isError = transferIsError,
                    onCancel = if (isTransferActive) onCancelTransfer else null
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            if (receiveProgress != null) {
                ProgressBanner(
                    title = receiveProgress.label,
                    progress = receiveProgress.progress,
                    isError = false,
                    onCancel = null
                )
                Spacer(modifier = Modifier.height(10.dp))
            }

            when (activeTab) {
                DropTab.SEND -> SendTabContent(
                    manualIp = manualIp,
                    onManualIpChange = onManualIpChange,
                    sharedFiles = sharedFiles,
                    lanPeers = lanPeers,
                    wifiDirectState = wifiDirectState,
                    onPickFiles = onPickFiles,
                    onScanQr = onScanQr,
                    onSendToManualIp = onSendToManualIp,
                    onSendToLanPeer = onSendToLanPeer,
                    onDiscoverWifiDirect = onDiscoverWifiDirect,
                    onConnectWifiDirect = onConnectWifiDirect,
                    onSendToWifiDirectOwner = onSendToWifiDirectOwner
                )
                DropTab.BROWSE -> BrowseTabContent(
                    manualIp = manualIp,
                    onManualIpChange = onManualIpChange,
                    lanPeers = lanPeers,
                    wifiDirectState = wifiDirectState,
                    hasAllFilesAccess = hasAllFilesAccess,
                    onRequestAllFilesAccess = onRequestAllFilesAccess,
                    browseTargetLabel = browseTargetLabel,
                    browseListing = browseListing,
                    browseLoading = browseLoading,
                    browseError = browseError,
                    browseSaveFolder = browseSaveFolder,
                    selectedRemotePaths = selectedRemotePaths,
                    onBrowseSaveFolderChange = onBrowseSaveFolderChange,
                    onScanQr = onScanQr,
                    onBrowseConnectHost = onBrowseConnectHost,
                    onBrowseNavigatePath = onBrowseNavigatePath,
                    thumbnailCache = thumbnailCache,
                    onRequestThumbnail = onRequestThumbnail,
                    onToggleRemoteSelection = onToggleRemoteSelection,
                    onCopySelectedRemoteFiles = onCopySelectedRemoteFiles,
                    onCloseRemoteBrowser = onCloseRemoteBrowser
                )
                DropTab.SCREEN -> ScreenTabContent(
                    isTvDevice = isTvDevice,
                    localIp = localIp,
                    manualIp = manualIp,
                    onManualIpChange = onManualIpChange,
                    lanPeers = lanPeers,
                    wifiDirectState = wifiDirectState,
                    isSharingScreen = isSharingScreen,
                    onToggleScreenShare = onToggleScreenShare,
                    onScanQr = onScanQr,
                    onWatchScreenHost = onWatchScreenHost
                )
                DropTab.RECEIVE -> ReceiveTabContent(
                    localIp = localIp,
                    receivedFiles = receivedFiles,
                    sharedCount = sharedFiles.size,
                    activeBrowsePeersCount = activeBrowsePeersCount,
                    hasAllFilesAccess = hasAllFilesAccess,
                    onRequestAllFilesAccess = onRequestAllFilesAccess,
                    onRevokeBrowseSessions = onRevokeBrowseSessions,
                    onClearTrustedDevices = onClearTrustedDevices
                )
            }
        }
    }

    if (pendingRequest != null) {
        IncomingFileDialog(
            request = pendingRequest,
            onRespond = { accepted, folder, policy ->
                onRespondToRequest(pendingRequest.requestId, accepted, folder, policy)
            }
        )
    }

    if (pendingBrowseRequest != null) {
        IncomingBrowseDialog(
            request = pendingBrowseRequest,
            onRespond = { accepted ->
                onRespondToBrowseRequest(pendingBrowseRequest.requestId, accepted)
            }
        )
    }
}

@Composable
private fun IncomingBrowseDialog(
    request: PendingBrowseRequest,
    onRespond: (Boolean) -> Unit
) {
    AlertDialog(
        onDismissRequest = { onRespond(false) },
        containerColor = SurfaceDark,
        titleContentColor = TextPrimary,
        textContentColor = TextMuted,
        title = {
            Text(
                text = "¿Autorizar acceso a tus archivos?",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Equipo: ${request.deviceName} (${request.senderIp})",
                    color = AccentBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Este equipo quiere explorar tus carpetas y elegir archivos para copiar.",
                    color = TextPrimary,
                    fontSize = 13.sp
                )
                Text(
                    text = "La autorización queda activa solo durante esta sesión (si cierras y vuelves a abrir LanDrop, volverá a pedir permiso).",
                    color = WarningAmber,
                    fontSize = 12.sp
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { onRespond(false) }) {
                Text("Rechazar", color = TextMuted)
            }
        },
        confirmButton = {
            Button(
                onClick = { onRespond(true) },
                colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen, contentColor = BgDark)
            ) {
                Text("Autorizar sesión", fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun BrowseTabContent(
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    lanPeers: List<LanPeer>,
    wifiDirectState: WifiDirectState,
    hasAllFilesAccess: Boolean,
    onRequestAllFilesAccess: () -> Unit,
    browseTargetLabel: String?,
    browseListing: RemoteBrowseListing?,
    browseLoading: Boolean,
    browseError: String?,
    browseSaveFolder: SaveFolderOption,
    selectedRemotePaths: Set<String>,
    onBrowseSaveFolderChange: (SaveFolderOption) -> Unit,
    onScanQr: () -> Unit,
    onBrowseConnectHost: (String, Int, String) -> Unit,
    onBrowseNavigatePath: (String) -> Unit,
    thumbnailCache: Map<String, ImageBitmap>,
    onRequestThumbnail: (String) -> Unit,
    onToggleRemoteSelection: (String) -> Unit,
    onCopySelectedRemoteFiles: () -> Unit,
    onCloseRemoteBrowser: () -> Unit
) {
    var previewEntry by remember { mutableStateOf<Pair<String, ImageBitmap>?>(null) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (!hasAllFilesAccess) {
            SectionCard(title = "Permiso para compartir tus archivos") {
                Text(
                    text = "Si quieres que otro dispositivo explore todas tus carpetas (Descargas, Documentos, etc.), habilita el acceso a archivos.",
                    color = WarningAmber,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onRequestAllFilesAccess,
                    colors = ButtonDefaults.buttonColors(containerColor = WarningAmber, contentColor = BgDark),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Permitir explorar mis archivos", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        if (browseListing == null) {
            SectionCard(title = "Explorar archivos de otro dispositivo") {
                Text(
                    text = "El otro equipo deberá aceptar tu solicitud de acceso (una vez por sesión).",
                    color = TextMuted,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = manualIp,
                    onValueChange = onManualIpChange,
                    singleLine = true,
                    placeholder = { Text("IP del equipo (ej: 192.168.1.50)", color = TextMuted, fontSize = 13.sp) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedBorderColor = AccentBlue,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.15f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onScanQr,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White.copy(alpha = 0.12f),
                            contentColor = TextPrimary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Escanear QR", fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = {
                            val cleaned = manualIp.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
                            if (cleaned.isNotBlank()) {
                                val parts = cleaned.split(":")
                                val h = parts[0].trim()
                                val p = parts.getOrNull(1)?.toIntOrNull() ?: LocalHttpServer.PORT
                                onBrowseConnectHost(h, p, h)
                            }
                        },
                        enabled = manualIp.isNotBlank() && !browseLoading,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgDark),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (browseLoading) "Conectando..." else "Explorar →", fontWeight = FontWeight.Bold)
                    }
                }

                if (browseError != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(text = browseError, color = Color(0xFFFF4757), fontSize = 12.sp)
                }

                if (lanPeers.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    lanPeers.forEach { peer ->
                        PeerRow(
                            name = peer.serviceName,
                            subtitle = "${peer.host}:${peer.port}",
                            actionLabel = "Explorar",
                            enabled = !browseLoading,
                            buttonColor = AccentBlue,
                            onClick = { onBrowseConnectHost(peer.host, peer.port, peer.serviceName) }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }

                if (wifiDirectState.connectedGroupOwnerIp != null && !wifiDirectState.isGroupOwner) {
                    Spacer(modifier = Modifier.height(8.dp))
                    PeerRow(
                        name = "Equipo conectado (Wi-Fi Direct)",
                        subtitle = wifiDirectState.connectedGroupOwnerIp,
                        actionLabel = "Explorar",
                        enabled = !browseLoading,
                        buttonColor = AccentBlue,
                        onClick = { onBrowseConnectHost(wifiDirectState.connectedGroupOwnerIp, LocalHttpServer.PORT, "Wi-Fi Direct") }
                    )
                }
            }
        } else {
            SectionCard(title = "Explorando: ${browseTargetLabel ?: "Equipo remoto"}") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = browseListing.currentPath,
                        color = AccentBlue,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onCloseRemoteBrowser) {
                        Text("Desconectar", color = Color(0xFFFF4757), fontSize = 12.sp)
                    }
                }

                if (browseListing.roots.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        browseListing.roots.forEach { root ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.White.copy(alpha = 0.08f))
                                    .clickable { onBrowseNavigatePath(root.path) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(text = root.name, color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (browseListing.parentPath != null) {
                        Button(
                            onClick = { onBrowseNavigatePath(browseListing.parentPath) },
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.1f), contentColor = TextPrimary),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("⬆ Subir", fontSize = 12.sp)
                        }
                    }
                    if (selectedRemotePaths.isNotEmpty()) {
                        Button(
                            onClick = onCopySelectedRemoteFiles,
                            colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen, contentColor = BgDark),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Copiar (${selectedRemotePaths.size})", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Text(text = "Guardar copias en:", color = TextMuted, fontSize = 11.sp)
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SaveFolderOption.entries.forEach { folder ->
                        val active = folder == browseSaveFolder
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) AccentBlue.copy(alpha = 0.2f) else BgDark)
                                .border(
                                    1.dp,
                                    if (active) AccentBlue else Color.White.copy(alpha = 0.1f),
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { onBrowseSaveFolderChange(folder) }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = folder.label,
                                color = if (active) AccentBlue else TextMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                if (browseListing.entries.isEmpty()) {
                    Text(text = "Carpeta vacía.", color = TextMuted, fontSize = 12.sp)
                } else {
                    browseListing.entries.forEach { entry ->
                        val thumb = thumbnailCache[entry.path]
                        RemoteEntryRow(
                            entry = entry,
                            selected = selectedRemotePaths.contains(entry.path),
                            thumbnail = thumb,
                            onRequestThumbnail = { onRequestThumbnail(entry.path) },
                            onPreviewThumb = { img -> previewEntry = entry.name to img },
                            onOpenDir = { onBrowseNavigatePath(entry.path) },
                            onToggleSelect = { onToggleRemoteSelection(entry.path) }
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }
            }
        }
    }

    val pv = previewEntry
    if (pv != null) {
        AlertDialog(
            onDismissRequest = { previewEntry = null },
            containerColor = SurfaceDark,
            title = { Text(pv.first, color = TextPrimary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Image(
                    bitmap = pv.second,
                    contentDescription = pv.first,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
            },
            confirmButton = {
                TextButton(onClick = { previewEntry = null }) {
                    Text("Cerrar", color = AccentBlue)
                }
            }
        )
    }
}

private fun isMediaPreviewable(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
}

private fun isVideoName(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
}

@Composable
private fun RemoteEntryRow(
    entry: RemoteFileEntry,
    selected: Boolean,
    thumbnail: ImageBitmap?,
    onRequestThumbnail: () -> Unit,
    onPreviewThumb: (ImageBitmap) -> Unit,
    onOpenDir: () -> Unit,
    onToggleSelect: () -> Unit
) {
    val previewable = !entry.isDir && isMediaPreviewable(entry.name)
    LaunchedEffect(entry.path) {
        if (previewable && thumbnail == null) {
            onRequestThumbnail()
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) AccentBlue.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.04f))
            .clickable { if (entry.isDir) onOpenDir() else onToggleSelect() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!entry.isDir) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggleSelect() },
                colors = CheckboxDefaults.colors(checkedColor = SuccessGreen)
            )
        } else {
            Text(text = "📁", fontSize = 18.sp, modifier = Modifier.padding(horizontal = 10.dp))
        }

        if (previewable) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(BgDark)
                    .clickable { if (thumbnail != null) onPreviewThumb(thumbnail) else onToggleSelect() },
                contentAlignment = Alignment.Center
            ) {
                if (thumbnail != null) {
                    Image(
                        bitmap = thumbnail,
                        contentDescription = entry.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (isVideoName(entry.name)) {
                        Text(text = "▶", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Text(text = if (isVideoName(entry.name)) "🎬" else "🖼️", fontSize = 16.sp)
                }
            }
            Spacer(modifier = Modifier.size(10.dp))
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = if (entry.isDir) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (entry.isDir) "Carpeta" else NetworkUtils.formatBytes(entry.sizeBytes),
                color = TextMuted,
                fontSize = 11.sp
            )
        }
        if (entry.isDir) {
            Text(text = "Abrir →", color = AccentBlue, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun IncomingFileDialog(
    request: PendingTransferRequest,
    onRespond: (Boolean, SaveFolderOption, TrustPolicy) -> Unit
) {
    var selectedFolder by remember(request.requestId) { mutableStateOf(SaveFolderOption.DOWNLOADS) }
    var trustAlways by remember(request.requestId) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { onRespond(false, selectedFolder, TrustPolicy.ASK) },
        containerColor = SurfaceDark,
        titleContentColor = TextPrimary,
        textContentColor = TextMuted,
        title = {
            Text(
                text = "¿Aceptar archivo entrante?",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "De: ${request.deviceName} (${request.senderIp})",
                    color = AccentBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${request.fileName} · ${NetworkUtils.formatBytes(request.fileSizeBytes)}",
                    color = TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )

                Text(
                    text = "Guardar en carpeta:",
                    color = TextMuted,
                    fontSize = 12.sp
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    SaveFolderOption.entries.forEach { folder ->
                        val active = folder == selectedFolder
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) AccentBlue.copy(alpha = 0.2f) else BgDark)
                                .border(
                                    1.dp,
                                    if (active) AccentBlue else Color.White.copy(alpha = 0.1f),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable { selectedFolder = folder }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = folder.label,
                                color = if (active) AccentBlue else TextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { trustAlways = !trustAlways }
                ) {
                    Checkbox(
                        checked = trustAlways,
                        onCheckedChange = { trustAlways = it },
                        colors = CheckboxDefaults.colors(checkedColor = SuccessGreen)
                    )
                    Text(
                        text = "Confiar siempre en este dispositivo (no volver a preguntar)",
                        color = TextPrimary,
                        fontSize = 12.sp
                    )
                }

                TextButton(
                    onClick = { onRespond(false, selectedFolder, TrustPolicy.BLOCKED) },
                    modifier = Modifier.align(Alignment.Start)
                ) {
                    Text("Bloquear este dispositivo", color = Color(0xFFFF4757), fontSize = 12.sp)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onRespond(false, selectedFolder, TrustPolicy.ASK) }) {
                Text("Rechazar", color = TextMuted)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val policy = if (trustAlways) TrustPolicy.TRUSTED else TrustPolicy.ASK
                    onRespond(true, selectedFolder, policy)
                },
                colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen, contentColor = BgDark)
            ) {
                Text("Aceptar", fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun ScreenTabContent(
    isTvDevice: Boolean,
    localIp: String?,
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    lanPeers: List<LanPeer>,
    wifiDirectState: WifiDirectState,
    isSharingScreen: Boolean,
    onToggleScreenShare: () -> Unit,
    onScanQr: () -> Unit,
    onWatchScreenHost: (String, Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (!isTvDevice) {
            SectionCard(title = "1. Transmitir mi pantalla en vivo") {
                Text(
                    text = if (isSharingScreen && localIp != null)
                        "Transmitiendo en vivo. Cualquier PC, celular o Android TV puede verla conectándose a $localIp:${LocalHttpServer.PORT}"
                    else
                        "Comparte tu pantalla por Wi-Fi, Ethernet o Wi-Fi Direct con mínima latencia y sin internet.",
                    color = if (isSharingScreen) SuccessGreen else TextMuted,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = onToggleScreenShare,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isSharingScreen) Color(0xFFFF4757) else AccentBlue,
                        contentColor = BgDark
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isSharingScreen) "Detener transmisión" else "Compartir mi pantalla",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        SectionCard(title = if (isTvDevice) "Ver pantalla de celular o PC" else "2. Ver pantalla de otro equipo") {
            OutlinedTextField(
                value = manualIp,
                onValueChange = onManualIpChange,
                singleLine = true,
                placeholder = { Text("IP del equipo (ej: 192.168.1.50)", color = TextMuted, fontSize = 13.sp) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    focusedBorderColor = AccentBlue,
                    unfocusedBorderColor = Color.White.copy(alpha = 0.15f)
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!isTvDevice) {
                    Button(
                        onClick = onScanQr,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White.copy(alpha = 0.12f),
                            contentColor = TextPrimary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Escanear QR", fontWeight = FontWeight.SemiBold)
                    }
                }
                Button(
                    onClick = {
                        val cleaned = manualIp.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
                        if (cleaned.isNotBlank()) {
                            val parts = cleaned.split(":")
                            val h = parts[0].trim()
                            val p = parts.getOrNull(1)?.toIntOrNull() ?: LocalHttpServer.PORT
                            onWatchScreenHost(h, p)
                        }
                    },
                    enabled = manualIp.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgDark),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Ver pantalla", fontWeight = FontWeight.Bold)
                }
            }

            if (lanPeers.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                lanPeers.forEach { peer ->
                    PeerRow(
                        name = peer.serviceName,
                        subtitle = "${peer.host}:${peer.port}",
                        actionLabel = "Ver",
                        enabled = true,
                        buttonColor = AccentBlue,
                        onClick = { onWatchScreenHost(peer.host, peer.port) }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            if (wifiDirectState.connectedGroupOwnerIp != null && !wifiDirectState.isGroupOwner) {
                Spacer(modifier = Modifier.height(8.dp))
                PeerRow(
                    name = "Equipo conectado (Wi-Fi Direct)",
                    subtitle = wifiDirectState.connectedGroupOwnerIp,
                    actionLabel = "Ver",
                    enabled = true,
                    buttonColor = AccentBlue,
                    onClick = { onWatchScreenHost(wifiDirectState.connectedGroupOwnerIp, LocalHttpServer.PORT) }
                )
            }
        }
    }
}

@Composable
private fun ProgressBanner(
    title: String,
    progress: Float?,
    isError: Boolean,
    onCancel: (() -> Unit)? = null
) {
    val borderColor = if (isError) Color(0xFFFF4757) else AccentBlue
    val textColor = if (isError) Color(0xFFFF4757) else SuccessGreen

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceDark)
            .border(1.dp, borderColor.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = textColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (progress != null && !isError) {
                Text(
                    text = "${(progress * 100).toInt()}%",
                    color = AccentBlue,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 10.dp)
                )
            }
            if (onCancel != null) {
                TextButton(onClick = onCancel) {
                    Text("Cancelar", color = Color(0xFFFF4757), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (!isError) {
            Spacer(modifier = Modifier.height(8.dp))
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    color = if (progress >= 1f) SuccessGreen else AccentBlue,
                    trackColor = BgDark,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            } else {
                LinearProgressIndicator(
                    color = AccentBlue,
                    trackColor = BgDark,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                )
            }
        }
    }
}

@Composable
private fun SendTabContent(
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    sharedFiles: List<SharedFileItem>,
    lanPeers: List<LanPeer>,
    wifiDirectState: WifiDirectState,
    onPickFiles: () -> Unit,
    onScanQr: () -> Unit,
    onSendToManualIp: () -> Unit,
    onSendToLanPeer: (LanPeer) -> Unit,
    onDiscoverWifiDirect: () -> Unit,
    onConnectWifiDirect: (android.net.wifi.p2p.WifiP2pDevice) -> Unit,
    onSendToWifiDirectOwner: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SectionCard(title = "Paso 1 · Elige qué archivos enviar") {
            Button(
                onClick = onPickFiles,
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgDark),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (sharedFiles.isEmpty()) "Elegir archivos" else "Cambiar archivos (${sharedFiles.size} seleccionados)",
                    fontWeight = FontWeight.Bold
                )
            }
            if (sharedFiles.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                sharedFiles.forEach { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "• ${file.name}",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = NetworkUtils.formatBytes(file.sizeBytes),
                            color = TextMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            }
        }

        SectionCard(title = "Paso 2 · Enviar a PC o celular por IP / QR") {
            OutlinedTextField(
                value = manualIp,
                onValueChange = onManualIpChange,
                singleLine = true,
                placeholder = { Text("IP del destino (ej: 192.168.1.50)", color = TextMuted, fontSize = 13.sp) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    focusedBorderColor = AccentBlue,
                    unfocusedBorderColor = Color.White.copy(alpha = 0.15f)
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onScanQr,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White.copy(alpha = 0.12f),
                        contentColor = TextPrimary
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Escanear QR", fontWeight = FontWeight.SemiBold)
                }
                Button(
                    onClick = onSendToManualIp,
                    enabled = sharedFiles.isNotEmpty() && manualIp.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = SuccessGreen, contentColor = BgDark),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Enviar ahora →", fontWeight = FontWeight.Bold)
                }
            }

            if (lanPeers.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Equipos detectados en tu red:",
                    color = TextMuted,
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                lanPeers.forEach { peer ->
                    PeerRow(
                        name = peer.serviceName,
                        subtitle = "${peer.host}:${peer.port}",
                        actionLabel = "Enviar →",
                        enabled = sharedFiles.isNotEmpty(),
                        buttonColor = SuccessGreen,
                        onClick = { onSendToLanPeer(peer) }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }
        }

        SectionCard(title = "Modo sin Wi-Fi (Wi-Fi Direct entre Androids)") {
            Text(
                text = wifiDirectState.statusMessage,
                color = TextMuted,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onDiscoverWifiDirect,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.10f),
                    contentColor = TextPrimary
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("1. Buscar celulares para emparejar", fontWeight = FontWeight.SemiBold)
            }

            if (wifiDirectState.connectedGroupOwnerIp != null && !wifiDirectState.isGroupOwner) {
                Spacer(modifier = Modifier.height(10.dp))
                PeerRow(
                    name = "Celular emparejado listo",
                    subtitle = wifiDirectState.connectedGroupOwnerIp,
                    actionLabel = "2. Enviar →",
                    enabled = sharedFiles.isNotEmpty(),
                    buttonColor = SuccessGreen,
                    onClick = { onSendToWifiDirectOwner(wifiDirectState.connectedGroupOwnerIp) }
                )
            }

            wifiDirectState.peers.forEach { device ->
                Spacer(modifier = Modifier.height(6.dp))
                PeerRow(
                    name = device.deviceName.ifBlank { "Android cercano" },
                    subtitle = device.deviceAddress,
                    actionLabel = "Emparejar",
                    enabled = true,
                    buttonColor = AccentBlue,
                    onClick = { onConnectWifiDirect(device) }
                )
            }
        }
    }
}

@Composable
private fun ReceiveTabContent(
    localIp: String?,
    receivedFiles: List<ReceivedFileItem>,
    sharedCount: Int,
    activeBrowsePeersCount: Int,
    hasAllFilesAccess: Boolean,
    onRequestAllFilesAccess: () -> Unit,
    onRevokeBrowseSessions: () -> Unit,
    onClearTrustedDevices: () -> Unit
) {
    val url = localIp?.let { "http://$it:${LocalHttpServer.PORT}" }
    val qrBitmap = remember(url) { url?.let { NetworkUtils.generateQrBitmap(it, 480) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SectionCard(title = "Portal Web Local y QR") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (qrBitmap != null && url != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .padding(12.dp)
                    ) {
                        Image(
                            bitmap = qrBitmap,
                            contentDescription = "Código QR",
                            modifier = Modifier.size(190.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = url,
                        color = AccentBlue,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (sharedCount > 0)
                            "Escanea el QR o abre esa dirección para descargar ($sharedCount archivo/s) o enviar archivos aquí."
                        else
                            "Abre esa dirección en cualquier navegador (o escanéala desde otro LanDrop) para transferir archivos o ver la pantalla.",
                        color = TextMuted,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                } else {
                    Text(
                        text = "Conéctate a un Wi-Fi, cable Ethernet o activa el Hotspot del teléfono para generar el enlace local.",
                        color = WarningAmber,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        SectionCard(title = "Seguridad y dispositivos") {
            Text(
                text = "Los dispositivos desconocidos siempre piden confirmación antes de recibir un archivo. La exploración de carpetas pide permiso una vez por sesión.",
                color = TextMuted,
                fontSize = 12.sp
            )
            if (activeBrowsePeersCount > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onRevokeBrowseSessions,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFFF4757).copy(alpha = 0.2f),
                        contentColor = Color(0xFFFF4757)
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Revocar acceso de exploración activo ($activeBrowsePeersCount)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (!hasAllFilesAccess) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onRequestAllFilesAccess,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = WarningAmber.copy(alpha = 0.18f),
                        contentColor = WarningAmber
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Habilitar acceso a carpetas del teléfono", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = onClearTrustedDevices,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White.copy(alpha = 0.08f),
                    contentColor = TextPrimary
                ),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Restablecer dispositivos confiables / bloqueados", fontSize = 12.sp)
            }
        }

        SectionCard(title = "Recibidos") {
            if (receivedFiles.isEmpty()) {
                Text(
                    text = "Todavía no recibiste archivos en esta sesión.",
                    color = TextMuted,
                    fontSize = 13.sp
                )
            } else {
                receivedFiles.forEach { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = file.name,
                            color = SuccessGreen,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = NetworkUtils.formatBytes(file.sizeBytes),
                            color = TextMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceDark)
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        Text(
            text = title.uppercase(),
            color = TextMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp
        )
        Spacer(modifier = Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun PeerRow(
    name: String,
    subtitle: String,
    actionLabel: String,
    enabled: Boolean,
    buttonColor: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.04f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = name, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(text = subtitle, color = TextMuted, fontSize = 11.sp)
        }
        Button(
            onClick = onClick,
            enabled = enabled,
            colors = ButtonDefaults.buttonColors(containerColor = buttonColor, contentColor = BgDark),
            shape = RoundedCornerShape(50)
        ) {
            Text(text = actionLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}
