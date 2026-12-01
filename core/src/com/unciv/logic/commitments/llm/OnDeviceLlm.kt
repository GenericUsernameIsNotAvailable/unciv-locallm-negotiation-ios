package com.unciv.logic.commitments.llm

import com.unciv.logic.commitments.roboHash
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale
import java.util.zip.ZipInputStream

/** Receives UTF-8 token chunks as they are decoded on-device. */
fun interface LlmTokenSink {
    fun onToken(chunk: String)
}

object LlmStreamContext {
    private val localSink = ThreadLocal<LlmTokenSink?>()

    fun currentSink(): LlmTokenSink? = localSink.get()

    fun <T> withSink(sink: LlmTokenSink?, block: () -> T): T {
        val prev = localSink.get()
        localSink.set(sink)
        return try {
            block()
        } finally {
            if (prev == null) localSink.remove() else localSink.set(prev)
        }
    }
}

data class MobileModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val approxSizeMb: Int,
    val recommendedRamGb: Int,
    val downloadUrl: String,
    val ollamaTag: String,
    val speedLabel: String = "~1-2s",
    val bestFor: String = "Balanced on-device diplomacy chat",
    val caveat: String = "",
    val isLegacy: Boolean = false,
    val isCustom: Boolean = false
) {
    override fun hashCode(): Int = roboHash(
        id, displayName, fileName, approxSizeMb, recommendedRamGb, downloadUrl,
        ollamaTag, speedLabel, bestFor, caveat, isLegacy, isCustom
    )

    fun formattedSize(): String =
        if (approxSizeMb >= 1024) String.format(Locale.ROOT, "%.1f GB", approxSizeMb / 1024.0)
        else "$approxSizeMb MB"

    companion object {
        const val RECOMMENDED_DEFAULT_TAG = "lfm2.5:1.2b"
        const val FASTEST_FALLBACK_ID = "lfm2.5-1.2b-q4"

        val CATALOG: List<MobileModelSpec> = listOf(
            MobileModelSpec(
                id = FASTEST_FALLBACK_ID,
                displayName = "LiquidAI LFM2.5 1.2B Instruct (Q4_K_M)",
                fileName = "LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
                approxSizeMb = 730,
                recommendedRamGb = 4,
                downloadUrl = "https://huggingface.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF/resolve/main/LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
                ollamaTag = RECOMMENDED_DEFAULT_TAG,
                speedLabel = "~1s",
                bestFor = "Instant replies, minimal storage, and smooth play on 4-6 GB devices",
                caveat = "Compact 1.2B voice; upgrade to Llama 3.2 3B for richer prose."
            ),
            MobileModelSpec(
                id = "llama3.2-3b-q4",
                displayName = "Llama 3.2 3B Instruct (Q4_K_M)",
                fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                approxSizeMb = 2020,
                recommendedRamGb = 6,
                downloadUrl = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                ollamaTag = "llama3.2:3b",
                speedLabel = "~2-3s",
                bestFor = "Best balanced upgrade: natural conversation and strong leader personality",
                caveat = "Needs ~2.0 GB storage and 6 GB+ RAM."
            ),
            MobileModelSpec(
                id = "qwen3.5-2b-q4",
                displayName = "Qwen 3.5 2B (Q4_K_M)",
                fileName = "Qwen3.5-2B-Q4_K_M.gguf",
                approxSizeMb = 1310,
                recommendedRamGb = 6,
                downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf",
                ollamaTag = "qwen3.5:2b",
                speedLabel = "~1-2s",
                bestFor = "Compact upgrade: sharper than 1.2B while smaller than 3B",
                caveat = "Hybrid architecture (no KV prefix reuse; non-thinking enforced)."
            ),
            MobileModelSpec(
                id = "gemma3-4b-q4",
                displayName = "Gemma 3 4B Instruct (Q4_K_M)",
                fileName = "gemma-3-4b-it-Q4_K_M.gguf",
                approxSizeMb = 2490,
                recommendedRamGb = 8,
                downloadUrl = "https://huggingface.co/unsloth/gemma-3-4b-it-GGUF/resolve/main/gemma-3-4b-it-Q4_K_M.gguf",
                ollamaTag = "gemma3:4b",
                speedLabel = "~3-4s",
                bestFor = "Richest historical prose and roleplay on 8 GB+ devices",
                caveat = "Heavier RAM footprint; falls back to LFM2.5 if iOS memory is tight."
            ),
            MobileModelSpec(
                id = "gemma4-e2b-q4",
                displayName = "Gemma 4 E2B Instruct (Q4_K_M — Legacy)",
                fileName = "gemma-4-e2b-it-Q4_K_M.gguf",
                approxSizeMb = 1520,
                recommendedRamGb = 8,
                downloadUrl = "https://huggingface.co/bartowski/google_gemma-4-E2B-it-GGUF/resolve/main/google_gemma-4-E2B-it-Q4_K_M.gguf",
                ollamaTag = "gemma4:e2b",
                speedLabel = "~3-6s",
                bestFor = "Legacy compatibility only",
                caveat = "Not recommended: slower thinking architecture (suppressed for chat).",
                isLegacy = true
            )
        )

        fun primaryCatalog(): List<MobileModelSpec> = CATALOG.filter { !it.isLegacy }
        fun legacyCatalog(): List<MobileModelSpec> = CATALOG.filter { it.isLegacy }
        fun fastestFallback(): MobileModelSpec = CATALOG.first { it.id == FASTEST_FALLBACK_ID }

        fun byIdOrDefault(id: String, customModels: List<MobileModelSpec> = emptyList()): MobileModelSpec =
            (CATALOG + customModels).firstOrNull {
                it.id.equals(id, ignoreCase = true) ||
                    it.ollamaTag.equals(id, ignoreCase = true) ||
                    it.fileName.equals(id, ignoreCase = true)
            } ?: fastestFallback()
    }
}

