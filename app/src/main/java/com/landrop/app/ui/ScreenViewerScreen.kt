package com.landrop.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.landrop.app.ui.theme.BgDark
import com.landrop.app.ui.theme.TextMuted
import com.landrop.app.ui.theme.TextPrimary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Visor de pantalla en tiempo real vía flujo MJPEG de baja latencia.
 * Compatible con Android, Android TV y Windows.
 */
@Composable
fun ScreenViewerScreen(
    targetHost: String,
    targetPort: Int,
    onClose: () -> Unit
) {
    var currentFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var statusText by remember { mutableStateOf("Conectando a $targetHost:$targetPort...") }

    LaunchedEffect(targetHost, targetPort) {
        withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("http://$targetHost:$targetPort/screen")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 10000
                }
                val input = BufferedInputStream(conn.inputStream, 131072)
                statusText = ""

                while (isActive) {
                    // Buscar cabecera Content-Length del siguiente frame MJPEG
                    var contentLength = -1
                    while (isActive) {
                        val line = readHeaderLine(input) ?: return@withContext
                        if (line.isEmpty()) {
                            if (contentLength > 0) break
                            continue
                        }
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(":").trim().toIntOrNull() ?: -1
                        }
                    }
                    if (contentLength <= 0 || contentLength > 8_000_000) continue

                    val jpegBytes = ByteArray(contentLength)
                    var readTotal = 0
                    while (readTotal < contentLength && isActive) {
                        val r = input.read(jpegBytes, readTotal, contentLength - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                    if (readTotal == contentLength) {
                        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                        if (bmp != null) {
                            val img = bmp.asImageBitmap()
                            withContext(Dispatchers.Main) {
                                currentFrame = img
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    statusText = "Desconectado de $targetHost (${e.message ?: "error"})"
                }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val frame = currentFrame
        if (frame != null) {
            Image(
                bitmap = frame,
                contentDescription = "Pantalla remota",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                text = statusText,
                color = TextMuted,
                fontSize = 15.sp,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "En vivo · $targetHost",
                color = TextPrimary,
                fontSize = 12.sp,
                modifier = Modifier
                    .background(BgDark.copy(alpha = 0.7f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            )
            Button(
                onClick = onClose,
                colors = ButtonDefaults.buttonColors(containerColor = BgDark.copy(alpha = 0.85f), contentColor = TextPrimary),
                shape = RoundedCornerShape(50)
            ) {
                Text("Salir", fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun readHeaderLine(input: BufferedInputStream): String? {
    val sb = StringBuilder()
    var prev = -1
    while (true) {
        val b = input.read()
        if (b == -1) return if (sb.isEmpty()) null else sb.toString()
        if (b == '\n'.code) {
            if (prev == '\r'.code && sb.isNotEmpty()) sb.deleteCharAt(sb.length - 1)
            return sb.toString()
        }
        sb.append(b.toChar())
        prev = b
    }
}
