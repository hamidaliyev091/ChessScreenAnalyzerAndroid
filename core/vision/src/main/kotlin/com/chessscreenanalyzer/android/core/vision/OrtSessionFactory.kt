package com.chessscreenanalyzer.android.core.vision

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession

data class CreatedOrtSession(
    val session: OrtSession,
    val providerName: String,
)

/**
 * Configures ONNX Runtime sessions with universal `XNNPACK` EP and automatic `CPU` fallback.
 */
object OrtSessionFactory {
    fun defaultIntraOpThreads(cores: Int = Runtime.getRuntime().availableProcessors()): Int =
        minOf(4, maxOf(2, cores / 2))

    fun createSession(
        modelPath: String,
        intraOpNumThreads: Int = defaultIntraOpThreads(),
    ): CreatedOrtSession {
        val threads = maxOf(1, intraOpNumThreads)
        val env = OrtEnvironment.getEnvironment()
        val available = try {
            OrtEnvironment.getAvailableProviders()
        } catch (t: Throwable) {
            runCatching { android.util.Log.w("ChessScreenAnalyzer", "OrtEnvironment.getAvailableProviders failed: ${t.message}", t) }
            emptySet()
        }

        if (OrtProvider.XNNPACK in available) {
            var xnnOpts: OrtSession.SessionOptions? = null
            try {
                xnnOpts = OrtSession.SessionOptions().apply {
                    setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(threads)
                    setInterOpNumThreads(1)
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                    addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
                val session = env.createSession(modelPath, xnnOpts)
                xnnOpts.close()
                return CreatedOrtSession(session = session, providerName = "XNNPACK")
            } catch (t: Throwable) {
                runCatching { android.util.Log.w("ChessScreenAnalyzer", "XNNPACK session creation failed for $modelPath, falling back to CPU: ${t.message}", t) }
                try {
                    xnnOpts?.close()
                } catch (_: Throwable) {
                }
            }
        }

        OrtSession.SessionOptions().use { cpuOpts ->
            cpuOpts.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
            cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            cpuOpts.setIntraOpNumThreads(threads)
            cpuOpts.setInterOpNumThreads(1)
            cpuOpts.addCPU(true)
            val session = env.createSession(modelPath, cpuOpts)
            return CreatedOrtSession(session = session, providerName = "CPU")
        }
    }
}
