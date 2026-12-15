package com.landrop.app.util

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class SharedFileItem(
    val id: String,
    val uri: Uri,
    val name: String,
    val sizeBytes: Long
)

data class ReceivedFileItem(
    val name: String,
    val sizeBytes: Long,
    val timestampMs: Long
)

object NetworkUtils {

    private val ignoredPrefixes = listOf("lo", "tun", "tap", "ppp", "rmnet", "ccmni", "v4-rmnet", "dummy")

    private fun interfacePriority(name: String): Int? {
        val low = name.lowercase()
        if (ignoredPrefixes.any { low.startsWith(it) }) return null
        return when {
            low.startsWith("eth") -> 1
            low.startsWith("wlan") -> 2
            low.startsWith("p2p") -> 3
            low.startsWith("ap") || low.startsWith("swlan") -> 4
            else -> 5
        }
    }

    fun getBestLocalIpAddress(): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val prio = interfacePriority(iface.name) ?: continue
                for (addr in iface.inetAddresses) {
                    if (!addr.isLoopbackAddress && !addr.isLinkLocalAddress && addr is Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        candidates.add(prio to host)
                    }
                }
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }

    fun getAllLocalIpv4Addresses(): Set<String> {
        val result = mutableSetOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        }
        return result
    }

    fun getBroadcastAddresses(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    if (interfacePriority(iface.name) == null) continue
                    for (ia in iface.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast != null && ia.address is Inet4Address) {
                            list.add(bcast)
                        }
                    }
                }
            }
        }
        runCatching { list.add(InetAddress.getByName("255.255.255.255")) }
        return list.distinctBy { it.hostAddress }
    }

    fun getConnectionLabel(): String {
        val candidates = mutableListOf<Pair<Int, String>>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "Sin red"
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val prio = interfacePriority(iface.name) ?: continue
                val hasIpv4 = iface.inetAddresses.toList().any {
                    !it.isLoopbackAddress && !it.isLinkLocalAddress && it is Inet4Address
                }
                if (!hasIpv4) continue
                val low = iface.name.lowercase()
                val label = when {
                    low.startsWith("eth") -> "Cable Ethernet"
                    low.startsWith("wlan") -> "Red Wi-Fi"
                    low.startsWith("p2p") -> "Wi-Fi Direct"
                    low.startsWith("ap") || low.startsWith("swlan") -> "Hotspot Local"
                    else -> "Red Local"
                }
                candidates.add(prio to label)
            }
        }
        return candidates.minByOrNull { it.first }?.second ?: "Sin red"
    }

    fun resolveFileMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = "archivo_${System.currentTimeMillis()}"
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
        if (size <= 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0) size = afd.length
                }
            }
        }
        return name to size
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "Tamaño desconocido"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }

    fun generateQrBitmap(content: String, sizePx: Int = 512): ImageBitmap? {
        return runCatching {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bmp.setPixel(x, y, if (matrix[x, y]) 0xFF0E1015.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            bmp.asImageBitmap()
        }.getOrNull()
    }
}
