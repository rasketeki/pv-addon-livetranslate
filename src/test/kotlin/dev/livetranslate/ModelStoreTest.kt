package dev.livetranslate

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class ModelStoreTest {
    private val bytes = "fake-model-weights-0123456789".toByteArray()
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun tempDir() = Files.createTempDirectory("model-store-test").toFile()

    @Test
    fun `validated model is reused without network and without re-hashing`() {
        val dir = tempDir()
        try {
            dir.resolve("model.gguf").writeBytes(bytes)
            val asset = ModelStore.Asset("model.gguf", "https://example.invalid", bytes.size.toLong(), hash(bytes))
            assertContentEquals(bytes, ModelStore(dir).ensure(asset).readBytes())
            assertTrue(dir.resolve("model.gguf.verified").isFile, "verification is remembered")
            assertTrue(ModelStore(dir).isReady(asset))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `automatic download is validated and partial never becomes final`() {
        val dir = tempDir()
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/model") { exchange ->
                requests.incrementAndGet()
                assertEquals("GET", exchange.requestMethod)
                assertEquals(0, exchange.requestBody.readAllBytes().size)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val fast = DownloadConfig().apply { attempts = 2 }
            val good = ModelStore.Asset("model.gguf", "http://127.0.0.1:${server.address.port}/model", bytes.size.toLong(), hash(bytes))
            val store = ModelStore(dir, fast)
            assertContentEquals(bytes, store.ensure(good).readBytes())
            store.ensure(good)
            assertEquals(1, requests.get())
            assertFalse(dir.resolve("model.gguf.part").exists())
            val bad = good.copy(name = "bad.gguf", sha256 = "0".repeat(64))
            assertFailsWith<IllegalStateException> { store.ensure(bad) }
            assertFalse(dir.resolve("bad.gguf").exists())
            assertFalse(dir.resolve("bad.gguf.part").exists())
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test
    fun `interrupted download resumes with a range request`() {
        val dir = tempDir()
        val ranges = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/model") { exchange ->
                val range = exchange.requestHeaders.getFirst("Range")
                synchronized(ranges) { ranges.add(range) }
                val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
                val body = bytes.copyOfRange(from, bytes.size)
                exchange.responseHeaders.add("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                exchange.sendResponseHeaders(if (range != null) 206 else 200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            // A previous session left the first 10 bytes behind.
            dir.resolve("model.gguf.part").writeBytes(bytes.copyOfRange(0, 10))
            val asset = ModelStore.Asset("model.gguf", "http://127.0.0.1:${server.address.port}/model", bytes.size.toLong(), hash(bytes))
            assertContentEquals(bytes, ModelStore(dir).ensure(asset).readBytes())
            assertEquals(listOf<String?>("bytes=10-"), ranges)
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test
    fun `server ignoring the range restarts the file instead of corrupting it`() {
        val dir = tempDir()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/model") { exchange ->
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            dir.resolve("model.gguf.part").writeBytes("garbage".toByteArray())
            val asset = ModelStore.Asset("model.gguf", "http://127.0.0.1:${server.address.port}/model", bytes.size.toLong(), hash(bytes))
            assertContentEquals(bytes, ModelStore(dir).ensure(asset).readBytes())
        } finally { server.stop(0); dir.deleteRecursively() }
    }

    @Test
    fun `assets may live in sub folders but cannot escape the model directory`() {
        val dir = tempDir()
        try {
            val store = ModelStore(dir)
            assertEquals(dir.resolve("gigaam/model.onnx").canonicalFile, store.fileFor(ModelStore.Asset("gigaam/model.onnx", "", 1, "")).canonicalFile)
            for (name in listOf("../escape", "a/../../escape", "/abs", "C:/abs", "", "a//b")) {
                assertFailsWith<IllegalArgumentException>(name) { store.ensure(ModelStore.Asset(name, "https://example.invalid", 1, "")) }
            }
        } finally { dir.deleteRecursively() }
    }
}
