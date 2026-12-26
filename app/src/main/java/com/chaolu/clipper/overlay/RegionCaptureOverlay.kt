package com.chaolu.clipper.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 全屏局部框选覆盖层。
 * 底层 1:1 定格无障碍静默截图，用户在屏幕上自由拖拽框选文字区域，
 * 松手即精确裁剪并交由端侧离线 OCR 识别。
 */
class RegionCaptureOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {

    private val density = context.resources.displayMetrics.density
    private var rootContainer: FrameLayout? = null
    private var captureView: SelectionCanvasView? = null
    private var sourceBitmap: Bitmap? = null
    private var isDismissing = false

    val isShowing: Boolean
        get() = rootContainer != null

    /**
     * 展示全屏定格框选层。
     * @param screenshot 必须为非硬件位图（软件 ARGB_8888），由本类在关闭时统一 recycle。
     */
    fun show(
        screenshot: Bitmap,
        onRegionCropped: (cropped: Bitmap) -> Unit,
        onCancelled: () -> Unit
    ) {
        dismissInternal(recycleBitmap = true)
        isDismissing = false
        sourceBitmap = screenshot

        val container = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    onCancelled()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode = true
            requestFocus()
        }

        val canvasView = SelectionCanvasView(
            context = context,
            bitmap = screenshot,
            density = density,
            onSelectionConfirmed = { screenRect, viewW, viewH ->
                val cropped = cropFromScreenRect(screenshot, screenRect, viewW, viewH)
                if (cropped == null) {
                    dismiss()
                    onCancelled()
                } else {
                    onRegionCropped(cropped)
                }
            },
            onCancelRequested = {
                dismiss()
                onCancelled()
            }
        )

        container.addView(
            canvasView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        rootContainer = container
        captureView = canvasView

        try {
            windowManager.addView(container, params)
            container.alpha = 0f
            container.animate().alpha(1f).setDuration(110L).start()
        } catch (_: Exception) {
            dismissInternal(recycleBitmap = true)
            onCancelled()
        }
    }

    /**
     * 更新选框上方的状态胶囊文案（如“离线识别中…”）。
     */
    fun setStatusText(text: String) {
        captureView?.setProcessingStatus(text)
    }

    /**
     * 优雅淡出关闭覆盖层并彻底回收全屏底图。
     */
    fun dismiss() {
        val container = rootContainer ?: return
        if (isDismissing) return
        isDismissing = true
        container.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction {
                dismissInternal(recycleBitmap = true)
                isDismissing = false
            }
            .start()
    }

    private fun dismissInternal(recycleBitmap: Boolean) {
        val container = rootContainer
        rootContainer = null
        captureView = null
        if (container != null) {
            try {
                windowManager.removeView(container)
            } catch (_: Exception) {
            }
        }
        if (recycleBitmap) {
            val bmp = sourceBitmap
            sourceBitmap = null
            if (bmp != null && !bmp.isRecycled) {
                bmp.recycle()
            }
        }
    }

    private fun cropFromScreenRect(
        bitmap: Bitmap,
        rect: RectF,
        viewW: Int,
        viewH: Int
    ): Bitmap? {
        if (bitmap.isRecycled || viewW <= 0 || viewH <= 0) return null
        val scaleX = bitmap.width.toFloat() / viewW.toFloat()
        val scaleY = bitmap.height.toFloat() / viewH.toFloat()

        val left = (rect.left * scaleX).roundToInt().coerceIn(0, bitmap.width - 1)
        val top = (rect.top * scaleY).roundToInt().coerceIn(0, bitmap.height - 1)
        val right = (rect.right * scaleX).roundToInt().coerceIn(left + 1, bitmap.width)
        val bottom = (rect.bottom * scaleY).roundToInt().coerceIn(top + 1, bitmap.height)

        val w = right - left
        val h = bottom - top
        if (w < 8 || h < 8) return null

        return try {
            Bitmap.createBitmap(bitmap, left, top, w, h)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 自定义框选画布：绘制暗幕、镂空选区、精致四角 L 形取景角标与悬浮胶囊提示。
     */
    private class SelectionCanvasView(
        context: Context,
        private val bitmap: Bitmap,
        private val density: Float,
        private val onSelectionConfirmed: (RectF, Int, Int) -> Unit,
        private val onCancelRequested: () -> Unit
    ) : View(context) {

        private val scrimPaint = Paint().apply {
            color = Color.parseColor("#88000000")
            style = Paint.Style.FILL
        }
        private val idleScrimPaint = Paint().apply {
            color = Color.parseColor("#72000000")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
        }
        private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DD111111")
            style = Paint.Style.FILL
        }
        private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * density
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val closeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D9111111")
            style = Paint.Style.FILL
        }
        private val closeIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
        }

        private val destRect = Rect()
        private val selectionRect = RectF()
        private val closeButtonRect = RectF()
        private val pillRect = RectF()

        private var startX = 0f
        private var startY = 0f
        private var hasSelection = false
        private var isDragging = false
        private var isProcessing = false
        private var statusText = ""

