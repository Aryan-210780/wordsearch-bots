package com.autobot.wordsearch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlin.math.abs
import kotlin.random.Random

class BotAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.35f).build())
    }

    private var windowManager: WindowManager? = null
    private var floatBtn: TextView? = null
    private var floatParams: WindowManager.LayoutParams? = null

    private var isRunning = false
    private var isBusy = false
    private var stuckCount = 0
    private var solvedLevels = 0
    private var swipedAnyInLevel = false
    private var seenTextWordsInLevel = false
    private var dictTriedInLevel = false
    private var offlineAiTriedInLevel = false
    private var cloudAiTriedInLevel = false
    private var useCleanedOcr = true
    private var lastActivityMs = 0L

    private val attemptedWords = mutableSetOf<String>()
    private val sweptKeys = mutableSetOf<String>()

    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val elapsed = System.currentTimeMillis() - lastActivityMs
            if (elapsed > 45_000L) {
                isBusy = false
                lastActivityMs = System.currentTimeMillis()
                updateButtonText("■ RECOVER")
                launchGame()
                scheduleNext(3000)
            }
            handler.postDelayed(this, 20_000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        showFloatingButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Active polling loop handles state
    }

    override fun onInterrupt() {
        stopBot()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopBot()
        floatBtn?.let { windowManager?.removeView(it) }
    }

    private fun getPrefs() = getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
    private fun targetPkg() = getPrefs().getString("pkg", "in.playsimple.wordsearch") ?: "in.playsimple.wordsearch"
    private fun loadWaitMs() = (getPrefs().getInt("load_wait", 5) * 1000L)
    private fun baseSwipeMs() = getPrefs().getInt("swipe_ms", 200).toLong()
    private fun isPureAi() = getPrefs().getBoolean("pure_ai_mode", true)
    private fun isTurbo() = getPrefs().getBoolean("turbo_mode", true)
    private fun autoSweepEnabled() = getPrefs().getBoolean("auto_sweep", true)

    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun setKeepScreenOn(enable: Boolean) {
        handler.post {
            val btn = floatBtn ?: return@post
            val params = floatParams ?: return@post
            if (enable) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            } else {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
            }
            try {
                windowManager?.updateViewLayout(btn, params)
            } catch (_: Throwable) {}
        }
    }

    private fun showFloatingButton() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val btn = TextView(this).apply {
            text = "▶ START"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(34, 18, 34, 18)
            setBackgroundResource(R.drawable.bg_pill_start)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 180
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        btn.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
                        params.x = initX + dx
                        params.y = initY + dy
                        windowManager?.updateViewLayout(btn, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleBot()
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(btn, params)
        floatBtn = btn
        floatParams = params
    }

    private fun updateButtonText(label: String) {
        handler.post {
            floatBtn?.text = label
            floatBtn?.setBackgroundResource(
                if (isRunning) R.drawable.bg_pill_stop else R.drawable.bg_pill_start
            )
        }
    }

    private fun toggleBot() {
        if (isRunning) stopBot() else startBot()
    }

    private fun resetLevelTracking() {
        stuckCount = 0
        swipedAnyInLevel = false
        seenTextWordsInLevel = false
        dictTriedInLevel = false
        offlineAiTriedInLevel = false
        cloudAiTriedInLevel = false
        useCleanedOcr = true
        attemptedWords.clear()
        sweptKeys.clear()
    }

    private fun startBot() {
        isRunning = true
        isBusy = false
        lastActivityMs = System.currentTimeMillis()
        resetLevelTracking()
        setKeepScreenOn(true)
        updateButtonText("■ STOP ($solvedLevels)")
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 20_000L)
        launchGame()
        scheduleNext(loadWaitMs())
    }

    private fun stopBot(label: String = "▶ START") {
        isRunning = false
        isBusy = false
        setKeepScreenOn(false)
        handler.removeCallbacksAndMessages(null)
        updateButtonText(label)
    }

    private fun scheduleNext(delayMs: Long) {
        if (!isRunning) return
        handler.postDelayed({ runCycle() }, delayMs)
    }

    private fun isInTargetApp(): Boolean {
        val activePkg = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (_: Throwable) {
            null
        } ?: return true
        return activePkg == targetPkg() ||
            activePkg == packageName ||
            activePkg == "com.android.systemui"
    }

    private fun runCycle() {
        if (!isRunning || isBusy) return
        isBusy = true
        lastActivityMs = System.currentTimeMillis()

        if (!isInTargetApp()) {
            updateButtonText("■ BACK")
            launchGame()
            isBusy = false
            scheduleNext(2200)
            return
        }

        updateButtonText("■ SCAN...")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val bmp = try {
                            Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            screenshot.hardwareBuffer.close()
                        }
                        if (bmp == null || !isRunning) {
                            isBusy = false
                            scheduleNext(1000)
                            return
                        }
                        processBitmap(bmp)
                    }

                    override fun onFailure(errorCode: Int) {
                        isBusy = false
                        updateButtonText("■ RETRY")
                        scheduleNext(1000)
                    }
                }
            )
        } else {
            val bmp = ScreenCaptureService.captureBitmap()
            if (bmp == null || !isRunning) {
                isBusy = false
                updateButtonText(if (ScreenCaptureService.isReady) "■ WAIT..." else "■ NO CAP")
                scheduleNext(800)
                return
            }
            processBitmap(bmp)
        }
    }

    private fun processBitmap(originalBitmap: Bitmap) {
        val (w, h) = screenSize()
        val ocrBitmap = if (useCleanedOcr) {
            try {
                PuzzleSolver.cleanBitmapForOcr(originalBitmap)
            } catch (_: Throwable) {
                originalBitmap
            }
        } else {
            originalBitmap
        }

        val image = InputImage.fromBitmap(ocrBitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                try {
                    if (!isRunning) {
                        isBusy = false
                        return@addOnSuccessListener
                    }

                    val result = PuzzleSolver.solve(visionText, originalBitmap, w, h)

                    if (!result.gridDetected) {
                        handleNonGridScreen(visionText, w, h)
                        return@addOnSuccessListener
                    }

                    // Track if this level has text words (vs. image-clue level)
                    if (result.unsolvedWords.isNotEmpty()) {
                        seenTextWordsInLevel = true
                    }

                    // 0. PURE AI-FIRST MODE: send directly to Vision AI for 100% accuracy (text + photo clues)
                    if (isPureAi() && !cloudAiTriedInLevel && AiVisionHelper.hasAiConfigured(this)) {
                        cloudAiTriedInLevel = true
                        val jpeg = AiVisionHelper.compressToJpeg(originalBitmap, 960, 82)
                        updateButtonText("■ PURE AI...")
                        runCloudAi(jpeg, result)
                        return@addOnSuccessListener
                    }

                    // 1. Standard OCR-matched text words
                    val newMoves = result.moves.filter { it.word !in attemptedWords }
                    if (newMoves.isNotEmpty()) {
                        stuckCount = 0
                        swipedAnyInLevel = true
                        useCleanedOcr = true
                        newMoves.forEach { attemptedWords.add(it.word) }
                        updateButtonText("■ ${newMoves.size}W ($solvedLevels)")
                        executeMoves(newMoves, 0, fastMode = false)
                        return@addOnSuccessListener
                    }

                    // 2. If this WAS a text-word level and now 0 unsolved words remain -> DONE!
                    if (seenTextWordsInLevel && result.unsolvedWords.isEmpty() && swipedAnyInLevel) {
                        stuckCount++
                        if (stuckCount >= 2 || isTurbo()) {
                            solvedLevels++
                            resetLevelTracking()
                            updateButtonText("■ DONE ($solvedLevels)")
                            handler.postDelayed({ closeAndReopenGame() }, if (isTurbo()) 700L else 1200L)
                        } else {
                            isBusy = false
                            scheduleNext(900)
                        }
                        return@addOnSuccessListener
                    }

                    // 3. Toggle OCR mode once (B&W <-> original) to catch missed words
                    stuckCount++
                    if (stuckCount == 1) {
                        useCleanedOcr = !useCleanedOcr
                        isBusy = false
                        updateButtonText("■ OCR2")
                        scheduleNext(350)
                        return@addOnSuccessListener
                    }

                    // 4. IMAGE-CLUE LEVEL (no text words ever seen on this grid!)
                    if (!seenTextWordsInLevel) {
                        // 4a. Offline ML Kit Image Labeling (100% unlimited, 0 API)
                        if (!offlineAiTriedInLevel) {
                            offlineAiTriedInLevel = true
                            val clueTop = (h * 0.11f).toInt().coerceIn(0, originalBitmap.height - 1)
                            val clueH = (h * 0.24f).toInt().coerceIn(1, originalBitmap.height - clueTop)
                            val clueCrop = Bitmap.createBitmap(originalBitmap, 0, clueTop, originalBitmap.width, clueH)
                            updateButtonText("■ AI IMG...")
                            runOfflineImageLabeling(clueCrop, result)
                            return@addOnSuccessListener
                        }
                        // 4b. Optional Hybrid Cloud AI (auto-rotates keys)
                        if (!cloudAiTriedInLevel && AiVisionHelper.hasAiConfigured(this)) {
                            cloudAiTriedInLevel = true
                            val jpeg = AiVisionHelper.compressToJpeg(originalBitmap, 1024, 80)
                            updateButtonText("■ CLOUD AI")
                            runCloudAi(jpeg, result)
                            return@addOnSuccessListener
                        }
                        // 4c. Built-in 500+ word dictionary
                        if (!dictTriedInLevel) {
                            dictTriedInLevel = true
                            val dictMoves = PuzzleSolver.findDictionaryMoves(result.grid, sweptKeys)
                            if (dictMoves.isNotEmpty()) {
                                swipedAnyInLevel = true
                                updateButtonText("■ IMG ${dictMoves.size}W")
                                executeMoves(dictMoves, 0, fastMode = true)
                                return@addOnSuccessListener
                            }
                        }
                        if (autoSweepEnabled()) {
                            val batch = PuzzleSolver.generateSweepBatch(
                                rowCenters = result.rowCenters,
                                colCenters = result.colCenters,
                                targetLengths = emptyList(),
                                alreadySwept = sweptKeys,
                                batchSize = 55
                            )
                            if (batch.isNotEmpty()) {
                                swipedAnyInLevel = true
                                updateButtonText("■ IMG SW (${sweptKeys.size})")
                                executeMoves(batch, 0, fastMode = true)
                                return@addOnSuccessListener
                            }
                        }
                        // Only restart if entire sweep is exhausted
                        resetLevelTracking()
                        updateButtonText("■ RESET")
                        closeAndReopenGame()
                        return@addOnSuccessListener
                    }

                    // 5. TEXT LEVEL WITH 1-2 MISSED WORDS -> Cloud AI (if keys added) then Smart Anchored Sweep!
                    if (!cloudAiTriedInLevel && AiVisionHelper.hasAiConfigured(this)) {
                        cloudAiTriedInLevel = true
                        val jpeg = AiVisionHelper.compressToJpeg(originalBitmap, 1024, 80)
                        updateButtonText("■ CLOUD AI")
                        runCloudAi(jpeg, result)
                        return@addOnSuccessListener
                    }
                    if (autoSweepEnabled()) {
                        val missed = result.unsolvedWords.filter { it !in attemptedWords }
                            .ifEmpty { result.unsolvedWords }

                        val anchored = PuzzleSolver.generateAnchoredSweepBatch(
                            grid = result.grid,
                            missedWords = missed,
                            alreadySwept = sweptKeys,
                            batchSize = 45
                        )
                        if (anchored.isNotEmpty()) {
                            swipedAnyInLevel = true
                            updateButtonText("■ FAST (${sweptKeys.size})")
                            executeMoves(anchored, 0, fastMode = true)
                            return@addOnSuccessListener
                        }

                        // Fallback to full length-based sweep
                        val lengths = missed.map { it.length }
                        val batch = PuzzleSolver.generateSweepBatch(
                            rowCenters = result.rowCenters,
                            colCenters = result.colCenters,
                            targetLengths = lengths,
                            alreadySwept = sweptKeys,
                            batchSize = 50
                        )
                        if (batch.isNotEmpty()) {
                            swipedAnyInLevel = true
                            updateButtonText("■ SWEEP (${sweptKeys.size})")
                            executeMoves(batch, 0, fastMode = true)
                            return@addOnSuccessListener
                        }
                    }

                    resetLevelTracking()
                    updateButtonText("■ RESET")
                    closeAndReopenGame()
                } finally {
                    if (ocrBitmap !== originalBitmap && !ocrBitmap.isRecycled) ocrBitmap.recycle()
                    if (!originalBitmap.isRecycled) originalBitmap.recycle()
                }
            }
            .addOnFailureListener {
                if (ocrBitmap !== originalBitmap && !ocrBitmap.isRecycled) ocrBitmap.recycle()
                if (!originalBitmap.isRecycled) originalBitmap.recycle()
                isBusy = false
                scheduleNext(1000)
            }
    }

    private fun runOfflineImageLabeling(clueCrop: Bitmap, result: SolveResult) {
        val cols = 4
        val tileW = (clueCrop.width / cols).coerceAtLeast(1)
        val crops = mutableListOf<Bitmap>()
        crops.add(clueCrop)
        for (i in 0 until cols) {
            val x = (i * tileW).coerceIn(0, clueCrop.width - 1)
            val w = if (i == cols - 1) clueCrop.width - x else tileW
            if (w > 10 && clueCrop.height > 10) {
                crops.add(Bitmap.createBitmap(clueCrop, x, 0, w, clueCrop.height))
            }
        }

        val collectedLabels = mutableListOf<String>()
        fun processNext(idx: Int) {
            if (!isRunning || idx >= crops.size) {
                crops.forEach { if (!it.isRecycled) it.recycle() }
                if (!isRunning) { isBusy = false; return }
                val moves = PuzzleSolver.matchCandidateWords(
                    entries = collectedLabels,
                    ocrGrid = result.grid,
                    aiGridRows = emptyList(),
                    rowCenters = result.rowCenters,
                    colCenters = result.colCenters,
                    alreadyTried = sweptKeys
                )
                if (moves.isNotEmpty()) {
                    swipedAnyInLevel = true
                    updateButtonText("■ ML ${moves.size}W")
                    executeMoves(moves, 0, fastMode = true)
                } else {
                    isBusy = false
                    scheduleNext(150)
                }
                return
            }
            val img = InputImage.fromBitmap(crops[idx], 0)
            labeler.process(img)
                .addOnSuccessListener { labels ->
                    for (lbl in labels) {
                        val t = lbl.text.trim()
                        if (t.isNotEmpty()) collectedLabels.add(t)
                    }
                    processNext(idx + 1)
                }
                .addOnFailureListener {
                    processNext(idx + 1)
                }
        }
        processNext(0)
    }

    private fun runCloudAi(jpegBytes: ByteArray, result: SolveResult) {
        lastActivityMs = System.currentTimeMillis()
        Thread {
            val aiRes = AiVisionHelper.querySync(this, jpegBytes)
            handler.post {
                lastActivityMs = System.currentTimeMillis()
                if (!isRunning) { isBusy = false; return@post }
                if (aiRes != null) {
                    val (sw, sh) = screenSize()
                    val moves = PuzzleSolver.matchCandidateWords(
                        entries = aiRes.words,
                        ocrGrid = result.grid,
                        aiGridRows = aiRes.gridRows,
                        rowCenters = result.rowCenters,
                        colCenters = result.colCenters,
                        alreadyTried = sweptKeys,
                        aiBox = aiRes.box,
                        screenW = sw,
                        screenH = sh
                    )
                    if (moves.isNotEmpty()) {
                        swipedAnyInLevel = true
                        updateButtonText("■ AI ${moves.size}W")
                        executeMoves(moves, 0, fastMode = true)
                        return@post
                    }
                }
                isBusy = false
                scheduleNext(200)
            }
        }.start()
    }

    private fun handleNonGridScreen(visionText: com.google.mlkit.vision.text.Text, w: Int, h: Int) {
        if (PuzzleSolver.isLevelComplete(visionText, h) && swipedAnyInLevel) {
            solvedLevels++
            resetLevelTracking()
            updateButtonText("■ DONE ($solvedLevels)")
            handler.postDelayed({ closeAndReopenGame() }, if (isTurbo()) 600L else 1100L)
            return
        }

        if (useCleanedOcr && stuckCount == 0) {
            useCleanedOcr = false
            stuckCount++
            isBusy = false
            scheduleNext(450)
            return
        }

        stuckCount++
        val btn = PuzzleSolver.findActionButton(visionText, w, h)
        if (btn != null && stuckCount <= 3) {
            updateButtonText("■ TAP")
            tap(btn.x, btn.y) {
                isBusy = false
                scheduleNext(1500)
            }
        } else if (stuckCount == 4) {
            updateButtonText("■ BACK")
            performGlobalAction(GLOBAL_ACTION_BACK)
            isBusy = false
            scheduleNext(1200)
        } else if (stuckCount == 5) {
            updateButtonText("■ CLOSE X")
            tap(w * 0.92f, h * 0.06f) {
                isBusy = false
                scheduleNext(1200)
            }
        } else if (stuckCount >= 7) {
            resetLevelTracking()
            updateButtonText("■ RESET")
            closeAndReopenGame()
        } else {
            isBusy = false
            scheduleNext(1100)
        }
    }

    private fun executeMoves(moves: List<SwipeMove>, index: Int, fastMode: Boolean) {
        if (!isRunning) { isBusy = false; return }
        lastActivityMs = System.currentTimeMillis()

        if (index >= moves.size) {
            isBusy = false
            updateButtonText("■ CHECK...")
            val checkDelay = when {
                fastMode && isTurbo() -> 350L
                fastMode -> 700L
                isTurbo() -> 650L
                else -> 1300L
            }
            scheduleNext(checkDelay)
            return
        }

        val m = moves[index]
        val turbo = isTurbo()
        val dur = when {
            fastMode && turbo -> 70L
            fastMode -> 120L
            turbo -> 125L + Random.nextLong(-15, 25)
            else -> (baseSwipeMs() + Random.nextLong(-30, 50)).coerceAtLeast(130L)
        }
        val gap = when {
            fastMode && turbo -> 30L
            fastMode -> 70L
            turbo -> 85L
            else -> 260L
        }

        swipe(m.x1, m.y1, m.x2, m.y2, dur) {
            handler.postDelayed({ executeMoves(moves, index + 1, fastMode) }, gap)
        }
    }

    private fun closeAndReopenGame() {
        if (!isRunning) { isBusy = false; return }
        lastActivityMs = System.currentTimeMillis()
        val (w, h) = screenSize()
        performGlobalAction(GLOBAL_ACTION_RECENTS)
        handler.postDelayed({
            if (!isRunning) { isBusy = false; return@postDelayed }
            swipe(w * 0.5f, h * 0.65f, w * 0.5f, h * 0.12f, 180) {
                handler.postDelayed({
                    if (!isRunning) { isBusy = false; return@postDelayed }
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    handler.postDelayed({
                        if (!isRunning) { isBusy = false; return@postDelayed }
                        launchGame()
                        isBusy = false
                        updateButtonText("■ STOP ($solvedLevels)")
                        scheduleNext(loadWaitMs())
                    }, 650)
                }, 500)
            }
        }, 550)
    }

    private fun launchGame() {
        val intent = packageManager.getLaunchIntentForPackage(targetPkg())?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (intent != null) startActivity(intent)
    }

    private fun tap(x: Float, y: Float, onDone: () -> Unit) {
        swipe(x, y, x + 1f, y + 1f, 60, onDone)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long, onDone: () -> Unit) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { onDone() }
            override fun onCancelled(gestureDescription: GestureDescription?) { onDone() }
        }, null)
        if (!ok) onDone()
    }
}
