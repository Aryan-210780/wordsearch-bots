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
    private var solvedLevels = 0
    private var emptyRetries = 0
    private var errorRetries = 0
    private var apiCallsInLevel = 0
    private var postSwipeChecks = 0
    private var levelSettled = false
    private var nonGridTries = 0
    private var lastActivityMs = 0L
    private val swipeCounts = mutableMapOf<String, Int>()

    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (System.currentTimeMillis() - lastActivityMs > 45_000L) {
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
    }

    private fun startBot() {
        if (GeminiClient.getKeys(this).isEmpty()) {
            updateButtonText("▶ NO KEY")
            return
        }
        isRunning = true
        isBusy = false
        lastActivityMs = System.currentTimeMillis()
        resetLevel()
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

        updateButtonText("■ CAP...")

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
                        scheduleNext(1200)
                    }
                }
            )
        } else {
            val bmp = ScreenCaptureService.captureBitmap()
            if (bmp == null || !isRunning) {
                isBusy = false
                updateButtonText(if (ScreenCaptureService.isReady) "■ WAIT..." else "■ NO CAP")
                scheduleNext(900)
                return
            }
            handleScreenshot(bmp)
        }
    }

    private fun handleScreenshot(bitmap: Bitmap) {
        val (w, h) = screenSize()
        updateButtonText(if (postSwipeChecks > 0) "■ VERIFY..." else "■ SCAN...")
        lastActivityMs = System.currentTimeMillis()

        // Step 1: Fast local ML Kit OCR on cleaned B&W grid (~150ms) for exact letters & pixel centers
        val cleaned = try {
            GridSolver.cleanBitmapForOcr(bitmap)
        } catch (_: Throwable) {
            bitmap
        }
        val cleanedImg = InputImage.fromBitmap(cleaned, 0)
        recognizer.process(cleanedImg)
            .addOnSuccessListener { visionText ->
                val ocrGrid = GridSolver.extractParsedGrid(visionText, w, h)
                if (cleaned !== bitmap && !cleaned.isRecycled) cleaned.recycle()

                if (!ocrGrid.isValid) {
                    // Grid not visible: scan ORIGINAL bitmap so white text on colored buttons (PLAY/NEXT/GREAT) is readable!
                    handleNonGridOffline(bitmap, w, h)
                    return@addOnSuccessListener
                }

                nonGridTries = 0

                // Level just opened: wait 650ms once so fade-in animation finishes before 1-shot Gemini capture
                if (!levelSettled && apiCallsInLevel == 0) {
                    levelSettled = true
                    if (!bitmap.isRecycled) bitmap.recycle()
                    updateButtonText("■ READY...")
                    isBusy = false
                    scheduleNext(650)
                    return@addOnSuccessListener
                }

                // After swiping a full batch, wait 1 extra beat so game finishes highlighting / celebration
                if (postSwipeChecks == 1) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    postSwipeChecks = 2
                    updateButtonText("■ VERIFY...")
                    isBusy = false
                    scheduleNext(950)
                    return@addOnSuccessListener
                }

                postSwipeChecks = 0
                sendToGemini(bitmap, ocrGrid, w, h)
            }
            .addOnFailureListener {
                if (cleaned !== bitmap && !cleaned.isRecycled) cleaned.recycle()
                sendToGemini(bitmap, ParsedGrid(emptyList(), emptyList(), emptyList()), w, h)
            }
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

                if (GridSolver.isLevelComplete(origText, h) && swipeCounts.isNotEmpty()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    finishLevel()
                    return@addOnSuccessListener
                }

                val btn = GridSolver.findActionButton(origText, h)
                if (btn != null && postSwipeChecks == 0) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    updateButtonText("■ TAP")
                    tap(btn.x, btn.y) {
                        isBusy = false
                        scheduleNext(1500)
                    }
                    return@addOnSuccessListener
                }

                // After swiping a full batch, if grid disappeared, level is complete!
                if (postSwipeChecks > 0 && swipeCounts.isNotEmpty()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    postSwipeChecks++
                    if (postSwipeChecks >= 2) {
                        finishLevel()
                    } else {
                        updateButtonText("■ DONE?")
                        isBusy = false
                        scheduleNext(800)
                    }
                    return@addOnSuccessListener
                }

                // Still loading splash screen / transition: wait before wasting a Gemini call
                nonGridTries++
                if (nonGridTries <= 2) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    updateButtonText("■ LOAD...")
                    isBusy = false
                    scheduleNext(1400)
                    return@addOnSuccessListener
                }

                // After 2 waits, ask Gemini if a custom popup/X button is blocking
                sendToGemini(bitmap, ParsedGrid(emptyList(), emptyList(), emptyList()), w, h)
            }
            .addOnFailureListener {
                sendToGemini(bitmap, ParsedGrid(emptyList(), emptyList(), emptyList()), w, h)
            }
    }

    private fun sendToGemini(bitmap: Bitmap, ocrGrid: ParsedGrid, w: Int, h: Int) {
        if (!isRunning) {
            if (!bitmap.isRecycled) bitmap.recycle()
            isBusy = false
            return
        }

        // Token Saver: if OCR grid is clean (<=1 '?') on the 1st call, send ONLY the top clue strip (<=768px = 1 vision tile!)
        val unknownCount = if (ocrGrid.isValid) ocrGrid.rows.sumOf { r -> r.count { it == '?' } } else 999
        val useClueOnly = ocrGrid.isValid && unknownCount <= 1 && apiCallsInLevel == 0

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
            scheduleNext(1500)
            return
        }
        if (!bitmap.isRecycled) bitmap.recycle()

        apiCallsInLevel++
        updateButtonText(if (useClueOnly) "■ AI #$apiCallsInLevel (LITE)" else "■ AI #$apiCallsInLevel...")
        lastActivityMs = System.currentTimeMillis()

        Thread {
            val outcome = GeminiClient.querySync(this, jpeg, if (ocrGrid.isValid) ocrGrid.rows else null, useClueOnly)
            handler.post {
                lastActivityMs = System.currentTimeMillis()
                if (!isRunning) {
                    isBusy = false
                    return@post
                }

                when (outcome) {
                    is GeminiOutcome.NoKeys -> stopBot("▶ NO KEY")
                    is GeminiOutcome.RateLimited -> {
                        updateButtonText("■ 429 ${outcome.retrySec}s")
                        isBusy = false
                        scheduleNext(outcome.retrySec * 1000L)
                    }
                    is GeminiOutcome.Error -> {
                        errorRetries++
                        updateButtonText("■ ERR ($errorRetries)")
                        isBusy = false
                        scheduleNext(if (errorRetries <= 3) 2200L else 5500L)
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
                                        scheduleNext(1600)
                                    }
                                } else {
                                    isBusy = false
                                    scheduleNext(1400)
                                }
                            }
                            "WAIT" -> {
                                updateButtonText("■ WAIT...")
                                isBusy = false
                                scheduleNext(1800)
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
        val calls = apiCallsInLevel
        resetLevel()
        updateButtonText("■ DONE ($solvedLevels)")
        if (autoRestart()) {
            handler.postDelayed({ closeAndReopenGame() }, 700)
        } else {
            isBusy = false
            scheduleNext(1500)
        }
    }

    private fun dispatchPuzzleMoves(puzzle: GeminiPuzzle, ocrGrid: ParsedGrid, w: Int, h: Int) {
        if (!isRunning) {
            isBusy = false
            return
        }
        val moves = GridSolver.computeMoves(puzzle, ocrGrid, w, h, swipeCounts, maxAttemptsPerCoord = 2)
        if (moves.isNotEmpty()) {
            emptyRetries = 0
            val tokTag = if (puzzle.tokens > 0) " • ${puzzle.tokens}t" else ""
            updateButtonText("■ ${moves.size}W$tokTag")
            executeMoves(moves, 0)
            return
        }

        if (puzzle.words.isEmpty() && swipeCounts.isNotEmpty()) {
            finishLevel()
            return
        }

        emptyRetries++
        if (emptyRetries == 1 && swipeCounts.isNotEmpty()) {
            swipeCounts.clear()
            updateButtonText("■ RE-SWIPE")
            isBusy = false
            scheduleNext(900)
        } else {
            updateButtonText("■ RE-SCAN")
            isBusy = false
            scheduleNext(2000)
        }
    }

    private fun executeMoves(moves: List<SwipeMove>, index: Int) {
        if (!isRunning) {
            isBusy = false
            return
        }
        lastActivityMs = System.currentTimeMillis()
        if (index >= moves.size) {
            postSwipeChecks = 1
            isBusy = false
            updateButtonText("■ CHECK...")
            scheduleNext(if (isTurbo()) 1000L else 1500L)
            return
        }
        val m = moves[index]
        val dist = hypot((m.x2 - m.x1).toDouble(), (m.y2 - m.y1).toDouble())
        val dur = if (isTurbo()) {
            (150.0 + dist * 0.22).toLong().coerceIn(160L, 340L) + Random.nextLong(-10, 15)
        } else {
            (220.0 + dist * 0.30).toLong().coerceIn(220L, 440L) + Random.nextLong(-20, 30)
        }
        val gap = if (isTurbo()) 120L else 220L
        swipe(m.x1, m.y1, m.x2, m.y2, dur.coerceAtLeast(140L)) {
            handler.postDelayed({ executeMoves(moves, index + 1) }, gap)
        }
    }

    private fun closeAndReopenGame() {
        if (!isRunning) {
            isBusy = false
            return
        }
        lastActivityMs = System.currentTimeMillis()
        val (w, h) = screenSize()
        performGlobalAction(GLOBAL_ACTION_RECENTS)
        handler.postDelayed({
            if (!isRunning) { isBusy = false; return@postDelayed }
            swipe(w * 0.5f, h * 0.65f, w * 0.5f, h * 0.12f, 200) {
                handler.postDelayed({
                    if (!isRunning) { isBusy = false; return@postDelayed }
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    handler.postDelayed({
                        if (!isRunning) { isBusy = false; return@postDelayed }
                        launchGame()
                        isBusy = false
                        updateButtonText("■ STOP ($solvedLevels)")
                        scheduleNext(loadWaitMs())
                    }, 700)
                }, 550)
            }
        }, 600)
    }

    private fun launchGame() {
        val intent = packageManager.getLaunchIntentForPackage(targetPkg())?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (intent != null) startActivity(intent)
    }

    private fun tap(x: Float, y: Float, onDone: () -> Unit) {
        swipe(x, y, x + 1f, y + 1f, 70, onDone)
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
