package dev.livetranslate

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.zip.ZipFile

/**
 * GPU support for the embedded LLM. The llama jar bundled in the mod is CPU-only; the
 * Vulkan build of the *same* version (one self-contained library, ~24 MB, runs on any
 * NVIDIA/AMD/Intel GPU with a current driver, no SDK) is downloaded on demand from Maven
 * Central and selected with `net.ladenthin.llama.lib.path` before the native library loads.
 * If the GPU library cannot load, llama falls back to its bundled CPU library by itself.
 * On Apple Silicon the bundled library already uses Metal.
 */
internal object LlamaNatives {
    private const val LIB_PATH_PROPERTY = "net.ladenthin.llama.lib.path"

    /** Backend chosen for this JVM; the native library can only be loaded once per process. */
    @Volatile var chosen: Boolean? = null
        private set

    fun llamaVersion(): String? = runCatching {
        net.ladenthin.llama.LlamaModel::class.java
            .getResourceAsStream("/META-INF/maven/net.ladenthin/llama/pom.properties")
            ?.use { Properties().apply { load(it) }.getProperty("version") }
    }.getOrNull()

    private fun platform(): Pair<String, String>? {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val o = when {
            os.contains("win") -> "windows"
            os.contains("linux") -> "linux"
            os.contains("mac") || os.contains("darwin") -> "macos"
            else -> return null
        }
        val a = when (arch) {
            "amd64", "x86_64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            else -> return null
        }
        return o to a
    }

    /**
     * Prepares the GPU native if [gpu] is requested. Returns true when GPU offload should be
     * used. Must run before the first `LlamaModel` is created.
     */
    fun prepare(gpu: Boolean, catalog: Catalog, store: ModelStore, sink: NoticeSink): Boolean {
        chosen?.let { already ->
            if (already != gpu) sink.notice(Notice.info("livetranslate.status.restart_required"))
            return already
        }
        val result = if (!gpu) false else try {
            enableGpu(catalog, store, sink)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            System.err.println("[LiveTranslate] GPU native unavailable: ${e.message}")
            sink.notice(Notice.warning("livetranslate.status.gpu_unavailable", e.message ?: e.javaClass.simpleName))
            false
        }
        chosen = result
        return result
    }

    private fun enableGpu(catalog: Catalog, store: ModelStore, sink: NoticeSink): Boolean {
        if (System.getProperty(LIB_PATH_PROPERTY) != null) return true // user supplied their own build
        val (os, arch) = platform() ?: error("unsupported platform")
        if (os == "macos") return arch == "aarch64" // Metal is built into the bundled library
        val version = llamaVersion() ?: error("cannot determine the llama runtime version")
        val id = "llama-$version-vulkan-$os-$arch"
        val entry = catalog.natives[id] ?: error("no GPU build listed for $id")
        val jar = store.ensure(entry.file("jar"), sink)
        val dir = File(store.root, "natives/$id")
        val lib = File(dir, entry.entry.substringAfterLast('/'))
        ZipFile(jar).use { zip ->
            val ze = zip.getEntry(entry.entry) ?: error("${entry.entry} missing in ${jar.name}")
            if (!lib.isFile || lib.length() != ze.size) {
                dir.mkdirs()
                val tmp = File(dir, "${lib.name}.tmp")
                zip.getInputStream(ze).use { Files.copy(it, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                Files.move(tmp.toPath(), lib.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        System.setProperty(LIB_PATH_PROPERTY, dir.absolutePath)
        sink.notice(Notice.info("livetranslate.status.gpu_enabled", entry.label.ifBlank { "GPU" }))
        return true
    }
}
