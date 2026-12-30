package com.autobot.wordsearch

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import com.google.mlkit.vision.text.Text
import kotlin.math.abs

data class SwipeMove(val word: String, val x1: Float, val y1: Float, val x2: Float, val y2: Float)
data class ParsedGrid(
    val rows: List<String>,              // Always UPPERCASE A-Z or '?'
    val highlighted: Array<BooleanArray>, // true = already colored/solved cell
    val rowCenters: List<Float>,
    val colCenters: List<Float>
) {
    val isValid: Boolean get() = rows.size >= 4 && rowCenters.size == rows.size && colCenters.size >= 4

    /**
     * Zero-extra-token mask for Gemini:
     * UPPERCASE = unsolved (white) cell
     * lowercase = already highlighted (solved) cell
     */
    fun maskedRows(): List<String> {
        return rows.mapIndexed { r, row ->
            val sb = StringBuilder(row.length)
            for (c in row.indices) {
                val ch = row[c]
                sb.append(if (ch in 'A'..'Z' && highlighted[r][c]) ch.lowercaseChar() else ch)
            }
            sb.toString()
        }
    }

    fun hasAnyHighlighted(): Boolean {
        for (r in highlighted) for (v in r) if (v) return true
        return false
    }

    fun unhighlightedCount(): Int {
        var cnt = 0
        for (r in highlighted) for (v in r) if (!v) cnt++
        return cnt
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedGrid) return false
        return rows == other.rows && rowCenters == other.rowCenters && colCenters == other.colCenters
    }

    override fun hashCode(): Int = rows.hashCode() * 31 + rowCenters.hashCode()
}

