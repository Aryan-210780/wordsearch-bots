package com.autobot.wordsearch

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs

data class SwipeMove(val word: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float)
data class GridCell(val ch: Char, val cx: Float, val cy: Float, val highlighted: Boolean = false)
data class SolveResult(
    val moves: List<SwipeMove>,
    val unsolvedWords: List<String>,
    val gridDetected: Boolean,
    val hasHiddenOrImageClues: Boolean,
    val rowCenters: List<Float>,
    val colCenters: List<Float>,
    val grid: Array<Array<GridCell>>
)

private data class ScoredMove(val key: String, val score: Int, val move: SwipeMove)

object PuzzleSolver {

    private val DIRS = arrayOf(
        intArrayOf(0, 1),   // Right
        intArrayOf(1, 0),   // Down
        intArrayOf(1, 1),   // Down-Right
        intArrayOf(1, -1),  // Down-Left
        intArrayOf(0, -1),  // Left
        intArrayOf(-1, 0),  // Up
        intArrayOf(-1, -1), // Up-Left
        intArrayOf(-1, 1)   // Up-Right
    )

    private val IGNORE_WORDS = setOf(
        "LEVEL", "SOLVED", "PLAYERS", "GET", "HINT", "HINTS", "NEXT",
        "PLAY", "CONTINUE", "SKIP", "CLOSE", "DONE", "SHOP", "STORE",
        "SETTINGS", "DAILY", "REWARD", "CLAIM", "COLLECT", "BONUS",
        "WORD", "SEARCH", "EXPLORER", "START", "STOP", "WORDS", "THE",
        "AND", "FOR", "GREAT", "AWESOME", "AMAZING", "EXCELLENT",
        "PERFECT", "WELL", "COMPLETE", "COMPLETED", "CLEARED", "FREE",
        "COINS", "WATCH", "VIDEO", "THANKS", "LATER", "NOW", "OUR",
        "WORLD", "SWEEP", "SCAN", "CHECK"
    )

    private val COMPLETE_KEYWORDS = listOf(
        "LEVEL COMPLETE", "LEVEL CLEARED", "NEXT LEVEL", "GREAT",
        "AWESOME", "AMAZING", "EXCELLENT", "WELL DONE", "PERFECT",
        "CONGRATULATIONS", "SUPERB", "FANTASTIC", "BRILLIANT"
    )

    private val ACTION_BUTTONS = setOf(
        "NEXT", "CONTINUE", "PLAY", "COLLECT", "CLAIM", "OK",
        "NO THANKS", "NOT NOW", "LATER", "SKIP", "CLOSE",
        "GOT IT", "ACCEPT", "TAP TO CONTINUE", "DONE"
    )

    private val SIMILAR_GROUPS = listOf("OQCG0D", "IL1JT", "MNHW", "EFB", "PRB8", "UVY", "S5Z2", "KX", "A4")