        fun setProcessingStatus(text: String) {
            isProcessing = true
            statusText = text
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            destRect.set(0, 0, w, h)
            val closeSize = 38f * density
            val topMargin = 46f * density
            val rightMargin = 20f * density
            closeButtonRect.set(
                w - rightMargin - closeSize,
                topMargin,
                w - rightMargin,
                topMargin + closeSize
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!bitmap.isRecycled) {
                canvas.drawBitmap(bitmap, null, destRect, null)
            }

            if (!hasSelection) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), idleScrimPaint)
                drawTopHintPill(canvas, "拖动框选要摘抄的文字 · 轻点取消")
                drawCloseButton(canvas)
                return
            }

            // 框外四块区域绘暗幕，框内保持原画面 100% 通透
            val l = selectionRect.left
            val t = selectionRect.top
            val r = selectionRect.right
            val b = selectionRect.bottom
            canvas.drawRect(0f, 0f, width.toFloat(), t, scrimPaint)
            canvas.drawRect(0f, b, width.toFloat(), height.toFloat(), scrimPaint)
            canvas.drawRect(0f, t, l, b, scrimPaint)
            canvas.drawRect(r, t, width.toFloat(), b, scrimPaint)

            // 选框细白边
            canvas.drawRect(selectionRect, borderPaint)

            // 精致四角 L 形取景角标
            val cornerLen = min(16f * density, min(selectionRect.width(), selectionRect.height()) * 0.35f)
            // 左上
            canvas.drawLine(l, t, l + cornerLen, t, cornerPaint)
            canvas.drawLine(l, t, l, t + cornerLen, cornerPaint)
            // 右上
            canvas.drawLine(r - cornerLen, t, r, t, cornerPaint)
            canvas.drawLine(r, t, r, t + cornerLen, cornerPaint)
            // 左下
            canvas.drawLine(l, b - cornerLen, l, b, cornerPaint)
            canvas.drawLine(l, b, l + cornerLen, b, cornerPaint)
            // 右下
            canvas.drawLine(r - cornerLen, b, r, b, cornerPaint)
            canvas.drawLine(r, b - cornerLen, r, b, cornerPaint)

            val badgeText = if (isProcessing && statusText.isNotEmpty()) {
                statusText
            } else {
                "松手自动识别"
            }
            drawSelectionBadge(canvas, badgeText)
        }

        private fun drawTopHintPill(canvas: Canvas, text: String) {
            val textW = pillTextPaint.measureText(text)
            val padH = 18f * density
            val pillH = 38f * density
            val cx = width / 2f
            val top = 46f * density
            pillRect.set(cx - textW / 2f - padH, top, cx + textW / 2f + padH, top + pillH)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillStrokePaint)
            val baseline = pillRect.centerY() - (pillTextPaint.descent() + pillTextPaint.ascent()) / 2f
            canvas.drawText(text, pillRect.centerX(), baseline, pillTextPaint)
        }

        private fun drawSelectionBadge(canvas: Canvas, text: String) {
            val textW = pillTextPaint.measureText(text)
            val padH = 14f * density
            val pillH = 30f * density
            val halfW = textW / 2f + padH
            val cx = selectionRect.centerX().coerceIn(halfW + 12f * density, width - halfW - 12f * density)
            val aboveTop = selectionRect.top - pillH - 10f * density
            val top = if (aboveTop >= 36f * density) {
                aboveTop
            } else {
                (selectionRect.bottom + 10f * density).coerceAtMost(height - pillH - 24f * density)
            }
            pillRect.set(cx - halfW, top, cx + halfW, top + pillH)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBgPaint)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillStrokePaint)
            val baseline = pillRect.centerY() - (pillTextPaint.descent() + pillTextPaint.ascent()) / 2f
            canvas.drawText(text, pillRect.centerX(), baseline, pillTextPaint)
        }

        private fun drawCloseButton(canvas: Canvas) {
            val cx = closeButtonRect.centerX()
            val cy = closeButtonRect.centerY()
            val r = closeButtonRect.width() / 2f
            canvas.drawCircle(cx, cy, r, closeBgPaint)
            canvas.drawCircle(cx, cy, r, pillStrokePaint)
            val arm = 6f * density
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, closeIconPaint)
            canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, closeIconPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (isProcessing) return true

            val x = event.x.coerceIn(0f, width.toFloat())
            val y = event.y.coerceIn(0f, height.toFloat())

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (closeButtonRect.contains(x, y)) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onCancelRequested()
                        return true
                    }
                    startX = x
                    startY = y
                    isDragging = true
                    hasSelection = false
                    selectionRect.set(x, y, x, y)
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging) return false
                    selectionRect.set(
                        min(startX, x),
                        min(startY, y),
                        max(startX, x),
                        max(startY, y)
                    )
                    if (selectionRect.width() > 10f * density || selectionRect.height() > 10f * density) {
                        hasSelection = true
                    }
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) return false
                    isDragging = false
                    val minSize = 24f * density
                    if (!hasSelection || selectionRect.width() < minSize || selectionRect.height() < minSize) {
                        onCancelRequested()
                        return true
                    }
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    isProcessing = true
                    statusText = "离线识别中…"
                    invalidate()
                    onSelectionConfirmed(RectF(selectionRect), width, height)
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    onCancelRequested()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
