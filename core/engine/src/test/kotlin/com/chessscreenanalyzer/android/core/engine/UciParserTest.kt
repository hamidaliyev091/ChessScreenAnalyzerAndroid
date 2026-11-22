package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.chess.Piece
import com.chessscreenanalyzer.android.core.model.WdlStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UciParserTest {

    @Test
    fun `parses id name and uci option lines including multi-word names`() {
        assertEquals("Stockfish 19", UciParser.parseIdName("id name Stockfish 19"))
        assertNull(UciParser.parseIdName("id author Stockfish developers"))

        val threads = UciParser.parseOptionLine("option name Threads type spin default 1 min 1 max 1024")
        assertNotNull(threads)
        assertEquals("Threads", threads!!.name)
        assertEquals(UciOptionType.SPIN, threads.type)
        assertEquals("1", threads.defaultValue)
        assertEquals(1L, threads.min)
        assertEquals(1024L, threads.max)

        val wdl = UciParser.parseOptionLine("option name UCI_ShowWDL type check default false")
        assertNotNull(wdl)
        assertEquals("UCI_ShowWDL", wdl!!.name)
        assertEquals(UciOptionType.CHECK, wdl.type)
        assertEquals("false", wdl.defaultValue)

        val skill = UciParser.parseOptionLine("option name Skill Level type spin default 20 min 0 max 20")
        assertNotNull(skill)
        assertEquals("Skill Level", skill!!.name)
        assertEquals(20L, skill.max)

        val clearHash = UciParser.parseOptionLine("option name Clear Hash type button")
        assertNotNull(clearHash)
        assertEquals("Clear Hash", clearHash!!.name)
        assertEquals(UciOptionType.BUTTON, clearHash.type)
    }

    @Test
    fun `parses info lines with cp mate wdl and bounds while skipping non-pv lines`() {
        assertNull(UciParser.parseInfoLine("info string NNUE evaluation using nn-1a298aa575a0.nnue"))
        assertNull(UciParser.parseInfoLine("info depth 12 currmove e2e4 currmovenumber 1"))

        val cpLine = UciParser.parseInfoLine(
            "info depth 12 seldepth 15 multipv 1 score cp -31 wdl 5 935 60 nodes 22841 nps 256640 hashfull 5 tbhits 0 time 89 pv c7c5 g1f3 b8c6"
        )
        assertNotNull(cpLine)
        assertEquals(12, cpLine!!.depth)
        assertEquals(15, cpLine.seldepth)
        assertEquals(1, cpLine.multipv)
        assertEquals(-31, cpLine.scoreCp)
        assertNull(cpLine.mate)
        assertFalse(cpLine.isBound)
        assertEquals(WdlStats(5, 935, 60), cpLine.wdl)
        assertEquals(22841L, cpLine.nodes)
        assertEquals(256640L, cpLine.nps)
        assertEquals(listOf("c7c5", "g1f3", "b8c6"), cpLine.pv)

        val mateLine = UciParser.parseInfoLine(
            "info depth 14 multipv 2 score mate -3 upperbound nodes 999 nps 100000 pv e7e5"
        )
        assertNotNull(mateLine)
        assertEquals(2, mateLine!!.multipv)
        assertEquals(-3, mateLine.mate)
        assertNull(mateLine.scoreCp)
        assertTrue(mateLine.isBound)
    }

    @Test
    fun `normalizes cp mate and wdl to white perspective`() {
        val raw = RawUciInfo(
            depth = 18,
            multipv = 1,
            scoreCp = 150,
            wdl = WdlStats(win = 600, draw = 300, loss = 100),
            pv = listOf("e7e5", "g1f3"),
        )

        val whiteLine = UciParser.toWhitePerspectiveLine(raw, Piece.WHITE)
        assertEquals(150, whiteLine.scoreCp)
        assertEquals(150, whiteLine.scoreWhiteCp)
        assertEquals(WdlStats(600, 300, 100), whiteLine.wdl)

        val blackLine = UciParser.toWhitePerspectiveLine(raw, Piece.BLACK)
        assertEquals(150, blackLine.scoreCp)
        assertEquals(-150, blackLine.scoreWhiteCp)
        assertEquals(WdlStats(100, 300, 600), blackLine.wdl)

        val mateRaw = RawUciInfo(depth = 10, multipv = 1, mate = 2, pv = listOf("d8h4"))
        val blackMateLine = UciParser.toWhitePerspectiveLine(mateRaw, Piece.BLACK)
        assertEquals(2, blackMateLine.mate)
        assertEquals(-2, blackMateLine.mateWhite)
    }
}
