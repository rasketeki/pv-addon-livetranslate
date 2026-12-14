package dev.livetranslate

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Downloads public model weights (GET only: no player audio, text or keys) into a shared
 * folder, with exact size + SHA-256 checks. Interrupted downloads are resumed, a stalled
 * connection is retried, and a validated file is not re-hashed on every launch.
 */
internal class ModelStore(
    private val directory: File = defaultDirectory(),
    private val settings: DownloadConfig = DownloadConfig()
) {
    internal data class Asset(val name: String, val url: String, val size: Long, val sha256: String)

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()

        /** `-Dlivetranslate.models.dir`, `LIVETRANSLATE_MODELS_DIR`, else `~/.livetranslate`. */
        fun defaultDirectory(configured: String = ""): File = File(
            configured.ifBlank { null }
                ?: System.getProperty("livetranslate.models.dir")?.ifBlank { null }
                ?: System.getenv("LIVETRANSLATE_MODELS_DIR")?.ifBlank { null }
                ?: File(System.getProperty("user.home"), ".livetranslate").path
        )
    }

    val root: File get() = directory

    /** Resolves [Asset.name] inside the store, refusing anything that would escape it. */
    fun fileFor(asset: Asset): File {
        val name = asset.name.replace('\\', '/')
        require(name.isNotBlank() && !name.startsWith("/") && !name.contains(':') &&
            name.split('/').none { it == ".." || it == "." || it.isEmpty() }) { "invalid asset name: ${asset.name}" }
        val dest = File(directory, name)
        require(dest.canonicalPath.startsWith(directory.canonicalFile.path + File.separator)) { "asset escapes model dir: ${asset.name}" }
        return dest
    }

    /** True if the file is already present and valid (cheap when it was validated before). */
    fun isReady(asset: Asset): Boolean = runCatching { valid(fileFor(asset), asset) }.getOrDefault(false)

    fun ensure(asset: Asset, sink: NoticeSink = NoticeSink.NONE): File {
        val dest = fileFor(asset)
        val label = dest.name
        synchronized(locks.computeIfAbsent(dest.canonicalPath) { Any() }) {
            dest.parentFile.mkdirs()
            // Prevents two Minecraft instances from publishing the same partial file.
            FileChannel.open(File(dest.parentFile, "${dest.name}.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use {
                    if (valid(dest, asset)) return dest
                    val part = File(dest.parentFile, "${dest.name}.part")
                    var failure: Exception? = null
                    val attempts = settings.attempts.coerceAtLeast(1)
                    for (attempt in 1..attempts) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        try {
                            val have = if (part.isFile && part.length() < asset.size) part.length() else 0L
                            if (have == 0L) Files.deleteIfExists(part.toPath())
                            check(dest.parentFile.usableSpace >= asset.size - have) { "not enough disk space for $label" }
                            sink.notice(Notice.progress("livetranslate.status.download_start", label, attempt, attempts))
                            download(asset, part, label, sink)
                            sink.notice(Notice.progress("livetranslate.status.verifying", label))
                            if (!valid(part, asset, writeMarker = false)) {
                                Files.deleteIfExists(part.toPath()) // corrupt: next attempt starts over
                                error("size or checksum mismatch for $label")
                            }
                            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            writeMarker(dest, asset)
                            return dest
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw e
                        } catch (e: Exception) {
                            failure = e
                            System.err.println("[LiveTranslate] download $label attempt $attempt/$attempts: ${e.message}")
                            if (attempt < attempts) Thread.sleep(attempt * 2000L)
                        }
                    }
                    throw IllegalStateException("cannot download $label: ${failure?.message}", failure)
                }
            }
        }
    }

    private fun markerFor(file: File) = File(file.parentFile, "${file.name}.verified")

    private fun markerText(file: File, asset: Asset) = "${asset.sha256}:${file.length()}:${file.lastModified()}"

    private fun writeMarker(file: File, asset: Asset) {
        runCatching { markerFor(file).writeText(markerText(file, asset)) }
    }

    private fun valid(file: File, asset: Asset, writeMarker: Boolean = true): Boolean {
        if (!file.isFile || file.length() != asset.size) return false
        val marker = markerFor(file)
        if (writeMarker && marker.isFile && runCatching { marker.readText() }.getOrNull() == markerText(file, asset)) return true
        val ok = sha256(file) == asset.sha256
        if (ok && writeMarker) writeMarker(file, asset)
        return ok
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Downloads into [part], resuming from its current length when the server supports ranges. */
    private fun download(asset: Asset, part: File, label: String, sink: NoticeSink) {
        val resumeFrom = if (part.isFile) part.length() else 0L
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(settings.connectTimeoutSeconds.toLong()))
            .followRedirects(HttpClient.Redirect.NORMAL).build().use { http ->
                val req = HttpRequest.newBuilder(URI.create(asset.url)).GET()
                    .header("User-Agent", "LiveTranslate/${BuildInfo.VERSION} model-download")
                    .apply { if (resumeFrom > 0) header("Range", "bytes=$resumeFrom-") }
                    .build()
                val opened = java.util.Collections.synchronizedList(mutableListOf<FileChannel>())
                val handler = HttpResponse.BodyHandler { info ->
                    when (info.statusCode()) {
                        206 -> fileSubscriber(part, append = resumeFrom > 0, opened)
                        200 -> fileSubscriber(part, append = false, opened) // server ignored the range: start over
                        else -> HttpResponse.BodySubscribers.replacing(null)
                    }
                }
                val future = http.sendAsync(req, handler)
                val stall = TimeUnit.SECONDS.toNanos(settings.stallTimeoutSeconds.toLong().coerceAtLeast(5))
                var lastSize = part.length()
                var lastProgress = System.nanoTime()
                var lastStep = -1L
                try {
                    while (true) {
                        try {
                            val response = future.get(1, TimeUnit.SECONDS)
                            check(response.statusCode() == 200 || response.statusCode() == 206) {
                                "HTTP ${response.statusCode()} for $label"
                            }
                            return
                        } catch (_: TimeoutException) {
                            val size = part.length()
                            if (size != lastSize) {
                                lastSize = size
                                lastProgress = System.nanoTime()
                            }
                            check(System.nanoTime() - lastProgress < stall) { "download stalled for $label" }
                            val percent = (size * 100 / asset.size.coerceAtLeast(1)).coerceIn(0, 100)
                            if (percent / 5 > lastStep) {
                                lastStep = percent / 5
                                sink.notice(Notice.progress("livetranslate.status.downloading", label, percent))
                            }
                        }
                    }
                } finally {
                    future.cancel(true)
                    http.shutdownNow()
                    // A cancelled exchange may never complete its subscriber; an open handle
                    // would keep the .part file locked on Windows.
                    synchronized(opened) { opened.forEach { runCatching { it.close() } } }
                }
            }
    }

    /** Writes the body straight to disk; append mode is used to resume a partial file. */
    private fun fileSubscriber(part: File, append: Boolean, opened: MutableList<FileChannel>): HttpResponse.BodySubscriber<Void?> {
        val options = if (append) arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
        else arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        val channel = FileChannel.open(part.toPath(), *options)
        opened.add(channel)
        val result = CompletableFuture<Void?>()
        return object : HttpResponse.BodySubscriber<Void?> {
            private var subscription: Flow.Subscription? = null
            override fun getBody() = result
            override fun onSubscribe(s: Flow.Subscription) {
                subscription = s
                s.request(1)
            }
            override fun onNext(item: MutableList<ByteBuffer>) {
                try {
                    for (b in item) while (b.hasRemaining()) channel.write(b)
                    subscription?.request(1)
                } catch (e: Exception) {
                    subscription?.cancel()
                    onError(e)
                }
            }
            override fun onError(t: Throwable) {
                runCatching { channel.close() }
                result.completeExceptionally(t)
            }
            override fun onComplete() {
                runCatching { channel.close() }
                result.complete(null)
            }
        }
    }
}
