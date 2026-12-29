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
    private var solvedLevels = 0
    private var emptyRetries = 0
    private var errorRetries = 0
    private var lastActivityMs = 0L
    private val swipedInLevel = mutableSetOf<String>()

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
        swipedInLevel.clear()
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
        val jpeg = try {
            GeminiClient.compressToJpeg(bitmap, 960, 82)
        } catch (_: Throwable) {
            bitmap.recycle()
            isBusy = false
            scheduleNext(1500)
            return
        }

        updateButtonText("■ GEMINI...")
        lastActivityMs = System.currentTimeMillis()

        Thread {
            val outcome = GeminiClient.querySync(this, jpeg)
            handler.post {
                lastActivityMs = System.currentTimeMillis()
                if (!isRunning) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    isBusy = false
                    return@post
                }

                when (outcome) {
                    is GeminiOutcome.NoKeys -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        stopBot("▶ NO KEY")
                    }
                    is GeminiOutcome.RateLimited -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        updateButtonText("■ 429 ${outcome.retrySec}s")
                        isBusy = false
                        scheduleNext(outcome.retrySec * 1000L)
                    }
                    is GeminiOutcome.Error -> {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        errorRetries++
                        updateButtonText("■ ERR ($errorRetries)")
                        isBusy = false
                        scheduleNext(if (errorRetries <= 3) 2500L else 6000L)
                    }
                    is GeminiOutcome.Success -> {
                        errorRetries = 0
                        val puzzle = outcome.puzzle
                        when (puzzle.status) {
                            "COMPLETE" -> {
                                if (!bitmap.isRecycled) bitmap.recycle()
                                solvedLevels++
                                resetLevel()
                                updateButtonText("■ DONE ($solvedLevels)")
                                if (autoRestart()) {
                                    handler.postDelayed({ closeAndReopenGame() }, 900)
                                } else {
                                    // Tap center-bottom area or wait for NEXT button
                                    isBusy = false
                                    scheduleNext(2000)
                                }
                            }
                            "BUTTON" -> {
                                if (!bitmap.isRecycled) bitmap.recycle()
                                val b = puzzle.btn
                                if (b != null) {
                                    updateButtonText("■ TAP")
                                    tap(b[1] * w, b[0] * h) {
                                        isBusy = false
                                        scheduleNext(1800)
                                    }
                                } else {
                                    isBusy = false
                                    scheduleNext(1500)
                                }
                            }
                            "WAIT" -> {
                                if (!bitmap.isRecycled) bitmap.recycle()
                                updateButtonText("■ WAIT...")
                                isBusy = false
                                scheduleNext(2000)
                            }
                            else -> {
                                // PUZZLE: calibrate exact pixel centers with ML Kit (fast, offline)
                                val image = InputImage.fromBitmap(bitmap, 0)
                                recognizer.process(image)
                                    .addOnSuccessListener { visionText ->
                                        val centers = GridSolver.extractGridCenters(visionText, w, h)
                                        if (!bitmap.isRecycled) bitmap.recycle()
                                        dispatchPuzzleMoves(puzzle, centers, w, h)
                                    }
                                    .addOnFailureListener {
                                        if (!bitmap.isRecycled) bitmap.recycle()
                                        dispatchPuzzleMoves(puzzle, GridCenters(emptyList(), emptyList()), w, h)
                                    }
                            }
                        }
                    }
                }
            }
        }.start()
    }

    private fun dispatchPuzzleMoves(puzzle: GeminiPuzzle, centers: GridCenters, w: Int, h: Int) {
        if (!isRunning) {
            isBusy = false
            return
        }
        val moves = GridSolver.computeMoves(puzzle, centers, w, h, swipedInLevel)
        if (moves.isNotEmpty()) {
            emptyRetries = 0
            updateButtonText("■ ${moves.size}W ($solvedLevels)")
            executeMoves(moves, 0)
            return
        }

        // If Gemini returned 0 unsolved words and we already swiped, level is done
        if (puzzle.words.isEmpty() && swipedInLevel.isNotEmpty()) {
            solvedLevels++
            resetLevel()
            updateButtonText("■ DONE ($solvedLevels)")
            if (autoRestart()) {
                handler.postDelayed({ closeAndReopenGame() }, 900)
            } else {
                isBusy = false
                scheduleNext(2000)
            }
            return
        }

        // Otherwise clear swiped cache once in case a swipe didn't register
        emptyRetries++
        if (emptyRetries == 1 && swipedInLevel.isNotEmpty()) {
            swipedInLevel.clear()
            updateButtonText("■ RE-SWIPE")
            isBusy = false
            scheduleNext(1200)
        } else {
            updateButtonText("■ RE-SCAN")
            isBusy = false
            scheduleNext(2500)
        }
    }

    private fun executeMoves(moves: List<SwipeMove>, index: Int) {
        if (!isRunning) {
            isBusy = false
            return
        }
        lastActivityMs = System.currentTimeMillis()
        if (index >= moves.size) {
            isBusy = false
            updateButtonText("■ CHECK...")
            scheduleNext(if (isTurbo()) 1200L else 1800L)
            return
        }
        val m = moves[index]
        val dur = if (isTurbo()) 130L + Random.nextLong(-15, 25) else 260L + Random.nextLong(-30, 50)
        val gap = if (isTurbo()) 110L else 260L
        swipe(m.x1, m.y1, m.x2, m.y2, dur.coerceAtLeast(100L)) {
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
