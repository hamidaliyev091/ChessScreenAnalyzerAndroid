package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.chess.Piece
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.WdlStats

enum class UciOptionType {
    CHECK,
    SPIN,
    COMBO,
    STRING,
    BUTTON,
    UNKNOWN,
    ;

    companion object {
        fun fromToken(token: String?): UciOptionType = when (token?.lowercase()) {
            "check" -> CHECK
            "spin" -> SPIN
            "combo" -> COMBO
            "string" -> STRING
            "button" -> BUTTON
            else -> UNKNOWN
        }
    }
}

data class UciOptionSpec(
    val name: String,
    val type: UciOptionType,
    val defaultValue: String? = null,
    val min: Long? = null,
    val max: Long? = null,
)

data class RawUciInfo(
    val depth: Int = 0,
    val seldepth: Int = 0,
    val multipv: Int = 1,
    val scoreCp: Int? = null,
    val mate: Int? = null,
    val isBound: Boolean = false,
    val nodes: Long = 0L,
    val nps: Long = 0L,
    val timeMs: Long = 0L,
    val wdl: WdlStats? = null,
    val pv: List<String> = emptyList(),
)

/**
 * Pure-Kotlin UCI line parser and White-perspective normalizer matching desktop `uci_client.py`.
 */
object UciParser {
    fun parseIdName(line: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("id name ")) return null
        return trimmed.removePrefix("id name ").trim().takeIf { it.isNotEmpty() }
    }

    fun parseOptionLine(line: String): UciOptionSpec? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("option name ")) return null
        val rest = trimmed.removePrefix("option name ")
        val typeMarkerIdx = rest.indexOf(" type ")
        if (typeMarkerIdx <= 0) return null

        val name = rest.substring(0, typeMarkerIdx).trim()
        if (name.isEmpty()) return null

        val tailTokens = rest.substring(typeMarkerIdx + " type ".length)
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tailTokens.isEmpty()) return null

        val type = UciOptionType.fromToken(tailTokens[0])
        var defaultValue: String? = null
        var minVal: Long? = null
        var maxVal: Long? = null

        var i = 1
        while (i < tailTokens.size) {
            when (tailTokens[i]) {
                "default" -> {
                    val sb = StringBuilder()
                    var j = i + 1
                    while (j < tailTokens.size && tailTokens[j] !in OPTION_KEYWORDS) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(tailTokens[j])
                        j++
                    }
                    defaultValue = sb.toString().takeIf { it.isNotEmpty() }
                    i = j
                }

                "min" -> {
                    minVal = tailTokens.getOrNull(i + 1)?.toLongOrNull()
                    i += 2
                }

                "max" -> {
                    maxVal = tailTokens.getOrNull(i + 1)?.toLongOrNull()
                    i += 2
                }

                "var" -> {
                    var j = i + 1
                    while (j < tailTokens.size && tailTokens[j] !in OPTION_KEYWORDS) {
                        j++
                    }
                    i = j
                }

                else -> i++
            }
        }

        return UciOptionSpec(
            name = name,
            type = type,
            defaultValue = defaultValue,
            min = minVal,
            max = maxVal,
        )
    }

    fun parseInfoLine(line: String): RawUciInfo? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("info ") || trimmed.startsWith("info string")) {
            return null
        }

        val tokens = trimmed.split(Regex("\\s+"))
        var depth = 0
        var seldepth = 0
        var multipv = 1
        var scoreCp: Int? = null
        var mate: Int? = null
        var isBound = false
        var nodes = 0L
        var nps = 0L
        var timeMs = 0L
        var wdl: WdlStats? = null
        var pv = emptyList<String>()

        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> {
                    depth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: depth
                    i += 2
                }

                "seldepth" -> {
                    seldepth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: seldepth
                    i += 2
                }

                "multipv" -> {
                    multipv = (tokens.getOrNull(i + 1)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                    i += 2
                }

                "nodes" -> {
                    nodes = tokens.getOrNull(i + 1)?.toLongOrNull() ?: nodes
                    i += 2
                }

                "nps" -> {
                    nps = tokens.getOrNull(i + 1)?.toLongOrNull() ?: nps
                    i += 2
                }

                "time" -> {
                    timeMs = tokens.getOrNull(i + 1)?.toLongOrNull() ?: timeMs
                    i += 2
                }

                "hashfull", "tbhits", "cpuload", "sbhits", "currmove", "currmovenumber" -> {
                    i += 2
                }

                "score" -> {
                    val kind = tokens.getOrNull(i + 1)
                    val value = tokens.getOrNull(i + 2)?.toIntOrNull()
                    if (kind == "cp" && value != null) {
                        scoreCp = value
                        mate = null
                        i += 3
                    } else if (kind == "mate" && value != null) {
                        mate = value
                        scoreCp = null
                        i += 3
                    } else {
                        i += 1
                    }
                    val boundTok = tokens.getOrNull(i)
                    if (boundTok == "lowerbound" || boundTok == "upperbound") {
                        isBound = true
                        i += 1
                    }
                }

                "wdl" -> {
                    val w = tokens.getOrNull(i + 1)?.toIntOrNull()
                    val d = tokens.getOrNull(i + 2)?.toIntOrNull()
                    val l = tokens.getOrNull(i + 3)?.toIntOrNull()
                    if (w != null && d != null && l != null) {
                        wdl = WdlStats(win = w, draw = d, loss = l)
                        i += 4
                    } else {
                        i += 1
                    }
                }

                "pv" -> {
                    if (i + 1 < tokens.size) {
                        pv = tokens.subList(i + 1, tokens.size).filter { it.isNotEmpty() }
                    }
                    break
                }

                else -> i++
            }
        }

        if (pv.isEmpty()) return null

        return RawUciInfo(
            depth = depth,
            seldepth = seldepth,
            multipv = multipv,
            scoreCp = scoreCp,
            mate = mate,
            isBound = isBound,
            nodes = nodes,
            nps = nps,
            timeMs = timeMs,
            wdl = wdl,
            pv = pv,
        )
    }

    fun parseBestMoveLine(line: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("bestmove ")) return null
        val tok = trimmed.removePrefix("bestmove ").trim().split(Regex("\\s+")).firstOrNull()
        if (tok.isNullOrEmpty() || tok == "(none)" || tok == "0000") return null
        return tok
    }

    /**
     * Converts side-to-move UCI scores & WDL into White's perspective (`scoreWhiteCp`,
     * `mateWhite`, and White-perspective `wdl`), matching desktop `uci_client.py`.
     */
    fun toWhitePerspectiveLine(raw: RawUciInfo, sideToMove: Int): AnalysisLine {
        val isBlackToMove = sideToMove == Piece.BLACK
        val scoreWhite = raw.scoreCp?.let { if (isBlackToMove) -it else it }
        val mateWhite = raw.mate?.let { if (isBlackToMove) -it else it }
        val whiteWdl = raw.wdl?.let {
            if (isBlackToMove) WdlStats(win = it.loss, draw = it.draw, loss = it.win) else it
        }
        return AnalysisLine(
            multipv = raw.multipv,
            move = raw.pv.first(),
            pv = raw.pv,
            scoreCp = raw.scoreCp,
            scoreWhiteCp = scoreWhite,
            mate = raw.mate,
            mateWhite = mateWhite,
            depth = raw.depth,
            seldepth = raw.seldepth,
            nodes = raw.nodes,
            nps = raw.nps,
            wdl = whiteWdl,
        )
    }

    private val OPTION_KEYWORDS = setOf("min", "max", "var", "default")
}
