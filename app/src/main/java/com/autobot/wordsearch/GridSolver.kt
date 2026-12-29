package com.autobot.wordsearch

import com.google.mlkit.vision.text.Text
import kotlin.math.abs

data class SwipeMove(val word: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float)
data class GridCenters(val rows: List<Float>, val cols: List<Float>)

object GridSolver {

    private val DIRS = arrayOf(
        intArrayOf(0, 1),   // Right
        intArrayOf(0, -1),  // Left
        intArrayOf(1, 0),   // Down
        intArrayOf(-1, 0),  // Up
        intArrayOf(1, 1),   // Down-Right
        intArrayOf(1, -1),  // Down-Left
        intArrayOf(-1, 1),  // Up-Right
        intArrayOf(-1, -1)  // Up-Left
    )

    private val SIMILAR_GROUPS = listOf("OQCG0D", "IL1JT", "MNHW", "EFB", "PRB8", "UVY", "S5Z2", "KX", "A4")

    fun extractGridCenters(visionText: Text?, screenW: Int, screenH: Int): GridCenters {
        if (visionText == null) return GridCenters(emptyList(), emptyList())
        val gridTop = screenH * 0.27f
        val gridBottom = screenH * 0.85f
        val xs = mutableListOf<Float>()
        val ys = mutableListOf<Float>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lBox = line.boundingBox ?: continue
                val cy = lBox.centerY().toFloat()
                if (cy !in gridTop..gridBottom) continue
                for (el in line.elements) {
                    val eBox = el.boundingBox ?: continue
                    if (eBox.height() < screenH * 0.014f || eBox.height() > screenH * 0.095f) continue
                    val symbols = el.symbols
                    if (symbols.isNotEmpty()) {
                        for (sym in symbols) {
                            val sBox = sym.boundingBox ?: continue
                            val ch = sym.text.firstOrNull()?.uppercaseChar() ?: continue
                            if (ch in 'A'..'Z' || ch in '0'..'9') {
                                xs.add(sBox.centerX().toFloat())
                                ys.add(sBox.centerY().toFloat())
                            }
                        }
                    } else {
                        val len = el.text.count { it.isLetterOrDigit() }
                        if (len <= 0) continue
                        val step = eBox.width().toFloat() / len
                        for (i in 0 until len) {
                            xs.add(eBox.left + step * (i + 0.5f))
                            ys.add(eBox.centerY().toFloat())
                        }
                    }
                }
            }
        }

        if (xs.size < 16) return GridCenters(emptyList(), emptyList())
        val rowCenters = keepLargestContiguous(clusterCenters(ys, screenH * 0.025f, 3), 1.85f)
        if (rowCenters.size < 4) return GridCenters(emptyList(), emptyList())

        val rTol = medianSpacing(rowCenters) * 0.5f
        val minY = rowCenters.first() - rTol
        val maxY = rowCenters.last() + rTol
        val filteredXs = xs.indices.filter { ys[it] in minY..maxY }.map { xs[it] }
        val colCenters = keepLargestContiguous(clusterCenters(filteredXs, screenW * 0.035f, 2), 1.85f)
        if (colCenters.size < 4) return GridCenters(emptyList(), emptyList())

        return GridCenters(rowCenters, colCenters)
    }

    fun computeMoves(
        puzzle: GeminiPuzzle,
        mlCenters: GridCenters,
        screenW: Int,
        screenH: Int,
        alreadySwiped: MutableSet<String>
    ): List<SwipeMove> {
        val rows = puzzle.gridRows
        if (rows.size < 4) return emptyList()
        val cCount = rows.groupingBy { it.length }.eachCount().maxByOrNull { it.value }?.key ?: return emptyList()
        if (cCount < 4) return emptyList()

        // Normalize rows to dominant column count
        val grid = rows.map { r ->
            when {
                r.length == cCount -> r
                r.length > cCount -> r.substring(0, cCount)
                else -> r.padEnd(cCount, '?')
            }
        }
        val rCount = grid.size

        // Choose exact pixel centers: ML Kit exact -> ML Kit edge interpolation -> Gemini box -> default portrait fallback
        val rowCoords: List<Float>
        val colCoords: List<Float>
        when {
            mlCenters.rows.size == rCount && mlCenters.cols.size == cCount -> {
                rowCoords = mlCenters.rows
                colCoords = mlCenters.cols
            }
            mlCenters.rows.size >= 2 && mlCenters.cols.size >= 2 -> {
                val rStep = (mlCenters.rows.last() - mlCenters.rows.first()) / (mlCenters.rows.size - 1)
                val cStep = (mlCenters.cols.last() - mlCenters.cols.first()) / (mlCenters.cols.size - 1)
                rowCoords = interpolate(mlCenters.rows.first() - rStep / 2f, mlCenters.rows.last() + rStep / 2f, rCount)
                colCoords = interpolate(mlCenters.cols.first() - cStep / 2f, mlCenters.cols.last() + cStep / 2f, cCount)
            }
            puzzle.box != null -> {
                val b = puzzle.box
                rowCoords = interpolate(b[0] * screenH, b[2] * screenH, rCount)
                colCoords = interpolate(b[1] * screenW, b[3] * screenW, cCount)
            }
            else -> {
                rowCoords = interpolate(screenH * 0.31f, screenH * 0.80f, rCount)
                colCoords = interpolate(screenW * 0.05f, screenW * 0.95f, cCount)
            }
        }

        val moves = mutableListOf<SwipeMove>()
        for (entry in puzzle.words) {
            val candidates = entry.split('|', ' ')
                .map { it.uppercase().replace(Regex("[^A-Z]"), "") }
                .filter { it.length >= 3 }
                .sortedByDescending { it.length }

            for (word in candidates) {
                val hit = findWord(word, grid, maxDiff = 0)
                    ?: (if (word.length >= 4) findWord(word, grid, maxDiff = 1) else null)
                if (hit != null) {
                    val key = "${hit[0]},${hit[1]}->${hit[2]},${hit[3]}"
                    if (alreadySwiped.add(key)) {
                        moves.add(
                            SwipeMove(
                                word = word,
                                x1 = colCoords[hit[1]],
                                y1 = rowCoords[hit[0]],
                                x2 = colCoords[hit[3]],
                                y2 = rowCoords[hit[2]]
                            )
                        )
                    }
                    break
                }
            }
        }
        return moves
    }

    private fun findWord(word: String, grid: List<String>, maxDiff: Int): IntArray? {
        val rCount = grid.size
        val cCount = grid[0].length
        val len = word.length
        var best: IntArray? = null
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
                        val gc = grid[r + d[0] * k][c + d[1] * k]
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
                        best = intArrayOf(r, c, er, ec)
                        if (penalty == 0.0) return best
                    }
                }
            }
        }
        return best
    }

    private fun charPenalty(a: Char, b: Char): Double {
        if (a == b) return 0.0
        for (g in SIMILAR_GROUPS) {
            if (g.contains(a) && g.contains(b)) return 0.45
        }
        return 1.0
    }

    private fun interpolate(start: Float, end: Float, count: Int): List<Float> {
        if (count <= 0) return emptyList()
        val step = (end - start) / count
        return List(count) { i -> start + step * (i + 0.5f) }
    }

    private fun clusterCenters(values: List<Float>, tol: Float, minCount: Int): List<Float> {
        if (values.isEmpty()) return emptyList()
        val sorted = values.sorted()
        val clusters = mutableListOf<MutableList<Float>>()
        for (v in sorted) {
            val last = clusters.lastOrNull()
            if (last != null && abs(last.average().toFloat() - v) <= tol) {
                last.add(v)
            } else {
                clusters.add(mutableListOf(v))
            }
        }
        return clusters.filter { it.size >= minCount }.map { it.average().toFloat() }.sorted()
    }

    private fun medianSpacing(sorted: List<Float>): Float {
        if (sorted.size < 2) return 0f
        val gaps = (1 until sorted.size).map { sorted[it] - sorted[it - 1] }.sorted()
        return gaps[gaps.size / 2]
    }

    private fun keepLargestContiguous(sorted: List<Float>, maxGapFactor: Float): List<Float> {
        if (sorted.size < 3) return sorted
        val med = medianSpacing(sorted)
        if (med <= 1f) return sorted
        val groups = mutableListOf<MutableList<Float>>()
        var cur = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            if (sorted[i] - sorted[i - 1] <= med * maxGapFactor) {
                cur.add(sorted[i])
            } else {
                groups.add(cur)
                cur = mutableListOf(sorted[i])
            }
        }
        groups.add(cur)
        return groups.maxByOrNull { it.size } ?: sorted
    }
}
