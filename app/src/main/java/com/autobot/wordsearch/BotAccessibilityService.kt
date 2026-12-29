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

    override fun onServiceConnected() {
        super.onServiceConnected()
        showFloatingButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Handled by active polling loop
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
    private fun targetPkg() = getPrefs().getString("pkg", "com.playsimple.wordsearch") ?: "com.playsimple.wordsearch"
    private fun loadWaitMs() = (getPrefs().getInt("load_wait", 6) * 1000L)
    private fun baseSwipeMs() = getPrefs().getInt("swipe_ms", 320).toLong()

    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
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

    private fun startBot() {
        isRunning = true
        isBusy = false
        stuckCount = 0
        updateButtonText("■ STOP ($solvedLevels)")
        launchGame()
        scheduleNext(loadWaitMs())
    }

    private fun stopBot() {
        isRunning = false
        isBusy = false
        handler.removeCallbacksAndMessages(null)
        updateButtonText("▶ START")
    }

    private fun scheduleNext(delayMs: Long) {
        if (!isRunning) return
        handler.postDelayed({ runCycle() }, delayMs)
    }

    private fun runCycle() {
        if (!isRunning || isBusy) return
        isBusy = true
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
                            scheduleNext(2000)
                            return
                        }
                        processBitmap(bmp)
                    }

                    override fun onFailure(errorCode: Int) {
                        isBusy = false
                        updateButtonText("■ RETRY")
                        scheduleNext(2000)
                    }
                }
            )
        } else {
            val bmp = ScreenCaptureService.captureBitmap()
            if (bmp == null || !isRunning) {
                isBusy = false
                updateButtonText(if (ScreenCaptureService.isReady) "■ WAIT..." else "■ NO CAP")
                scheduleNext(1500)
                return
            }
            processBitmap(bmp)
        }
    }

    private fun processBitmap(bitmap: Bitmap) {
        val (w, h) = screenSize()
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                bitmap.recycle()
                if (!isRunning) { isBusy = false; return@addOnSuccessListener }

                val moves = PuzzleSolver.solve(visionText, w, h)
                if (moves.isNotEmpty()) {
                    stuckCount = 0
                    updateButtonText("■ ${moves.size}W")
                    executeMoves(moves, 0)
                } else {
                    stuckCount++
                    val btn = PuzzleSolver.findActionButton(visionText, w, h)
                    if (btn != null && stuckCount <= 2) {
                        updateButtonText("■ TAP")
                        tap(btn.x, btn.y) {
                            isBusy = false
                            scheduleNext(2500)
                        }
                    } else if (stuckCount >= 4) {
                        stuckCount = 0
                        updateButtonText("■ RESET")
                        closeAndReopenGame()
                    } else {
                        isBusy = false
                        scheduleNext(2000)
                    }
                }
            }
            .addOnFailureListener {
                bitmap.recycle()
                isBusy = false
                scheduleNext(2000)
            }
    }

    private fun executeMoves(moves: List<SwipeMove>, index: Int) {
        if (!isRunning) { isBusy = false; return }
        if (index >= moves.size) {
            solvedLevels++
            updateButtonText("■ RESTART")
            // Wait for level complete animation, then close & reopen
            handler.postDelayed({ closeAndReopenGame() }, 2500)
            return
        }
        val m = moves[index]
        val jitter = Random.nextLong(-40, 80)
        swipe(m.x1, m.y1, m.x2, m.y2, (baseSwipeMs() + jitter).coerceAtLeast(150)) {
            handler.postDelayed({ executeMoves(moves, index + 1) }, 380)
        }
    }

    private fun closeAndReopenGame() {
        if (!isRunning) { isBusy = false; return }
        val (w, h) = screenSize()
        performGlobalAction(GLOBAL_ACTION_RECENTS)
        handler.postDelayed({
            if (!isRunning) { isBusy = false; return@postDelayed }
            // Swipe up center card to clear from recents
            swipe(w * 0.5f, h * 0.65f, w * 0.5f, h * 0.12f, 260) {
                handler.postDelayed({
                    if (!isRunning) { isBusy = false; return@postDelayed }
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    handler.postDelayed({
                        if (!isRunning) { isBusy = false; return@postDelayed }
                        launchGame()
                        isBusy = false
                        updateButtonText("■ STOP ($solvedLevels)")
                        scheduleNext(loadWaitMs())
                    }, 1200)
                }, 900)
            }
        }, 900)
    }

    private fun launchGame() {
        val intent = packageManager.getLaunchIntentForPackage(targetPkg())?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (intent != null) startActivity(intent)
    }

    private fun tap(x: Float, y: Float, onDone: () -> Unit) {
        swipe(x, y, x + 1f, y + 1f, 80, onDone)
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
