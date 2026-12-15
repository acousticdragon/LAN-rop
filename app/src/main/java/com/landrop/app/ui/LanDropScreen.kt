package com.landrop.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.landrop.app.network.LanPeer
import com.landrop.app.network.LocalHttpServer
import com.landrop.app.network.TransferProgressState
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
    receiveProgress: TransferProgressState?,
    onPickFiles: () -> Unit,
    onScanQr: () -> Unit,
    onSendToManualIp: () -> Unit,
    onSendToLanPeer: (LanPeer) -> Unit,
    onDiscoverWifiDirect: () -> Unit,
    onConnectWifiDirect: (android.net.wifi.p2p.WifiP2pDevice) -> Unit,
    onSendToWifiDirectOwner: (String) -> Unit,
    onToggleScreenShare: () -> Unit,
    onWatchScreenHost: (String, Int) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .safeDrawingPadding()
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = if (isTvDevice) "LANDROP TV" else "LANDROP",
                color = TextPrimary,
                fontSize = 18.sp,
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
                            .padding(horizontal = 16.dp, vertical = 8.dp)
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

            Spacer(modifier = Modifier.height(14.dp))

            if (receiveProgress != null) {
                ProgressBanner(
                    title = receiveProgress.label,
                    progress = receiveProgress.progress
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
                    transferStatus = transferStatus,
                    transferProgress = transferProgress,
                    onPickFiles = onPickFiles,
                    onScanQr = onScanQr,
                    onSendToManualIp = onSendToManualIp,
                    onSendToLanPeer = onSendToLanPeer,
                    onDiscoverWifiDirect = onDiscoverWifiDirect,
                    onConnectWifiDirect = onConnectWifiDirect,
                    onSendToWifiDirectOwner = onSendToWifiDirectOwner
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
                    sharedCount = sharedFiles.size
                )
            }
        }
    }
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
                    onClick = { onWatchScreenHost(wifiDirectState.connectedGroupOwnerIp, LocalHttpServer.PORT) }
                )
            }
        }
    }
}

@Composable
private fun ProgressBanner(
    title: String,
    progress: Float?
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceDark)
            .border(1.dp, AccentBlue.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = SuccessGreen,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (progress != null) {
                Text(
                    text = "${(progress * 100).toInt()}%",
                    color = AccentBlue,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        if (progress != null) {
            LinearProgressIndicator(
                progress = { progress },
                color = AccentBlue,
                trackColor = BgDark,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            LinearProgressIndicator(
                color = AccentBlue,
                trackColor = BgDark,
                modifier = Modifier.fillMaxWidth()
            )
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
    transferStatus: String?,
    transferProgress: Float?,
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
        SectionCard(title = "1. Archivos a enviar") {
            Button(
                onClick = onPickFiles,
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgDark),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (sharedFiles.isEmpty()) "Elegir archivos" else "Cambiar archivos (${sharedFiles.size})",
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
                            text = file.name,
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

        if (transferStatus != null) {
            ProgressBanner(
                title = transferStatus,
                progress = transferProgress
            )
        }

        SectionCard(title = "2. Escanear QR o escribir IP") {
            OutlinedTextField(
                value = manualIp,
                onValueChange = onManualIpChange,
                singleLine = true,
                placeholder = { Text("Ej: 192.168.1.50", color = TextMuted, fontSize = 13.sp) },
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
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgDark),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Enviar a IP", fontWeight = FontWeight.Bold)
                }
            }
        }

        SectionCard(title = "3. Detectados en Wi-Fi / Ethernet") {
            if (lanPeers.isEmpty()) {
                Text(
                    text = "Buscando otros equipos LanDrop... Si no aparecen, usa el QR o escribe la IP arriba.",
                    color = TextMuted,
                    fontSize = 12.sp
                )
            } else {
                lanPeers.forEach { peer ->
                    PeerRow(
                        name = peer.serviceName,
                        subtitle = "${peer.host}:${peer.port}",
                        actionLabel = "Enviar",
                        enabled = sharedFiles.isNotEmpty(),
                        onClick = { onSendToLanPeer(peer) }
                    )
                }
            }
        }

        SectionCard(title = "4. Sin router Wi-Fi (Wi-Fi Direct)") {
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
                Text("Buscar Android cercano (P2P)", fontWeight = FontWeight.SemiBold)
            }

            if (wifiDirectState.connectedGroupOwnerIp != null && !wifiDirectState.isGroupOwner) {
                Spacer(modifier = Modifier.height(10.dp))
                PeerRow(
                    name = "Dispositivo conectado (P2P)",
                    subtitle = wifiDirectState.connectedGroupOwnerIp,
                    actionLabel = "Enviar",
                    enabled = sharedFiles.isNotEmpty(),
                    onClick = { onSendToWifiDirectOwner(wifiDirectState.connectedGroupOwnerIp) }
                )
            }

            wifiDirectState.peers.forEach { device ->
                Spacer(modifier = Modifier.height(6.dp))
                PeerRow(
                    name = device.deviceName.ifBlank { "Android cercano" },
                    subtitle = device.deviceAddress,
                    actionLabel = "Conectar",
                    enabled = true,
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
    sharedCount: Int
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

        SectionCard(title = "Recibidos (Carpeta Descargas/LanDrop)") {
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
            colors = ButtonDefaults.buttonColors(containerColor = AccentBlue, contentColor = BgDark),
            shape = RoundedCornerShape(50)
        ) {
            Text(text = actionLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}