data class ActionHit(val label: String, val x: Float, val y: Float, val isDismissOnly: Boolean)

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
        "CONGRATULATIONS", "SUPERB", "FANTASTIC", "BRILLIANT", "MAGNIFICENT",
        "WONDERFUL", "SPLENDID", "OUTSTANDING"
    )

    private val OVERLAY_POPUP_BUTTONS = setOf(
        "CLAIM", "COLLECT", "NO THANKS", "NOT NOW", "MAYBE LATER",
        "LATER", "SKIP", "CLOSE", "GOT IT", "ACCEPT", "OK",
        "CONTINUE", "YES", "KEEP", "TAP TO CONTINUE",
        "CLAIM REWARD", "COLLECT REWARD", "CLAIM NOW", "COLLECT NOW"
    )

    private val NON_GRID_BUTTONS = OVERLAY_POPUP_BUTTONS + setOf(
        "NEXT", "PLAY", "START", "DONE", "RETRY", "PLAY ON", "CONTINUE GAME"
    )

    private val SIMILAR_GROUPS = listOf("OQCG0D", "IL1JT", "MNHW", "EFB", "PRB8", "UVY", "S5Z2", "KX", "A4")

    fun emptyGrid(): ParsedGrid = ParsedGrid(emptyList(), emptyArray(), emptyList(), emptyList())

    fun isLevelComplete(visionText: Text?, screenH: Int): Boolean {
        if (visionText == null) return false
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() < screenH * 0.10f) continue
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "").replace(Regex("\\s+"), " ")
                if (COMPLETE_KEYWORDS.any { txt.contains(it) }) return true
            }
        }
        return false
    }

    /**
     * Finds a clickable popup/action button. When overlayOnly=true, only matches
     * popup dismiss/claim buttons in the middle/lower zone so it won't tap game words.
     */
    fun findActionButton(visionText: Text?, screenH: Int, overlayOnly: Boolean = false): ActionHit? {
        if (visionText == null) return null
        val allowed = if (overlayOnly) OVERLAY_POPUP_BUTTONS else NON_GRID_BUTTONS
        val minY = if (overlayOnly) screenH * 0.35f else screenH * 0.12f
        val maxY = if (overlayOnly) screenH * 0.78f else screenH * 0.80f

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val cy = box.centerY().toFloat()
                if (cy !in minY..maxY) continue
                val txt = line.text.uppercase().trim().replace(Regex("[^A-Z ]"), "").replace(Regex("\\s+"), " ")
                if (txt.length !in 2..18) continue
                if (allowed.any { txt == it || txt.startsWith("$it ") }) {
                    val isDismiss = txt !in setOf("NEXT", "PLAY", "START", "DONE", "PLAY ON")
                    return ActionHit(txt, box.centerX().toFloat(), cy, isDismiss)
                }
            }
        }
        return null
    }

    /**
     * Checks if the top clue panel still has colorful/gold pixels (icons or coin mystery words).
     */

    /**
     * Extracts dark (unsolved) text words from the top clue panel directly via ML Kit OCR.
     * Skips faded/greyed/already-found words by checking minimum pixel luminance in each word's box.
     */
    fun extractDarkClueWords(visionText: Text?, originalBitmap: Bitmap, screenW: Int, screenH: Int, gridTopY: Float): List<String> {
        if (visionText == null) return emptyList()
        val minY = screenH * 0.145f
        val maxY = (gridTopY - screenH * 0.015f).coerceAtMost(screenH * 0.34f)
        if (maxY <= minY + 12f) return emptyList()

        val ignore = setOf(
            "LEVEL", "STAGE", "CHAPTER", "HINT", "HINTS", "COINS", "COIN",
            "SHOP", "STORE", "PLAY", "PAUSE", "MENU", "FREE", "BONUS",
            "THEME", "DAILY", "QUEST", "REWARD", "WORDS", "WORD"
        )
        val out = linkedSetOf<String>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                for (el in line.elements) {
                    val box = el.boundingBox ?: continue
                    val cy = box.centerY().toFloat()
                    if (cy !in minY..maxY) continue
                    if (box.left < screenW * 0.04f || box.right > screenW * 0.96f) continue
                    val word = el.text.uppercase().replace(Regex("[^A-Z]"), "")
                    if (word.length !in 3..14) continue
                    if (word in ignore) continue
                    if (isBoxDarkText(originalBitmap, box.left, box.top, box.right, box.bottom)) {
                        out.add(word)
                        // Gold coin icon glued before word (e.g. 🪙BOTTLE -> OBOTTLE/CBOTTLE)
                        if (word.length >= 4 && word[0] in "OCQGDU") {
                            out.add(word.substring(1))
                        }
                    }
                }
            }
        }
        return out.toList()
    }

    private fun isBoxDarkText(bmp: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        val x0 = left.coerceIn(0, bmp.width - 1)
        val y0 = top.coerceIn(0, bmp.height - 1)
        val x1 = right.coerceIn(x0 + 1, bmp.width)
        val y1 = bottom.coerceIn(y0 + 1, bmp.height)
        val stepX = ((x1 - x0) / 10).coerceAtLeast(1)
        val stepY = ((y1 - y0) / 8).coerceAtLeast(1)
        var darkPixels = 0
        var total = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val p = bmp.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) shr 8
                total++
                // Unsolved text in Word Search Explorer is dark ink (< 105 lum); solved is faded grey (> 130)
                if (lum < 105) darkPixels++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && darkPixels >= 2
    }

    fun hasColorfulClues(bitmap: Bitmap, screenW: Int, screenH: Int): Boolean {
        val left = (screenW * 0.12f).toInt().coerceIn(0, bitmap.width - 1)
        val right = (screenW * 0.88f).toInt().coerceIn(left + 1, bitmap.width)
        val top = (screenH * 0.16f).toInt().coerceIn(0, bitmap.height - 1)
        val bottom = (screenH * 0.28f).toInt().coerceIn(top + 1, bitmap.height)
        val w = right - left
        val h = bottom - top
        if (w < 20 || h < 10) return false
        val stepX = (w / 45).coerceAtLeast(2)
        val stepY = (h / 18).coerceAtLeast(2)
        var total = 0
        var satCount = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val p = bitmap.getPixel(x, y)
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                total++
                if (maxOf(r, g, b) - minOf(r, g, b) > 55) satCount++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && (satCount.toFloat() / total.toFloat()) > 0.015f
    }

    /**
     * Converts dark black grid letters to pure black and washes out colored highlight bars to pure white.
     */
    fun cleanBitmapForOcr(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val topY = (h * 0.22f).toInt().coerceIn(0, h)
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
            if (lum > 110) {
                checked++
                if (sat > 36 || lum < 222) colored++
            }
        }
        return checked >= 3 && colored >= (checked * 0.55f)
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

    fun extractParsedGrid(visionText: Text?, originalBitmap: Bitmap, screenW: Int, screenH: Int): ParsedGrid {
        if (visionText == null) return emptyGrid()
        val gridTop = screenH * 0.275f
        val gridBottom = screenH * 0.88f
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

        if (rawCells.size < 16) return emptyGrid()
        val rowCenters = keepLargestContiguous(clusterCenters(rawCells.map { it.cy }, screenH * 0.025f, 3), 1.85f)
        if (rowCenters.size < 4) return emptyGrid()

        val rowSpacing = if (rowCenters.size >= 2) medianSpacing(rowCenters) else screenH * 0.06f
        val rTol = rowSpacing * 0.48f
        val minY = rowCenters.first() - rTol
        val maxY = rowCenters.last() + rTol
        val filtered = rawCells.filter { it.cy in minY..maxY }
        val colCenters = keepLargestContiguous(clusterCenters(filtered.map { it.cx }, screenW * 0.035f, 2), 1.85f)
        if (colCenters.size < 4) return emptyGrid()

        val colSpacing = if (colCenters.size >= 2) medianSpacing(colCenters) else screenW * 0.09f
        val cTol = colSpacing * 0.48f
        val sampleRadius = (minOf(rowSpacing, colSpacing) * 0.30f).toInt()

        val rCount = rowCenters.size
        val cCount = colCenters.size
        val chars = Array(rCount) { CharArray(cCount) { '?' } }
        val dists = Array(rCount) { FloatArray(cCount) { Float.MAX_VALUE } }
        val hl = Array(rCount) { r ->
            BooleanArray(cCount) { c ->
                isCellHighlighted(originalBitmap, colCenters[c], rowCenters[r], sampleRadius)
            }
        }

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

        return ParsedGrid(chars.map { String(it) }, hl, rowCenters, colCenters)
    }

    private fun countUnhighlightedOnPath(hl: Array<BooleanArray>, r1: Int, c1: Int, r2: Int, c2: Int): Int {
        val dr = (r2 - r1).coerceIn(-1, 1)
        val dc = (c2 - c1).coerceIn(-1, 1)
        val steps = maxOf(abs(r2 - r1), abs(c2 - c1))
        var clean = 0
        for (k in 0..steps) {
            val r = r1 + dr * k
            val c = c1 + dc * k
            if (r in hl.indices && c in hl[r].indices && !hl[r][c]) clean++
        }
        return clean
    }

    fun computeMoves(
        puzzle: GeminiPuzzle,
        ocrGrid: ParsedGrid,
        screenW: Int,
        screenH: Int,
        swipeCounts: MutableMap<String, Int>,
        maxAttemptsPerCoord: Int = 1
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
            val rawParts = entry.split('|', ',', ' ')
                .map { it.uppercase().replace(Regex("[^A-Z]"), "") }
                .filter { it.length >= 3 }
            val candidates = (rawParts + rawParts.filter { it.length >= 4 && it[0] in "OCQGDU" }.map { it.substring(1) })
                .distinct()
                .sortedByDescending { it.length }

            val isAmbiguous = entry.contains('|')
            val maxHitsForEntry = if (isAmbiguous) 4 else 1
            var hitsAdded = 0

            for (word in candidates) {
                var hit: IntArray? = null
                var usedCoords: Pair<List<Float>, List<Float>>? = null
                var usedHl: Array<BooleanArray>? = null

                if (ocrGrid.isValid) {
                    hit = findWord(word, ocrGrid.rows, ocrGrid.highlighted, maxDiff = 0, maxWild = 0)
                    if (hit != null) { usedCoords = ocrCoords; usedHl = ocrGrid.highlighted }
                }
                if (hit == null && normGem.isNotEmpty()) {
                    val hlMask = if (ocrGrid.isValid && ocrGrid.rows.size == normGem.size && ocrGrid.colCenters.size == normGem[0].length) ocrGrid.highlighted else null
                    hit = findWord(word, normGem, hlMask, maxDiff = 0, maxWild = 0)
                    if (hit != null) { usedCoords = gemCoords; usedHl = hlMask }
                }
                if (hit == null && ocrGrid.isValid) {
                    val md = when { word.length >= 7 -> 2; word.length >= 4 -> 1; else -> 0 }
                    val mw = when { word.length >= 6 -> 2; word.length >= 3 -> 1; else -> 0 }
                    hit = findWord(word, ocrGrid.rows, ocrGrid.highlighted, maxDiff = md, maxWild = mw)
                    if (hit != null) { usedCoords = ocrCoords; usedHl = ocrGrid.highlighted }
                }
                if (hit == null && normGem.isNotEmpty() && word.length >= 4) {
                    val md = if (word.length >= 7) 2 else 1
                    val hlMask = if (ocrGrid.isValid && ocrGrid.rows.size == normGem.size && ocrGrid.colCenters.size == normGem[0].length) ocrGrid.highlighted else null
                    hit = findWord(word, normGem, hlMask, maxDiff = md, maxWild = 1)
                    if (hit != null) { usedCoords = gemCoords; usedHl = hlMask }
                }

                if (hit != null && usedCoords != null) {
                    // SKIP if every single cell on this path is already highlighted (solved)!
                    if (usedHl != null && countUnhighlightedOnPath(usedHl, hit[0], hit[1], hit[2], hit[3]) == 0) {
                        continue
                    }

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
                        hitsAdded++
                        if (hitsAdded >= maxHitsForEntry) break
                    }
                }
            }
        }
        return moves
    }

    /**
     * Generates a targeted sweep batch strictly touching unhighlighted cells (last-resort fallback when stuck).
     */
    private val DIRS_4_FWD = arrayOf(
        intArrayOf(0, 1),   // Right
        intArrayOf(1, 0),   // Down
        intArrayOf(1, 1),   // Down-Right
        intArrayOf(1, -1)   // Down-Left
    )

    private val DIRS_4_REV = arrayOf(
        intArrayOf(0, -1),  // Left
        intArrayOf(-1, 0),  // Up
        intArrayOf(-1, -1), // Up-Left
        intArrayOf(-1, 1)   // Up-Right
    )

    /**
     * 4-Phase Exhaustive Offline Combination Sweep:
     * Phase 1: 4 forward dirs, clean >= max(2, len/2)  (hottest unsolved segments first)
     * Phase 2: 4 forward dirs, clean >= 1              (overlapping words)
     * Phase 3: 4 reverse dirs, clean >= 1              (exact direction-sensitive reverse words)
     * Phase 4: All 8 dirs, clean >= 0                  (fully nested words like OIL inside SOIL)
     */
    fun generateExhaustiveSweep(
        ocrGrid: ParsedGrid,
        phase: Int,
        alreadyTried: MutableSet<String>,
        alreadySwiped: Set<String>,
        batchSize: Int = 36
    ): List<SwipeMove> {
        if (!ocrGrid.isValid) return emptyList()
        val rCount = ocrGrid.rows.size
        val cCount = ocrGrid.colCenters.size
        val maxDim = maxOf(rCount, cCount).coerceAtMost(12)
        val lengths = listOf(6, 5, 7, 4, 8, 9, 10, 3, 11, 12).filter { it <= maxDim }
        val dirs = when (phase) {
            1, 2 -> DIRS_4_FWD
            3 -> DIRS_4_REV
            else -> DIRS
        }
        val checkReverseInSwiped = (phase == 1 || phase == 2)

        class Cand(val r: Int, val c: Int, val er: Int, val ec: Int, val len: Int, val clean: Int, val key: String)
        val cands = ArrayList<Cand>(256)

        for (len in lengths) {
            val minClean = when (phase) {
                1 -> maxOf(2, len / 2).coerceAtMost(len)
                2, 3 -> 1
                else -> 0
            }
            for (d in dirs) {
                for (r in 0 until rCount) {
                    val er = r + d[0] * (len - 1)
                    if (er !in 0 until rCount) continue
                    for (c in 0 until cCount) {
                        val ec = c + d[1] * (len - 1)
                        if (ec !in 0 until cCount) continue
                        val coordKey = "$r,$c->$er,$ec"
                        val revKey = "$er,$ec->$r,$c"
                        val key = "SW_$coordKey"
                        if (key in alreadyTried || coordKey in alreadySwiped) continue
                        if (checkReverseInSwiped && revKey in alreadySwiped) continue
                        val clean = countUnhighlightedOnPath(ocrGrid.highlighted, r, c, er, ec)
                        if (clean < minClean) continue
                        cands.add(Cand(r, c, er, ec, len, clean, key))
                    }
                }
            }
        }

        if (cands.isEmpty()) return emptyList()

        // Prioritize segments covering the most unsolved (white) cells first, then common word lengths
        cands.sortWith(compareByDescending<Cand> { it.clean }.thenByDescending { it.len })

        val out = ArrayList<SwipeMove>(minOf(batchSize, cands.size))
        for (cd in cands) {
            if (alreadyTried.add(cd.key)) {
                out.add(
                    SwipeMove(
                        word = "SW${phase}_${cd.len}",
                        x1 = ocrGrid.colCenters[cd.c],
                        y1 = ocrGrid.rowCenters[cd.r],
                        x2 = ocrGrid.colCenters[cd.ec],
                        y2 = ocrGrid.rowCenters[cd.er]
                    )
                )
                if (out.size >= batchSize) break
            }
        }
        return out
    }
    private fun findWord(
        word: String,
        grid: List<String>,
        hl: Array<BooleanArray>?,
        maxDiff: Int,
        maxWild: Int
    ): IntArray? {
        val rCount = grid.size
        val cCount = grid[0].length
        val len = word.length
        var best: IntArray? = null
        var bestScore = Double.MAX_VALUE

        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                for (d in DIRS) {
                    val er = r + d[0] * (len - 1)
                    val ec = c + d[1] * (len - 1)
                    if (er !in 0 until rCount || ec !in 0 until cCount) continue

                    var diffs = 0
                    var wilds = 0
                    var penalty = 0.0
                    var allHighlighted = (hl != null)
                    for (k in 0 until len) {
                        val cr = r + d[0] * k
                        val cc = c + d[1] * k
                        if (hl != null && !hl[cr][cc]) allHighlighted = false
                        val gc = grid[cr][cc]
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
                    if (penalty < 999.0 && matched >= minMatched) {
                        // Prefer unhighlighted occurrence if the same word appears twice!
                        val score = penalty + if (allHighlighted) 50.0 else 0.0
                        if (score < bestScore) {
                            bestScore = score
                            best = intArrayOf(r, c, er, ec)
                            if (score == 0.0) return best
                        }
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