interface NativeLlmBridge {
    val runtimeName: String
    val isLoaded: Boolean
    fun loadModel(modelPath: String, contextSize: Int = 2048, gpuLayers: Int = -1)
    fun unloadModel()
    fun generate(request: LlmRequest): LlmResponse
    fun getChatTemplate(): String = ""
    fun runtimeSummary(): String = ""
    fun prePrefill(systemPrompt: String) {}
}

class OnDeviceModelManager(private val modelsDirProvider: () -> File) {
    fun modelsDir(): File = modelsDirProvider().apply { if (!exists()) mkdirs() }
    fun binDir(): File = File(modelsDir(), "bin").apply { if (!exists()) mkdirs() }
    fun modelFile(spec: MobileModelSpec): File = File(modelsDir(), spec.fileName)

    fun isValidGgufFile(file: File): Boolean {
        if (!file.isFile || file.length() <= MIN_VALID_MODEL_BYTES) return false
        return hasGgufMagicHeader(file)
    }

    fun isDownloaded(spec: MobileModelSpec): Boolean {
        val file = modelFile(spec)
        return file.isFile && file.length() > MIN_VALID_MODEL_BYTES
    }

    fun customModels(): List<MobileModelSpec> {
        val dir = modelsDir()
        val knownNames = MobileModelSpec.CATALOG.map { it.fileName.lowercase(Locale.ROOT) }.toSet()
        val files = dir.listFiles() ?: return emptyList()
        return files
            .filter { f ->
                f.isFile &&
                    f.name.endsWith(".gguf", ignoreCase = true) &&
                    f.name.lowercase(Locale.ROOT) !in knownNames &&
                    isValidGgufFile(f)
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .map { f ->
                val sizeMb = ((f.length() / (1024L * 1024L)).toInt()).coerceAtLeast(1)
                val base = f.name.removeSuffix(".gguf").removeSuffix(".GGUF")
                val id = "custom:${f.name}"
                MobileModelSpec(
                    id = id,
                    displayName = "$base (Custom GGUF)",
                    fileName = f.name,
                    approxSizeMb = sizeMb,
                    recommendedRamGb = ((sizeMb / 500) + 2).coerceIn(4, 16),
                    downloadUrl = "",
                    ollamaTag = id,
                    speedLabel = "Custom",
                    bestFor = "User-supplied GGUF model (auto-detected chat template)",
                    caveat = "Performance and RAM usage depend on your chosen quantisation.",
                    isLegacy = false,
                    isCustom = true
                )
            }
    }

    fun allModels(): List<MobileModelSpec> = MobileModelSpec.CATALOG + customModels()
    fun downloadedModels(): List<MobileModelSpec> = allModels().filter { isDownloaded(it) }
    fun hasAnyDownloadedModel(): Boolean = downloadedModels().isNotEmpty()
    fun deleteModel(spec: MobileModelSpec): Boolean = modelFile(spec).takeIf { it.exists() }?.delete() ?: false

    fun findLlamaServerBinary(): File? {
        val isWin = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")
        val exeName = if (isWin) "llama-server.exe" else "llama-server"
        val candidates = listOf(File(binDir(), exeName), File(modelsDir(), exeName))
        for (c in candidates) {
            if (c.isFile && c.length() > 10_000L) return c
        }
        return BackgroundLlmRunner.findExecutableOnPath(exeName)
    }

    fun download(spec: MobileModelSpec, onProgress: (downloadedMb: Int, totalMb: Int) -> Unit = { _, _ -> }): File {
        try {
            if (findLlamaServerBinary() == null) {
                downloadStandaloneLlamaServerIfDesktop()
            }
        } catch (_: Exception) {
        }
        return downloadGgufToFile(spec.downloadUrl, spec.fileName, spec.approxSizeMb, onProgress)
    }

    fun downloadCustomUrl(
        url: String,
        onProgress: (downloadedMb: Int, totalMb: Int) -> Unit = { _, _ -> }
    ): MobileModelSpec {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            throw LlmException("Custom model URL must start with https://")
        }
        val rawPath = try {
            URI(trimmed).path.orEmpty()
        } catch (e: Exception) {
            throw LlmException("Invalid custom model URL", e)
        }
        val rawName = rawPath.substringAfterLast('/').ifBlank { "custom-model.gguf" }
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val fileName = if (rawName.endsWith(".gguf", ignoreCase = true)) rawName else "$rawName.gguf"
        val downloaded = downloadGgufToFile(trimmed, fileName, approxSizeMb = 0, onProgress = onProgress)
        return customModels().firstOrNull { it.fileName.equals(downloaded.name, ignoreCase = true) }
            ?: MobileModelSpec.CATALOG.firstOrNull { it.fileName.equals(downloaded.name, ignoreCase = true) }
            ?: throw LlmException("Downloaded file is not a valid GGUF model.")
    }

