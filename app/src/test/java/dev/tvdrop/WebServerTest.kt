package dev.tvdrop

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.Socket
import java.net.URI
import kotlin.random.Random

class WebServerTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var store: FileStore
    private lateinit var server: WebServer

    @Before fun setUp() {
        store = FileStore(File(temp.root, "TV Drop"))
        store.prepare()
        server = WebServer(store, "Test \"TV\"", "0042") { File("src/main/assets/$it").inputStream() }
        server.start(preferredPort = 18080)
    }

    @After fun tearDown() = server.stop()

    private fun request(method: String, path: String, pin: String? = "0042", body: ByteArray? = null): Pair<Int, ByteArray> {
        val c = URI("http://127.0.0.1:${server.port}$path").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.requestMethod = method
        pin?.let { c.setRequestProperty("X-Pin", it) }
        if (body != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        val status = c.responseCode
        return status to ((if (status < 400) c.inputStream else c.errorStream)?.readBytes() ?: ByteArray(0))
    }

    private fun waitFor(condition: () -> Boolean) {
        repeat(100) { if (condition()) return else Thread.sleep(20) }
        throw AssertionError("Timed out")
    }

    @Test fun `upload, list, download, delete`() {
        val data = Random(1).nextBytes(3_000_000)
        assertEquals(201, request("PUT", "/api/files/Beach%20caf%C3%A9%20%2B%201.mov", body = data).first)
        assertArrayEquals(data, File(store.dir, "Beach café + 1.mov").readBytes())
        val state = String(request("GET", "/api/state").second)
        assertTrue(state, """"files":[{"name":"Beach café + 1.mov","size":3000000}]""" in state)
        assertTrue(state, """"device":"Test \"TV\""""" in state)
        assertArrayEquals(data, request("GET", "/api/files/Beach%20caf%C3%A9%20%2B%201.mov?pin=0042", pin = null).second)
        assertEquals(200, request("DELETE", "/api/files/Beach%20caf%C3%A9%20%2B%201.mov").first)
        assertTrue(store.list().isEmpty())
    }

    @Test fun `same name is kept, not overwritten`() {
        repeat(3) { request("PUT", "/api/files/IMG_1.jpg", body = byteArrayOf(it.toByte())) }
        assertEquals(setOf("IMG_1.jpg", "IMG_1 (2).jpg", "IMG_1 (3).jpg"), store.list().map { it.name }.toSet())
        assertEquals(0, File(store.dir, "IMG_1.jpg").readBytes()[0].toInt())
    }

    @Test fun `empty file`() {
        assertEquals(201, request("PUT", "/api/files/empty.txt", body = ByteArray(0)).first)
        assertEquals(0L, store.list().single().length())
    }

    @Test fun `names can't leave the folder`() {
        File(temp.root, "secret").writeText("x")
        assertEquals(404, request("GET", "/api/files/..%2Fsecret").first)
        assertEquals(404, request("DELETE", "/api/files/..%2Fsecret").first)
        assertEquals(201, request("PUT", "/api/files/..%2F..%2Fsecret", body = byteArrayOf(1)).first)
        assertEquals("x", File(temp.root, "secret").readText())
        assertEquals("secret", store.list().single().name)
    }

    @Test fun `api needs the PIN and locks out guessing`() {
        assertEquals(200, request("GET", "/", pin = null).first)
        assertEquals(401, request("GET", "/api/state", pin = null).first)
        // A large rejected upload must still get its answer rather than a reset connection.
        assertEquals(401, request("PUT", "/api/files/a", pin = "1111", body = ByteArray(5_000_000)).first)
        assertTrue(store.list().isEmpty())
        repeat(7) { assertEquals(401, request("GET", "/api/state", pin = "9999").first) }
        assertEquals(429, request("GET", "/api/state").first)
    }

    @Test fun `interrupted upload leaves nothing behind`() {
        Socket("127.0.0.1", server.port).use {
            it.getOutputStream().write("PUT /api/files/a.bin HTTP/1.1\r\nX-Pin: 0042\r\nContent-Length: 1000\r\n\r\nabc".toByteArray())
            waitFor { store.transfers.firstOrNull()?.received == 3L }
            assertTrue(store.list().isEmpty())
        }
        waitFor { store.transfers.isEmpty() }
        assertEquals(0, store.dir.listFiles()!!.size)
    }

    @Test fun `stopping ends uploads and closes the port`() {
        val socket = Socket("127.0.0.1", server.port)
        socket.getOutputStream().write("PUT /api/files/a.bin HTTP/1.1\r\nX-Pin: 0042\r\nContent-Length: 1000\r\n\r\nabc".toByteArray())
        waitFor { store.transfers.isNotEmpty() }
        server.stop()
        waitFor { store.transfers.isEmpty() }
        assertFalse(runCatching { Socket("127.0.0.1", server.port).close() }.isSuccess)
    }

    @Test fun `https attempt is closed at once`() {
        Socket("127.0.0.1", server.port).use {
            it.soTimeout = 2000
            it.getOutputStream().write(byteArrayOf(0x16, 3, 1, 0, 5))
            assertEquals(-1, runCatching { it.getInputStream().read() }.getOrDefault(-1))
        }
    }

    @Test fun `awkward names`() {
        assertEquals("a_b.txt", FileStore.cleanName("a:b.txt"))
        assertEquals("file", FileStore.cleanName(".."))
        val long = FileStore.cleanName("😀".repeat(100) + ".heic")
        assertTrue(long.endsWith("😀.heic") && long.toByteArray().size <= 200)
        assertEquals("100% + é%zz", WebServer.decode("100% + %C3%A9%zz"))
    }
}
