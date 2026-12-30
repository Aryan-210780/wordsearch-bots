package com.autobot.wordsearch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class BotAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var windowManager: WindowManager? = null
    private var floatBtn: TextView? = null
    private var floatParams: WindowManager.LayoutParams? = null

    private var isRunning = false
    private var isBusy = false
    private var isRestarting = false
    private var solvedLevels = 0
    private var emptyRetries = 0
    private var errorRetries = 0
    private var apiCallsInLevel = 0
    private var postSwipeChecks = 0
    private var levelSettled = false
    private var nonGridTries = 0
    private var lastActivityMs = 0L
    private var levelStartMs = 0L
    private var offlineTextTried = false
    private var dictHitsCache: List<DictHit> = emptyList()
    private var dictNestedTried = false
    private var sweepPhase = 1
    private var lastUnhlCount = -1
    private var lastProgressMs = 0L

    private val swipeCounts = mutableMapOf<String, Int>()
    private val triedWords = linkedSetOf<String>()
    private val sweepTried = hashSetOf<String>()

    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (!isRestarting && System.currentTimeMillis() - lastActivityMs > 45_000L) {
                isBusy = false
                lastActivityMs = System.currentTimeMillis()
                updateButtonText("■ RECOVER")
                launchGame(clearTask = true)
                scheduleNext(3000)
            }
            handler.postDelayed(this, 20_000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        DictionaryEngine.preloadAsync(this)
        showFloatingButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopBot()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopBot()
        floatBtn?.let { windowManager?.removeView(it) }
    }

    private fun prefs() = getSharedPreferences("bot_prefs", Context.MODE_PRIVATE)
    private fun targetPkg() = prefs().getString("pkg", "in.playsimple.wordsearch") ?: "in.playsimple.wordsearch"
    private fun loadWaitMs() = prefs().getInt("load_wait", 5) * 1000L
    private fun isTurbo() = prefs().getBoolean("turbo_mode", true)
    private fun isOfflineOnly() = prefs().getBoolean("offline_only", true)
    private fun autoRestart() = prefs().getBoolean("auto_restart", true)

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

    private fun resetLevel() {
        emptyRetries = 0
        errorRetries = 0
        apiCallsInLevel = 0
        postSwipeChecks = 0
        levelSettled = false
        nonGridTries = 0
        swipeCounts.clear()
        triedWords.clear()
        sweepTried.clear()
        levelStartMs = System.currentTimeMillis()
        offlineTextTried = false
        dictHitsCache = emptyList()
        dictNestedTried = false
        sweepPhase = 1
        lastUnhlCount = -1
        lastProgressMs = System.currentTimeMillis()
    }

    private fun startBot() {
        DictionaryEngine.preloadAsync(this)
        isRunning = true
        isBusy = false
        isRestarting = false
        lastActivityMs = System.currentTimeMillis()
        resetLevel()
        setKeepScreenOn(true)
        updateButtonText("■ STOP ($solvedLevels)")
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 20_000L)
        launchGame(clearTask = false)
        scheduleNext(loadWaitMs())
    }

    private fun stopBot(label: String = "▶ START") {
        isRunning = false
        isBusy = false
        isRestarting = false
        setKeepScreenOn(false)
        handler.removeCallbacksAndMessages(null)
        updateButtonText(label)
    }

    private fun scheduleNext(delayMs: Long) {
        if (!isRunning) return
        handler.postDelayed({ runCycle() }, delayMs)
    }

    private fun isInTargetApp(): Boolean {
        if (isRestarting) return true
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
        if (!isRunning || isBusy || isRestarting) return
        isBusy = true
        lastActivityMs = System.currentTimeMillis()

        if (!isInTargetApp()) {
            updateButtonText("■ BACK")
            launchGame(clearTask = false)
            isBusy = false
            scheduleNext(2000)
            return
        }

        updateButtonText(if (postSwipeChecks > 0) "■ VERIFY..." else "■ SCAN...")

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
                        handleScreenshot(bmp)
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
            handleScreenshot(bmp)
        }
    }

    private fun handleScreenshot(bitmap: Bitmap) {
        val (w, h) = screenSize()
        lastActivityMs = System.currentTimeMillis()

        val cleaned = try {
            GridSolver.cleanBitmapForOcr(bitmap)
        } catch (_: Throwable) {
            bitmap
        }
        val cleanedImg = InputImage.fromBitmap(cleaned, 0)
        recognizer.process(cleanedImg)
            .addOnSuccessListener { visionText ->
                val ocrGrid = GridSolver.extractParsedGrid(visionText, bitmap, w, h)
                if (cleaned !== bitmap && !cleaned.isRecycled) cleaned.recycle()

                if (!ocrGrid.isValid) {
                    handleNonGridOffline(bitmap, w, h)
                    return@addOnSuccessListener
                }

                nonGridTries = 0

                // Quick overlay popup check on ORIGINAL bitmap if stuck/after swipe or at start
                if (!levelSettled || postSwipeChecks == 2) {
                    val origImg = InputImage.fromBitmap(bitmap, 0)
                    recognizer.process(origImg)
                        .addOnSuccessListener { origText ->
                            val popupBtn = GridSolver.findActionButton(origText, h, overlayOnly = true)
                            if (popupBtn != null) {
                                if (!bitmap.isRecycled) bitmap.recycle()
                                updateButtonText("■ POPUP")
                                tap(popupBtn.x, popupBtn.y) {
                                    isBusy = false
                                    scheduleNext(1200)
                                }
                                return@addOnSuccessListener
                            }
                            continueWithGrid(bitmap, ocrGrid, w, h)
                        }
                        .addOnFailureListener {
                            continueWithGrid(bitmap, ocrGrid, w, h)
                        }
                } else {
                    continueWithGrid(bitmap, ocrGrid, w, h)
                }
            }
            .addOnFailureListener {
                if (cleaned !== bitmap && !cleaned.isRecycled) cleaned.recycle()
                sendToGemini(bitmap, GridSolver.emptyGrid(), w, h)
            }
    }

    private fun continueWithGrid(bitmap: Bitmap, ocrGrid: ParsedGrid, w: Int, h: Int) {
        if (!isRunning) {
            if (!bitmap.isRecycled) bitmap.recycle()
            isBusy = false
            return
        }

        if (levelStartMs == 0L) levelStartMs = System.currentTimeMillis()
        val elapsedMs = System.currentTimeMillis() - levelStartMs

        // Wait 550ms once when grid first appears so fade-in completes cleanly
        if (!levelSettled && apiCallsInLevel == 0 && !offlineTextTried) {
            levelSettled = true
            if (!bitmap.isRecycled) bitmap.recycle()
            updateButtonText("■ READY...")
            isBusy = false
            scheduleNext(550)
            return
        }

        // After swiping, wait 1 extra beat so game finishes highlighting / celebration
        if (postSwipeChecks == 1) {
            if (!bitmap.isRecycled) bitmap.recycle()
            postSwipeChecks = 2
            updateButtonText("■ VERIFY...")
            isBusy = false
            scheduleNext(800)
            return
        }

        // If EVERY cell is highlighted, level is definitely done!
        if (ocrGrid.unhighlightedCount() == 0 && swipeCounts.isNotEmpty()) {
            if (!bitmap.isRecycled) bitmap.recycle()
            finishLevel()
            return
        }

        postSwipeChecks = 0

        val curUnhl = ocrGrid.unhighlightedCount()
        val nowMs = System.currentTimeMillis()
        if (lastUnhlCount == -1 || curUnhl < lastUnhlCount) {
            lastUnhlCount = curUnhl
            lastProgressMs = nowMs
            // Reset sweep phase to 1 whenever new cells get highlighted so we hit hot lines first
            if (sweepPhase > 1) sweepPhase = 1
        }
        if (lastProgressMs == 0L) lastProgressMs = nowMs

        // Refresh offline dictionary hits for current unhighlighted cells
        if (DictionaryEngine.isLoaded) {
            dictHitsCache = DictionaryEngine.findAllWordsInGrid(ocrGrid, minLen = 3, maxLen = 14, minUnhighlighted = 1)
        }

        // STAGE 0: 100% OFFLINE Text-Clue Solver (0 AI, 0 Tokens, ~2s)
        if (!offlineTextTried) {
            offlineTextTried = true
            val gridTopY = ocrGrid.rowCenters.firstOrNull() ?: (h * 0.30f)
            val origImg = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(origImg)
                .addOnSuccessListener { origText ->
                    val darkWords = GridSolver.extractDarkClueWords(origText, bitmap, w, h, gridTopY)
                    if (darkWords.isNotEmpty()) {
                        val fakePuzzle = GeminiPuzzle("PUZZLE", darkWords, emptyList())
                        val moves = GridSolver.computeMoves(fakePuzzle, ocrGrid, w, h, swipeCounts, maxAttemptsPerCoord = 1)
                        if (moves.isNotEmpty()) {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            moves.forEach { triedWords.add(it.word) }
                            updateButtonText("■ OCR ${moves.size}W (0t)")
                            executeMoves(moves, 0, fastSweep = false)
                            return@addOnSuccessListener
                        }
                    }
                    proceedAfterOfflineText(bitmap, ocrGrid, w, h, elapsedMs)
                }
                .addOnFailureListener {
                    proceedAfterOfflineText(bitmap, ocrGrid, w, h, elapsedMs)
                }
            return
        }

        proceedAfterOfflineText(bitmap, ocrGrid, w, h, elapsedMs)
    }

    private fun proceedAfterOfflineText(bitmap: Bitmap, ocrGrid: ParsedGrid, w: Int, h: Int, elapsedMs: Long) {
        if (!isRunning) {
            if (!bitmap.isRecycled) bitmap.recycle()
            isBusy = false
            return
        }

        val nowMs = System.currentTimeMillis()
        val stallMs = if (lastProgressMs > 0L) nowMs - lastProgressMs else 0L
        val offlineOnly = isOfflineOnly()
        val hasAi = !offlineOnly && AiRouter.hasConfiguredKeys(this)

        // STAGE 1: 100% Offline Dictionary Burst (0 AI — clears ~90-95% of coin/photo/text words fast!)
        if (dictHitsCache.isNotEmpty()) {
            val batch = DictionaryEngine.toSwipeMoves(dictHitsCache, ocrGrid, swipeCounts, maxCount = 32)
            if (batch.isNotEmpty()) {
                if (!bitmap.isRecycled) bitmap.recycle()
                updateButtonText("■ DICT ${batch.size}W")
                executeMoves(batch, 0, fastSweep = true)
                return
            }
        }

        // STAGE 1b: Check nested real English words (e.g. OIL completely inside SOIL)
        if (!dictNestedTried && DictionaryEngine.isLoaded) {
            dictNestedTried = true
            val nested = DictionaryEngine.findAllWordsInGrid(ocrGrid, minLen = 3, maxLen = 7, minUnhighlighted = 0)
            val batch = DictionaryEngine.toSwipeMoves(nested, ocrGrid, swipeCounts, maxCount = 32)
            if (batch.isNotEmpty()) {
                if (!bitmap.isRecycled) bitmap.recycle()
                updateButtonText("■ NEST ${batch.size}W")
                executeMoves(batch, 0, fastSweep = true)
                return
            }
        }

        // STAGE 2: Escalating 4-Phase Exhaustive Combination Sweep (0 AI, zero OCR dependence!)
        // Covers EVERY straight-line segment on the board: P1(hot 4-dir) -> P2(white 4-dir) -> P3(rev 4-dir) -> P4(all 8-dir nested)
        if (stallMs < 120_000L && elapsedMs < 210_000L) {
            while (sweepPhase <= 4) {
                val sweep = GridSolver.generateExhaustiveSweep(
                    ocrGrid = ocrGrid,
                    phase = sweepPhase,
                    alreadyTried = sweepTried,
                    alreadySwiped = swipeCounts.keys,
                    batchSize = 36
                )
                if (sweep.isNotEmpty()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    updateButtonText("■ P$sweepPhase (${sweepTried.size})")
                    executeMoves(sweep, 0, fastSweep = true)
                    return
                }
                sweepPhase++
            }
        }

        // STAGE 3: Optional AI safety net (only if user disabled 100% Offline Mode and provided keys)
        if (hasAi && apiCallsInLevel < 2 && elapsedMs < 220_000L) {
            sendToGemini(bitmap, ocrGrid, w, h)
            return
        }

        if (!bitmap.isRecycled) bitmap.recycle()
        resetLevel()
        updateButtonText("■ RESTART")
        closeAndReopenGame()
    }

    private fun handleNonGridOffline(bitmap: Bitmap, w: Int, h: Int) {
        val origImg = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(origImg)
            .addOnSuccessListener { origText ->
                if (!isRunning) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    isBusy = false
                    return@addOnSuccessListener
                }

                // 1. Check for CLAIM / COLLECT / NO THANKS / OK popups FIRST (even after a swipe!)
                val btn = GridSolver.findActionButton(origText, h, overlayOnly = false)
                if (btn != null && btn.isDismissOnly) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    updateButtonText("■ TAP")
                    tap(btn.x, btn.y) {
                        isBusy = false
                        scheduleNext(1300)
                    }
                    return@addOnSuccessListener
                }

                // 2. Check for level complete banner
                if (GridSolver.isLevelComplete(origText, h) && swipeCounts.isNotEmpty()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    finishLevel()
                    return@addOnSuccessListener
                }

                // 3. After swiping, if grid disappeared, level is complete!
                if (postSwipeChecks > 0 && swipeCounts.isNotEmpty()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    postSwipeChecks++
                    if (postSwipeChecks >= 2) {
                        finishLevel()
                    } else {
                        updateButtonText("■ DONE?")
                        isBusy = false
                        scheduleNext(750)
                    }
                    return@addOnSuccessListener
                }

                // 4. Tap PLAY / NEXT / START when not just finished swiping
                if (btn != null && postSwipeChecks == 0) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    updateButtonText("■ TAP")
                    tap(btn.x, btn.y) {
                        isBusy = false
                        scheduleNext(1400)
                    }
                    return@addOnSuccessListener
                }

                // 5. Escalating recovery on unknown non-grid screen (splash/ad/popup)
                nonGridTries++
                when {
                    nonGridTries <= 2 -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        updateButtonText("■ LOAD...")
                        isBusy = false
                        scheduleNext(1300)
                    }
                    nonGridTries == 3 -> {
                        if (!isOfflineOnly() && AiRouter.hasConfiguredKeys(this)) {
                            sendToGemini(bitmap, GridSolver.emptyGrid(), w, h)
                        } else {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            updateButtonText("■ BACK")
                            performGlobalAction(GLOBAL_ACTION_BACK)
                            isBusy = false
                            scheduleNext(1400)
                        }
                    }
                    nonGridTries == 4 -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        updateButtonText("■ BACK")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        isBusy = false
                        scheduleNext(1100)
                    }
                    nonGridTries == 5 -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        updateButtonText("■ CLOSE X")
                        tap(w * 0.92f, h * 0.06f) {
                            isBusy = false
                            scheduleNext(1100)
                        }
                    }
                    else -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        resetLevel()
                        updateButtonText("■ RESTART")
                        closeAndReopenGame()
                    }
                }
            }
            .addOnFailureListener {
                sendToGemini(bitmap, GridSolver.emptyGrid(), w, h)
            }
    }

    private fun sendToGemini(bitmap: Bitmap, ocrGrid: ParsedGrid, w: Int, h: Int) {
        if (!isRunning) {
            if (!bitmap.isRecycled) bitmap.recycle()
            isBusy = false
            return
        }

        val unknownCount = if (ocrGrid.isValid) ocrGrid.rows.sumOf { r -> r.count { it == '?' } } else 999
        val useClueOnly = ocrGrid.isValid && unknownCount <= 1 && apiCallsInLevel == 0
        val preferSmart = apiCallsInLevel >= 1 // Escalate to flash on retries (e.g. missed coin word)

        val topFrac = if (ocrGrid.isValid) 0.11f else 0f
        val botFrac = when {
            useClueOnly -> {
                val rStep = if (ocrGrid.rowCenters.size >= 2) {
                    (ocrGrid.rowCenters.last() - ocrGrid.rowCenters.first()) / (ocrGrid.rowCenters.size - 1)
                } else h * 0.06f
                ((ocrGrid.rowCenters.first() - rStep * 0.65f) / h).coerceIn(0.24f, 0.36f)
            }
            ocrGrid.isValid -> 0.84f
            else -> 1f
        }
        val maxSide = when {
            useClueOnly -> 768
            apiCallsInLevel == 0 -> 1024
            else -> 1280
        }
        val quality = if (useClueOnly) 86 else 85

        val jpeg = try {
            GeminiClient.compressCropToJpeg(bitmap, topFrac, botFrac, maxSide, quality)
        } catch (_: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            isBusy = false
            scheduleNext(1400)
            return
        }
        if (!bitmap.isRecycled) bitmap.recycle()

        apiCallsInLevel++
        val maskedRows = if (ocrGrid.isValid) ocrGrid.maskedRows() else null
        val modeTag = if (useClueOnly && dictHitsCache.isNotEmpty()) "MCQ" else if (useClueOnly) "LITE" else "PRO"
        updateButtonText("■ AI #$apiCallsInLevel ($modeTag)")
        lastActivityMs = System.currentTimeMillis()

        val skipSnapshot = HashSet(triedWords)
        val mcqCandidates = if (ocrGrid.isValid && dictHitsCache.isNotEmpty()) {
            dictHitsCache.filter { it.word !in skipSnapshot }
                .take(75)
                .map { it.word }
        } else emptyList()

        Thread {
            val outcome = AiRouter.querySync(this, jpeg, maskedRows, useClueOnly, skipSnapshot, preferSmart, mcqCandidates)
            handler.post {
                lastActivityMs = System.currentTimeMillis()
                if (!isRunning) {
                    isBusy = false
                    return@post
                }

                when (outcome) {
                    is GeminiOutcome.NoKeys -> stopBot("▶ NO KEY")
                    is GeminiOutcome.RateLimited -> {
                        if (ocrGrid.isValid && dictHitsCache.isNotEmpty()) {
                            apiCallsInLevel = 2 // Jump straight to Stage 2 offline dictionary brute!
                            updateButtonText("■ 429→DICT")
                            isBusy = false
                            scheduleNext(300)
                        } else {
                            updateButtonText("■ 429 ${outcome.retrySec}s")
                            isBusy = false
                            scheduleNext(outcome.retrySec * 1000L)
                        }
                    }
                    is GeminiOutcome.Error -> {
                        errorRetries++
                        updateButtonText("■ ERR ($errorRetries)")
                        isBusy = false
                        scheduleNext(if (errorRetries <= 3) 2000L else 5000L)
                    }
                    is GeminiOutcome.Success -> {
                        errorRetries = 0
                        val puzzle = outcome.puzzle
                        when (puzzle.status) {
                            "COMPLETE" -> finishLevel()
                            "BUTTON" -> {
                                val b = puzzle.btn
                                if (b != null) {
                                    val tapY = (topFrac + b[0] * (botFrac - topFrac)) * h
                                    val tapX = b[1] * w
                                    updateButtonText("■ TAP")
                                    tap(tapX, tapY) {
                                        isBusy = false
                                        scheduleNext(1500)
                                    }
                                } else {
                                    isBusy = false
                                    scheduleNext(1300)
                                }
                            }
                            "WAIT" -> {
                                updateButtonText("■ WAIT...")
                                isBusy = false
                                scheduleNext(1600)
                            }
                            else -> dispatchPuzzleMoves(puzzle, ocrGrid, w, h)
                        }
                    }
                }
            }
        }.start()
    }

    private fun finishLevel() {
        solvedLevels++
        resetLevel()
        updateButtonText("■ DONE ($solvedLevels)")
        if (autoRestart()) {
            handler.postDelayed({ closeAndReopenGame() }, 600)
        } else {
            isBusy = false
            scheduleNext(1400)
        }
    }

    private fun dispatchPuzzleMoves(puzzle: GeminiPuzzle, ocrGrid: ParsedGrid, w: Int, h: Int) {
        if (!isRunning) {
            isBusy = false
            return
        }
        val moves = GridSolver.computeMoves(puzzle, ocrGrid, w, h, swipeCounts, maxAttemptsPerCoord = 1)
        if (moves.isNotEmpty()) {
            emptyRetries = 0
            moves.forEach { triedWords.add(it.word) }
            val tokTag = if (puzzle.tokens > 0) " • ${puzzle.tokens}t" else ""
            updateButtonText("■ ${moves.size}W$tokTag")
            executeMoves(moves, 0, fastSweep = false)
            return
        }

        if (puzzle.words.isEmpty() && swipeCounts.isNotEmpty()) {
            finishLevel()
            return
        }

        // Do NOT clear swipeCounts blindly — only retry if unhighlighted cells remain
        emptyRetries++
        if (emptyRetries <= 2) {
            updateButtonText("■ RE-SCAN")
            isBusy = false
            scheduleNext(1500)
        } else {
            // Allow 1 extra retry on unhighlighted coords only
            swipeCounts.clear()
            emptyRetries = 0
            updateButtonText("■ RETRY...")
            isBusy = false
            scheduleNext(1000)
        }
    }

    private fun executeMoves(moves: List<SwipeMove>, index: Int, fastSweep: Boolean) {
        if (!isRunning) {
            isBusy = false
            return
        }
        lastActivityMs = System.currentTimeMillis()
        if (index >= moves.size) {
            postSwipeChecks = 1
            isBusy = false
            updateButtonText("■ CHECK...")
            scheduleNext(if (fastSweep) 550L else if (isTurbo()) 950L else 1400L)
            return
        }
        val m = moves[index]
        val dist = hypot((m.x2 - m.x1).toDouble(), (m.y2 - m.y1).toDouble())
        val dur = when {
            fastSweep && isTurbo() -> (75.0 + dist * 0.10).toLong().coerceIn(75L, 160L)
            fastSweep -> (115.0 + dist * 0.14).toLong().coerceIn(115L, 220L)
            isTurbo() -> (140.0 + dist * 0.20).toLong().coerceIn(150L, 310L) + Random.nextLong(-10, 15)
            else -> (210.0 + dist * 0.28).toLong().coerceIn(210L, 410L) + Random.nextLong(-20, 30)
        }
        val gap = when {
            fastSweep && isTurbo() -> 38L
            fastSweep -> 65L
            isTurbo() -> 105L
            else -> 195L
        }
        swipe(m.x1, m.y1, m.x2, m.y2, dur.coerceAtLeast(75L)) {
            handler.postDelayed({ executeMoves(moves, index + 1, fastSweep) }, gap)
        }
    }

    /**
     * 100% guaranteed app kill on Android 10+:
     * Opens App Info -> clicks "Force stop" -> clicks "OK" -> relaunches fresh.
     * Falls back to Recents swipe if Settings node isn't found.
     */
    private fun closeAndReopenGame() {
        if (!isRunning) {
            isBusy = false
            return
        }
        isRestarting = true
        lastActivityMs = System.currentTimeMillis()
        updateButtonText("■ KILLING...")

        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${targetPkg()}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            fallbackRecentsRestart()
            return
        }

        handler.postDelayed({ clickForceStopStep(attempt = 1) }, 850)
    }

    private fun clickForceStopStep(attempt: Int) {
        if (!isRunning) { finishRestart(relaunch = false); return }
        val root = rootInActiveWindow
        val labels = listOf("Force stop", "FORCE STOP", "ज़बरदस्ती रोकें", "Stop app")
        val node = findClickableByLabels(root, labels)

        if (node != null) {
            if (!node.isEnabled) {
                // Already force-stopped!
                handler.postDelayed({ finishRestart(relaunch = true) }, 350)
                return
            }
            clickNode(node)
            handler.postDelayed({ clickConfirmOkStep(attempt = 1) }, 550)
            return
        }

        if (attempt < 3) {
            handler.postDelayed({ clickForceStopStep(attempt + 1) }, 600)
        } else {
            fallbackRecentsRestart()
        }
    }

    private fun clickConfirmOkStep(attempt: Int) {
        if (!isRunning) { finishRestart(relaunch = false); return }
        val root = rootInActiveWindow
        val labels = listOf("OK", "Ok", "Force stop", "FORCE STOP", "ठीक है", "Yes")
        val node = findClickableByLabels(root, labels)

        if (node != null && node.isEnabled) {
            clickNode(node)
            handler.postDelayed({ finishRestart(relaunch = true) }, 450)
            return
        }

        if (attempt < 3) {
            handler.postDelayed({ clickConfirmOkStep(attempt + 1) }, 450)
        } else {
            finishRestart(relaunch = true)
        }
    }

    private fun findClickableByLabels(root: AccessibilityNodeInfo?, labels: List<String>): AccessibilityNodeInfo? {
        if (root == null) return null
        for (lbl in labels) {
            val list = try { root.findAccessibilityNodeInfosByText(lbl) } catch (_: Throwable) { null }
            if (list != null) {
                for (n in list) {
                    val text = n.text?.toString()?.trim().orEmpty()
                    val desc = n.contentDescription?.toString()?.trim().orEmpty()
                    if (text.equals(lbl, ignoreCase = true) || desc.equals(lbl, ignoreCase = true)) {
                        var cur: AccessibilityNodeInfo? = n
                        var depth = 0
                        while (cur != null && depth < 4) {
                            if (cur.isClickable) return cur
                            cur = cur.parent
                            depth++
                        }
                        return n
                    }
                }
            }
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo) {
        val ok = try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
        if (!ok) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (!r.isEmpty) {
                tap(r.exactCenterX(), r.exactCenterY()) {}
            }
        }
    }

    private fun fallbackRecentsRestart() {
        val (w, h) = screenSize()
        performGlobalAction(GLOBAL_ACTION_RECENTS)
        handler.postDelayed({
            if (!isRunning) { finishRestart(relaunch = false); return@postDelayed }
            swipe(w * 0.5f, h * 0.70f, w * 0.5f, h * 0.08f, 220) {
                handler.postDelayed({
                    if (!isRunning) { finishRestart(relaunch = false); return@postDelayed }
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    handler.postDelayed({ finishRestart(relaunch = true) }, 650)
                }, 550)
            }
        }, 750)
    }

    private fun finishRestart(relaunch: Boolean) {
        isRestarting = false
        isBusy = false
        lastActivityMs = System.currentTimeMillis()
        if (!relaunch || !isRunning) return
        launchGame(clearTask = true)
        updateButtonText("■ STOP ($solvedLevels)")
        scheduleNext(loadWaitMs())
    }

    private fun launchGame(clearTask: Boolean) {
        val intent = packageManager.getLaunchIntentForPackage(targetPkg())?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (clearTask) {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            } else {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        if (intent != null) startActivity(intent)
    }

    private fun tap(x: Float, y: Float, onDone: () -> Unit) {
        swipe(x, y, x + 1f, y + 1f, 65, onDone)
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
