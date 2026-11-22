package com.chessscreenanalyzer.android.core.vision

import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

sealed interface ModelPreparationResult {
    data class Ready(
        val format: String,
        val readerFile: File,
        val yoloFile: File,
    ) : ModelPreparationResult

    data class MissingModels(val missingFiles: List<String>) : ModelPreparationResult

    data class VerificationFailed(val reason: String) : ModelPreparationResult
}

/**
 * Streams bundled `.onnx` assets (once) into `noBackupFilesDir/models/` with SHA-256
 * verification, or accepts imported/pushed files for the `slim` flavor, and creates ONNX sessions
 * exclusively from file paths (`createSession(filePath, opts)`) to avoid `ByteArray` RAM spikes.
 */
class ModelManager(
    private val context: Context,
    private val modelsDir: File = File(context.noBackupFilesDir, MODELS_SUBDIR),
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val ioMutex = Mutex()
    private val sessionLock = Any()

    private var readerSession: OrtSession? = null
    private var yoloSession: OrtSession? = null

    @Volatile
    var activeReaderProvider: String = ""
        private set

    @Volatile
    var activeYoloProvider: String = ""
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun getModelsDir(): File = modelsDir

    fun getReaderModelFile(): File = File(modelsDir, BOARD_READER_FILE)

    fun getYoloModelFile(): File = File(modelsDir, CHESS_YOLO_FILE)

    fun getManifestFile(): File = File(modelsDir, MANIFEST_FILE)

    fun loadManifest(): ModelsManifest? {
        val assetManifest = runCatching {
            context.assets.open("$ASSETS_MODELS_DIR/$MANIFEST_FILE").bufferedReader().use { it.readText() }
        }.onFailure { err ->
            if (err !is FileNotFoundException) {
                lastError = "loadManifest asset read failed: ${err.message}"
                runCatching { android.util.Log.w("ChessScreenAnalyzer", lastError!!, err) }
            }
        }.getOrNull()
        val raw = assetManifest ?: getManifestFile().takeIf { it.isFile }?.readText() ?: return null
        return runCatching { json.decodeFromString<ModelsManifest>(raw) }.onFailure { err ->
            lastError = "loadManifest JSON decode failed: ${err.message}"
            runCatching { android.util.Log.e("ChessScreenAnalyzer", lastError!!, err) }
        }.getOrNull()
    }

    fun areModelsPresent(): Boolean =
        isReaderReady() && isYoloReady()

    fun isReaderReady(): Boolean = synchronized(sessionLock) {
        readerSession != null || hasNonEmptyFile(getReaderModelFile())
    }

    fun isYoloReady(): Boolean = synchronized(sessionLock) {
        yoloSession != null || hasNonEmptyFile(getYoloModelFile())
    }

    suspend fun ensureModelsReady(): ModelPreparationResult = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!modelsDir.exists()) {
                modelsDir.mkdirs()
            }
            val manifest = loadManifest()
            if (manifest != null) {
                runCatching {
                    val assetText = context.assets.open("$ASSETS_MODELS_DIR/$MANIFEST_FILE").bufferedReader().use { it.readText() }
                    getManifestFile().writeText(assetText)
                }.onFailure { err ->
                    if (err !is FileNotFoundException) {
                        runCatching { android.util.Log.w("ChessScreenAnalyzer", "Failed persisting manifest cache: ${err.message}", err) }
                    }
                }
            }

            val missing = ArrayList<String>()
            for (fileName in listOf(BOARD_READER_FILE, CHESS_YOLO_FILE)) {
                val target = File(modelsDir, fileName)
                val expectedSha = manifest?.models?.get(fileName)?.sha256?.takeIf { it.isNotBlank() }

                val existingValid = if (hasNonEmptyFile(target)) {
                    expectedSha == null || sha256Hex(target).equals(expectedSha, ignoreCase = true)
                } else {
                    false
                }
                if (existingValid) continue

                val assetOpened = try {
                    context.assets.open("$ASSETS_MODELS_DIR/$fileName")
                } catch (_: FileNotFoundException) {
                    null
                }

                if (assetOpened == null) {
                    missing.add(fileName)
                    continue
                }

                val streamRes = assetOpened.use { input ->
                    streamVerifyToTarget(input, target, expectedSha)
                }
                if (streamRes.isFailure) {
                    val err = streamRes.exceptionOrNull()
                    val msg = err?.message ?: "Failed extracting $fileName"
                    lastError = msg
                    runCatching { android.util.Log.e("ChessScreenAnalyzer", "Model extraction failed ($fileName): $msg", err) }
                    return@withContext ModelPreparationResult.VerificationFailed(msg)
                }
            }

            if (missing.isNotEmpty()) {
                lastError = "Missing models: ${missing.joinToString()}"
                runCatching { android.util.Log.w("ChessScreenAnalyzer", lastError!!) }
                return@withContext ModelPreparationResult.MissingModels(missing)
            }

            lastError = null

            ModelPreparationResult.Ready(
                format = manifest?.selectedFormat ?: "FP32",
                readerFile = getReaderModelFile(),
                yoloFile = getYoloModelFile(),
            )
        }
    }

    suspend fun importModelFile(
        fileName: String,
        input: InputStream,
        expectedSha256: String? = null,
    ): Result<File> = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!modelsDir.exists()) modelsDir.mkdirs()
            val target = File(modelsDir, fileName)
            val expected = expectedSha256?.takeIf { it.isNotBlank() }
                ?: loadManifest()?.models?.get(fileName)?.sha256?.takeIf { it.isNotBlank() }
            streamVerifyToTarget(input, target, expected).map { target }
        }
    }

    fun getOrLoadReaderSession(
        threads: Int = OrtSessionFactory.defaultIntraOpThreads(),
    ): OrtSession = synchronized(sessionLock) {
        readerSession?.let { return it }
        val file = getReaderModelFile()
        require(hasNonEmptyFile(file)) { "board_reader.onnx missing at ${file.absolutePath}" }
        val created = try {
            OrtSessionFactory.createSession(file.absolutePath, threads)
        } catch (t: Throwable) {
            lastError = "Failed loading board_reader.onnx: ${t.message}"
            runCatching { android.util.Log.e("ChessScreenAnalyzer", lastError!!, t) }
            throw t
        }
        readerSession = created.session
        activeReaderProvider = created.providerName
        created.session
    }

    fun getOrLoadYoloSession(
        threads: Int = OrtSessionFactory.defaultIntraOpThreads(),
    ): OrtSession = synchronized(sessionLock) {
        yoloSession?.let { return it }
        val file = getYoloModelFile()
        require(hasNonEmptyFile(file)) { "chess_yolo.onnx missing at ${file.absolutePath}" }
        val created = try {
            OrtSessionFactory.createSession(file.absolutePath, threads)
        } catch (t: Throwable) {
            lastError = "Failed loading chess_yolo.onnx: ${t.message}"
            runCatching { android.util.Log.e("ChessScreenAnalyzer", lastError!!, t) }
            throw t
        }
        yoloSession = created.session
        activeYoloProvider = created.providerName
        created.session
    }

    fun closeYolo() {
        synchronized(sessionLock) {
            val s = yoloSession
            yoloSession = null
            activeYoloProvider = ""
            if (s != null) {
                runCatching { s.close() }
            }
        }
    }

    fun closeReader() {
        synchronized(sessionLock) {
            val s = readerSession
            readerSession = null
            activeReaderProvider = ""
            if (s != null) {
                runCatching { s.close() }
            }
        }
    }

    fun closeAll() {
        synchronized(sessionLock) {
            closeYolo()
            closeReader()
        }
    }

    private fun streamVerifyToTarget(
        input: InputStream,
        target: File,
        expectedSha256: String?,
    ): Result<Unit> {
        val tmp = File(modelsDir, "${target.name}.tmp")
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(STREAM_BUFFER_BYTES)
            FileOutputStream(tmp).use { out ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                    out.write(buf, 0, read)
                }
                out.flush()
            }
            val actualHex = digest.digest().joinToString("") { "%02X".format(it) }
            if (expectedSha256 != null && !actualHex.equals(expectedSha256, ignoreCase = true)) {
                tmp.delete()
                return Result.failure(
                    IllegalStateException("SHA-256 mismatch for ${target.name}: expected $expectedSha256, got $actualHex"),
                )
            }
            if (target.exists()) {
                target.delete()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            tmp.delete()
            Result.failure(t)
        }
    }

    private fun hasNonEmptyFile(file: File): Boolean = file.isFile && file.length() > 0L

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02X".format(it) }
    }

    companion object {
        const val ASSETS_MODELS_DIR = "models"
        const val MODELS_SUBDIR = "models"
        const val CHESS_YOLO_FILE = "chess_yolo.onnx"
        const val BOARD_READER_FILE = "board_reader.onnx"
        const val MANIFEST_FILE = "models_manifest.json"
        private const val STREAM_BUFFER_BYTES = 64 * 1024
    }
}
