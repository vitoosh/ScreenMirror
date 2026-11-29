package com.drumcam.app

import android.content.res.AssetManager
import android.util.Log
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Collections
import kotlin.concurrent.thread

/** Server HTTP mini: satu thread per koneksi, tanpa library. */
class WebServer(
    private val port: Int,
    private val assets: AssetManager,
    private val cam: CameraController,
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val clients: MutableSet<Socket> = Collections.synchronizedSet(HashSet())

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        serverSocket = ss
        running = true
        thread(name = "http-accept", isDaemon = true) {
            while (running) {
                val s = try {
                    ss.accept()
                } catch (e: IOException) {
                    break
                }
                clients.add(s)
                thread(name = "http-conn", isDaemon = true) { handle(s) }
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: IOException) {}
        synchronized(clients) {
            clients.forEach { try { it.close() } catch (_: IOException) {} }
            clients.clear()
        }
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 15_000
            val input = s.getInputStream()
            val requestLine = readLine(input) ?: return
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
            }
            val parts = requestLine.split(" ")
            val method = parts.getOrElse(0) { "" }
            val target = parts.getOrElse(1) { "/" }
            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> sendAsset(out, "index.html")
                method == "GET" && path == "/stream" -> stream(s, out)
                method == "GET" && path == "/api/status" -> sendJson(out, 200, cam.statusJson())
                method == "POST" && path == "/api/start" -> sendResult(out, cam.startRecording())
                method == "POST" && path == "/api/stop" -> sendResult(out, cam.stopRecording())
                method == "POST" && path == "/api/quality" -> sendResult(out, cam.setQuality(query["q"]))
                method == "POST" && path == "/api/zoom" -> sendResult(out, cam.setZoom(query["r"]?.toFloatOrNull()))
                else -> send(out, 404, "text/plain; charset=utf-8", "Not found".toByteArray())
            }
        } catch (e: Exception) {
            Log.d(TAG, "Koneksi selesai: ${e.message}")
        } finally {
            clients.remove(s)
            try { s.close() } catch (_: IOException) {}
        }
    }

    private fun stream(s: Socket, out: OutputStream) {
        s.soTimeout = 0
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.flush()
        cam.streamClients.incrementAndGet()
        try {
            var seq = -1L
            while (running && !s.isClosed) {
                val frame = cam.awaitFrame(seq, 2_000) ?: continue
                seq = frame.first
                val jpeg = frame.second
                out.write(
                    ("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n").toByteArray()
                )
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            cam.streamClients.decrementAndGet()
        }
    }

    private fun sendAsset(out: OutputStream, name: String) {
        val bytes = assets.open(name).use { it.readBytes() }
        send(out, 200, "text/html; charset=utf-8", bytes)
    }

    private fun sendResult(out: OutputStream, error: String?) {
        if (error == null) {
            sendJson(out, 200, """{"ok":true}""")
        } else {
            val msg = org.json.JSONObject().put("ok", false).put("error", error).toString()
            sendJson(out, 409, msg)
        }
    }

    private fun sendJson(out: OutputStream, code: Int, json: String) =
        send(out, code, "application/json; charset=utf-8", json.toByteArray())

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) {
            200 -> "OK"; 404 -> "Not Found"; 409 -> "Conflict"; else -> "Error"
        }
        out.write(
            ("HTTP/1.1 $code $reason\r\n" +
                "Content-Type: $type\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IOException("Header terlalu panjang")
            sb.append(c.toChar())
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        return q.split('&').mapNotNull {
            val k = it.substringBefore('=')
            if (k.isEmpty()) null
            else URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }.toMap()
    }

    companion object {
        private const val TAG = "DrumCamHttp"
    }
}