    private fun downloadGgufToFile(
        url: String,
        fileName: String,
        approxSizeMb: Int,
        onProgress: (downloadedMb: Int, totalMb: Int) -> Unit
    ): File {
        val dir = modelsDir().apply { mkdirs() }
        val target = File(dir, fileName)
        val part = File(dir, "$fileName.part")
        part.parentFile?.mkdirs()
        var connection: HttpURLConnection? = null
        try {
            val conn = openWithRedirects(url)
            connection = conn
            val status = conn.responseCode
            if (status !in 200..299) {
                throw LlmException("Model download failed with HTTP $status")
            }
            val totalBytes = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
            val totalMb = if (totalBytes > 0) (totalBytes / (1024 * 1024)).toInt() else approxSizeMb
            var downloadedBytes = 0L
            var lastReportedMb = -1

            conn.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        val currentMb = (downloadedBytes / (1024 * 1024)).toInt()
                        if (currentMb != lastReportedMb) {
                            lastReportedMb = currentMb
                            onProgress(currentMb, totalMb)
                        }
                    }
                }
            }
            if (!hasGgufMagicHeader(part)) {
                part.delete()
                throw LlmException("Downloaded file is not a valid GGUF model (missing GGUF header).")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                throw LlmException("Could not move downloaded model into ${target.absolutePath}")
            }
            return target
        } catch (e: IOException) {
            part.delete()
            throw LlmException("Model download interrupted: ${e.message}", e)
        } finally {
            connection?.disconnect()
        }
    }

    private fun openWithRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(8) {
            val conn = try {
                URI(currentUrl).toURL().openConnection() as HttpURLConnection
            } catch (e: Exception) {
                throw LlmException("Invalid model download URL '$currentUrl'", e)
            }
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "Unciv-LLM/1.3.6")
            val status = try {
                conn.responseCode
            } catch (e: Throwable) {
                conn.disconnect()
                throw e
            }
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw LlmException("Model download redirect (HTTP $status) had no Location header")
                }
                currentUrl = if (location.startsWith("http://") || location.startsWith("https://")) {
                    location
                } else {
                    URI(currentUrl).resolve(location).toString()
                }
            } else {
                return conn
            }
        }
        throw LlmException("Too many redirects while downloading '$initialUrl'")
    }

    private fun downloadStandaloneLlamaServerIfDesktop() {
        if (JniLlamaCppBridge.isNativeLibraryAvailable) return
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        val zipUrl = when {
            os.contains("win") ->
                "https://github.com/ggml-org/llama.cpp/releases/download/b5092/llama-b5092-bin-win-avx2-x64.zip"
            os.contains("mac") && (arch.contains("aarch64") || arch.contains("arm")) ->
                "https://github.com/ggml-org/llama.cpp/releases/download/b5092/llama-b5092-bin-macos-arm64.zip"
            os.contains("mac") ->
                "https://github.com/ggml-org/llama.cpp/releases/download/b5092/llama-b5092-bin-macos-x64.zip"
            os.contains("linux") ->
                "https://github.com/ggml-org/llama.cpp/releases/download/b5092/llama-b5092-bin-ubuntu-x64.zip"
            else -> return
        }
        val conn = openWithRedirects(zipUrl)
        try {
            if (conn.responseCode !in 200..299) return
            val targetDir = binDir()
            ZipInputStream(conn.inputStream).use { zis ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val simpleName = File(entry.name).name
                        if (simpleName.startsWith("llama-server") ||
                            simpleName.endsWith(".dll") ||
                            simpleName.endsWith(".dylib") ||
                            simpleName.contains(".so")
                        ) {
                            val outFile = File(targetDir, simpleName)
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val r = zis.read(buf)
                                    if (r < 0) break
                                    fos.write(buf, 0, r)
                                }
                            }
                            outFile.setExecutable(true)
                        }
                    }
                    zis.closeEntry()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val MIN_VALID_MODEL_BYTES = 1024L * 1024L

        fun hasGgufMagicHeader(file: File): Boolean {
            if (!file.isFile || file.length() < 4L) return false
            return try {
                FileInputStream(file).use { fis ->
                    val magic = ByteArray(4)
                    fis.read(magic) == 4 &&
                        magic[0] == 'G'.code.toByte() &&
                        magic[1] == 'G'.code.toByte() &&
                        magic[2] == 'U'.code.toByte() &&
                        magic[3] == 'F'.code.toByte()
                }
            } catch (_: IOException) {
                false
            }
        }
    }
}

