package com.autobot.wordsearch

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs

data class DictHit(
    val word: String,
    val r1: Int,
    val c1: Int,
    val r2: Int,
    val c2: Int,
    val unhighlighted: Int,
    val wildcards: Int
) {
    val coordKey: String get() = "$r1,$c1->$r2,$c2"
    val unhighlightedRatio: Float get() = if (word.isNotEmpty()) unhighlighted.toFloat() / word.length else 0f
}

object DictionaryEngine {

    private class TrieNode {
        val children = arrayOfNulls<TrieNode>(26)
        var isWord = false
    }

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

    @Volatile
    private var root: TrieNode? = null

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var wordCount: Int = 0
        private set

    @Volatile
    private var loading = false

    fun preloadAsync(context: Context) {
        if (isLoaded || loading) return
        loading = true
        val appCtx = context.applicationContext
        Thread {
            loadSync(appCtx)
        }.start()
    }

    @Synchronized
    fun loadSync(context: Context) {
        if (isLoaded) return
        val newRoot = TrieNode()
        var count = 0
        try {
            context.assets.open("words.txt").use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8), 32_768).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val w = line.trim()
                        if (w.length in 3..14) {
                            var node = newRoot
                            var valid = true
                            for (i in w.indices) {
                                val idx = w[i].code - 'A'.code
                                if (idx !in 0..25) {
                                    valid = false
                                    break
                                }
                                var next = node.children[idx]
                                if (next == null) {
                                    next = TrieNode()
                                    node.children[idx] = next
                                }
                                node = next
                            }
                            if (valid && !node.isWord) {
                                node.isWord = true
                                count++
                            }
                        }
                        line = reader.readLine()
                    }
                }
            }
        } catch (_: Throwable) {
            // Asset missing or unreadable; stay empty safely
        }
        root = newRoot
        wordCount = count
        isLoaded = count > 0
        loading = false
    }

    /**
     * Scans the grid in all 8 straight directions and returns all valid English words
     * that touch at least `minUnhighlighted` unsolved (white) cells.
     * Supports up to 1 '?' OCR wildcard for words of length >= 4.
     */
    fun findAllWordsInGrid(
        ocrGrid: ParsedGrid,
        minLen: Int = 3,
        maxLen: Int = 14,
        minUnhighlighted: Int = 1
    ): List<DictHit> {
        val trieRoot = root ?: return emptyList()
        if (!isLoaded || !ocrGrid.isValid) return emptyList()

        val rows = ocrGrid.rows
        val hl = ocrGrid.highlighted
        val rCount = rows.size
        val cCount = rows[0].length
        val bestByWord = HashMap<String, DictHit>(256)
        val buf = CharArray(maxLen)

        fun dfs(
            startR: Int,
            startC: Int,
            dr: Int,
            dc: Int,
            r: Int,
            c: Int,
            depth: Int,
            node: TrieNode,
            unhl: Int,
            wilds: Int
        ) {
            if (depth >= maxLen || r !in 0 until rCount || c !in 0 until cCount) return
            val ch = rows[r][c]
            val isUn = !hl[r][c]
            val nextUnhl = unhl + if (isUn) 1 else 0

            if (ch in 'A'..'Z') {
                val next = node.children[ch.code - 'A'.code] ?: return
                buf[depth] = ch
                val len = depth + 1
                if (next.isWord && len >= minLen && nextUnhl >= minUnhighlighted && (wilds == 0 || len >= 4)) {
                    val word = String(buf, 0, len)
                    val hit = DictHit(word, startR, startC, r, c, nextUnhl, wilds)
                    val prev = bestByWord[word]
                    if (prev == null || hit.wildcards < prev.wildcards ||
                        (hit.wildcards == prev.wildcards && hit.unhighlighted > prev.unhighlighted)
                    ) {
                        bestByWord[word] = hit
                    }
                }
                dfs(startR, startC, dr, dc, r + dr, c + dc, len, next, nextUnhl, wilds)
            } else if (ch == '?' && wilds == 0) {
                for (i in 0 until 26) {
                    val next = node.children[i] ?: continue
                    buf[depth] = ('A'.code + i).toChar()
                    val len = depth + 1
                    if (next.isWord && len >= 4 && nextUnhl >= minUnhighlighted) {
                        val word = String(buf, 0, len)
                        val hit = DictHit(word, startR, startC, r, c, nextUnhl, 1)
                        val prev = bestByWord[word]
                        if (prev == null || (prev.wildcards == 1 && hit.unhighlighted > prev.unhighlighted)) {
                            bestByWord[word] = hit
                        }
                    }
                    dfs(startR, startC, dr, dc, r + dr, c + dc, len, next, nextUnhl, 1)
                }
            }
        }

        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                for (d in DIRS) {
                    dfs(r, c, d[0], d[1], r, c, 0, trieRoot, 0, 0)
                }
            }
        }

        return bestByWord.values.sortedWith(
            compareByDescending<DictHit> { it.word.length }
                .thenBy { it.wildcards }
                .thenByDescending { it.unhighlightedRatio }
        )
    }

    /**
     * Converts a list of DictHits into SwipeMoves using exact grid pixel centers,
     * filtering out already-tried coordinates and words.
     */
    fun toSwipeMoves(
        hits: List<DictHit>,
        ocrGrid: ParsedGrid,
        swipeCounts: MutableMap<String, Int>,
        maxCount: Int = 25
    ): List<SwipeMove> {
        if (!ocrGrid.isValid) return emptyList()
        val out = mutableListOf<SwipeMove>()
        val seenCoords = hashSetOf<String>()
        for (h in hits) {
            val key = h.coordKey
            if ((swipeCounts[key] ?: 0) >= 1) continue
            if (!seenCoords.add(key)) continue
            if (h.r1 !in ocrGrid.rowCenters.indices || h.r2 !in ocrGrid.rowCenters.indices) continue
            if (h.c1 !in ocrGrid.colCenters.indices || h.c2 !in ocrGrid.colCenters.indices) continue
            swipeCounts[key] = 1
            out.add(
                SwipeMove(
                    word = h.word,
                    x1 = ocrGrid.colCenters[h.c1],
                    y1 = ocrGrid.rowCenters[h.r1],
                    x2 = ocrGrid.colCenters[h.c2],
                    y2 = ocrGrid.rowCenters[h.r2]
                )
            )
            if (out.size >= maxCount) break
        }
        return out
    }
}
