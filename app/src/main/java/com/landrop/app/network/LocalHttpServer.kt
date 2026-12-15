package com.landrop.app.network

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.landrop.app.screen.ScreenCaptureService
import com.landrop.app.util.NetworkUtils
import com.landrop.app.util.ReceivedFileItem
import com.landrop.app.util.SharedFileItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class TransferProgressState(
    val label: String,
    val progress: Float?
)

sealed class ApprovalResult {
    data class Approved(val token: String) : ApprovalResult()
    object Rejected : ApprovalResult()
    object NetworkError : ApprovalResult()
}

sealed class SendResult {
    object Success : SendResult()
    object Rejected : SendResult()
    object Cancelled : SendResult()
    data class Error(val reason: String) : SendResult()
}

class LocalHttpServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val trustManager: DeviceTrustManager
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

    private val _pendingRequest = MutableStateFlow<PendingTransferRequest?>(null)
    val pendingRequest: StateFlow<PendingTransferRequest?> = _pendingRequest.asStateFlow()

    private val _pendingBrowseRequest = MutableStateFlow<PendingBrowseRequest?>(null)
    val pendingBrowseRequest: StateFlow<PendingBrowseRequest?> = _pendingBrowseRequest.asStateFlow()

    private val _activeBrowsePeersCount = MutableStateFlow(0)
    val activeBrowsePeersCount: StateFlow<Int> = _activeBrowsePeersCount.asStateFlow()

    private val pendingApprovals = ConcurrentHashMap<String, CompletableDeferred<Pair<Boolean, SaveFolderOption>>>()
    private val approvedTokens = ConcurrentHashMap<String, SaveFolderOption>()

    // Autorización de exploración: estrictamente en memoria por sesión (se borra al cerrar la app)
    private val sessionBrowseTokens = ConcurrentHashMap<String, String>()
    private val validBrowseTokens = ConcurrentHashMap<String, String>()
    private val pendingBrowseApprovals = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    fun setSharedFiles(files: List<SharedFileItem>) {
        _sharedFiles.value = files
    }

    fun respondToPendingRequest(
        requestId: String,
        accepted: Boolean,
        folder: SaveFolderOption,
        newPolicy: TrustPolicy
    ) {
        val req = _pendingRequest.value
        if (req != null && req.requestId == requestId) {
            val key = "${req.senderIp}_${req.deviceName}"
            if (newPolicy != TrustPolicy.ASK) {
                trustManager.setPolicy(key, newPolicy)
            }
            if (accepted) {
                trustManager.setPreferredFolder(key, folder)
            }
            _pendingRequest.value = null
        }
        pendingApprovals.remove(requestId)?.complete(accepted to folder)
    }

    fun respondToPendingBrowseRequest(requestId: String, accepted: Boolean) {
        val req = _pendingBrowseRequest.value
        if (req != null && req.requestId == requestId) {
            _pendingBrowseRequest.value = null
        }
        pendingBrowseApprovals.remove(requestId)?.complete(accepted)
    }

    fun revokeAllBrowseSessions() {
        sessionBrowseTokens.clear()
        validBrowseTokens.clear()
        _activeBrowsePeersCount.value = 0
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
        revokeAllBrowseSessions()
        runCatching { serverSocket?.close() }
        serverSocket = null
        serverJob?.cancel()
        serverJob = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.tcpNoDelay = true
            s.soTimeout = 300000
            val senderIp = s.inetAddress?.hostAddress ?: "desconocida"
            val input = BufferedInputStream(s.getInputStream(), CHUNK_SIZE)
            val output = BufferedOutputStream(s.getOutputStream(), CHUNK_SIZE)

            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore("?")
            val query = rawTarget.substringAfter("?", "")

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
                method == "POST" && path == "/api/request" -> {
                    val encodedName = headers["x-file-name"] ?: "archivo"
                    val fileName = URLDecoder.decode(encodedName, "UTF-8")
                    val deviceName = URLDecoder.decode(headers["x-device-name"] ?: senderIp, "UTF-8")
                    val fileSize = headers["x-file-size"]?.toLongOrNull() ?: -1L
                    handleTransferApprovalRequest(senderIp, deviceName, fileName, fileSize, output)
                }
                method == "POST" && (path == "/api/send" || path == "/upload") -> {
                    val token = headers["x-transfer-token"]
                    val folder = if (token != null) approvedTokens.remove(token) else null
                    if (folder == null) {
                        sendTextResponse(output, 403, "Forbidden", "Transferencia no autorizada")
                    } else {
                        val encodedName = headers["x-file-name"] ?: "archivo_${System.currentTimeMillis()}"
                        val fileName = URLDecoder.decode(encodedName, "UTF-8")
                        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
                        receiveRawStream(input, fileName, contentLength, folder, output)
                    }
                }
                method == "POST" && path == "/api/browse/request" -> {
                    val deviceName = URLDecoder.decode(headers["x-device-name"] ?: senderIp, "UTF-8")
                    handleBrowseApprovalRequest(senderIp, deviceName, output)
                }
                method == "GET" && path == "/api/browse/list" -> {
                    val token = headers["x-browse-token"]
                    if (token == null || !validBrowseTokens.containsKey(token)) {
                        sendTextResponse(output, 403, "Forbidden", "Sesión de exploración no autorizada")
                    } else {
                        val requestedPath = parseQueryParam(query, "path")
                        serveBrowseList(requestedPath, output)
                    }
                }
                method == "GET" && path == "/api/browse/download" -> {
                    val token = headers["x-browse-token"]
                    if (token == null || !validBrowseTokens.containsKey(token)) {
                        sendTextResponse(output, 403, "Forbidden", "Sesión de exploración no autorizada")
                    } else {
                        val requestedPath = parseQueryParam(query, "path")
                        serveBrowseDownload(requestedPath, output)
                    }
                }
                method == "GET" && path == "/api/browse/thumb" -> {
                    val token = headers["x-browse-token"]
                    if (token == null || !validBrowseTokens.containsKey(token)) {
                        sendTextResponse(output, 403, "Forbidden", "Sesión de exploración no autorizada")
                    } else {
                        val requestedPath = parseQueryParam(query, "path")
                        serveBrowseThumbnail(requestedPath, output)
                    }
                }
                else -> sendTextResponse(output, 404, "Not Found", "Ruta no encontrada")
            }
            output.flush()
        }
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                if (k == key) {
                    return URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }
            }
        }
        return null
    }

    private fun handleBrowseApprovalRequest(
        senderIp: String,
        deviceName: String,
        output: OutputStream
    ) {
        val key = "${senderIp}_${deviceName}"
        val existing = sessionBrowseTokens[key]
        if (existing != null && validBrowseTokens.containsKey(existing)) {
            sendTextResponse(output, 200, "OK", existing)
            return
        }

        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Boolean>()
        pendingBrowseApprovals[reqId] = deferred
        _pendingBrowseRequest.value = PendingBrowseRequest(
            requestId = reqId,
            senderIp = senderIp,
            deviceName = deviceName
        )

        val accepted = runBlocking {
            withTimeoutOrNull(60000L) { deferred.await() }
        } ?: false
        pendingBrowseApprovals.remove(reqId)
        if (_pendingBrowseRequest.value?.requestId == reqId) {
            _pendingBrowseRequest.value = null
        }

        if (accepted) {
            val token = UUID.randomUUID().toString()
            sessionBrowseTokens[key] = token
            validBrowseTokens[token] = key
            _activeBrowsePeersCount.value = validBrowseTokens.size
            sendTextResponse(output, 200, "OK", token)
        } else {
            sendTextResponse(output, 403, "Forbidden", "Acceso a archivos rechazado")
        }
    }

    private fun getBrowseRoot(): File =
        Environment.getExternalStorageDirectory().canonicalFile

    private fun resolveSafeBrowseTarget(requestedPath: String?): File? {
        val root = getBrowseRoot()
        val candidate = if (requestedPath.isNullOrBlank()) {
            root
        } else {
            runCatching { File(requestedPath).canonicalFile }.getOrNull() ?: return null
        }
        val rootPath = root.canonicalPath
        val candPath = candidate.canonicalPath
        return if (candPath == rootPath || candPath.startsWith("$rootPath${File.separator}")) {
            candidate
        } else {
            null
        }
    }

    private fun serveBrowseList(requestedPath: String?, output: OutputStream) {
        val root = getBrowseRoot()
        val target = resolveSafeBrowseTarget(requestedPath) ?: root
        if (!target.exists() || !target.isDirectory) {
            sendTextResponse(output, 404, "Not Found", "Carpeta no encontrada")
            return
        }

        val rootsArr = JSONArray()
        val quickDirs = listOf(
            "Inicio" to root,
            "Descargas" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Documentos" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "Imágenes" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "DCIM" to Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        )
        for ((label, dir) in quickDirs) {
            if (dir.exists() && dir.isDirectory) {
                rootsArr.put(JSONObject().apply {
                    put("name", label)
                    put("path", dir.canonicalPath)
                    put("isDir", true)
                    put("size", 0L)
                })
            }
        }

        val entriesArr = JSONArray()
        val children = (target.listFiles() ?: emptyArray())
            .filter { !it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))

        for (child in children) {
            entriesArr.put(JSONObject().apply {
                put("name", child.name)
                put("path", child.canonicalPath)
                put("isDir", child.isDirectory)
                put("size", if (child.isFile) child.length() else 0L)
            })
        }

        val parentPath = if (target.canonicalPath == root.canonicalPath) {
            null
        } else {
            target.parentFile?.canonicalPath?.takeIf {
                it == root.canonicalPath || it.startsWith("${root.canonicalPath}${File.separator}")
            }
        }

        val json = JSONObject().apply {
            put("currentPath", target.canonicalPath)
            put("parentPath", parentPath ?: JSONObject.NULL)
            put("roots", rootsArr)
            put("entries", entriesArr)
        }.toString()

        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val header = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.write(bytes)
    }

    private fun serveBrowseThumbnail(requestedPath: String?, output: OutputStream) {
        val target = resolveSafeBrowseTarget(requestedPath)
        if (target == null || !target.exists() || !target.isFile || !target.canRead()) {
            sendTextResponse(output, 404, "Not Found", "Archivo no accesible")
            return
        }
        val ext = target.extension.lowercase()
        val isImage = ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic")
        val isVideo = ext in setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v")
        if (!isImage && !isVideo) {
            sendTextResponse(output, 404, "Not Found", "Sin vista previa")
            return
        }

        val jpgBytes = runCatching {
            val bmp: Bitmap? = if (isImage) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(target.canonicalPath, opts)
                val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
                val sample = (maxDim / 240).coerceAtLeast(1)
                val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(target.canonicalPath, decOpts)
            } else {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(target.canonicalPath)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            1_000_000L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            240,
                            240
                        ) ?: retriever.frameAtTime
                    } else {
                        retriever.frameAtTime
                    }
                } finally {
                    runCatching { retriever.release() }
                }
            }
            if (bmp == null) null
            else {
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                bmp.recycle()
                baos.toByteArray()
            }
        }.getOrNull()

        if (jpgBytes == null || jpgBytes.isEmpty()) {
            sendTextResponse(output, 404, "Not Found", "No se pudo generar miniatura")
            return
        }

        val header = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: image/jpeg\r\n" +
            "Content-Length: ${jpgBytes.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.write(jpgBytes)
    }

    private fun serveBrowseDownload(requestedPath: String?, output: OutputStream) {
        val target = resolveSafeBrowseTarget(requestedPath)
        if (target == null || !target.exists() || !target.isFile || !target.canRead()) {
            sendTextResponse(output, 404, "Not Found", "Archivo no accesible")
            return
        }
        val fileLen = target.length()
        val encodedName = URLEncoder.encode(target.name, "UTF-8").replace("+", "%20")
        val header = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename*=UTF-8''$encodedName\r\n" +
            "Content-Length: $fileLen\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        FileInputStream(target).use { stream ->
            val buf = ByteArray(CHUNK_SIZE)
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
            }
        }
    }

    private fun handleTransferApprovalRequest(
        senderIp: String,
        deviceName: String,
        fileName: String,
        fileSize: Long,
        output: OutputStream
    ) {
        val key = "${senderIp}_${deviceName}"
        val policy = trustManager.getPolicy(key)
        when (policy) {
            TrustPolicy.BLOCKED -> {
                sendTextResponse(output, 403, "Forbidden", "Dispositivo bloqueado")
                return
            }
            TrustPolicy.TRUSTED -> {
                val token = UUID.randomUUID().toString()
                approvedTokens[token] = trustManager.getPreferredFolder(key)
                sendTextResponse(output, 200, "OK", token)
                return
            }
            TrustPolicy.ASK -> {
                val reqId = UUID.randomUUID().toString()
                val deferred = CompletableDeferred<Pair<Boolean, SaveFolderOption>>()
                pendingApprovals[reqId] = deferred
                _pendingRequest.value = PendingTransferRequest(
                    requestId = reqId,
                    senderIp = senderIp,
                    deviceName = deviceName,
                    fileName = fileName,
                    fileSizeBytes = fileSize
                )

                val result = runBlocking {
                    withTimeoutOrNull(60000L) { deferred.await() }
                }
                pendingApprovals.remove(reqId)
                if (_pendingRequest.value?.requestId == reqId) {
                    _pendingRequest.value = null
                }

                if (result != null && result.first) {
                    val token = UUID.randomUUID().toString()
                    approvedTokens[token] = result.second
                    sendTextResponse(output, 200, "OK", token)
                } else {
                    sendTextResponse(output, 403, "Forbidden", "Rechazado por el usuario")
                }
            }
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
function uploadSingle(file, token, onProgress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload', true);
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
    xhr.setRequestHeader('X-Transfer-Token', token);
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
    status.textContent = 'Esperando confirmación en el teléfono para ' + file.name + '...';
    const req = await fetch('/api/request', {
      method: 'POST',
      headers: {
        'X-Device-Name': encodeURIComponent('Navegador Web'),
        'X-File-Name': encodeURIComponent(file.name),
        'X-File-Size': String(file.size)
      }
    });
    if (!req.ok) { status.textContent = 'Transferencia rechazada en el teléfono.'; return; }
    const token = await req.text();
    try {
      await uploadSingle(file, token, (pct) => {
        status.textContent = 'Enviando ' + file.name + ' (' + pct + '%)';
      });
    } catch {
      status.textContent = 'Error enviando ' + file.name;
      return;
    }
  }
  status.textContent = '¡Enviado correctamente (100%)!';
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
        folder: SaveFolderOption,
        output: OutputStream
    ) {
        val safeName = rawFileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        _receiveProgress.value = TransferProgressState("Recibiendo: $safeName", if (contentLength > 0) 0f else null)
        val savedBytes = saveToFolder(safeName, input, contentLength, folder) { p ->
            _receiveProgress.value = TransferProgressState("Recibiendo: $safeName", p)
        }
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

    private fun saveToFolder(
        fileName: String,
        input: InputStream,
        contentLength: Long,
        folder: SaveFolderOption,
        onProgress: ((Float) -> Unit)? = null
    ): Long {
        return runCatching {
            var total = 0L
            val buf = ByteArray(CHUNK_SIZE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val ext = fileName.substringAfterLast('.', "").lowercase()
                val detectedMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
                val (collection, baseDir) = when {
                    folder == SaveFolderOption.PICTURES && detectedMime.startsWith("image/") ->
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
                    folder == SaveFolderOption.DOCUMENTS && !detectedMime.startsWith("video/") && !detectedMime.startsWith("image/") ->
                        MediaStore.Files.getContentUri("external") to Environment.DIRECTORY_DOCUMENTS
                    else ->
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
                }
                val resolver = context.contentResolver
                val primaryValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, detectedMime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$baseDir/${folder.subPath}")
                }
                val uri = runCatching { resolver.insert(collection, primaryValues) }.getOrNull()
                    ?: runCatching {
                        val fallbackValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(MediaStore.MediaColumns.MIME_TYPE, detectedMime)
                            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${folder.subPath}")
                        }
                        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, fallbackValues)
                    }.getOrNull()
                    ?: return -1L
                val streamOk = resolver.openOutputStream(uri)?.use { rawOut ->
                    BufferedOutputStream(rawOut, CHUNK_SIZE).use { out ->
                        total = copyExact(input, out, buf, contentLength, onProgress)
                        out.flush()
                    }
                    true
                } ?: false
                if (!streamOk || total < 0L) {
                    runCatching { resolver.delete(uri, null, null) }
                    return -1L
                }
            } else {
                val dirType = when (folder) {
                    SaveFolderOption.DOWNLOADS -> Environment.DIRECTORY_DOWNLOADS
                    SaveFolderOption.DOCUMENTS -> Environment.DIRECTORY_DOCUMENTS
                    SaveFolderOption.PICTURES -> Environment.DIRECTORY_PICTURES
                }
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(dirType), folder.subPath)
                dir.mkdirs()
                val outFile = File(dir, fileName)
                FileOutputStream(outFile).use { out ->
                    total = copyExact(input, out, buf, contentLength, onProgress)
                }
                if (total < 0L) {
                    runCatching { outFile.delete() }
                    return -1L
                }
            }
            total
        }.getOrDefault(-1L)
    }

    private fun copyExact(
        input: InputStream,
        out: OutputStream,
        buf: ByteArray,
        contentLength: Long,
        onProgress: ((Float) -> Unit)?
    ): Long {
        var total = 0L
        var lastPct = -1
        while (contentLength < 0 || total < contentLength) {
            val maxToRead = if (contentLength < 0) buf.size
            else minOf(buf.size.toLong(), contentLength - total).toInt()
            val read = input.read(buf, 0, maxToRead)
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
            if (contentLength > 0 && onProgress != null) {
                val p = (total.toFloat() / contentLength).coerceIn(0f, 1f)
                val pctInt = (p * 100).toInt()
                if (pctInt != lastPct) {
                    lastPct = pctInt
                    onProgress(p)
                }
            }
        }
        return if (contentLength > 0 && total < contentLength) -1L else total
    }

    fun requestBrowseAccess(host: String, port: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$host:$port/api/browse/request")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10000
                readTimeout = 65000
                setRequestProperty("Connection", "close")
                setRequestProperty("X-Device-Name", URLEncoder.encode(Build.MODEL, "UTF-8"))
                setFixedLengthStreamingMode(0)
            }
            conn.outputStream.close()
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().readText().trim()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun fetchRemoteDirectory(
        host: String,
        port: Int,
        token: String,
        remotePath: String?
    ): RemoteBrowseListing? {
        var conn: HttpURLConnection? = null
        return try {
            val encodedPath = if (remotePath != null) "?path=${URLEncoder.encode(remotePath, "UTF-8")}" else ""
            val url = URL("http://$host:$port/api/browse/list$encodedPath")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 20000
                setRequestProperty("Connection", "close")
                setRequestProperty("X-Browse-Token", token)
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().readText()
            val obj = JSONObject(body)
            val currentPath = obj.getString("currentPath")
            val parentPath = if (obj.isNull("parentPath")) null else obj.optString("parentPath")

            fun parseArr(arr: JSONArray?): List<RemoteFileEntry> {
                if (arr == null) return emptyList()
                val out = mutableListOf<RemoteFileEntry>()
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    out.add(
                        RemoteFileEntry(
                            name = item.getString("name"),
                            path = item.getString("path"),
                            isDir = item.getBoolean("isDir"),
                            sizeBytes = item.optLong("size", 0L)
                        )
                    )
                }
                return out
            }

            RemoteBrowseListing(
                currentPath = currentPath,
                parentPath = parentPath,
                roots = parseArr(obj.optJSONArray("roots")),
                entries = parseArr(obj.optJSONArray("entries"))
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun fetchRemoteThumbnail(
        host: String,
        port: Int,
        token: String,
        remotePath: String
    ): ImageBitmap? {
        var conn: HttpURLConnection? = null
        return try {
            val encodedPath = URLEncoder.encode(remotePath, "UTF-8")
            val url = URL("http://$host:$port/api/browse/thumb?path=$encodedPath")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 8000
                setRequestProperty("Connection", "close")
                setRequestProperty("X-Browse-Token", token)
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            bmp.asImageBitmap()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun downloadRemoteFile(
        host: String,
        port: Int,
        token: String,
        remotePath: String,
        fileName: String,
        fileSize: Long,
        folder: SaveFolderOption,
        onProgress: (Float) -> Unit
    ): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val encodedPath = URLEncoder.encode(remotePath, "UTF-8")
            val url = URL("http://$host:$port/api/browse/download?path=$encodedPath")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 300000
                setRequestProperty("Connection", "close")
                setRequestProperty("X-Browse-Token", token)
            }
            if (conn.responseCode !in 200..299) return false
            val totalLen = conn.contentLengthLong.takeIf { it > 0L } ?: fileSize
            val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val savedBytes = conn.inputStream.use { stream ->
                saveToFolder(safeName, stream, totalLen, folder, onProgress)
            }
            if (savedBytes >= 0) {
                val item = ReceivedFileItem(
                    name = safeName,
                    sizeBytes = savedBytes,
                    timestampMs = System.currentTimeMillis()
                )
                _receivedFiles.value = listOf(item) + _receivedFiles.value
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun requestApprovalFromPeer(
        host: String,
        port: Int,
        file: SharedFileItem,
        exactSize: Long
    ): ApprovalResult {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$host:$port/api/request")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10000
                readTimeout = 65000
                setRequestProperty("Connection", "close")
                setRequestProperty("X-Device-Name", URLEncoder.encode(Build.MODEL, "UTF-8"))
                setRequestProperty("X-File-Name", URLEncoder.encode(file.name, "UTF-8"))
                setRequestProperty("X-File-Size", exactSize.toString())
                setFixedLengthStreamingMode(0)
            }
            conn.outputStream.close()
            val code = conn.responseCode
            if (code in 200..299) {
                ApprovalResult.Approved(conn.inputStream.bufferedReader().readText().trim())
            } else if (code == 403) {
                ApprovalResult.Rejected
            } else {
                ApprovalResult.NetworkError
            }
        } catch (_: Exception) {
            ApprovalResult.NetworkError
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun resolveExactSize(file: SharedFileItem): Long {
        var counted = 0L
        var ok = false
        runCatching {
            context.contentResolver.openInputStream(file.uri)?.use { stream ->
                val tmp = ByteArray(CHUNK_SIZE)
                while (true) {
                    val r = stream.read(tmp)
                    if (r <= 0) break
                    counted += r
                }
                ok = true
            }
        }
        return if (ok) counted else file.sizeBytes.coerceAtLeast(0L)
    }

    fun sendFileToPeer(
        host: String,
        port: Int,
        file: SharedFileItem,
        exactSize: Long,
        transferToken: String,
        shouldCancel: () -> Boolean = { false },
        onProgress: (Float) -> Unit
    ): SendResult {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), 10000)
            socket.soTimeout = 300000
            socket.tcpNoDelay = true
            runCatching { socket.sendBufferSize = 256 * 1024 }

            val inputStream = context.contentResolver.openInputStream(file.uri)
                ?: return SendResult.Error("No se pudo abrir el archivo")

            val encodedName = URLEncoder.encode(file.name, "UTF-8")
            val headers = buildString {
                append("POST /api/send HTTP/1.1\r\n")
                append("Host: $host:$port\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Length: $exactSize\r\n")
                append("X-File-Name: $encodedName\r\n")
                append("X-Transfer-Token: $transferToken\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.US_ASCII)

            val rawOut = BufferedOutputStream(socket.getOutputStream(), CHUNK_SIZE)
            rawOut.write(headers)

            var sent = 0L
            inputStream.use { input ->
                val buf = ByteArray(CHUNK_SIZE)
                var lastPct = -1
                while (true) {
                    if (shouldCancel()) return SendResult.Cancelled
                    val read = input.read(buf)
                    if (read <= 0) break
                    rawOut.write(buf, 0, read)
                    sent += read
                    if (exactSize > 0L) {
                        val p = (sent.toFloat() / exactSize).coerceIn(0f, 1f)
                        val pctInt = (p * 100).toInt()
                        if (pctInt != lastPct) {
                            lastPct = pctInt
                            onProgress(p)
                        }
                    }
                }
            }
            rawOut.flush()

            if (exactSize >= 0L && sent != exactSize) {
                return SendResult.Error("Lectura incompleta ($sent/$exactSize)")
            }

            val statusLine = readLineAscii(socket.getInputStream())
                ?: return SendResult.Error("Sin respuesta del receptor")
            val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            when {
                code in 200..299 -> SendResult.Success
                code == 403 -> SendResult.Rejected
                else -> SendResult.Error("HTTP $code")
            }
        } catch (e: Exception) {
            if (shouldCancel()) SendResult.Cancelled
            else SendResult.Error(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } finally {
            runCatching { socket.close() }
        }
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
