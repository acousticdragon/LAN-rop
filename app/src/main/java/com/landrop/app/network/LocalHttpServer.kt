package com.landrop.app.network

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.landrop.app.screen.ScreenCaptureService
import com.landrop.app.util.NetworkUtils
import com.landrop.app.util.ReceivedFileItem
import com.landrop.app.util.SharedFileItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class TransferProgressState(
    val label: String,
    val progress: Float?
)

class LocalHttpServer(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        const val PORT = 8080
        private const val CHUNK_SIZE = 128 * 1024
    }

    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null

    private val _sharedFiles = MutableStateFlow<List<SharedFileItem>>(emptyList())
    val sharedFiles: StateFlow<List<SharedFileItem>> = _sharedFiles.asStateFlow()

    private val _receivedFiles = MutableStateFlow<List<ReceivedFileItem>>(emptyList())
    val receivedFiles: StateFlow<List<ReceivedFileItem>> = _receivedFiles.asStateFlow()

    private val _receiveProgress = MutableStateFlow<TransferProgressState?>(null)
    val receiveProgress: StateFlow<TransferProgressState?> = _receiveProgress.asStateFlow()

    fun setSharedFiles(files: List<SharedFileItem>) {
        _sharedFiles.value = files
    }

    fun start() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val socket = ServerSocket(PORT)
                serverSocket = socket
                while (isActive && !socket.isClosed) {
                    val client = socket.accept()
                    launch(Dispatchers.IO) {
                        handleClient(client)
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverJob?.cancel()
        serverJob = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.tcpNoDelay = true
            s.soTimeout = 30000
            val input = BufferedInputStream(s.getInputStream(), CHUNK_SIZE)
            val output = BufferedOutputStream(s.getOutputStream(), CHUNK_SIZE)

            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    headers[k] = v
                }
            }

            when {
                method == "GET" && path == "/" -> servePortalHtml(output)
                method == "GET" && path == "/screen" -> serveScreenStream(s, output)
                method == "GET" && path.startsWith("/download/") -> {
                    val id = path.removePrefix("/download/")
                    serveFileDownload(id, output)
                }
                method == "POST" && (path == "/api/send" || path == "/upload") -> {
                    val encodedName = headers["x-file-name"] ?: "archivo_${System.currentTimeMillis()}"
                    val fileName = URLDecoder.decode(encodedName, "UTF-8")
                    val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
                    receiveRawStream(input, fileName, contentLength, output)
                }
                else -> sendTextResponse(output, 404, "Not Found", "Ruta no encontrada")
            }
            output.flush()
        }
    }

    private fun serveScreenStream(socket: Socket, output: OutputStream) {
        if (!ScreenCaptureService.isSharing.value) {
            sendTextResponse(output, 503, "Service Unavailable", "La transmisión de pantalla no está activa")
            return
        }
        val header = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.flush()

        var lastSeq = -1L
        try {
            while (!socket.isClosed && ScreenCaptureService.isSharing.value) {
                val seq = ScreenCaptureService.frameSequence.get()
                if (seq == lastSeq) {
                    synchronized(ScreenCaptureService.frameLock) {
                        ScreenCaptureService.frameLock.wait(250)
                    }
                    continue
                }
                lastSeq = seq
                val jpg = ScreenCaptureService.latestFrame.get() ?: continue
                val partHeader = ("--frame\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${jpg.size}\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
                output.write(partHeader)
                output.write(jpg)
                output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun servePortalHtml(output: OutputStream) {
        val filesHtml = if (_sharedFiles.value.isEmpty()) {
            """<p class="empty">El teléfono aún no seleccionó archivos para compartir, pero puedes enviarle archivos desde aquí abajo.</p>"""
        } else {
            _sharedFiles.value.joinToString("\n") { item ->
                val sizeLabel = NetworkUtils.formatBytes(item.sizeBytes)
                """<a class="file-card" href="/download/${item.id}">
                    <div>
                      <div class="fname">${escapeHtml(item.name)}</div>
                      <div class="fsize">$sizeLabel</div>
                    </div>
                    <span class="btn">Descargar</span>
                  </a>"""
            }
        }

        val screenCard = if (ScreenCaptureService.isSharing.value) {
            """<div class="section">
                <div class="stitle">Pantalla en vivo</div>
                <a class="btn" style="display:inline-block;text-decoration:none;" href="/screen">Ver pantalla del teléfono ahora</a>
               </div>"""
        } else ""

        val html = """<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>LanDrop · Transferencia Local</title>
<style>
  body { margin:0; font-family: system-ui, -apple-system, sans-serif; background:#0e1015; color:#f3f5f8; padding:24px; }
  .wrap { max-width:560px; margin:0 auto; }
  h1 { font-size:22px; margin:0 0 6px; }
  .sub { color:#8b93a7; font-size:14px; margin-bottom:24px; }
  .section { background:#171a22; border:1px solid rgba(255,255,255,.08); border-radius:16px; padding:18px; margin-bottom:18px; }
  .stitle { font-size:13px; text-transform:uppercase; letter-spacing:1.2px; color:#8b93a7; margin:0 0 12px; }
  .file-card { display:flex; justify-content:space-between; align-items:center; text-decoration:none; color:inherit; background:rgba(255,255,255,.03); padding:12px 14px; border-radius:12px; margin-bottom:8px; }
  .fname { font-weight:600; font-size:15px; word-break:break-all; }
  .fsize { font-size:12px; color:#8b93a7; margin-top:2px; }
  .btn { background:#38bdf8; color:#0e1015; font-weight:700; font-size:13px; padding:8px 14px; border-radius:99px; border:none; cursor:pointer; }
  .empty { color:#8b93a7; font-size:14px; margin:0; }
  input[type=file] { width:100%; margin-bottom:12px; color:#8b93a7; }
  #status { margin-top:10px; font-size:13px; color:#2ed573; }
</style>
</head>
<body>
<div class="wrap">
  <h1>LanDrop</h1>
  <div class="sub">Transferencia directa por red local (LAN / Ethernet / Wi-Fi)</div>
  $screenCard
  <div class="section">
    <div class="stitle">Archivos del teléfono</div>
    $filesHtml
  </div>
  <div class="section">
    <div class="stitle">Enviar archivo al teléfono</div>
    <input type="file" id="picker" multiple>
    <button class="btn" onclick="uploadFiles()">Enviar al teléfono</button>
    <div id="status"></div>
  </div>
</div>
<script>
function uploadSingle(file, onProgress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload', true);
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) onProgress(Math.round((e.loaded / e.total) * 100));
    };
    xhr.onload = () => xhr.status >= 200 && xhr.status < 300 ? resolve() : reject();
    xhr.onerror = () => reject();
    xhr.send(file);
  });
}
async function uploadFiles() {
  const input = document.getElementById('picker');
  const status = document.getElementById('status');
  if (!input.files.length) { status.textContent = 'Selecciona al menos un archivo.'; return; }
  for (const file of input.files) {
    try {
      await uploadSingle(file, (pct) => {
        status.textContent = 'Enviando ' + file.name + ' (' + pct + '%)';
      });
    } catch {
      status.textContent = 'Error enviando ' + file.name;
      return;
    }
  }
  status.textContent = '¡Enviado correctamente (100%) a Descargas/LanDrop!';
  input.value = '';
}
</script>
</body>
</html>"""
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val header = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.write(bytes)
    }

    private fun serveFileDownload(id: String, output: OutputStream) {
        val item = _sharedFiles.value.find { it.id == id }
        if (item == null) {
            sendTextResponse(output, 404, "Not Found", "Archivo no disponible")
            return
        }
        val encodedName = URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")
        val lengthHeader = if (item.sizeBytes > 0) "Content-Length: ${item.sizeBytes}\r\n" else ""
        val header = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename*=UTF-8''$encodedName\r\n" +
            lengthHeader +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)

        context.contentResolver.openInputStream(item.uri)?.use { stream ->
            val buf = ByteArray(CHUNK_SIZE)
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
            }
        }
    }

    private fun receiveRawStream(
        input: InputStream,
        rawFileName: String,
        contentLength: Long,
        output: OutputStream
    ) {
        val safeName = rawFileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        _receiveProgress.value = TransferProgressState("Recibiendo: $safeName", if (contentLength > 0) 0f else null)
        val savedBytes = saveToDownloads(safeName, input, contentLength)
        _receiveProgress.value = null
        if (savedBytes >= 0) {
            val item = ReceivedFileItem(
                name = safeName,
                sizeBytes = savedBytes,
                timestampMs = System.currentTimeMillis()
            )
            _receivedFiles.value = listOf(item) + _receivedFiles.value
            sendTextResponse(output, 200, "OK", "OK")
        } else {
            sendTextResponse(output, 500, "Internal Server Error", "Error al guardar")
        }
    }

    private fun saveToDownloads(fileName: String, input: InputStream, contentLength: Long): Long {
        return runCatching {
            var total = 0L
            val buf = ByteArray(CHUNK_SIZE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LanDrop")
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return -1L
                resolver.openOutputStream(uri)?.use { out ->
                    total = copyExact(fileName, input, out, buf, contentLength)
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LanDrop")
                dir.mkdirs()
                FileOutputStream(File(dir, fileName)).use { out ->
                    total = copyExact(fileName, input, out, buf, contentLength)
                }
            }
            total
        }.getOrDefault(-1L)
    }

    private fun copyExact(
        fileName: String,
        input: InputStream,
        out: OutputStream,
        buf: ByteArray,
        contentLength: Long
    ): Long {
        var total = 0L
        while (contentLength < 0 || total < contentLength) {
            val maxToRead = if (contentLength < 0) buf.size
            else minOf(buf.size.toLong(), contentLength - total).toInt()
            val read = input.read(buf, 0, maxToRead)
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
            if (contentLength > 0) {
                _receiveProgress.value = TransferProgressState(
                    label = "Recibiendo: $fileName",
                    progress = (total.toFloat() / contentLength).coerceIn(0f, 1f)
                )
            }
        }
        return total
    }

    fun sendFileToPeer(
        host: String,
        port: Int,
        file: SharedFileItem,
        onProgress: (Float) -> Unit
    ): Boolean {
        return runCatching {
            val url = URL("http://$host:$port/api/send")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10000
                readTimeout = 60000
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-File-Name", URLEncoder.encode(file.name, "UTF-8"))
                if (file.sizeBytes > 0) {
                    setFixedLengthStreamingMode(file.sizeBytes)
                } else {
                    setChunkedStreamingMode(CHUNK_SIZE)
                }
            }
            context.contentResolver.openInputStream(file.uri)?.use { input ->
                BufferedOutputStream(conn.outputStream, CHUNK_SIZE).use { out ->
                    val buf = ByteArray(CHUNK_SIZE)
                    var sent = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        sent += read
                        if (file.sizeBytes > 0) {
                            onProgress((sent.toFloat() / file.sizeBytes).coerceIn(0f, 1f))
                        }
                    }
                    out.flush()
                }
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        }.getOrDefault(false)
    }

    private fun sendTextResponse(output: OutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = ("HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.write(bytes)
    }

    private fun readLineAscii(input: InputStream): String? {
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

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