/**
 * Automatically starts, monitors, and stops a local neural language model process in the background when
 * needed by Diplomacy chat, so the player never has to manually start or manage an external server.
 *
 * Supports:
 * 1. Standalone `llama-server` running a downloaded `.gguf` file inside `llm-models/` (port `11435`).
 * 2. Auto-spawned hidden background `ollama serve` process when Ollama is installed on the machine (port `11434`).
 * 3. Automatic model weight unloading (`keep_alive: 0`) and process termination when `DiplomacyScreen` closes.
 */
object BackgroundLlmRunner {
    const val STANDALONE_GGUF_URL = "http://127.0.0.1:11435/v1"

    private val lock = Any()

    @Volatile
    private var managedProcess: Process? = null

    @Volatile
    private var activeManagedUrl: String? = null

    @Volatile
    private var activeManagedLabel: String? = null

    @Volatile
    private var lastVerifiedAliveMs: Long = 0L

    /** Pluggable hooks for deterministic unit testing without spawning real OS processes in test suites. */
    @Volatile
    var testEndpointProbe: ((String) -> Boolean)? = null

    @Volatile
    var testProcessSpawner: ((List<String>, String) -> Boolean)? = null

    init {
        try {
            Runtime.getRuntime().addShutdownHook(Thread {
                stopManagedProcessSync()
            })
        } catch (_: Throwable) {
        }
    }

    val isManagingBackgroundProcess: Boolean
        get() = isProcessRunning(managedProcess) || (testProcessSpawner != null && activeManagedUrl != null)

    val managedStatusLabel: String?
        get() = activeManagedLabel

    /**
     * Ensures a local neural language model is running in the background and returns the active OpenAI-compatible
     * base URL (`http://127.0.0.1:11435/v1` for standalone `.gguf` or [configuredBaseUrl] for Ollama).
     */
    fun ensureRunning(
        configuredBaseUrl: String,
        spec: MobileModelSpec,
        modelManager: OnDeviceModelManager
    ): String = synchronized(lock) {
        val now = System.currentTimeMillis()
        val currentManagedUrl = activeManagedUrl
        if (currentManagedUrl != null && isManagingBackgroundProcess) {
            if (now - lastVerifiedAliveMs < 5_000L || isEndpointAlive(currentManagedUrl)) {
                lastVerifiedAliveMs = System.currentTimeMillis()
                return currentManagedUrl
            }
        }

        // 1. Prefer standalone self-contained GGUF + llama-server in llm-models/ if both are downloaded
        val llamaBin = modelManager.findLlamaServerBinary()
        if (llamaBin != null && modelManager.isDownloaded(spec)) {
            if (isEndpointAlive(STANDALONE_GGUF_URL)) {
                activeManagedUrl = STANDALONE_GGUF_URL
                activeManagedLabel = "Local GGUF (${spec.fileName} — running in background)"
                lastVerifiedAliveMs = System.currentTimeMillis()
                return STANDALONE_GGUF_URL
            }
            val modelFile = modelManager.modelFile(spec)
            val cmd = listOf(
                llamaBin.absolutePath,
                "-m", modelFile.absolutePath,
                "--host", "127.0.0.1",
                "--port", "11435",
                "-c", "4096",
                "-ngl", "99"
            )
            if (spawnAndAwait(cmd, llamaBin.parentFile, STANDALONE_GGUF_URL, maxWaitMs = 25_000L)) {
                activeManagedUrl = STANDALONE_GGUF_URL
                activeManagedLabel = "Local GGUF (${spec.fileName} — auto-started in background)"
                lastVerifiedAliveMs = System.currentTimeMillis()
                return STANDALONE_GGUF_URL
            }
        }

        // 2. Check if the configured local endpoint (e.g. localhost:11434) is already awake
        if (isEndpointAlive(configuredBaseUrl)) {
            lastVerifiedAliveMs = System.currentTimeMillis()
            if (activeManagedLabel == null) {
                activeManagedLabel = "Local Model (${spec.ollamaTag} — active)"
            }
            return configuredBaseUrl
        }

        // 3. Auto-spawn local `ollama serve` in the background if Ollama is installed on the machine
        val ollamaBin = findOllamaExecutable()
        if (ollamaBin != null) {
            val cmd = listOf(ollamaBin.absolutePath, "serve")
            if (spawnAndAwait(cmd, ollamaBin.parentFile, configuredBaseUrl, maxWaitMs = 20_000L)) {
                activeManagedUrl = configuredBaseUrl
                activeManagedLabel = "Local Model (${spec.ollamaTag} — auto-started in background)"
                lastVerifiedAliveMs = System.currentTimeMillis()
                return configuredBaseUrl
            }
        } else if (testProcessSpawner != null) {
            val cmd = listOf("ollama", "serve")
            if (spawnAndAwait(cmd, null, configuredBaseUrl, maxWaitMs = 2_000L)) {
                activeManagedUrl = configuredBaseUrl
                activeManagedLabel = "Local Model (${spec.ollamaTag} — auto-started in background)"
                lastVerifiedAliveMs = System.currentTimeMillis()
                return configuredBaseUrl
            }
        }

        return configuredBaseUrl
    }

