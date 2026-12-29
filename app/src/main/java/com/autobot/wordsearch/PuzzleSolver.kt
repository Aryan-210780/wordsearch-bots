package com.autobot.wordsearch

import android.graphics.PointF
import com.google.mlkit.vision.text.Text
import kotlin.math.abs

data class SwipeMove(val word: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float)
data class GridCell(val ch: Char, val cx: Float, val cy: Float)

object PuzzleSolver {

    private val DIRS = arrayOf(
        intArrayOf(0, 1), intArrayOf(0, -1),
        intArrayOf(1, 0), intArrayOf(-1, 0),
        intArrayOf(1, 1), intArrayOf(1, -1),
        intArrayOf(-1, 1), intArrayOf(-1, -1)
    )

    private val IGNORE_WORDS = setOf(
        "LEVEL", "SOLVED", "PLAYERS", "GET", "HINT", "HINTS", "NEXT",
        "PLAY", "CONTINUE", "SKIP", "CLOSE", "DONE", "SHOP", "STORE",
        "SETTINGS", "DAILY", "REWARD", "CLAIM", "COLLECT", "BONUS",
        "WORD", "SEARCH", "EXPLORER", "START", "STOP", "WORDS", "THE",
        "AND", "FOR", "THINGS", "TO", "RIDE", "GREAT", "AWESOME", "AMAZING"
    )

    private val ACTION_BUTTONS = setOf(
        "NEXT", "CONTINUE", "PLAY", "COLLECT", "CLAIM", "OK", "NO THANKS", "LATER", "SKIP"
    )

    private val SIMILAR_GROUPS = listOf("OQCG0D", "IL1JT", "MNHW", "EFB", "PRB8", "UVY", "S5Z2", "KX", "A4")

    private fun normalizeChar(raw: Char): Char {
        return when (raw.uppercaseChar()) {
            '0' -> 'O'
            '1', '|' -> 'I'
            '5' -> 'S'
            '8' -> 'B'
            '2' -> 'Z'
            '4' -> 'A'
            else -> raw.uppercaseChar()
        }
    }

    private fun charPenalty(a: Char, b: Char): Double {
        if (a == b) return 0.0
        for (g in SIMILAR_GROUPS) {
            if (g.contains(a) && g.contains(b)) return 0.45
        }
        return 1.0
    }

