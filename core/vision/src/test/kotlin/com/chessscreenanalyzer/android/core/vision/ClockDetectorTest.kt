package com.chessscreenanalyzer.android.core.vision

import com.chessscreenanalyzer.android.core.model.ClockTurnState
import com.chessscreenanalyzer.android.core.model.GameOverReason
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

    @Test
    fun parsesAllZeroClockFormatsAndRequiresTwoConsecutiveFramesForFlagWithPreGameSuppression() {
        val w = 720
        val h = 1280
        val boardRect = ScreenRect(0, 280, 720, 720)
        val detector = ClockDetector()

        // All 5 zero clock formats must parse accurately (including "00:00.0" and "0:00")
        val zeroFormats = listOf("00:00", "00:00.0", "0:00", "0:00.0", "0.0")
        for (fmt in zeroFormats) {
            assertEquals("parseClockTextToMs($fmt)", 0L, ClockDetector.parseClockTextToMs(fmt))
            detector.reset()
            val frame = ClockDetector.renderSyntheticClockFrame(
                imgWidth = w,
                imgHeight = h,
                boardRect = boardRect,
                topText = "01:12",
                bottomText = fmt,
            )
            val snap = detector.detect(frame, w, h, w * 4, 4, boardRect, nowMs = 1_000L)
            assertEquals("myTimeMs for '$fmt'", 0L, snap.myTimeMs)
            assertEquals("myFormatted for '$fmt'", fmt, snap.myFormatted)
            assertEquals(72_000L, snap.opponentTimeMs)
            // Single zero frame must NOT confirm flag yet
            assertEquals(GameOverReason.NONE, snap.confirmedFlagReason)
        }

        // Pre-game 00:00 / 00:00 across multiple frames must never trigger a flag
        detector.reset()
        val preGameFrame = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "00:00",
            bottomText = "00:00",
        )
        repeat(4) { idx ->
            val preSnap = detector.detect(preGameFrame, w, h, w * 4, 4, boardRect, nowMs = 1_000L + idx * 500L)
            assertEquals(0L, preSnap.myTimeMs)
            assertEquals(0L, preSnap.opponentTimeMs)
            assertEquals(GameOverReason.NONE, preSnap.confirmedFlagReason)
        }

        // 2 consecutive zero frames on self with opponent > 0L -> FLAGGED_SELF
        detector.reset()
        val selfZeroFrame = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "0:42",
            bottomText = "00:00.0",
        )
        val self1 = detector.detect(selfZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 5_000L)
        assertEquals(GameOverReason.NONE, self1.confirmedFlagReason)
        val self2 = detector.detect(selfZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 5_500L)
        assertEquals(GameOverReason.FLAGGED_SELF, self2.confirmedFlagReason)

        // Unreadable frame resets consecutive counter; requires 2 fresh zero frames after
        val blank = ByteBuffer.allocateDirect(w * h * 4)
        val blankSnap = detector.detect(blank, w, h, w * 4, 4, boardRect, nowMs = 6_000L)
        assertEquals(GameOverReason.NONE, blankSnap.confirmedFlagReason)
        val afterBlank1 = detector.detect(selfZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 6_500L)
        assertEquals(GameOverReason.NONE, afterBlank1.confirmedFlagReason)
        val afterBlank2 = detector.detect(selfZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 7_000L)
        assertEquals(GameOverReason.FLAGGED_SELF, afterBlank2.confirmedFlagReason)

        // Reading > 0L resets consecutive counter; reset() clears consecutive counter
        val nonZeroFrame = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "0:42",
            bottomText = "0:05",
        )
        val recovered = detector.detect(nonZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 7_500L)
        assertEquals(GameOverReason.NONE, recovered.confirmedFlagReason)
        val postRecoverZero1 = detector.detect(selfZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 8_000L)
        assertEquals(GameOverReason.NONE, postRecoverZero1.confirmedFlagReason)
        detector.reset()
        val postResetZero1 = detector.detect(selfZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 8_500L)
        assertEquals(GameOverReason.NONE, postResetZero1.confirmedFlagReason)

        // 2 consecutive zero frames on opponent with self > 0L -> FLAGGED_OPPONENT
        detector.reset()
        val oppZeroFrame = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "0:00",
            bottomText = "0:15.2",
        )
        val opp1 = detector.detect(oppZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 9_000L)
        assertEquals(0L, opp1.opponentTimeMs)
        assertEquals(15_200L, opp1.myTimeMs)
        assertEquals(GameOverReason.NONE, opp1.confirmedFlagReason)
        val opp2 = detector.detect(oppZeroFrame, w, h, w * 4, 4, boardRect, nowMs = 9_500L)
        assertEquals(GameOverReason.FLAGGED_OPPONENT, opp2.confirmedFlagReason)
    }

    @Test
    fun detectsDarkModeLichessClocksWithSmallTenthsAndTriggersFlaggedSelf() {
        val w = 720
        val h = 1280
        val boardRect = ScreenRect(0, 280, 720, 720)
        val detector = ClockDetector()

        // Lichess dark mode: top 01:15 light-on-#262421, bottom 00:00.0 light-on-maroon #4A2322 with smaller .0
        val frame = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "01:15",
            bottomText = "00:00.0",
            topBgRgb = intArrayOf(0x26, 0x24, 0x21),
            topFgRgb = intArrayOf(0xF0, 0xF4, 0xF8),
            bottomBgRgb = intArrayOf(0x4A, 0x23, 0x22),
            bottomFgRgb = intArrayOf(0xF0, 0xF4, 0xF8),
            smallTenths = true,
        )

        val snap1 = detector.detect(frame, w, h, w * 4, 4, boardRect, nowMs = 1_000L)
        assertEquals(75_000L, snap1.opponentTimeMs)
        assertEquals(0L, snap1.myTimeMs)
        assertEquals(GameOverReason.NONE, snap1.confirmedFlagReason)

        frame.rewind()
        val snap2 = detector.detect(frame, w, h, w * 4, 4, boardRect, nowMs = 1_500L)
        assertEquals(75_000L, snap2.opponentTimeMs)
        assertEquals(0L, snap2.myTimeMs)
        assertEquals(GameOverReason.FLAGGED_SELF, snap2.confirmedFlagReason)
    }

    @Test
    fun detectsDarkModeChessComClocksBothPolarities() {
        val w = 720
        val h = 1280
        val boardRect = ScreenRect(0, 280, 720, 720)
        val detector = ClockDetector()

        // Chess.com dark mode: top 4:58 light-on-#262421, bottom 4:50 dark-on-light-grey #D8DCE2
        val frame = ClockDetector.renderSyntheticClockFrame(
            imgWidth = w,
            imgHeight = h,
            boardRect = boardRect,
            topText = "4:58",
            bottomText = "4:50",
            topBgRgb = intArrayOf(0x26, 0x24, 0x21),
            topFgRgb = intArrayOf(0xE8, 0xEC, 0xF2),
            bottomBgRgb = intArrayOf(0xD8, 0xDC, 0xE2),
            bottomFgRgb = intArrayOf(0x1E, 0x22, 0x2A),
        )

        val snap = detector.detect(frame, w, h, w * 4, 4, boardRect, nowMs = 1_000L)
        assertEquals(298_000L, snap.opponentTimeMs)
        assertEquals(290_000L, snap.myTimeMs)
        assertEquals(ClockTurnState.MY_CLOCK_ACTIVE, snap.turnState)
    }
}
