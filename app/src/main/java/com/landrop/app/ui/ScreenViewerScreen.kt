package com.landrop.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import com.landrop.app.ui.theme.BgDark
import com.landrop.app.ui.theme.SuccessGreen
import com.landrop.app.ui.theme.TextMuted
import com.landrop.app.ui.theme.TextPrimary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

enum class TvScaleMode(val label: String, val contentScale: ContentScale) {
    FIT("Ajustar (sin cortar)", ContentScale.Fit),
    FILL_WIDTH("Ancho TV (4K)", ContentScale.FillWidth),
    CROP("Llenar pantalla", ContentScale.Crop)
}

/**
 * Visor de pantalla en tiempo real vía flujo MJPEG de baja latencia.
 * Optimizado para TV 4K, control remoto (D-Pad) y ajuste de escala/overscan sin perder bordes.
 */
@Composable
fun ScreenViewerScreen(
    targetHost: String,
    targetPort: Int,
    isTvDevice: Boolean = false,
    onClose: () -> Unit
) {
    var currentFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var statusText by remember { mutableStateOf("Conectando a $targetHost:$targetPort...") }
    var scaleMode by remember { mutableStateOf(if (isTvDevice) TvScaleMode.FILL_WIDTH else TvScaleMode.FIT) }
    // Compensación de overscan / zoom (0.80 = 80% para no perder bordes en TV 4K, hasta 1.50)
    var zoomScale by remember { mutableFloatStateOf(if (isTvDevice) 0.94f else 1.0f) }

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
            .clipToBounds()
    ) {
        val frame = currentFrame
        if (frame != null) {
            Image(
                bitmap = frame,
                contentDescription = "Pantalla remota",
                contentScale = scaleMode.contentScale,
                filterQuality = FilterQuality.High,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                    }
            )
        } else {
            Text(
                text = statusText,
                color = TextMuted,
                fontSize = if (isTvDevice) 20.sp else 15.sp,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // Barra superior compacta con margen seguro para TV 4K
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(horizontal = if (isTvDevice) 36.dp else 16.dp, vertical = if (isTvDevice) 24.dp else 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "En vivo · $targetHost",
                color = TextPrimary,
                fontSize = if (isTvDevice) 16.sp else 12.sp,
                modifier = Modifier
                    .background(BgDark.copy(alpha = 0.78f), RoundedCornerShape(50))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        val nextIdx = (TvScaleMode.entries.indexOf(scaleMode) + 1) % TvScaleMode.entries.size
                        scaleMode = TvScaleMode.entries[nextIdx]
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = BgDark.copy(alpha = 0.85f), contentColor = TextPrimary),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(scaleMode.label, fontWeight = FontWeight.SemiBold, fontSize = if (isTvDevice) 14.sp else 12.sp)
                }

                Button(
                    onClick = { zoomScale = (zoomScale - 0.04f).coerceAtLeast(0.76f) },
                    colors = ButtonDefaults.buttonColors(containerColor = BgDark.copy(alpha = 0.85f), contentColor = TextPrimary),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("− Bordes", fontWeight = FontWeight.Bold, fontSize = if (isTvDevice) 14.sp else 12.sp)
                }

                Surface(
                    color = BgDark.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        text = String.format(Locale.US, "%.0f%%", zoomScale * 100f),
                        color = SuccessGreen,
                        fontWeight = FontWeight.Bold,
                        fontSize = if (isTvDevice) 14.sp else 12.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }

                Button(
                    onClick = { zoomScale = (zoomScale + 0.04f).coerceAtMost(1.40f) },
                    colors = ButtonDefaults.buttonColors(containerColor = BgDark.copy(alpha = 0.85f), contentColor = TextPrimary),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("+ Zoom", fontWeight = FontWeight.Bold, fontSize = if (isTvDevice) 14.sp else 12.sp)
                }

                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626).copy(alpha = 0.9f), contentColor = Color.White),
                    shape = RoundedCornerShape(50)
                ) {
                    Text("Salir", fontWeight = FontWeight.Bold, fontSize = if (isTvDevice) 14.sp else 12.sp)
                }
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