    fun findActionButton(visionText: Text, screenW: Int, screenH: Int): PointF? {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "")
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.12f) continue
                if (ACTION_BUTTONS.any { txt == it || txt.startsWith("$it ") }) {
                    return PointF(box.centerX().toFloat(), box.centerY().toFloat())
                }
            }
        }
        return null
    }

    fun solve(visionText: Text, screenW: Int, screenH: Int): List<SwipeMove> {
        val wordBankTop = screenH * 0.14f
        val wordBankBottom = screenH * 0.34f
        val gridTop = screenH * 0.30f
        val gridBottom = screenH * 0.86f

        val targetWords = linkedSetOf<String>()
        val rawCells = mutableListOf<GridCell>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lBox = line.boundingBox ?: continue
                val cy = lBox.centerY().toFloat()

                // Collect target words from upper white panel
                if (cy in wordBankTop..wordBankBottom) {
                    for (el in line.elements) {
                        val cleaned = el.text.map { normalizeChar(it) }
                            .filter { it in 'A'..'Z' }
                            .joinToString("")
                        if (cleaned.length >= 3 && cleaned !in IGNORE_WORDS) {
                            targetWords.add(cleaned)
                        }
                    }
                }

                // Collect individual letters from main grid
                if (cy in gridTop..gridBottom) {
                    for (el in line.elements) {
                        val eBox = el.boundingBox ?: continue
                        if (eBox.height() < screenH * 0.015f || eBox.height() > screenH * 0.09f) continue
                        val symbols = el.symbols
                        if (symbols.isNotEmpty()) {
                            for (sym in symbols) {
                                val sBox = sym.boundingBox ?: continue
                                val ch = sym.text.firstOrNull()?.let { normalizeChar(it) } ?: continue
                                if (ch in 'A'..'Z') {
                                    rawCells.add(GridCell(ch, sBox.centerX().toFloat(), sBox.centerY().toFloat()))
                                }
                            }
                        } else {
                            val txt = el.text.map { normalizeChar(it) }.filter { it in 'A'..'Z' }
                            if (txt.isEmpty()) continue
                            val step = eBox.width().toFloat() / txt.size
                            txt.forEachIndexed { idx, ch ->
                                rawCells.add(GridCell(ch, eBox.left + step * (idx + 0.5f), eBox.centerY().toFloat()))
                            }
                        }
                    }
                }
            }
        }

        if (targetWords.isEmpty() || rawCells.size < 16) return emptyList()

        // Cluster rawCells into rows by Y-coordinate
        rawCells.sortBy { it.cy }
        val rowTol = screenH * 0.028f
        val rows = mutableListOf<MutableList<GridCell>>()
        for (cell in rawCells) {
            val match = rows.firstOrNull { r -> abs(r[0].cy - cell.cy) <= rowTol }
            if (match != null) match.add(cell) else rows.add(mutableListOf(cell))
        }

        // Deduplicate closely overlapping cells in same row & sort by X
        val colTol = screenW * 0.04f
        val cleanRows = rows.map { row ->
            row.sortBy { it.cx }
            val dedup = mutableListOf<GridCell>()
            for (c in row) {
                if (dedup.isEmpty() || abs(dedup.last().cx - c.cx) > colTol) {
                    dedup.add(c)
                }
            }
            dedup
        }.filter { it.size >= 4 }

        if (cleanRows.size < 4) return emptyList()

        // Find dominant column count (mode) to reject noisy header/footer rows
        val modeCols = cleanRows.groupingBy { it.size }.eachCount().maxByOrNull { it.value }?.key ?: return emptyList()
        val grid = cleanRows.filter { it.size == modeCols }
        if (grid.size < 4) return emptyList()

        val moves = mutableListOf<SwipeMove>()
        for (word in targetWords) {
            val exact = findWord(word, grid, 0)
            if (exact != null) {
                moves.add(exact)
                continue
            }
            val maxDiff = when {
                word.length >= 7 -> 2
                word.length >= 4 -> 1
                else -> 0
            }
            if (maxDiff > 0) {
                val fuzzy = findWord(word, grid, maxDiff)
                if (fuzzy != null) moves.add(fuzzy)
            }
        }
        return moves
    }

    private fun findWord(word: String, grid: List<List<GridCell>>, maxDiff: Int): SwipeMove? {
        val rCount = grid.size
        val cCount = grid[0].size
        val len = word.length
        var bestMove: SwipeMove? = null
        var bestPenalty = Double.MAX_VALUE

        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                for (d in DIRS) {
                    val er = r + d[0] * (len - 1)
                    val ec = c + d[1] * (len - 1)
                    if (er !in 0 until rCount || ec !in 0 until cCount) continue

                    var diffs = 0
                    var penalty = 0.0
                    for (k in 0 until len) {
                        val gc = grid[r + d[0] * k][c + d[1] * k].ch
                        val wc = word[k]
                        if (gc != wc) {
                            diffs++
                            if (diffs > maxDiff) {
                                penalty = 999.0
                                break
                            }
                            penalty += charPenalty(gc, wc)
                        }
                    }
                    if (penalty < 999.0 && penalty < bestPenalty) {
                        bestPenalty = penalty
                        val start = grid[r][c]
                        val end = grid[er][ec]
                        bestMove = SwipeMove(word, start.cx, start.cy, end.cx, end.cy)
                        if (penalty == 0.0) return bestMove
                    }
                }
            }
        }
        return bestMove
    }
}
