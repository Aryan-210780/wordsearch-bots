package com.autobot.wordsearch

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import com.google.mlkit.vision.text.Text
import kotlin.math.abs

data class SwipeMove(val word: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float)
data class ParsedGrid(
    val rows: List<String>,
    val rowCenters: List<Float>,
    val colCenters: List<Float>
) {
    val isValid: Boolean get() = rows.size >= 4 && rowCenters.size == rows.size && colCenters.size >= 4
}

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

    private val COMPLETE_KEYWORDS = listOf(
        "LEVEL COMPLETE", "LEVEL CLEARED", "NEXT LEVEL", "GREAT",
        "AWESOME", "AMAZING", "EXCELLENT", "WELL DONE", "PERFECT",
        "CONGRATULATIONS", "SUPERB", "FANTASTIC", "BRILLIANT", "MAGNIFICENT"
    )

    private val ACTION_BUTTONS = setOf(
        "NEXT", "CONTINUE", "PLAY", "COLLECT", "CLAIM", "OK",
        "NO THANKS", "NOT NOW", "LATER", "SKIP", "CLOSE",
        "GOT IT", "ACCEPT", "TAP TO CONTINUE", "DONE"
    )

    fun isLevelComplete(visionText: Text?, screenH: Int): Boolean {
        if (visionText == null) return false
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.10f) continue
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "")
                if (COMPLETE_KEYWORDS.any { txt.contains(it) }) return true
            }
        }
        return false
    }

    fun findActionButton(visionText: Text?, screenH: Int): PointF? {
        if (visionText == null) return null
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.12f) continue
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "")
                if (ACTION_BUTTONS.any { txt == it || txt.startsWith("$it ") }) {
                    return PointF(box.centerX().toFloat(), box.centerY().toFloat())
                }
            }
        }
        return null
    }

    private val SIMILAR_GROUPS = listOf("OQCG0D", "IL1JT", "MNHW", "EFB", "PRB8", "UVY", "S5Z2", "KX", "A4")

    /**
     * Converts dark black grid letters to pure black and washes out colored highlight bars to pure white.
     */
    fun cleanBitmapForOcr(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val topY = (h * 0.25f).toInt().coerceIn(0, h)
        val botY = (h * 0.87f).toInt().coerceIn(topY, h)
        val startIdx = topY * w
        val endIdx = botY * w

        for (i in startIdx until endIdx) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (77 * r + 150 * g + 29 * b) shr 8
            pixels[i] = if (lum < 122) Color.BLACK else Color.WHITE
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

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

    private data class RawCell(val ch: Char, val cx: Float, val cy: Float)

    fun extractParsedGrid(visionText: Text?, screenW: Int, screenH: Int): ParsedGrid {
        if (visionText == null) return ParsedGrid(emptyList(), emptyList(), emptyList())
        val gridTop = screenH * 0.27f
        val gridBottom = screenH * 0.85f
        val rawCells = mutableListOf<RawCell>()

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
                            val ch = sym.text.firstOrNull()?.let { normalizeChar(it) } ?: continue
                            if (ch in 'A'..'Z') {
                                rawCells.add(RawCell(ch, sBox.centerX().toFloat(), sBox.centerY().toFloat()))
                            }
                        }
                    } else {
                        val txt = el.text.map { normalizeChar(it) }.filter { it in 'A'..'Z' }
                        if (txt.isEmpty()) continue
                        val step = eBox.width().toFloat() / txt.size
                        txt.forEachIndexed { idx, ch ->
                            rawCells.add(RawCell(ch, eBox.left + step * (idx + 0.5f), eBox.centerY().toFloat()))
                        }
                    }
                }
            }
        }

        if (rawCells.size < 16) return ParsedGrid(emptyList(), emptyList(), emptyList())
        val rowCenters = keepLargestContiguous(clusterCenters(rawCells.map { it.cy }, screenH * 0.025f, 3), 1.85f)
        if (rowCenters.size < 4) return ParsedGrid(emptyList(), emptyList(), emptyList())

        val rTol = medianSpacing(rowCenters) * 0.48f
        val minY = rowCenters.first() - rTol
        val maxY = rowCenters.last() + rTol
        val filtered = rawCells.filter { it.cy in minY..maxY }
        val colCenters = keepLargestContiguous(clusterCenters(filtered.map { it.cx }, screenW * 0.035f, 2), 1.85f)
        if (colCenters.size < 4) return ParsedGrid(emptyList(), emptyList(), emptyList())

        val cTol = medianSpacing(colCenters) * 0.48f
        val rCount = rowCenters.size
        val cCount = colCenters.size
        val chars = Array(rCount) { CharArray(cCount) { '?' } }
        val dists = Array(rCount) { FloatArray(cCount) { Float.MAX_VALUE } }

        for (cell in filtered) {
            val r = nearestIndex(rowCenters, cell.cy)
            val c = nearestIndex(colCenters, cell.cx)
            val dy = abs(rowCenters[r] - cell.cy)
            val dx = abs(colCenters[c] - cell.cx)
            if (dy <= rTol && dx <= cTol) {
                val d2 = dx * dx + dy * dy
                if (d2 < dists[r][c]) {
                    dists[r][c] = d2
                    chars[r][c] = cell.ch
                }
            }
        }

        val rows = chars.map { String(it) }
        return ParsedGrid(rows, rowCenters, colCenters)
    }

    fun computeMoves(
        puzzle: GeminiPuzzle,
        ocrGrid: ParsedGrid,
        screenW: Int,
        screenH: Int,
        swipeCounts: MutableMap<String, Int>,
        maxAttemptsPerCoord: Int = 2
    ): List<SwipeMove> {
        val gemRows = puzzle.gridRows
        val gemValid = gemRows.size >= 4
        val gemCols = if (gemValid) {
            gemRows.groupingBy { it.length }.eachCount().maxByOrNull { it.value }?.key ?: 0
        } else 0
        val normGem = if (gemValid && gemCols >= 4) {
            gemRows.map { r ->
                when {
                    r.length == gemCols -> r
                    r.length > gemCols -> r.substring(0, gemCols)
                    else -> r.padEnd(gemCols, '?')
                }
            }
        } else emptyList()

        // Decide coordinate mapping for OCR grid vs Gemini grid
        fun coordsFor(rCount: Int, cCount: Int): Pair<List<Float>, List<Float>> {
            return when {
                ocrGrid.isValid && ocrGrid.rowCenters.size == rCount && ocrGrid.colCenters.size == cCount ->
                    ocrGrid.rowCenters to ocrGrid.colCenters
                ocrGrid.rowCenters.size >= 2 && ocrGrid.colCenters.size >= 2 -> {
                    val rStep = (ocrGrid.rowCenters.last() - ocrGrid.rowCenters.first()) / (ocrGrid.rowCenters.size - 1)
                    val cStep = (ocrGrid.colCenters.last() - ocrGrid.colCenters.first()) / (ocrGrid.colCenters.size - 1)
                    interpolate(ocrGrid.rowCenters.first() - rStep / 2f, ocrGrid.rowCenters.last() + rStep / 2f, rCount) to
                        interpolate(ocrGrid.colCenters.first() - cStep / 2f, ocrGrid.colCenters.last() + cStep / 2f, cCount)
                }
                puzzle.box != null -> {
                    val b = puzzle.box
                    interpolate(b[0] * screenH, b[2] * screenH, rCount) to
                        interpolate(b[1] * screenW, b[3] * screenW, cCount)
                }
                else -> {
                    interpolate(screenH * 0.31f, screenH * 0.80f, rCount) to
                        interpolate(screenW * 0.05f, screenW * 0.95f, cCount)
                }
            }
        }

        val ocrCoords = if (ocrGrid.isValid) coordsFor(ocrGrid.rows.size, ocrGrid.colCenters.size) else null
        val gemCoords = if (normGem.isNotEmpty()) coordsFor(normGem.size, normGem[0].length) else null
        if (ocrCoords == null && gemCoords == null) return emptyList()

        val moves = mutableListOf<SwipeMove>()
        val addedThisBatch = hashSetOf<String>()

        for (entry in puzzle.words) {
            val candidates = entry.split('|', ',', ' ')
                .map { it.uppercase().replace(Regex("[^A-Z]"), "") }
                .filter { it.length >= 3 }
                .distinct()
                .sortedByDescending { it.length }

            val isAmbiguous = entry.contains('|')
            val maxHitsForEntry = if (isAmbiguous) 3 else 1
            var hitsAdded = 0

            for (word in candidates) {
                var hit: IntArray? = null
                var usedCoords: Pair<List<Float>, List<Float>>? = null

                // 1. Exact in OCR grid
                if (ocrGrid.isValid) {
                    hit = findWord(word, ocrGrid.rows, maxDiff = 0, maxWild = 0)
                    if (hit != null) usedCoords = ocrCoords
                }
                // 2. Exact in Gemini grid
                if (hit == null && normGem.isNotEmpty()) {
                    hit = findWord(word, normGem, maxDiff = 0, maxWild = 0)
                    if (hit != null) usedCoords = gemCoords
                }
                // 3. Fuzzy in OCR grid (allows '?' wildcards + 1-2 OCR slips)
                if (hit == null && ocrGrid.isValid) {
                    val md = when { word.length >= 7 -> 2; word.length >= 4 -> 1; else -> 0 }
                    val mw = when { word.length >= 6 -> 2; word.length >= 3 -> 1; else -> 0 }
                    hit = findWord(word, ocrGrid.rows, maxDiff = md, maxWild = mw)
                    if (hit != null) usedCoords = ocrCoords
                }
                // 4. Fuzzy in Gemini grid
                if (hit == null && normGem.isNotEmpty() && word.length >= 4) {
                    val md = if (word.length >= 7) 2 else 1
                    hit = findWord(word, normGem, maxDiff = md, maxWild = 1)
                    if (hit != null) usedCoords = gemCoords
                }

                if (hit != null && usedCoords != null) {
                    val key = "${hit[0]},${hit[1]}->${hit[2]},${hit[3]}"
                    val prev = swipeCounts[key] ?: 0
                    if (prev < maxAttemptsPerCoord && addedThisBatch.add(key)) {
                        swipeCounts[key] = prev + 1
                        moves.add(
                            SwipeMove(
                                word = word,
                                x1 = usedCoords.second[hit[1]],
                                y1 = usedCoords.first[hit[0]],
                                x2 = usedCoords.second[hit[3]],
                                y2 = usedCoords.first[hit[2]]
                            )
                        )
                    }
                    hitsAdded++
                    if (hitsAdded >= maxHitsForEntry) break
                }
            }
        }
        return moves
    }

    private fun findWord(word: String, grid: List<String>, maxDiff: Int, maxWild: Int): IntArray? {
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
                    var wilds = 0
                    var penalty = 0.0
                    for (k in 0 until len) {
                        val gc = grid[r + d[0] * k][c + d[1] * k]
                        val wc = word[k]
                        if (gc == '?') {
                            wilds++
                            if (wilds > maxWild) { penalty = 999.0; break }
                            penalty += 0.35
                        } else if (gc != wc) {
                            diffs++
                            if (diffs > maxDiff) { penalty = 999.0; break }
                            penalty += charPenalty(gc, wc)
                        }
                    }
                    val matched = len - diffs - wilds
                    val minMatched = if (len <= 3) 2 else (len - 2).coerceAtLeast(3)
                    if (penalty < 999.0 && matched >= minMatched && penalty < bestPenalty) {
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

    private fun nearestIndex(sorted: List<Float>, target: Float): Int {
        var bestIdx = 0
        var bestDist = abs(sorted[0] - target)
        for (i in 1 until sorted.size) {
            val d = abs(sorted[i] - target)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }
}
