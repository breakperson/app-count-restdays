package cn.lanwatch

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LanServer(
    private val port: Int,
    private val token: String,
    private val recordingsDir: File,
    private val onStatus: (String) -> Unit,
    private val onContinuousRecordingChanged: (Boolean) -> Unit,
    private val onStopRecording: () -> Unit,
    initialContinuousRecordingEnabled: Boolean = false
) : AutoCloseable {
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val frameVersion = AtomicLong(0L)
    private val clients: ExecutorService = Executors.newCachedThreadPool()
    private val acceptExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var running = true
    @Volatile private var cameraStatus = "正在启动相机"
    @Volatile private var activeRecordingName: String? = null
    @Volatile private var continuousRecordingEnabled = initialContinuousRecordingEnabled
    private var server: ServerSocket? = null

    fun start() {
        val socketServer = ServerSocket(port)
        server = socketServer
        acceptExecutor.execute {
            try {
                while (running) {
                    val socket = socketServer.accept()
                    clients.execute { handleClient(socket) }
                }
            } catch (error: SocketException) {
                if (running) onStatus("局域网服务异常：${error.localizedMessage}")
            } catch (error: IOException) {
                if (running) onStatus("局域网服务异常：${error.localizedMessage}")
            }
        }
    }

    fun publishJpeg(jpeg: ByteArray?) {
        if (jpeg != null) {
            latestJpeg.set(jpeg)
            frameVersion.incrementAndGet()
            cameraStatus = "实时画面正常"
        }
    }

    fun setCameraStatus(status: String) {
        cameraStatus = status
    }

    fun setActiveRecording(name: String?) {
        activeRecordingName = name
    }

    fun clearActiveRecording(name: String) {
        if (activeRecordingName == name) activeRecordingName = null
    }

    fun setContinuousRecordingEnabled(enabled: Boolean) {
        continuousRecordingEnabled = enabled
    }

    override fun close() {
        running = false
        server?.close()
        acceptExecutor.shutdownNow()
        clients.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = 10_000
                val input = BufferedInputStream(client.getInputStream())
                val output = BufferedOutputStream(client.getOutputStream())
                val reader = input.bufferedReader(StandardCharsets.US_ASCII)
                val request = reader.readLine() ?: return
                var rangeHeader: String? = null
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                    if (header.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = header.substringAfter(':').trim()
                    }
                }
                val parts = request.split(' ')
                if (parts.size < 2) {
                    respond(output, 400, "Bad Request", "text/plain", "Invalid request")
                    return
                }
                val method = parts[0]
                val path = URLDecoder.decode(parts[1].substringBefore('?'), "UTF-8")
                val prefix = "/$token"
                val route = when {
                    path == "/" -> ""
                    path == prefix || path.startsWith("$prefix/") -> path.removePrefix(prefix)
                    else -> null
                }
                if (route == null) {
                    respond(output, 403, "Forbidden", "text/plain", "Forbidden")
                    return
                }
                when {
                    (method == "DELETE" && route.startsWith("/api/videos/")) ||
                        (method == "POST" && route.startsWith("/api/videos/delete/")) ->
                        deleteVideo(
                            output,
                            route.removePrefix(
                                if (method == "DELETE") "/api/videos/" else "/api/videos/delete/"
                            )
                        )
                    method == "POST" && route == "/api/recording/continuous/on" -> {
                        continuousRecordingEnabled = true
                        onContinuousRecordingChanged(true)
                        respond(output, 200, "OK", "application/json", """{"ok":true}""")
                    }
                    method == "POST" && route == "/api/recording/continuous/off" -> {
                        continuousRecordingEnabled = false
                        onContinuousRecordingChanged(false)
                        respond(output, 200, "OK", "application/json", """{"ok":true}""")
                    }
                    method == "POST" && route == "/api/recording/stop" -> {
                        continuousRecordingEnabled = false
                        onStopRecording()
                        respond(output, 200, "OK", "application/json", """{"ok":true}""")
                    }
                    method != "GET" -> respond(
                        output, 405, "Method Not Allowed", "text/plain", "Method not allowed"
                    )
                    route.isEmpty() || route == "/" -> respond(
                        output, 200, "OK", "text/html; charset=utf-8", viewerHtml(prefix)
                    )
                    route == "/stream.mjpg" -> stream(output, client)
                    route == "/api/status" -> respond(
                        output,
                        200,
                        "OK",
                        "application/json; charset=utf-8",
                        JSONObject()
                            .put("camera", cameraStatus)
                            .put("hasFrame", latestJpeg.get() != null)
                            .put("continuousRecording", continuousRecordingEnabled)
                            .toString()
                    )
                    route == "/api/videos" -> {
                        val listing = recordingsDir.listFiles()
                            .orEmpty()
                            .filter {
                                it.isFile && it.extension == "mp4" &&
                                    it.name != activeRecordingName
                            }
                            .sortedByDescending { it.lastModified() }
                        val json = JSONArray()
                        listing.forEach { file ->
                            json.put(
                                JSONObject()
                                    .put("name", file.name)
                                    .put("bytes", file.length())
                                    .put("modified", file.lastModified())
                                    .put("url", "$prefix/play/${file.name}")
                            )
                        }
                        respond(output, 200, "OK", "application/json; charset=utf-8", json.toString())
                    }
                    route.startsWith("/play/") ->
                        showVideoPlayer(output, route.removePrefix("/play/"), prefix)
                    route.startsWith("/videos/") ->
                        sendVideo(output, route.removePrefix("/videos/"), rangeHeader)
                    else -> respond(output, 404, "Not Found", "text/plain", "Not found")
                }
            }
        } catch (error: SocketException) {
            Log.d(TAG, "Viewer closed its connection", error)
        } catch (error: IOException) {
            Log.e(TAG, "Unable to serve viewer request", error)
        }
    }

    private fun stream(output: BufferedOutputStream, client: Socket) {
        output.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII)
        )
        output.flush()
        try {
            var sentVersion = -1L
            while (running && !client.isClosed) {
                val version = frameVersion.get()
                val jpeg = latestJpeg.get()
                if (jpeg != null && version != sentVersion) {
                    output.write("--frame\r\nContent-Type: image/jpeg\r\n".toByteArray())
                    output.write("Content-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                    output.write(jpeg)
                    output.write("\r\n".toByteArray())
                    output.flush()
                    sentVersion = version
                }
                Thread.sleep(100)
            }
        } catch (_: IOException) {
            // The viewer may close the stream at any time.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun sendVideo(
        output: BufferedOutputStream,
        name: String,
        rangeHeader: String?
    ) {
        if (!name.matches(Regex("[A-Za-z0-9._-]+\\.mp4"))) {
            respond(output, 400, "Bad Request", "text/plain", "Invalid filename")
            return
        }
        val file = File(recordingsDir, name)
        if (!file.isFile || file.canonicalFile.parentFile != recordingsDir.canonicalFile) {
            respond(output, 404, "Not Found", "text/plain", "Not found")
            return
        }
        val fileLength = file.length()
        val range = rangeHeader?.let { parseRange(it, fileLength) }
        if (rangeHeader != null && range == null) {
            output.write(
                ("HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Range: bytes */$fileLength\r\n" +
                    "Accept-Ranges: bytes\r\nContent-Length: 0\r\n" +
                    "Connection: close\r\n\r\n")
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            output.flush()
            return
        }

        val start = range?.first ?: 0L
        val end = range?.second ?: (fileLength - 1)
        val contentLength = if (fileLength == 0L) 0L else end - start + 1
        val status = if (range == null) "200 OK" else "206 Partial Content"
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $contentLength\r\n")
            if (range != null) append("Content-Range: bytes $start-$end/$fileLength\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        if (contentLength > 0L) {
            RandomAccessFile(file, "r").use { video ->
                video.seek(start)
                val buffer = ByteArray(16 * 1024)
                var remaining = contentLength
                while (remaining > 0) {
                    val count = video.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    remaining -= count
                }
            }
        }
        output.flush()
    }

    private fun deleteVideo(output: BufferedOutputStream, name: String) {
        if (!name.matches(Regex("[A-Za-z0-9._-]+\\.mp4"))) {
            respond(output, 400, "Bad Request", "text/plain", "Invalid filename")
            return
        }
        val file = File(recordingsDir, name)
        if (!file.isFile || file.canonicalFile.parentFile != recordingsDir.canonicalFile) {
            respond(output, 404, "Not Found", "text/plain", "Not found")
            return
        }
        if (name == activeRecordingName) {
            respond(output, 409, "Conflict", "text/plain", "Recording is still active")
            return
        }
        if (!file.delete()) {
            Log.e(TAG, "Unable to delete recording: ${file.name}")
            respond(output, 500, "Internal Server Error", "text/plain", "Unable to delete recording")
            return
        }
        respond(output, 200, "OK", "application/json", """{"ok":true}""")
    }

    private fun showVideoPlayer(
        output: BufferedOutputStream,
        name: String,
        prefix: String
    ) {
        if (!name.matches(Regex("[A-Za-z0-9._-]+\\.mp4"))) {
            respond(output, 400, "Bad Request", "text/plain", "Invalid filename")
            return
        }
        val file = File(recordingsDir, name)
        if (!file.isFile || file.canonicalFile.parentFile != recordingsDir.canonicalFile ||
            name == activeRecordingName
        ) {
            respond(output, 404, "Not Found", "text/plain", "Not found")
            return
        }
        val player = """
            <!doctype html><html lang="zh-CN"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>查看录像</title>
            <style>
              body{font:16px system-ui;margin:16px;background:#111;color:#eee}
              a{color:#8cf}video{display:block;width:100%;max-height:75vh;background:#000;margin:16px 0}
              #playbackStatus{color:#fbb;overflow-wrap:anywhere}
            </style>
            <a href="$prefix/">← 返回监控画面</a>
            <p id="playbackStatus">正在加载录像…</p>
            <video id="recording" controls autoplay playsinline preload="metadata">
              <source src="$prefix/videos/$name" type="video/mp4">
            </video>
            <a href="$prefix/videos/$name" download>下载录像</a>
            <script>
              const player=document.getElementById("recording");
              const status=document.getElementById("playbackStatus");
              player.addEventListener("loadedmetadata",()=>{
                status.textContent="媒体信息已读取，画面尺寸："+player.videoWidth+"×"+player.videoHeight;
              });
              player.addEventListener("playing",()=>{status.textContent="正在播放";});
              player.addEventListener("error",()=>{
                const error=player.error;
                const messages={1:"播放已中止",2:"读取录像失败",3:"浏览器解码失败",4:"录像格式或编码不受浏览器支持"};
                status.textContent="网页播放失败（错误 "+(error?error.code:"未知")+ "）："+
                  (error?(messages[error.code]||error.message||"未知媒体错误"):"无法读取媒体状态")+
                  "。请把此错误码告诉维护者；下载播放不受影响。";
              });
            </script>
            </html>
        """.trimIndent()
        respond(output, 200, "OK", "text/html; charset=utf-8", player)
    }

    private fun parseRange(header: String, fileLength: Long): Pair<Long, Long>? {
        val match = Regex("^bytes=(\\d*)-(\\d*)$").matchEntire(header) ?: return null
        val startText = match.groupValues[1]
        val endText = match.groupValues[2]
        if (fileLength == 0L || (startText.isEmpty() && endText.isEmpty())) return null

        return if (startText.isEmpty()) {
            val suffixLength = endText.toLongOrNull()?.takeIf { it > 0 } ?: return null
            (fileLength - suffixLength).coerceAtLeast(0L) to (fileLength - 1)
        } else {
            val start = startText.toLongOrNull()?.takeIf { it < fileLength } ?: return null
            val end = endText.toLongOrNull()?.coerceAtMost(fileLength - 1) ?: (fileLength - 1)
            if (end < start) null else start to end
        }
    }

    private fun respond(
        output: BufferedOutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: String
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        output.write(
            ("HTTP/1.1 $status $reason\r\nContent-Type: $contentType\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(StandardCharsets.US_ASCII)
        )
        output.write(bytes)
        output.flush()
    }

    private fun viewerHtml(prefix: String): String = """
        <!doctype html><html lang="zh-CN"><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>局域网监控</title>
        <style>
          body{font:16px system-ui;margin:16px;background:#111;color:#eee}
          img{width:100%;max-height:65vh;object-fit:contain;background:#000}
          a{color:#8cf}li{margin:12px 0}
        </style>
        <h2>实时画面</h2><p id="status">正在连接相机…</p>
        <img src="$prefix/stream.mjpg" alt="等待摄像头画面">
        <p id="operationStatus" role="status"></p>
        <h2>录像控制</h2>
        <button id="continuous" onclick="setContinuous()">连续录像：读取中…</button>
        <button onclick="stopRecording()">停止当前录像</button>
        <p>停止当前录像不会关闭人员识别；之后识别到人员仍会录像。</p>
        <h2>人员识别录像</h2><div id="videos">加载中…</div>
        <script>
          async function refresh(){
            const response=await fetch("$prefix/api/videos");
            const videos=await response.json();
            const list=document.createElement("ul");
            for(const video of videos){
              const item=document.createElement("li");
              const link=document.createElement("a");
              link.href=video.url; link.textContent=new Date(video.modified).toLocaleString()+" · "+(video.bytes/1048576).toFixed(1)+" MB";
              const remove=document.createElement("button");
              remove.textContent="删除";
              remove.onclick=()=>deleteVideo(video.name);
              item.append(link," ",remove); list.append(item);
            }
            const target=document.getElementById("videos");
            target.replaceChildren(list);
            if(!videos.length) target.textContent="还没有检测到移动录像";
          }
          async function updateStatus(){
            try{
              const response=await fetch("$prefix/api/status");
              const state=await response.json();
              document.getElementById("status").textContent=state.camera+
                (state.continuousRecording?" · 连续录像已开启":"");
              document.getElementById("continuous").textContent=
                "连续录像："+(state.continuousRecording?"开启中（点击关闭）":"关闭（点击开启）");
            }catch(error){
              document.getElementById("status").textContent="无法读取相机状态";
            }
          }
          async function setContinuous(){
            const state=await (await fetch("$prefix/api/status")).json();
            const action=state.continuousRecording?"off":"on";
            await fetch("$prefix/api/recording/continuous/"+action,{method:"POST"});
            await updateStatus();
          }
          async function stopRecording(){
            await fetch("$prefix/api/recording/stop",{method:"POST"});
            await updateStatus();
          }
          async function deleteVideo(name){
            if(!confirm("确定删除这段录像？此操作无法撤销。")) return;
            const status=document.getElementById("operationStatus");
            status.textContent="正在删除录像…";
            try{
              const response=await fetch("$prefix/api/videos/delete/"+encodeURIComponent(name),{method:"POST"});
              if(!response.ok) throw new Error(response.status===409?"录像仍在录制中，暂不能删除":"服务器删除失败（"+response.status+"）");
              status.textContent="录像已删除";
              await refresh();
            }catch(error){
              status.textContent="删除失败："+error.message;
              alert(status.textContent);
            }
          }
          refresh(); updateStatus(); setInterval(refresh,5000); setInterval(updateStatus,2000);
        </script></html>
    """.trimIndent()

    private companion object {
        const val TAG = "LanServer"
    }
}
