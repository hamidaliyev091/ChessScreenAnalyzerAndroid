package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.ScreenRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class ClockDetectorTest {

    @Test
    fun detectsLichessStyleGreenActivePlayerAndOpponentClocksAndParsesRemainingTime() {
        val w = 720
        val h = 1280
        val boardRect = ScreenRect(0, 280, 720, 720)
        val detector = ClockDetector()

        // Frame 1: Top inactive (16:47), Bottom active green (14:41)
        val frame1 = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "16:47",
            bottomText = "14:41",
            topActiveGreen = false,
            bottomActiveGreen = true,
        )
        val snap1 = detector.detect(frame1, w, h, w * 4, 4, boardRect, nowMs = 1_000L)
        assertEquals(ClockTurnState.MY_CLOCK_ACTIVE, snap1.turnState)
        assertEquals(881_000L, snap1.myTimeMs)
        assertEquals(1_007_000L, snap1.opponentTimeMs)

        // Frame 2 (1s later): Bottom ticks down to 14:40 -> ticking cue confirms MY_CLOCK_ACTIVE
        val frame2 = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "16:47",
            bottomText = "14:40",
            topActiveGreen = false,
            bottomActiveGreen = true,
        )
        val snap2 = detector.detect(frame2, w, h, w * 4, 4, boardRect, nowMs = 2_000L)
        assertEquals(ClockTurnState.MY_CLOCK_ACTIVE, snap2.turnState)
        assertEquals(880_000L, snap2.myTimeMs)
        assertEquals(1_007_000L, snap2.opponentTimeMs)

        // Frame 3: Opponent's turn (top green active & ticks down, bottom static with tenths 0:08.4)
        detector.reset()
        val oppFrame1 = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "16:46",
            bottomText = "0:08.4",
            topActiveGreen = true,
            bottomActiveGreen = false,
        )
        val snap3 = detector.detect(oppFrame1, w, h, w * 4, 4, boardRect, nowMs = 3_000L)
        assertEquals(ClockTurnState.OPPONENT_CLOCK_ACTIVE, snap3.turnState)
        assertEquals(8_400L, snap3.myTimeMs)
        assertEquals(1_006_000L, snap3.opponentTimeMs)
    }

    @Test
    fun detectsChessComBrightHighlightAndFallsBackGracefullyWhenNoClocksVisible() {
        val w = 720
        val h = 1280
        val boardRect = ScreenRect(0, 280, 720, 720)
        val detector = ClockDetector()

        val chessComOpp = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "03:12",
            bottomText = "02:55",
            topActiveBright = true,
            bottomActiveBright = false,
        )
        val snap = detector.detect(chessComOpp, w, h, w * 4, 4, boardRect, nowMs = 1_000L)
        assertEquals(ClockTurnState.OPPONENT_CLOCK_ACTIVE, snap.turnState)
        assertEquals(175_000L, snap.myTimeMs)
        assertEquals(192_000L, snap.opponentTimeMs)

        // Blank frame (no clocks / puzzle view) -> UNKNOWN and null times
        val blank = ByteBuffer.allocateDirect(w * h * 4)
        val blankSnap = detector.detect(blank, w, h, w * 4, 4, boardRect, nowMs = 2_000L)
        assertEquals(ClockTurnState.UNKNOWN, blankSnap.turnState)
        assertNull(blankSnap.myTimeMs)
        assertNull(blankSnap.opponentTimeMs)

        // Untimed bot game: stray text/clock in only top band -> must stay UNKNOWN with null times
        detector.reset()
        val oneBandOnly = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "05:00",
            bottomText = "----",
            topActiveGreen = true,
            bottomActiveGreen = false,
        )
        val oneBandSnap = detector.detect(oneBandOnly, w, h, w * 4, 4, boardRect, nowMs = 3_000L)
        assertEquals(ClockTurnState.UNKNOWN, oneBandSnap.turnState)
        assertNull(oneBandSnap.myTimeMs)
        assertNull(oneBandSnap.opponentTimeMs)
    }
}
