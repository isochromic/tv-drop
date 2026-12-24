package dev.tvdrop

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A small HTTP/1.1 server for the phone page and its API.
 *
 *     GET    /                      the page (no PIN needed; it asks for one)
 *     GET    /api/state             device name, free space, transfers, files
 *     PUT    /api/files/{name}      upload; the request body is the file
 *     GET    /api/files/{name}      download
 *     DELETE /api/files/{name}      delete
 *
 * API calls carry the PIN in an X-Pin header, or in ?pin= for download links.
 */
class WebServer(
    private val store: FileStore,
    private val deviceName: String,
    private val pin: String,
    private val openAsset: (String) -> InputStream,
) {
    private val listener = ServerSocket()
    private val connections = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val workers = ThreadPoolExecutor(0, 24, 30, TimeUnit.SECONDS, SynchronousQueue())
    private val wrongPins = HashMap<String, WrongPins>()

    val port: Int get() = listener.localPort

    /** Tries the usual port first so that the address stays the same between runs. */
    fun start(preferredPort: Int = 8080) {
        listener.reuseAddress = true
        for (candidate in (preferredPort..preferredPort + 9) + 0) {
            try {
                listener.bind(InetSocketAddress(candidate))
                break
            } catch (e: IOException) {
                if (candidate == 0) throw e
            }
        }
        Thread(::acceptLoop, "tvdrop-accept").start()
    }

    fun stop() {
        listener.close()
        connections.forEach { runCatching { it.close() } }
        workers.shutdown()
    }

    private fun acceptLoop() {
        while (!listener.isClosed) {
            val socket = try {
                listener.accept()
            } catch (e: IOException) {
                if (!listener.isClosed) Thread.sleep(100)
                continue
            }
            connections += socket
            // stop() may have run between accept() and the line above.
            if (listener.isClosed) socket.close()
            try {
                workers.execute { serve(socket) }
            } catch (e: RejectedExecutionException) {
                connections -= socket
                socket.close()
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
            val request = readRequest(input) ?: return
            val bodyRead = try {
                respond(request, socket, input, output)
            } catch (e: HttpError) {
                output.send(e.status, "application/json", """{"error":${json(e.message!!)}}""".toByteArray())
                false
            }
            output.flush()
            if (!bodyRead) drain(socket, input)
        } catch (e: IOException) {
            // The phone went away, or the server was stopped.
        } finally {
            connections -= socket
            runCatching { socket.close() }
        }
    }

    /** Returns whether the request body, if any, was read to its end. */
    private fun respond(request: Request, socket: Socket, input: InputStream, output: OutputStream): Boolean {
        val path = request.path
        if (!path.startsWith("/api/")) {
            if (request.method != "GET") throw HttpError(405, "Not allowed")
            val (asset, type) = ASSETS[path] ?: throw HttpError(404, "Not found")
            output.send(200, type, openAsset(asset).use { it.readBytes() })
            return !request.hasBody
        }

        checkPin(request, socket.inetAddress.hostAddress.orEmpty())
        if (path == "/api/state" && request.method == "GET") {
            output.send(200, "application/json", state().toByteArray())
            return !request.hasBody
        }
        if (!path.startsWith(FILES)) throw HttpError(404, "Not found")
        val name = path.removePrefix(FILES)

        when (request.method) {
            "PUT" -> {
                val length = request.length ?: throw HttpError(411, "Missing file size")
                if (length > store.freeBytes - RESERVE) throw HttpError(507, "Not enough space on the TV")
                if (request.headers["expect"].equals("100-continue", ignoreCase = true)) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                    output.flush()
                }
                val body = BodyStream(input)
                val file = try {
                    store.receive(name, length, body)
                } catch (e: IOException) {
                    if (body.failed) throw e
                    throw HttpError(500, "The TV couldn't save this file")
                }
                output.send(201, "application/json", """{"name":${json(file.name)}}""".toByteArray())
                return true
            }
            "GET" -> sendFile(store.find(name) ?: throw HttpError(404, "File not found"), output)
            "DELETE" -> {
                if (!store.delete(name)) throw HttpError(404, "File not found")
                output.send(200, "application/json", "{}".toByteArray())
            }
            else -> throw HttpError(405, "Not allowed")
        }
        return !request.hasBody
    }

    private fun sendFile(file: File, output: OutputStream) {
        file.inputStream().use { source ->
            val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
            output.head(
                200, "application/octet-stream", file.length(),
                "Content-Disposition: attachment; filename*=UTF-8''$encoded",
            )
            source.copyTo(output, 128 * 1024)
        }
    }

    private fun state(): String {
        val transfers = store.transfers.joinToString(",") {
            """{"name":${json(it.name)},"received":${it.received},"total":${it.total}}"""
        }
        val files = store.list().joinToString(",") { """{"name":${json(it.name)},"size":${it.length()}}""" }
        return """{"device":${json(deviceName)},"free":${maxOf(0, store.freeBytes - RESERVE)},""" +
            """"transfers":[$transfers],"files":[$files]}"""
    }

    // --- PIN ---

    private class WrongPins(var count: Int, var last: Long)

    private fun checkPin(request: Request, client: String) = synchronized(wrongPins) {
        val now = System.nanoTime()
        wrongPins.values.removeAll { now - it.last > LOCKOUT_NANOS }
        val wrong = wrongPins[client]
        if (wrong != null && wrong.count >= MAX_WRONG_PINS) {
            throw HttpError(429, "Too many wrong PINs. Wait a minute and try again.")
        }
        val given = request.headers["x-pin"] ?: request.query["pin"]
        if (given != null && MessageDigest.isEqual(given.toByteArray(), pin.toByteArray())) {
            wrongPins.remove(client)
            return@synchronized
        }
        if (given != null) wrongPins[client] = WrongPins((wrong?.count ?: 0) + 1, now)
        throw HttpError(401, "Wrong PIN")
    }

    // --- HTTP ---

    private class HttpError(val status: Int, message: String) : Exception(message)

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
    ) {
        val length: Long? = headers["content-length"]?.toLongOrNull()?.takeIf { it >= 0 }
        val hasBody = (length ?: 0) > 0 || "transfer-encoding" in headers
    }

    /** Remembers whether a failure came from the network rather than from the TV's storage. */
    private class BodyStream(private val source: InputStream) : InputStream() {
        var failed = false
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int = try {
            source.read(b, off, len).also { if (it < 0) failed = true }
        } catch (e: IOException) {
            failed = true
            throw e
        }
    }

    /** Returns null for anything that isn't HTTP, such as a browser trying HTTPS first. */
    private fun readRequest(input: InputStream): Request? {
        input.mark(1)
        val first = input.read()
        if (first < 'A'.code || first > 'Z'.code) return null
        input.reset()

        val requestLine = readLine(input)?.split(' ') ?: return null
        if (requestLine.size != 3) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            if (headers.size > 100) return null
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        val target = requestLine[1]
        val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
            .associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=', "")) }
        return Request(requestLine[0], decode(target.substringBefore('?')), query, headers)
    }

    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0 || line.size() > 8192) return null
            if (b == '\n'.code) return line.toString("UTF-8").removeSuffix("\r")
            line.write(b)
        }
    }

    /**
     * Closing with unread data resets the connection, and the phone would then never see
     * the error. Finish our side and give the phone a moment to stop sending.
     */
    private fun drain(socket: Socket, input: InputStream) {
        socket.shutdownOutput()
        socket.soTimeout = 1000
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val buffer = ByteArray(64 * 1024)
        while (System.nanoTime() < until && input.read(buffer) >= 0) Unit
    }

    private fun OutputStream.send(status: Int, type: String, body: ByteArray) {
        head(status, type, body.size.toLong())
        write(body)
    }

    private fun OutputStream.head(status: Int, type: String, length: Long, vararg extra: String) {
        val lines = listOf(
            "HTTP/1.1 $status ${REASONS[status]}",
            "Content-Type: $type",
            "Content-Length: $length",
            "Cache-Control: no-store",
            "X-Content-Type-Options: nosniff",
            "Referrer-Policy: no-referrer",
            "Connection: close",
        ) + extra
        write(lines.joinToString("\r\n", postfix = "\r\n\r\n").toByteArray())
    }

    companion object {
        private const val FILES = "/api/files/"
        private const val MAX_WRONG_PINS = 8
        private val LOCKOUT_NANOS = TimeUnit.MINUTES.toNanos(1)

        /** Never fill the TV's storage completely; Android misbehaves when it's full. */
        private const val RESERVE = 200L * 1024 * 1024

        private val ASSETS = mapOf(
            "/" to ("index.html" to "text/html; charset=utf-8"),
            "/icon.png" to ("icon.png" to "image/png"),
        )
        private val REASONS = mapOf(
            200 to "OK", 201 to "Created", 401 to "Unauthorized", 404 to "Not Found",
            405 to "Method Not Allowed", 411 to "Length Required", 429 to "Too Many Requests",
            500 to "Internal Server Error", 507 to "Insufficient Storage",
        )

        /** Percent-decoding that, unlike URLDecoder, keeps "+" and tolerates a stray "%". */
        internal fun decode(text: String): String {
            val out = ByteArrayOutputStream()
            val bytes = text.toByteArray()
            var i = 0
            while (i < bytes.size) {
                val hex = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) {
                    String(bytes, i + 1, 2).takeIf { h -> h.all { it in "0123456789abcdefABCDEF" } }
                } else null
                if (hex != null) {
                    out.write(hex.toInt(16))
                    i += 3
                } else {
                    out.write(bytes[i++].toInt())
                }
            }
            return out.toString("UTF-8")
        }

        internal fun json(text: String): String = buildString {
            append('"')
            for (c in text) when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
            append('"')
        }
    }
}
