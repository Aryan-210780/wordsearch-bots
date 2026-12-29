package com.autobot.wordsearch

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

object DictionaryManager {

    private val loading = AtomicBoolean(false)

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var allWords: HashSet<String> = HashSet()
        private set

    @Volatile
    var commonWords: HashSet<String> = HashSet()
        private set

    fun init(context: Context, onReady: (() -> Unit)? = null) {
        if (isLoaded) {
            onReady?.invoke()
            return
        }
        val appCtx = context.applicationContext
        if (!loading.compareAndSet(false, true)) {
            if (onReady != null) {
                Thread {
                    while (!isLoaded && loading.get()) {
                        try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                    }
                    onReady()
                }.start()
            }
            return
        }

        Thread {
            try {
                val mainSet = HashSet<String>(200_000)
                val commonSet = HashSet<String>(25_000)

                try {
                    appCtx.assets.open("words.txt").use { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                            var line = br.readLine()
                            while (line != null) {
                                val w = line.trim()
                                if (w.length in 3..14) mainSet.add(w)
                                line = br.readLine()
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Fallback if built without assets
                }

                try {
                    appCtx.assets.open("common_words.txt").use { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                            var line = br.readLine()
                            while (line != null) {
                                val w = line.trim()
                                if (w.length in 3..14) {
                                    commonSet.add(w)
                                    mainSet.add(w)
                                }
                                line = br.readLine()
                            }
                        }
                    }
                } catch (_: Throwable) {}

                allWords = mainSet
                commonWords = commonSet
                isLoaded = true
            } finally {
                loading.set(false)
                onReady?.invoke()
            }
        }.start()
    }

    fun wordCount(): Int = allWords.size

    fun isWord(w: String): Boolean = allWords.contains(w)

    fun isCommon(w: String): Boolean = commonWords.contains(w)
}
