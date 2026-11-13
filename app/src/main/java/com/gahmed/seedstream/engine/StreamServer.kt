package com.gahmed.seedstream.engine

import android.net.Uri
import android.util.Log
import com.gahmed.seedstream.util.MediaFiles
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * A tiny web server on 127.0.0.1 (reachable only from inside the phone) that hands the video
 * player the file being streamed. It understands "Range" requests, so the player can jump around.
 */
class StreamServer(@Suppress("unused") private val engine: TorrentEngine) {

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Volatile private var current: StreamController? = null
    @Volatile private var token = ""

    /** Starts serving [controller] and returns the address to give the player. */
    @Synchronized
    fun serve(controller: StreamController): String {
        val s = server ?: startServer()
        current = controller
        token = UUID.randomUUID().toString().replace("-", "")
        return "http://127.0.0.1:${s.localPort}/$token/${Uri.encode(controller.fileName)}"
    }

    @Synchronized
    fun stopServing(controller: StreamController) {
        if (current === controller) {
            current = null
            token = ""
        }
    }

    private fun startServer(): ServerSocket {
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        thread(isDaemon = true, name = "stream-accept") {
            while (!s.isClosed) {
                val socket = try {
                    s.accept()
                } catch (e: IOException) {
                    break
                }
                pool.execute { handle(socket) }
            }
        }
        return s
    }

    private fun handle(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 15_000
                s.tcpNoDelay = true
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0)?.uppercase() ?: return
                val path = parts.getOrNull(1) ?: return
                val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)

                val c = current
                val t = token
                if (c == null || t.isEmpty() || !path.startsWith("/$t/") || c.stopped) {
                    writeHead(out, "404 Not Found", listOf("Content-Length" to "0"))
                    out.flush()
                    return
                }
                if (method != "GET" && method != "HEAD") {
                    writeHead(out, "405 Method Not Allowed", listOf("Content-Length" to "0"))
                    out.flush()
                    return
                }

                val size = c.fileSize
                val common = listOf(
                    "Content-Type" to MediaFiles.mimeType(c.fileName),
                    "Accept-Ranges" to "bytes",
                    "Connection" to "close",
                )
                val start: Long
                val end: Long
                when (val range = RangeHeader.parse(headers["range"], size)) {
                    is RangeHeader.Result.Unsatisfiable -> {
                        writeHead(out, "416 Range Not Satisfiable", listOf("Content-Range" to "bytes */$size", "Content-Length" to "0"))
                        out.flush()
                        return
                    }
                    is RangeHeader.Result.Part -> {
                        start = range.start
                        end = range.end
                        writeHead(
                            out, "206 Partial Content",
                            common + listOf(
                                "Content-Range" to "bytes $start-$end/$size",
                                "Content-Length" to (end - start + 1).toString(),
                            ),
                        )
                    }
                    is RangeHeader.Result.Full -> {
                        start = 0
                        end = size - 1
                        writeHead(out, "200 OK", common + listOf("Content-Length" to size.toString()))
                    }
                }
                if (method == "HEAD" || size <= 0) {
                    out.flush()
                    return
                }
                out.flush()
                // The player stops reading while paused: writes may then wait as long as it likes.
                s.soTimeout = 0
                c.pump(start, end, out) { peerGone(s, input) }
            }
        } catch (e: IOException) {
            // The player closed the connection (it does this on every seek): nothing to do.
        } catch (e: Throwable) {
            Log.w(TAG, "Streaming failed", e)
        }
    }

    /** While we wait for a piece: has the player hung up? (A read then returns end-of-stream.) */
    private fun peerGone(s: Socket, input: InputStream): Boolean = try {
        s.soTimeout = 1
        input.read() == -1
    } catch (e: SocketTimeoutException) {
        false
    } catch (e: IOException) {
        true
    } finally {
        try {
            s.soTimeout = 0
        } catch (e: IOException) {
        }
    }

    private fun writeHead(out: OutputStream, status: String, headers: List<Pair<String, String>>) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    companion object {
        private const val TAG = "StreamServer"
    }
}
