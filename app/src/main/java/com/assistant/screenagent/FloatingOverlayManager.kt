package com.assistant.screenagent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import kotlin.math.abs

class FloatingOverlayManager(
    private val context: Context,
    private val useAccessibilityOverlay: Boolean,
    private val onReadClicked: () -> Unit,
    private val onAutoReadClicked: () -> Unit,
    private val onStopClicked: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var overlayView: View? = null
    private var statusView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    val isShowing: Boolean get() = overlayView != null

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(): Boolean {
        if (overlayView != null) return true

        val overlayType = if (useAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            if (!Settings.canDrawOverlays(context)) return false
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

        return try {
            val view = LayoutInflater.from(context).inflate(R.layout.overlay_bar, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 24
                y = 180
            }

            statusView = view.findViewById(R.id.overlay_status_text)

            view.findViewById<Button>(R.id.overlay_btn_app).setOnClickListener {
                val intent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                context.startActivity(intent)
            }
            view.findViewById<Button>(R.id.overlay_btn_read).setOnClickListener {
                onReadClicked()
            }
            view.findViewById<Button>(R.id.overlay_btn_auto).setOnClickListener {
                onAutoReadClicked()
            }
            view.findViewById<Button>(R.id.overlay_btn_stop).setOnClickListener {
                onStopClicked()
            }

            val dragHandle = view.findViewById<View>(R.id.overlay_drag_handle)
            attachDragListener(dragHandle, view, params)
            attachDragListener(view, view, params)

            windowManager.addView(view, params)
            overlayView = view
            layoutParams = params
            true
        } catch (_: Exception) {
            overlayView = null
            statusView = null
            layoutParams = null
            false
        }
    }

    fun hide() {
        val view = overlayView ?: return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
            // Already removed
        }
        overlayView = null
        statusView = null
        layoutParams = null
    }

    fun updateStatus(message: String?) {
        mainHandler.post {
            val tv = statusView ?: return@post
            if (message.isNullOrBlank()) {
                tv.visibility = View.GONE
            } else {
                tv.text = message.take(120)
                tv.visibility = View.VISIBLE
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        target: View,
        root: View,
        params: WindowManager.LayoutParams
    ) {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var startRawX = 0f
        var startRawY = 0f
        var startParamX = 0
        var startParamY = 0
        var dragging = false

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startParamX = params.x
                    startParamY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val metrics = context.resources.displayMetrics
                        // Gravity is TOP|END so moving right decreases params.x
                        params.x = (startParamX - dx.toInt()).coerceIn(0, (metrics.widthPixels - 120).coerceAtLeast(0))
                        params.y = (startParamY + dy.toInt()).coerceIn(48, (metrics.heightPixels - 140).coerceAtLeast(48))
                        try {
                            windowManager.updateViewLayout(root, params)
                        } catch (_: Exception) {
                            // Ignore if detached
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging
                else -> false
            }
        }
    }
}