    /** Returns true if a local model endpoint is currently responding. */
    fun isEndpointAlive(baseUrl: String): Boolean {
        testEndpointProbe?.let { return it(baseUrl) }
        val trimmed = baseUrl.trimEnd('/')
        val probeUrls = listOf("$trimmed/models", "${trimmed.removeSuffix("/v1")}/health")
        for (url in probeUrls) {
            var conn: HttpURLConnection? = null
            try {
                conn = URI(url).toURL().openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 450
                conn.readTimeout = 800
                val code = conn.responseCode
                if (code in 200..299) return true
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return false
    }

    private fun spawnAndAwait(
        command: List<String>,
        workingDir: File?,
        targetBaseUrl: String,
        maxWaitMs: Long
    ): Boolean {
        testProcessSpawner?.let { spawner ->
            return spawner(command, targetBaseUrl)
        }
        return try {
            stopManagedProcessSync()
            val pb = ProcessBuilder(command)
            if (workingDir != null && workingDir.isDirectory) {
                pb.directory(workingDir)
            }
            pb.redirectErrorStream(true)
            val proc = pb.start()
            managedProcess = proc
            // Drain stdout/stderr on a daemon thread so OS pipe buffers never block the background LLM
            Thread {
                try {
                    val buf = ByteArray(4096)
                    proc.inputStream.use { input ->
                        while (input.read(buf) >= 0) {
                            // discard output
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                name = "Unciv-Background-LLM-Drain"
                isDaemon = true
                start()
            }

            val deadline = System.currentTimeMillis() + maxWaitMs
            while (System.currentTimeMillis() < deadline) {
                if (isEndpointAlive(targetBaseUrl)) return true
                if (!isProcessRunning(proc)) {
                    // Process exited early (or handed off to an existing instance); check one final time
                    return isEndpointAlive(targetBaseUrl)
                }
                Thread.sleep(250L)
            }
            isEndpointAlive(targetBaseUrl)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Unloads the active model weights from RAM/VRAM and terminates any background server process
     * that Unciv itself spawned when the player closes `DiplomacyScreen`.
     */
    fun stopManagedModelAsync(configuredBaseUrl: String, modelName: String) {
        if (testProcessSpawner != null) {
            stopManagedProcessSync()
            return
        }
        Thread {
            synchronized(lock) {
                unloadOllamaModelWeights(configuredBaseUrl, modelName)
                stopManagedProcessSync()
            }
        }.apply {
            name = "Unciv-Background-LLM-Shutdown"
            isDaemon = true
            start()
        }
    }

    fun stopManagedProcessSync() = synchronized(lock) {
        val proc = managedProcess
        managedProcess = null
        activeManagedUrl = null
        activeManagedLabel = null
        lastVerifiedAliveMs = 0L
        if (proc != null) {
            try {
                proc.destroy()
                for (i in 0 until 8) {
                    if (!isProcessRunning(proc)) break
                    Thread.sleep(100L)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun unloadOllamaModelWeights(baseUrl: String, modelName: String) {
        val rootUrl = baseUrl.trimEnd('/').removeSuffix("/v1")
        var conn: HttpURLConnection? = null
        try {
            conn = URI("$rootUrl/api/generate").toURL().openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 800
            conn.readTimeout = 1500
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val payload = """{"model":${MiniJson.quote(modelName)},"keep_alive":0}"""
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (_: Throwable) {
        } finally {
            conn?.disconnect()
        }
    }

    fun findOllamaExecutable(): File? {
        val isWin = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")
        val exeName = if (isWin) "ollama.exe" else "ollama"
        val explicitPaths = ArrayList<File>()
        if (isWin) {
            System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let {
                explicitPaths += File(it, "Programs\\Ollama\\ollama.exe")
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
                explicitPaths += File(it, "AppData\\Local\\Programs\\Ollama\\ollama.exe")
            }
            System.getenv("ProgramFiles")?.takeIf { it.isNotBlank() }?.let {
                explicitPaths += File(it, "Ollama\\ollama.exe")
            }
        } else {
            explicitPaths += File("/opt/homebrew/bin/ollama")
            explicitPaths += File("/usr/local/bin/ollama")
            explicitPaths += File("/usr/bin/ollama")
        }
        for (f in explicitPaths) {
            if (f.isFile) return f
        }
        return findExecutableOnPath(exeName)
    }

    fun findExecutableOnPath(exeName: String): File? {
        val pathEnv = System.getenv("PATH") ?: return null
        for (dirStr in pathEnv.split(File.pathSeparatorChar)) {
            if (dirStr.isBlank()) continue
            val candidate = File(dirStr.trim(), exeName)
            if (candidate.isFile) return candidate
        }
        return null
    }

    private fun isProcessRunning(process: Process?): Boolean {
        if (process == null) return false
        return try {
            process.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }
}

class OnDeviceLlmBackend(
    private val bridgeProvider: () -> NativeLlmBridge?,
    private val modelManager: OnDeviceModelManager,
    private val selectedSpec: () -> MobileModelSpec
) : LlmBackend {
    private val lock = Any()
    private var loadedPath: String? = null
    @Volatile
    var activeLoadedSpec: MobileModelSpec? = null
        private set

    fun resolveActiveSpec(): MobileModelSpec? {
        val preferred = selectedSpec()
        if (modelManager.isDownloaded(preferred)) return preferred
        val fallback = MobileModelSpec.fastestFallback()
        if (modelManager.isDownloaded(fallback)) return fallback
        return modelManager.downloadedModels().minByOrNull { it.approxSizeMb }
    }

    override val isAvailable: Boolean
        get() = bridgeProvider() != null && resolveActiveSpec() != null

    private fun loadWithFallback(bridge: NativeLlmBridge, preferred: MobileModelSpec): MobileModelSpec {
        val preferredPath = modelManager.modelFile(preferred).absolutePath
        if (bridge.isLoaded && loadedPath == preferredPath) {
            activeLoadedSpec = preferred
            return preferred
        }
        try {
            if (bridge.isLoaded) bridge.unloadModel()
            bridge.loadModel(preferredPath)
            loadedPath = preferredPath
            activeLoadedSpec = preferred
            return preferred
        } catch (e: Throwable) {
            val fallback = MobileModelSpec.fastestFallback()
            if (fallback.id != preferred.id && modelManager.isDownloaded(fallback)) {
                val fallbackPath = modelManager.modelFile(fallback).absolutePath
                try {
                    if (bridge.isLoaded) bridge.unloadModel()
                    bridge.loadModel(fallbackPath)
                    loadedPath = fallbackPath
                    activeLoadedSpec = fallback
                    return fallback
                } catch (_: Throwable) {
                }
            }
            loadedPath = null
            activeLoadedSpec = null
            throw if (e is LlmException) e else LlmException("Failed to load model '${preferred.displayName}': ${e.message}", e)
        }
    }

    fun warmUp() = synchronized(lock) {
        val bridge = bridgeProvider() ?: return@synchronized
        val spec = resolveActiveSpec() ?: return@synchronized
        loadWithFallback(bridge, spec)
    }

    fun prePrefill(systemPrompt: String) = synchronized(lock) {
        val bridge = bridgeProvider() ?: return@synchronized
        val spec = resolveActiveSpec() ?: return@synchronized
        loadWithFallback(bridge, spec)
        bridge.prePrefill(systemPrompt)
    }

    override fun generate(request: LlmRequest): LlmResponse = synchronized(lock) {
        val bridge = bridgeProvider()
            ?: throw LlmException("No on-device native LLM runtime is registered on this platform.")
        val spec = resolveActiveSpec()
            ?: throw LlmException("On-device model is not downloaded yet. Open AI Model Setup to download one.")
        loadWithFallback(bridge, spec)
        bridge.generate(request)
    }

    fun runtimeSummary(): String = bridgeProvider()?.runtimeSummary().orEmpty()

    fun unload() {
        synchronized(lock) {
            val bridge = bridgeProvider()
            if (bridge != null && bridge.isLoaded) {
                bridge.unloadModel()
            }
            loadedPath = null
            activeLoadedSpec = null
        }
    }
}

object JniLlamaCppBridge : NativeLlmBridge {
    override val runtimeName: String = "llama.cpp-jni"
    @Volatile private var libraryLinked: Boolean = false
    @Volatile private var modelHandle: Long = 0L
    @Volatile private var activeModelPath: String = ""
    @Volatile private var cachedChatTemplate: String = ""

    init {
        libraryLinked = try {
            System.loadLibrary("unciv_llama")
            true
        } catch (_: UnsatisfiedLinkError) {
            try {
                nativeIsAvailable()
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        } catch (_: SecurityException) {
            false
        }
    }

    val isNativeLibraryAvailable: Boolean get() = libraryLinked
    override val isLoaded: Boolean get() = modelHandle != 0L

    override fun loadModel(modelPath: String, contextSize: Int, gpuLayers: Int) {
        if (!libraryLinked) throw LlmException("Native on-device library 'unciv_llama' is not linked in this build.")
        if (modelHandle != 0L) unloadModel()
        activeModelPath = modelPath
        modelHandle = nativeLoadModel(modelPath, contextSize, gpuLayers)
        if (modelHandle == 0L) throw LlmException("Failed to load on-device GGUF model at $modelPath")
        cachedChatTemplate = try {
            nativeGetChatTemplate(modelHandle)
        } catch (_: Throwable) {
            ""
        }
    }

    override fun unloadModel() {
        val h = modelHandle
        if (h != 0L && libraryLinked) {
            modelHandle = 0L
            cachedChatTemplate = ""
            nativeFreeModel(h)
        }
    }

    override fun getChatTemplate(): String = cachedChatTemplate

    override fun runtimeSummary(): String {
        val h = modelHandle
        if (h == 0L || !libraryLinked) return ""
        return try {
            nativeGetRuntimeSummary(h)
        } catch (_: Throwable) {
            ""
        }
    }

    override fun prePrefill(systemPrompt: String) {
        val h = modelHandle
        if (h == 0L || !libraryLinked || systemPrompt.isBlank()) return
        val allowReuse = supportsPrefixReuse(activeModelPath, cachedChatTemplate)
        if (!allowReuse) return
        val prefix = buildSystemPrefixForModel(systemPrompt, activeModelPath, cachedChatTemplate)
        if (prefix.isNotEmpty()) {
            try {
                nativePrePrefill(h, prefix, true)
            } catch (_: Throwable) {
            }
        }
    }

    override fun generate(request: LlmRequest): LlmResponse {
        val h = modelHandle
        if (h == 0L || !libraryLinked) throw LlmException("On-device GGUF model is not loaded.")
        val prompt = buildPromptForModel(request, activeModelPath, cachedChatTemplate)
        val suppressThinking = shouldSuppressThinking(request, activeModelPath, cachedChatTemplate)
        val allowReuse = supportsPrefixReuse(activeModelPath, cachedChatTemplate)
        val sink = LlmStreamContext.currentSink()
        val out = nativeGenerateStream(h, prompt, request.maxTokens, request.temperature, suppressThinking, allowReuse, sink)
        return LlmResponse(out)
    }

    fun supportsPrefixReuse(modelPath: String, nativeTemplate: String = ""): Boolean {
        val lower = modelPath.lowercase(Locale.ROOT)
        if (lower.contains("gemma-4") || lower.contains("gemma4")) return false
        if (lower.contains("lfm2") || lower.contains("lfm-2")) return false
        if (lower.contains("qwen3.5") || lower.contains("qwen-3.5") || lower.contains("qwen_3.5")) return false
        if (nativeTemplate.contains("<|turn>")) return false
        return true
    }

    fun shouldSuppressThinking(request: LlmRequest, modelPath: String, nativeTemplate: String = ""): Boolean {
        if (request.reasoningEffort != null && !request.reasoningEffort.equals("none", ignoreCase = true)) {
            return false
        }
        val lower = modelPath.lowercase(Locale.ROOT)
        return lower.contains("gemma-4") || lower.contains("gemma4") ||
            lower.contains("qwen3") || lower.contains("qwen-3") ||
            nativeTemplate.contains("<|channel>") || nativeTemplate.contains("<think>")
    }

    private enum class PromptFamily { Gemma4, Llama3, Gemma23, Mistral, Qwen3Thinking, ChatMl }

    private fun detectPromptFamily(modelPath: String, nativeTemplate: String): PromptFamily {
        val lower = modelPath.lowercase(Locale.ROOT)
        return when {
            nativeTemplate.contains("<|turn>") || lower.contains("gemma-4") || lower.contains("gemma4") ->
                PromptFamily.Gemma4
            nativeTemplate.contains("<|start_header_id|>") || lower.contains("llama-3") || lower.contains("llama3") ->
                PromptFamily.Llama3
            nativeTemplate.contains("<start_of_turn>") || lower.contains("gemma-3") || lower.contains("gemma3") ||
                lower.contains("gemma-2") || lower.contains("gemma2") || lower.contains("gemma") ->
                PromptFamily.Gemma23
            nativeTemplate.contains("[INST]") || lower.contains("mistral") || lower.contains("mixtral") ->
                PromptFamily.Mistral
            nativeTemplate.contains("<think>") || lower.contains("qwen3") || lower.contains("qwen-3") ->
                PromptFamily.Qwen3Thinking
            else -> PromptFamily.ChatMl
        }
    }

    fun buildSystemPrefixForModel(system: String, modelPath: String, nativeTemplate: String = ""): String =
        when (detectPromptFamily(modelPath, nativeTemplate)) {
            PromptFamily.Llama3 ->
                "<|start_header_id|>system<|end_header_id|>\n\n${system.trim()}<|eot_id|>"
            PromptFamily.Gemma23 ->
                "<start_of_turn>user\n${system.trim()}\n\n"
            PromptFamily.ChatMl, PromptFamily.Qwen3Thinking ->
                "<|im_start|>system\n${system.trim()}<|im_end|>\n"
            PromptFamily.Gemma4 ->
                "<|turn>system\n${system.trim()}<turn|>\n"
            PromptFamily.Mistral ->
                "[INST] ${system.trim()}\n\n"
        }

    fun buildPromptForModel(request: LlmRequest, modelPath: String, nativeTemplate: String = ""): String = buildString {
        val family = detectPromptFamily(modelPath, nativeTemplate)
        val thinkingOff = request.reasoningEffort == null || request.reasoningEffort.equals("none", ignoreCase = true)
        val recentHistory = request.history.takeLast(6)
        when (family) {
            PromptFamily.Gemma4 -> {
                append("<|turn>system\n").append(request.system.trim()).append("<turn|>\n")
                for (msg in recentHistory) {
                    val role = if (msg.role == "assistant") "model" else "user"
                    append("<|turn>").append(role).append("\n").append(msg.content.trim()).append("<turn|>\n")
                }
                append("<|turn>user\n").append(request.user.trim()).append("<turn|>\n")
                if (thinkingOff) {
                    append("<|turn>model\n<|channel>thought\nThinking skipped.\n<channel|>")
                } else {
                    append("<|turn>model\n")
                }
            }
            PromptFamily.Llama3 -> {
                append("<|start_header_id|>system<|end_header_id|>\n\n").append(request.system.trim()).append("<|eot_id|>")
                for (msg in recentHistory) {
                    val role = if (msg.role == "assistant") "assistant" else "user"
                    append("<|start_header_id|>").append(role).append("<|end_header_id|>\n\n")
                        .append(msg.content.trim()).append("<|eot_id|>")
                }
                append("<|start_header_id|>user<|end_header_id|>\n\n").append(request.user.trim()).append("<|eot_id|>")
                append("<|start_header_id|>assistant<|end_header_id|>\n\n")
            }
            PromptFamily.Gemma23 -> {
                val sys = request.system.trim()
                if (recentHistory.isEmpty()) {
                    append("<start_of_turn>user\n").append(sys).append("\n\n").append(request.user.trim())
                        .append("<end_of_turn>\n<start_of_turn>model\n")
                } else {
                    var prepended = false
                    for (msg in recentHistory) {
                        val role = if (msg.role == "assistant") "model" else "user"
                        append("<start_of_turn>").append(role).append("\n")
                        if (!prepended && role == "user") {
                            append(sys).append("\n\n")
                            prepended = true
                        }
                        append(msg.content.trim()).append("<end_of_turn>\n")
                    }
                    append("<start_of_turn>user\n")
                    if (!prepended) append(sys).append("\n\n")
                    append(request.user.trim()).append("<end_of_turn>\n<start_of_turn>model\n")
                }
            }
            PromptFamily.Mistral -> {
                val sys = request.system.trim()
                if (recentHistory.isEmpty()) {
                    append("[INST] ").append(sys).append("\n\n").append(request.user.trim()).append(" [/INST]")
                } else {
                    var prepended = false
                    for (msg in recentHistory) {
                        if (msg.role == "assistant") {
                            append(" ").append(msg.content.trim()).append("</s>")
                        } else {
                            append("[INST] ")
                            if (!prepended) {
                                append(sys).append("\n\n")
                                prepended = true
                            }
                            append(msg.content.trim()).append(" [/INST]")
                        }
                    }
                    append("[INST] ")
                    if (!prepended) append(sys).append("\n\n")
                    append(request.user.trim()).append(" [/INST]")
                }
            }
            PromptFamily.Qwen3Thinking -> {
                append("<|im_start|>system\n").append(request.system.trim()).append("<|im_end|>\n")
                for (msg in recentHistory) {
                    append("<|im_start|>").append(msg.role).append("\n").append(msg.content.trim()).append("<|im_end|>\n")
                }
                append("<|im_start|>user\n").append(request.user.trim()).append("<|im_end|>\n<|im_start|>assistant\n")
                if (thinkingOff) {
                    append("<think>\n\n</think>\n")
                }
            }
            PromptFamily.ChatMl -> {
                append("<|im_start|>system\n").append(request.system.trim()).append("<|im_end|>\n")
                for (msg in recentHistory) {
                    append("<|im_start|>").append(msg.role).append("\n").append(msg.content.trim()).append("<|im_end|>\n")
                }
                append("<|im_start|>user\n").append(request.user.trim()).append("<|im_end|>\n<|im_start|>assistant\n")
            }
        }
    }

    @JvmStatic private external fun nativeIsAvailable(): Boolean
    @JvmStatic private external fun nativeLoadModel(modelPath: String, contextSize: Int, gpuLayers: Int): Long
    @JvmStatic private external fun nativeFreeModel(handle: Long)
    @JvmStatic private external fun nativeGetChatTemplate(handle: Long): String
    @JvmStatic private external fun nativeGetRuntimeSummary(handle: Long): String
    @JvmStatic private external fun nativePrePrefill(handle: Long, promptPrefix: String, allowPrefixReuse: Boolean)
    @JvmStatic private external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, temperature: Float): String
    @JvmStatic private external fun nativeGenerateStream(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        suppressThoughtChannel: Boolean,
        allowPrefixReuse: Boolean,
        tokenSink: LlmTokenSink?
    ): String
}
