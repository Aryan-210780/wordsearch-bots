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
import kotlin.random.Random

class BotAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private var windowManager: WindowManager? = null
    private var floatBtn: TextView? = null
    private var floatParams: WindowManager.LayoutParams? = null

    private var isRunning = false
    private var isBusy = false
    private var stuckCount = 0
    private var solvedLevels = 0
    private var swipedAnyInLevel = false
    private var useCleanedOcr = true
    private var lastActivityMs = 0L

    private val attemptedWords = mutableSetOf<String>()
    private val triedKeys = mutableSetOf<String>()

    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val elapsed = System.currentTimeMillis() - lastActivityMs
            if (elapsed > 40_000L) {
                isBusy = false
                lastActivityMs = System.currentTimeMillis()
                updateButtonText("■ RECOVER")
                launchGame()
                scheduleNext(2500)
            }
            handler.postDelayed(this, 20_000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        DictionaryManager.init(this)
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
        useCleanedOcr = true
        attemptedWords.clear()
        triedKeys.clear()
    }

    private fun startBot() {
        isRunning = true
        isBusy = false
        lastActivityMs = System.currentTimeMillis()
        resetLevelTracking()
        setKeepScreenOn(true)
        DictionaryManager.init(this)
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
            scheduleNext(2000)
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
                scheduleNext(700)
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

                    // 1. Visible text words from word bank (fastest & exact)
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

                    // 2. If NO text words remain AND NO hidden coin/image clues remain -> level finished!
                    if (result.unsolvedWords.isEmpty() && !result.hasHiddenOrImageClues && swipedAnyInLevel) {
                        stuckCount++
                        if (stuckCount >= 2 || isTurbo()) {
                            solvedLevels++
                            resetLevelTracking()
                            updateButtonText("■ DONE ($solvedLevels)")
                            handler.postDelayed({ closeAndReopenGame() }, if (isTurbo()) 650L else 1100L)
                        } else {
                            isBusy = false
                            scheduleNext(800)
                        }
                        return@addOnSuccessListener
                    }

                    // 3. Full Offline Dictionary Scan (solves hidden coin clues, photo clues & missed words!)
                    val dictBatch = PuzzleSolver.findDictionaryBatch(
                        grid = result.grid,
                        alreadyTried = triedKeys,
                        batchSize = 18
                    )
                    if (dictBatch.isNotEmpty()) {
                        stuckCount = 0
                        swipedAnyInLevel = true
                        useCleanedOcr = true
                        updateButtonText("■ DICT ${dictBatch.size}W")
                        executeMoves(dictBatch, 0, fastMode = true)
                        return@addOnSuccessListener
                    }

                    // 4. Toggle OCR mode once (B&W <-> original) to pick up any faint letter
                    stuckCount++
                    if (stuckCount == 1) {
                        useCleanedOcr = !useCleanedOcr
                        isBusy = false
                        updateButtonText("■ OCR2")
                        scheduleNext(300)
                        return@addOnSuccessListener
                    }

                    // 5. Fuzzy 1-letter-error dictionary scan (catches O/Q, I/L, '?' OCR glitches)
                    val fuzzyBatch = PuzzleSolver.findFuzzyDictionaryBatch(
                        grid = result.grid,
                        alreadyTried = triedKeys,
                        batchSize = 18
                    )
                    if (fuzzyBatch.isNotEmpty()) {
                        swipedAnyInLevel = true
                        updateButtonText("■ FUZZY ${fuzzyBatch.size}W")
                        executeMoves(fuzzyBatch, 0, fastMode = true)
                        return@addOnSuccessListener
                    }

                    // 6. Ultimate fallback: Smart unhighlighted-only sweep
                    if (autoSweepEnabled()) {
                        val lengths = result.unsolvedWords.map { it.length }
                        val sweepBatch = PuzzleSolver.generateSweepBatch(
                            grid = result.grid,
                            targetLengths = lengths,
                            alreadyTried = triedKeys,
                            batchSize = 45
                        )
                        if (sweepBatch.isNotEmpty()) {
                            swipedAnyInLevel = true
                            updateButtonText("■ SWEEP (${triedKeys.size})")
                            executeMoves(sweepBatch, 0, fastMode = true)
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
                scheduleNext(900)
            }
    }

    private fun handleNonGridScreen(visionText: com.google.mlkit.vision.text.Text, w: Int, h: Int) {
        if (PuzzleSolver.isLevelComplete(visionText, h) && swipedAnyInLevel) {
            solvedLevels++
            resetLevelTracking()
            updateButtonText("■ DONE ($solvedLevels)")
            handler.postDelayed({ closeAndReopenGame() }, if (isTurbo()) 550L else 1000L)
            return
        }

        if (useCleanedOcr && stuckCount == 0) {
            useCleanedOcr = false
            stuckCount++
            isBusy = false
            scheduleNext(400)
            return
        }

        stuckCount++
        val btn = PuzzleSolver.findActionButton(visionText, w, h)
        if (btn != null && stuckCount <= 3) {
            updateButtonText("■ TAP")
            tap(btn.x, btn.y) {
                isBusy = false
                scheduleNext(1400)
            }
        } else if (stuckCount == 4) {
            updateButtonText("■ BACK")
            performGlobalAction(GLOBAL_ACTION_BACK)
            isBusy = false
            scheduleNext(1100)
        } else if (stuckCount == 5) {
            updateButtonText("■ CLOSE X")
            tap(w * 0.92f, h * 0.06f) {
                isBusy = false
                scheduleNext(1100)
            }
        } else if (stuckCount >= 7) {
            resetLevelTracking()
            updateButtonText("■ RESET")
            closeAndReopenGame()
        } else {
            isBusy = false
            scheduleNext(1000)
        }
    }

    private fun executeMoves(moves: List<SwipeMove>, index: Int, fastMode: Boolean) {
        if (!isRunning) { isBusy = false; return }
        lastActivityMs = System.currentTimeMillis()

        if (index >= moves.size) {
            isBusy = false
            updateButtonText("■ CHECK...")
            val checkDelay = when {
                fastMode && isTurbo() -> 420L
                fastMode -> 750L
                isTurbo() -> 650L
                else -> 1200L
            }
            scheduleNext(checkDelay)
            return
        }

        val m = moves[index]
        val turbo = isTurbo()
        val dur = when {
            fastMode && turbo -> 75L
            fastMode -> 120L
            turbo -> 115L + Random.nextLong(-15, 20)
            else -> (baseSwipeMs() + Random.nextLong(-25, 45)).coerceAtLeast(110L)
        }
        val gap = when {
            fastMode && turbo -> 35L
            fastMode -> 70L
            turbo -> 75L
            else -> 220L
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
                    }, 600)
                }, 480)
            }
        }, 520)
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
