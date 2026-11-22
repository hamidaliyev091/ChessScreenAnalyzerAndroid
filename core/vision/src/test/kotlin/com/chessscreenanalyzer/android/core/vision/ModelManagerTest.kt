package com.chessscreenanalyzer.android.core.vision

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
class ModelManagerTest {
    @Test
    fun slimImportVerifiesSha256AndTracksPresence() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tempDir = File(ctx.cacheDir, "test_models_${System.nanoTime()}").apply { mkdirs() }
        try {
            val manager = ModelManager(ctx, modelsDir = tempDir)
            assertFalse(manager.areModelsPresent())

            val missingRes = manager.ensureModelsReady()
            assertTrue(missingRes is ModelPreparationResult.MissingModels)

            val payload1 = "fake-reader-model-bytes".toByteArray()
            val sha1 = MessageDigest.getInstance("SHA-256")
                .digest(payload1)
                .joinToString("") { "%02X".format(it) }

            val badImport = manager.importModelFile(
                ModelManager.BOARD_READER_FILE,
                ByteArrayInputStream(payload1),
                expectedSha256 = "0000000000000000",
            )
            assertTrue("SHA mismatch must fail", badImport.isFailure)
            assertFalse(manager.isReaderReady())

            val okReader = manager.importModelFile(
                ModelManager.BOARD_READER_FILE,
                ByteArrayInputStream(payload1),
                expectedSha256 = sha1,
            )
            assertTrue(okReader.isSuccess)
            assertTrue(manager.isReaderReady())
            assertFalse(manager.areModelsPresent())

            val payload2 = "fake-yolo-model-bytes".toByteArray()
            val okYolo = manager.importModelFile(
                ModelManager.CHESS_YOLO_FILE,
                ByteArrayInputStream(payload2),
            )
            assertTrue(okYolo.isSuccess)
            assertTrue(manager.areModelsPresent())

            // closeYolo and closeAll are safe even before sessions are opened
            manager.closeYolo()
            manager.closeAll()
            assertEquals("", manager.activeYoloProvider)
            assertEquals("", manager.activeReaderProvider)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