    fun cleanBitmapForOcr(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val topY = (h * 0.08f).toInt().coerceIn(0, h)
        val botY = (h * 0.90f).toInt().coerceIn(topY, h)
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

    private fun charPenalty(a: Char, b: Char): Double {
        if (a == b) return 0.0
        for (g in SIMILAR_GROUPS) {
            if (g.contains(a) && g.contains(b)) return 0.45
        }
        return 1.0
    }

    /**
     * Detects whether a cell in the grid is already covered by a colored highlight bar.
     * Samples a small ring around the cell center (skipping the black letter strokes).
     */
    private fun isCellHighlighted(bitmap: Bitmap, cx: Float, cy: Float, radius: Int): Boolean {
        val r = radius.coerceIn(6, 28)
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val bw = bitmap.width
        val bh = bitmap.height
        var colored = 0
        var checked = 0

        val offsets = arrayOf(
            intArrayOf(-r, -r), intArrayOf(0, -r), intArrayOf(r, -r),
            intArrayOf(-r, 0),                     intArrayOf(r, 0),
            intArrayOf(-r, r),  intArrayOf(0, r),  intArrayOf(r, r)
        )
        for (o in offsets) {
            val px = (x0 + o[0]).coerceIn(0, bw - 1)
            val py = (y0 + o[1]).coerceIn(0, bh - 1)
            val p = bitmap.getPixel(px, py)
            val red = (p shr 16) and 0xFF
            val grn = (p shr 8) and 0xFF
            val blu = p and 0xFF
            val maxC = maxOf(red, grn, blu)
            val minC = minOf(red, grn, blu)
            val sat = maxC - minC
            val lum = (77 * red + 150 * grn + 29 * blu) shr 8
            // Skip black letter pixels
            if (lum > 110) {
                checked++
                if (sat > 38 || lum < 225) {
                    colored++
                }
            }
        }
        return checked >= 3 && colored >= (checked * 0.55f)
    }

    /**
     * Checks if the word bank panel still contains colorful icons (photo-clue levels)
     * or gold coin bars (hidden-word levels like Level 39).
     */
    private fun detectHiddenOrImageClues(bitmap: Bitmap, screenW: Int, screenH: Int): Boolean {
        val left = (screenW * 0.12f).toInt().coerceIn(0, bitmap.width - 1)
        val right = (screenW * 0.88f).toInt().coerceIn(left + 1, bitmap.width)
        val top = (screenH * 0.175f).toInt().coerceIn(0, bitmap.height - 1)
        val bottom = (screenH * 0.275f).toInt().coerceIn(top + 1, bitmap.height)
        val w = right - left
        val h = bottom - top
        if (w < 20 || h < 10) return false

        val stepX = (w / 45).coerceAtLeast(2)
        val stepY = (h / 18).coerceAtLeast(2)
        var total = 0
        var saturated = 0

        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val p = bitmap.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                total++
                if (maxC - minC > 55) {
                    saturated++
                }
                x += stepX
            }
            y += stepY
        }
        return total > 0 && (saturated.toFloat() / total.toFloat()) > 0.018f
    }

    private fun isWordFaded(bitmap: Bitmap, box: Rect): Boolean {
        val left = box.left.coerceIn(0, bitmap.width - 1)
        val top = box.top.coerceIn(0, bitmap.height - 1)
        val right = box.right.coerceIn(left + 1, bitmap.width)
        val bottom = box.bottom.coerceIn(top + 1, bitmap.height)
        val w = right - left
        val h = bottom - top
        if (w < 4 || h < 4) return false

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, left, top, w, h)

        val stepX = (w / 20).coerceAtLeast(1)
        val stepY = (h / 10).coerceAtLeast(1)

        var total = 0
        var darkCount = 0
        var brightSum = 0L
        var brightCount = 0

        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val p = pixels[rowOff + x]
                val lum = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
                total++
                if (lum > 195) {
                    brightSum += lum
                    brightCount++
                }
                if (lum < 115) {
                    darkCount++
                }
                x += stepX
            }
            y += stepY
        }

        if (total == 0) return false
        val bgLum = if (brightCount > 0) brightSum / brightCount else 235L
        if (bgLum < 160L) return false

        return (darkCount.toFloat() / total.toFloat()) < 0.028f
    }

    fun isLevelComplete(visionText: Text, screenH: Int): Boolean {
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.10f) continue
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "")
                if (COMPLETE_KEYWORDS.any { txt.contains(it) }) {
                    return true
                }
            }
        }
        return false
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

    fun solve(visionText: Text, originalBitmap: Bitmap, screenW: Int, screenH: Int): SolveResult {
        val wordBankTop = screenH * 0.16f
        val wordBankBottom = screenH * 0.29f
        val gridTop = screenH * 0.29f
        val gridBottom = screenH * 0.84f

        val targetWords = linkedSetOf<String>()
        val rawCells = mutableListOf<GridCell>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lBox = line.boundingBox ?: continue
                val cy = lBox.centerY().toFloat()

                if (cy in wordBankTop..wordBankBottom) {
                    for (el in line.elements) {
                        val eBox = el.boundingBox ?: continue
                        val cleaned = el.text.map { normalizeChar(it) }
                            .filter { it in 'A'..'Z' }
                            .joinToString("")
                        if (cleaned.length >= 3 && cleaned !in IGNORE_WORDS) {
                            if (!isWordFaded(originalBitmap, eBox)) {
                                targetWords.add(cleaned)
                            }
                        }
                    }
                }

                if (cy in gridTop..gridBottom) {
                    for (el in line.elements) {
                        val eBox = el.boundingBox ?: continue
                        if (eBox.height() < screenH * 0.015f || eBox.height() > screenH * 0.095f) continue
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

        if (rawCells.size < 16) {
            return SolveResult(emptyList(), targetWords.toList(), false, false, emptyList(), emptyList(), emptyArray())
        }

        val rowCenters = clusterCenters(rawCells.map { it.cy }, screenH * 0.025f, minCount = 3)
        val mainRowCenters = keepLargestContiguous(rowCenters, maxGapFactor = 1.85f)
        if (mainRowCenters.size < 4) {
            return SolveResult(emptyList(), targetWords.toList(), false, false, emptyList(), emptyList(), emptyArray())
        }

        val rowSpacing = if (mainRowCenters.size >= 2) medianSpacing(mainRowCenters) else screenH * 0.06f
        val rowTol = rowSpacing * 0.48f
        val minY = mainRowCenters.first() - rowTol
        val maxY = mainRowCenters.last() + rowTol
        val gridCells = rawCells.filter { it.cy in minY..maxY }

        val colCenters = clusterCenters(gridCells.map { it.cx }, screenW * 0.035f, minCount = 2)
        val mainColCenters = keepLargestContiguous(colCenters, maxGapFactor = 1.85f)
        if (mainColCenters.size < 4) {
            return SolveResult(emptyList(), targetWords.toList(), false, false, emptyList(), emptyList(), emptyArray())
        }

        val colSpacing = if (mainColCenters.size >= 2) medianSpacing(mainColCenters) else screenW * 0.09f
        val colTol = colSpacing * 0.48f
        val sampleRadius = (minOf(rowSpacing, colSpacing) * 0.30f).toInt()

        val rCount = mainRowCenters.size
        val cCount = mainColCenters.size
        val grid = Array(rCount) { r ->
            Array(cCount) { c ->
                val cx = mainColCenters[c]
                val cy = mainRowCenters[r]
                val hl = isCellHighlighted(originalBitmap, cx, cy, sampleRadius)
                GridCell('?', cx, cy, hl)
            }
        }
        val distGrid = Array(rCount) { FloatArray(cCount) { Float.MAX_VALUE } }

        for (cell in gridCells) {
            val r = nearestIndex(mainRowCenters, cell.cy)
            val c = nearestIndex(mainColCenters, cell.cx)
            val dy = abs(mainRowCenters[r] - cell.cy)
            val dx = abs(mainColCenters[c] - cell.cx)
            if (dy <= rowTol && dx <= colTol) {
                val dist = dx * dx + dy * dy
                if (dist < distGrid[r][c]) {
                    distGrid[r][c] = dist
                    grid[r][c] = GridCell(cell.ch, cell.cx, cell.cy, grid[r][c].highlighted)
                }
            }
        }

        val hasHidden = detectHiddenOrImageClues(originalBitmap, screenW, screenH)

        if (targetWords.isEmpty()) {
            return SolveResult(emptyList(), emptyList(), true, hasHidden, mainRowCenters, mainColCenters, grid)
        }

        val moves = mutableListOf<SwipeMove>()
        for (word in targetWords) {
            val exact = findWord(word, grid, maxDiff = 0, maxWildcards = 0)
            if (exact != null) {
                moves.add(exact)
                continue
            }
            val maxDiff = when {
                word.length >= 7 -> 2
                word.length >= 4 -> 1
                else -> 0
            }
            val maxWild = when {
                word.length >= 6 -> 2
                word.length >= 3 -> 1
                else -> 0
            }
            val fuzzy = findWord(word, grid, maxDiff = maxDiff, maxWildcards = maxWild)
            if (fuzzy != null) moves.add(fuzzy)
        }
        return SolveResult(moves, targetWords.toList(), true, hasHidden, mainRowCenters, mainColCenters, grid)
    }

    /**
     * Scans ALL 8 directions across the grid against the full 170k+ offline dictionary.
     * Ranked by: unhighlighted cells count -> common English word -> total length.
     * On a 9x8 grid this runs in < 5ms!
     */
    fun findDictionaryBatch(
        grid: Array<Array<GridCell>>,
        alreadyTried: MutableSet<String>,
        batchSize: Int = 18
    ): List<SwipeMove> {
        if (!DictionaryManager.isLoaded || DictionaryManager.wordCount() == 0) return emptyList()
        val rCount = grid.size
        if (rCount < 4) return emptyList()
        val cCount = grid[0].size
        if (cCount < 4) return emptyList()

        val scored = mutableListOf<ScoredMove>()
        val seenInBatch = hashSetOf<String>()
        val sb = StringBuilder(14)

        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                for (d in DIRS) {
                    sb.setLength(0)
                    var unhighlighted = 0
                    var cr = r
                    var cc = c
                    var step = 0
                    while (cr in 0 until rCount && cc in 0 until cCount && step < 14) {
                        val cell = grid[cr][cc]
                        if (cell.ch == '?') break
                        sb.append(cell.ch)
                        if (!cell.highlighted) unhighlighted++
                        step++
                        if (step >= 3 && unhighlighted > 0) {
                            val word = sb.toString()
                            if (DictionaryManager.isWord(word)) {
                                val key = "D_$r,$c->$cr,$cc"
                                if (key !in alreadyTried && seenInBatch.add(key)) {
                                    val commonBonus = if (DictionaryManager.isCommon(word)) 60 else 0
                                    val allCleanBonus = if (unhighlighted == step) 40 else 0
                                    val score = unhighlighted * 100 + step * 25 + commonBonus + allCleanBonus
                                    val start = grid[r][c]
                                    val end = grid[cr][cc]
                                    scored.add(ScoredMove(key, score, SwipeMove(word, start.cx, start.cy, end.cx, end.cy)))
                                }
                            }
                        }
                        cr += d[0]
                        cc += d[1]
                    }
                }
            }
        }

        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.score }

        val out = mutableListOf<SwipeMove>()
        for (item in scored) {
            if (alreadyTried.add(item.key)) {
                out.add(item.move)
                if (out.size >= batchSize) break
            }
        }
        return out
    }

    /**
     * 1-letter OCR-error tolerant dictionary scan for lengths >= 5 (only used if exact dictionary
     * batch misses a word due to a single misread letter like O/Q or '?').
     */
    fun findFuzzyDictionaryBatch(
        grid: Array<Array<GridCell>>,
        alreadyTried: MutableSet<String>,
        batchSize: Int = 18
    ): List<SwipeMove> {
        if (!DictionaryManager.isLoaded || DictionaryManager.commonWords.isEmpty()) return emptyList()
        val rCount = grid.size
        if (rCount < 4) return emptyList()
        val cCount = grid[0].size
        if (cCount < 4) return emptyList()

        val scored = mutableListOf<ScoredMove>()
        val seenInBatch = hashSetOf<String>()
        val sb = StringBuilder(12)

        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                for (d in DIRS) {
                    sb.setLength(0)
                    var unhighlighted = 0
                    var wilds = 0
                    var wildIdx = -1
                    var cr = r
                    var cc = c
                    var step = 0
                    while (cr in 0 until rCount && cc in 0 until cCount && step < 12) {
                        val cell = grid[cr][cc]
                        if (cell.ch == '?') {
                            wilds++
                            wildIdx = step
                            if (wilds > 1) break
                        }
                        sb.append(cell.ch)
                        if (!cell.highlighted) unhighlighted++
                        step++
                        if (step >= 5 && unhighlighted >= 2) {
                            val raw = sb.toString()
                            val key = "F_$r,$c->$cr,$cc"
                            if (key !in alreadyTried && "D_$r,$c->$cr,$cc" !in alreadyTried && key !in seenInBatch) {
                                var matchedWord: String? = null
                                if (wilds == 1) {
                                    val arr = raw.toCharArray()
                                    for (ch in 'A'..'Z') {
                                        arr[wildIdx] = ch
                                        val cand = String(arr)
                                        if (DictionaryManager.isCommon(cand)) {
                                            matchedWord = cand
                                            break
                                        }
                                    }
                                } else {
                                    val arr = raw.toCharArray()
                                    outer@ for (i in 0 until step) {
                                        val orig = arr[i]
                                        for (grp in SIMILAR_GROUPS) {
                                            if (grp.contains(orig)) {
                                                for (alt in grp) {
                                                    if (alt != orig && alt in 'A'..'Z') {
                                                        arr[i] = alt
                                                        val cand = String(arr)
                                                        if (DictionaryManager.isCommon(cand)) {
                                                            matchedWord = cand
                                                            break@outer
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        arr[i] = orig
                                    }
                                }
                                if (matchedWord != null && seenInBatch.add(key)) {
                                    val score = unhighlighted * 100 + step * 25
                                    val start = grid[r][c]
                                    val end = grid[cr][cc]
                                    scored.add(ScoredMove(key, score, SwipeMove(matchedWord, start.cx, start.cy, end.cx, end.cy)))
                                }
                            }
                        }
                        cr += d[0]
                        cc += d[1]
                    }
                }
            }
        }

        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.score }

        val out = mutableListOf<SwipeMove>()
        for (item in scored) {
            if (alreadyTried.add(item.key)) {
                out.add(item.move)
                if (out.size >= batchSize) break
            }
        }
        return out
    }

    /**
     * Generates fast brute-force swipe segments strictly covering unhighlighted cells (ultimate fallback).
     */
    fun generateSweepBatch(
        grid: Array<Array<GridCell>>,
        targetLengths: List<Int>,
        alreadyTried: MutableSet<String>,
        batchSize: Int = 45
    ): List<SwipeMove> {
        val rCount = grid.size
        val cCount = if (rCount > 0) grid[0].size else 0
        if (rCount < 4 || cCount < 4) return emptyList()

        val maxDim = maxOf(rCount, cCount)
        val lengths = if (targetLengths.isNotEmpty()) {
            targetLengths.distinct().filter { it in 3..maxDim }
        } else {
            listOf(6, 5, 7, 4, 8, 9, 3, 10).filter { it <= maxDim }
        }

        val batch = mutableListOf<SwipeMove>()
        for (len in lengths) {
            for (d in DIRS) {
                for (r in 0 until rCount) {
                    val er = r + d[0] * (len - 1)
                    if (er !in 0 until rCount) continue
                    for (c in 0 until cCount) {
                        val ec = c + d[1] * (len - 1)
                        if (ec !in 0 until cCount) continue
                        val key = "SW_$r,$c->$er,$ec"
                        if (key in alreadyTried || "D_$r,$c->$er,$ec" in alreadyTried) continue
                        var hasClean = false
                        for (k in 0 until len) {
                            if (!grid[r + d[0] * k][c + d[1] * k].highlighted) {
                                hasClean = true
                                break
                            }
                        }
                        if (!hasClean) continue
                        if (alreadyTried.add(key)) {
                            val s = grid[r][c]
                            val e = grid[er][ec]
                            batch.add(SwipeMove("SW_$len", s.cx, s.cy, e.cx, e.cy))
                            if (batch.size >= batchSize) return batch
                        }
                    }
                }
            }
        }
        return batch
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

    private fun findWord(
        word: String,
        grid: Array<Array<GridCell>>,
        maxDiff: Int,
        maxWildcards: Int
    ): SwipeMove? {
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
                    var wilds = 0
                    var penalty = 0.0
                    for (k in 0 until len) {
                        val gc = grid[r + d[0] * k][c + d[1] * k].ch
                        val wc = word[k]
                        if (gc == '?') {
                            wilds++
                            if (wilds > maxWildcards) {
                                penalty = 999.0
                                break
                            }
                            penalty += 0.35
                        } else if (gc != wc) {
                            diffs++
                            if (diffs > maxDiff) {
                                penalty = 999.0
                                break
                            }
                            penalty += charPenalty(gc, wc)
                        }
                    }
                    val matched = len - diffs - wilds
                    val minMatched = if (len <= 3) 2 else (len - 2).coerceAtLeast(3)
                    if (penalty < 999.0 && matched >= minMatched && penalty < bestPenalty) {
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
