package com.chessscreenanalyzer.android.service.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.FlagSecureMode
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.vision.FrameChangeDetector
import com.chessscreenanalyzer.android.core.vision.VisionPreprocessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayCanvasRendererTest {

    @Test
    fun `squareCenter maps white_bottom and black_bottom accurately`() {
        val region = ScreenRect(100, 200, 800, 800)

        val e2White = OverlayCanvasRenderer.squareCenter("e2", region, BoardOrientation.WHITE_BOTTOM)
        assertEquals(550f, e2White.x, 0.5f)
        assertEquals(850f, e2White.y, 0.5f)

        val e2Black = OverlayCanvasRenderer.squareCenter("e2", region, BoardOrientation.BLACK_BOTTOM)
        assertEquals(450f, e2Black.x, 0.5f)
        assertEquals(350f, e2Black.y, 0.5f)
    }

    @Test
    fun `isKnightMove detects L-shaped jumps only`() {
        assertTrue(OverlayCanvasRenderer.isKnightMove("g1", "f3"))
        assertTrue(OverlayCanvasRenderer.isKnightMove("b1", "c3"))
        assertFalse(OverlayCanvasRenderer.isKnightMove("e2", "e4"))
        assertFalse(OverlayCanvasRenderer.isKnightMove("f1", "c4"))
    }

    @Test
    fun `hollow square brackets keep center interior transparent for FrameChangeDetector`() {
        val bounds = ScreenRect(0, 0, 1080, 1920)
        val region = ScreenRect(100, 400, 800, 800)
        val bmp = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        OverlayCanvasRenderer.drawHollowSquareBrackets(
            canvas = canvas,
            square = "e2",
            region = region,
            orientation = BoardOrientation.WHITE_BOTTOM,
            color = Color.rgb(245, 158, 11),
        )
        OverlayCanvasRenderer.drawHollowSquareBrackets(
            canvas = canvas,
            square = "e4",
            region = region,
            orientation = BoardOrientation.WHITE_BOTTOM,
            color = Color.rgb(16, 185, 129),
        )

        val e2Center = OverlayCanvasRenderer.squareCenter("e2", region, BoardOrientation.WHITE_BOTTOM)
        val e4Center = OverlayCanvasRenderer.squareCenter("e4", region, BoardOrientation.WHITE_BOTTOM)
        assertEquals(0, bmp.getPixel(e2Center.x.toInt(), e2Center.y.toInt()))
        assertEquals(0, bmp.getPixel(e4Center.x.toInt(), e4Center.y.toInt()))

        // Corner edge of e4 (col=4, row=4 -> x=500..600, y=800..900) should have emerald ink
        val e4Bounds = OverlayCanvasRenderer.squareBoundsF("e4", region, BoardOrientation.WHITE_BOTTOM)
        val cornerPx = bmp.getPixel((e4Bounds.left + 6).toInt(), (e4Bounds.top + 5).toInt())
        assertTrue("Expected bracket stroke near corner", Color.alpha(cornerPx) > 0)

        // Check bounds sanity
        assertTrue(bounds.width > region.width)
    }

    @Test
    fun `computeOcclusionStrokes leaves over 70 percent of squares clear in FrameChangeDetector`() {
        val region = ScreenRect(100, 400, 800, 800)
        val state = OverlayRenderState(
            region = region,
            orientation = BoardOrientation.WHITE_BOTTOM,
            fromSq = "e2",
            toSq = "e4",
            rankedMoves = listOf(
                RankedMoveArrow(1, "e2", "e4"),
                RankedMoveArrow(2, "g1", "f3"),
                RankedMoveArrow(3, "d2", "d4"),
            ),
            threatMove = "d7" to "d5",
            config = ChessConfig(showTopMoves = 3, showThreat = true),
        )

        val strokes = OverlayCanvasRenderer.computeOcclusionStrokes(state)
        // Straight + 4-segment knight + straight + dashed threat = 7 segments
        assertEquals(7, strokes.size)

        val detector = FrameChangeDetector()
        val mask = detector.buildSampleMask(
            imgWidth = 1080,
            imgHeight = 1920,
            boardRect = region,
            occlusionStrokes = strokes,
        )
        val occludedCount = mask.count { it }
        val clearRatio = 1.0f - (occludedCount.toFloat() / VisionPreprocessor.TILE_SAMPLE_COUNT)
        assertTrue("Expected >70% clear points, got ${clearRatio * 100f}%", clearRatio > 0.70f)
    }

    @Test
    fun `origin offset subtraction shifts rendered pixels cleanly`() {
        val bounds = ScreenRect(0, 0, 1000, 1000)
        val region = ScreenRect(200, 200, 400, 400)
        val state = OverlayRenderState(
            region = region,
            flashRect = region,
            sentinelPoint = 50 to 50,
            config = ChessConfig(),
        )
        val bmp = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        OverlayCanvasRenderer.draw(
            canvas = canvas,
            state = state,
            displayBounds = bounds,
            originDx = 20,
            originDy = 10,
        )

        // Sentinel at physical (50, 50) -> drawn at view-local (30, 40)
        val drawn = bmp.getPixel(31, 41)
        assertEquals(OverlayCanvasRenderer.SENTINEL_ARGB, drawn)
        assertEquals(0, bmp.getPixel(52, 52))
    }

    @Test
    fun `pickOffBoardSentinelPoint avoids boardRegion`() {
        val bounds = ScreenRect(0, 0, 1080, 2400)
        val topLeftBoard = ScreenRect(0, 0, 600, 600)
        val sentinel = OverlayCanvasRenderer.pickOffBoardSentinelPoint(bounds, topLeftBoard)
        assertNotNull(sentinel)
        val (sx, sy) = sentinel!!
        val overlapsTopLeft = sx <= topLeftBoard.right && sy <= topLeftBoard.bottom
        assertFalse(overlapsTopLeft)

        val fullBoard = ScreenRect(0, 0, 1080, 2400)
        assertNull(OverlayCanvasRenderer.pickOffBoardSentinelPoint(bounds, fullBoard))
    }

    @Test
    fun `FlagSecureProbeOverlay classifies PASS_THROUGH, BLACKED_OUT, SELF_CAPTURED`() {
        assertEquals(
            FlagSecureMode.PASS_THROUGH,
            FlagSecureProbeOverlay.classifySample(FlagSecurePixelSample(16, 185, 129)),
        )
        assertEquals(
            FlagSecureMode.BLACKED_OUT,
            FlagSecureProbeOverlay.classifySample(FlagSecurePixelSample(0, 0, 0)),
        )
        assertEquals(
            FlagSecureMode.SELF_CAPTURED,
            FlagSecureProbeOverlay.classifySample(FlagSecurePixelSample(244, 63, 94)),
        )
        assertEquals(
            FlagSecureMode.UNKNOWN,
            FlagSecureProbeOverlay.classifySample(null),
        )
    }

    @Test
    fun `BoardOverlayView single-layer onDraw rasterizes move arrow pixels`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val bounds = ScreenRect(0, 0, 1080, 1920)
        val region = ScreenRect(100, 400, 800, 800)
        val view = BoardOverlayView(context, bounds, initialSecure = false)
        view.updateState(
            OverlayRenderState(
                region = region,
                orientation = BoardOrientation.WHITE_BOTTOM,
                fromSq = "e2",
                toSq = "e4",
                rankedMoves = listOf(RankedMoveArrow(1, "e2", "e4")),
                overlayVisible = true,
            ),
        )
        val bmp = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        view.layout(0, 0, 1080, 1920)
        view.draw(canvas)

        val e3 = OverlayCanvasRenderer.squareCenter("e3", region, BoardOrientation.WHITE_BOTTOM)
        var nonTransparentCount = 0
        for (y in (e3.y.toInt() - 30)..(e3.y.toInt() + 30)) {
            for (x in (e3.x.toInt() - 30)..(e3.x.toInt() + 30)) {
                if (Color.alpha(bmp.getPixel(x, y)) > 0) nonTransparentCount++
            }
        }
        assertTrue("Expected drawn arrow shaft pixels in single-layer View.onDraw", nonTransparentCount > 10)
    }
}
