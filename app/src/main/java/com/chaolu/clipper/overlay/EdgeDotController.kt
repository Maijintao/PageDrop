package com.chaolu.clipper.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.chaolu.clipper.data.DotSide
import com.chaolu.clipper.data.DotStyle
import com.chaolu.clipper.data.PrefsStore
import kotlin.math.abs

/**
 * 屏幕边缘极简微点控制器。
 * 支持：
 * - 单击：触发全屏静默截图与局部框选
 * - 上下拖动：平滑贴靠边缘并记忆垂直位置比例
 * - 长按：弹出极简微菜单（锁定当前页 / 隐藏微点）
 * - 闲置 3 秒后自动半透明并微缩进边缘，降低视觉干扰
 */
class EdgeDotController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val store: PrefsStore,
    private val onCaptureRequested: () -> Unit,
    private val onOpenAppRequested: () -> Unit,
    private val onHideDotRequested: () -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootView: FrameLayout? = null
    private var visualDotContainer: FrameLayout? = null
    private var innerCoreDot: View? = null
    private var dotLayoutParams: WindowManager.LayoutParams? = null
    private var quickMenuView: View? = null

    private var isTemporarilyHidden = false
    private var downRawY = 0f
    private var downRawX = 0f
    private var initialParamY = 0
    private var isDragging = false
    private var longPressTriggered = false

    private val idleDimRunnable = Runnable { applyIdleState() }
    private val longPressRunnable = Runnable {
        if (!isDragging && rootView != null) {
            longPressTriggered = true
            rootView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showQuickMenu()
        }
    }

    /**
     * 显示侧边微点；若已挂载则刷新位置与外观。
     */
    fun show() {
        val existing = rootView
        if (existing != null) {
            refreshAppearance()
            existing.visibility = if (isTemporarilyHidden) View.INVISIBLE else View.VISIBLE
            return
        }

        val container = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }

        val outerDot = FrameLayout(context).apply {
            elevation = 6f * density
        }
        val coreDot = View(context)
        val coreLp = FrameLayout.LayoutParams(0, 0, Gravity.CENTER)
        outerDot.addView(coreDot, coreLp)

        val outerLp = FrameLayout.LayoutParams(0, 0, Gravity.CENTER)
        container.addView(outerDot, outerLp)

        rootView = container
        visualDotContainer = outerDot
        innerCoreDot = coreDot

        val params = createDotLayoutParams()
        dotLayoutParams = params
        applyDotVisualStyle()
        container.visibility = if (isTemporarilyHidden) View.INVISIBLE else View.VISIBLE

        container.setOnTouchListener { v, event ->
            handleDotTouch(v, event)
        }

        try {
            windowManager.addView(container, params)
            scheduleIdleDim()
        } catch (_: Exception) {
            rootView = null
            visualDotContainer = null
            innerCoreDot = null
            dotLayoutParams = null
        }
    }

    /**
     * 彻底移除侧边微点与可能展开的微菜单。
     */
    fun remove() {
        mainHandler.removeCallbacks(idleDimRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        dismissQuickMenu()
        val view = rootView ?: return
        rootView = null
        visualDotContainer = null
        innerCoreDot = null
        dotLayoutParams = null
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    /**
     * 截图前临时隐藏微点避免入镜，截图结束后立即恢复。
     */
    fun setTemporarilyHidden(hidden: Boolean) {
        isTemporarilyHidden = hidden
        if (hidden) {
            dismissQuickMenu()
        }
        rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        if (!hidden && rootView != null) {
            wakeUpVisualState()
            scheduleIdleDim()
        }
    }

    /**
     * 设置变更后实时刷新停靠边、大小、风格与闲置透明度。
     */
    fun refreshAppearance() {
        val view = rootView ?: return
        val params = dotLayoutParams ?: return
        val dm = context.resources.displayMetrics
        val touchW = (TOUCH_WIDTH_DP * density).toInt()
        val touchH = (TOUCH_HEIGHT_DP * density).toInt()

        params.gravity = Gravity.TOP or if (store.dotSide == DotSide.RIGHT) Gravity.END else Gravity.START
        params.x = 0
        params.y = computeYFromFraction(dm.heightPixels, touchH)
        applyDotVisualStyle()

        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
        wakeUpVisualState()
        scheduleIdleDim()
    }

    private fun createDotLayoutParams(): WindowManager.LayoutParams {
        val dm = context.resources.displayMetrics
        val touchW = (TOUCH_WIDTH_DP * density).toInt()
        val touchH = (TOUCH_HEIGHT_DP * density).toInt()
        return WindowManager.LayoutParams(
            touchW,
            touchH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (store.dotSide == DotSide.RIGHT) Gravity.END else Gravity.START
            x = 0
            y = computeYFromFraction(dm.heightPixels, touchH)
        }
    }

    private fun computeYFromFraction(screenHeight: Int, touchHeight: Int): Int {
        val minY = (48 * density).toInt()
        val maxY = (screenHeight - touchHeight - (64 * density).toInt()).coerceAtLeast(minY)
        return (screenHeight * store.dotYFraction - touchHeight / 2f).toInt().coerceIn(minY, maxY)
    }

    private fun applyDotVisualStyle() {
        val outer = visualDotContainer ?: return
        val core = innerCoreDot ?: return
        val sizePx = (store.dotSize.visualDp * density).toInt()
        val outerMarginEdge = (6 * density).toInt()
        val outerGravity = Gravity.CENTER_VERTICAL or
            if (store.dotSide == DotSide.RIGHT) Gravity.END else Gravity.START

        val outerLp = (outer.layoutParams as FrameLayout.LayoutParams).apply {
            width = sizePx
            height = sizePx
            gravity = outerGravity
            if (store.dotSide == DotSide.RIGHT) {
                setMargins(0, 0, outerMarginEdge, 0)
            } else {
                setMargins(outerMarginEdge, 0, 0, 0)
            }
        }
        outer.layoutParams = outerLp

        val strokePx = (1.1f * density).toInt().coerceAtLeast(1)
        val coreSizePx = (sizePx * 0.34f).toInt().coerceAtLeast((5 * density).toInt())
        core.layoutParams = FrameLayout.LayoutParams(coreSizePx, coreSizePx, Gravity.CENTER)

        when (store.dotStyle) {
            DotStyle.AUTO -> {
                // 半透明深炭外环 + 细腻白边 + 纯白小核，亮暗画面下均克制清晰
                outer.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#B8111111"))
                    setStroke(strokePx, Color.parseColor("#D9FFFFFF"))
                }
                core.visibility = View.VISIBLE
                core.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
            }

            DotStyle.DARK -> {
                outer.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E6000000"))
                    setStroke(strokePx, Color.parseColor("#44FFFFFF"))
                }
                core.visibility = View.VISIBLE
                core.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#CCFFFFFF"))
                }
            }

            DotStyle.LIGHT -> {
                outer.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#EEFFFFFF"))
                    setStroke(strokePx, Color.parseColor("#38000000"))
                }
                core.visibility = View.VISIBLE
                core.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#CC111111"))
                }
            }
        }
    }

    private fun handleDotTouch(view: View, event: MotionEvent): Boolean {
        val params = dotLayoutParams ?: return false
        val dm = context.resources.displayMetrics
        val minY = (48 * density).toInt()
        val maxY = (dm.heightPixels - params.height - (64 * density).toInt()).coerceAtLeast(minY)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                initialParamY = params.y
                isDragging = false
                longPressTriggered = false
                dismissQuickMenu()
                wakeUpVisualState()
                visualDotContainer?.animate()
                    ?.scaleX(1.16f)
                    ?.scaleY(1.16f)
                    ?.setDuration(90L)
                    ?.start()
                mainHandler.removeCallbacks(idleDimRunnable)
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - downRawY
                val dx = event.rawX - downRawX
                if (!isDragging && (abs(dy) > touchSlop || abs(dx) > touchSlop)) {
                    isDragging = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
                if (isDragging) {
                    params.y = (initialParamY + dy).toInt().coerceIn(minY, maxY)
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                visualDotContainer?.animate()
                    ?.scaleX(1f)
                    ?.scaleY(1f)
                    ?.setDuration(120L)
                    ?.start()

                if (isDragging) {
                    val centerFraction = (params.y + params.height / 2f) / dm.heightPixels.toFloat()
                    store.dotYFraction = centerFraction
                    scheduleIdleDim()
                } else if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onCaptureRequested()
                } else {
                    scheduleIdleDim()
                }
                return true
            }
        }
        return false
    }

    private fun wakeUpVisualState() {
        val outer = visualDotContainer ?: return
        outer.animate().cancel()
        outer.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun scheduleIdleDim() {
        mainHandler.removeCallbacks(idleDimRunnable)
        mainHandler.postDelayed(idleDimRunnable, IDLE_DIM_DELAY_MS)
    }

    private fun applyIdleState() {
        val outer = visualDotContainer ?: return
        if (quickMenuView != null) return
        val targetAlpha = (store.dotIdleAlphaPercent / 100f).coerceIn(0.15f, 0.9f)
        val tuckedOffset = (if (store.dotSide == DotSide.RIGHT) 5f else -5f) * density
        outer.animate().cancel()
        outer.animate()
            .alpha(targetAlpha)
            .translationX(tuckedOffset)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /**
     * 长按微点时在微点内侧弹出的极简黑白圆角微菜单。
     */
    private fun showQuickMenu() {
        dismissQuickMenu()
        val params = dotLayoutParams ?: return
        val dm = context.resources.displayMetrics

        val menuCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 12f * density
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5111111"))
                cornerRadius = 14f * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#33FFFFFF"))
            }
            val padV = (4 * density).toInt()
            setPadding(0, padV, 0, padV)
        }

        fun createMenuItem(title: String, onClick: () -> Unit): TextView {
            return TextView(context).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                val padH = (16 * density).toInt()
                val padV = (11 * density).toInt()
                setPadding(padH, padV, padH, padV)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    dismissQuickMenu()
                    onClick()
                }
            }
        }

        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#24FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * density).toInt().coerceAtLeast(1)
            ).apply {
                setMargins((14 * density).toInt(), 0, (14 * density).toInt(), 0)
            }
        }

        menuCard.addView(createMenuItem("打开摘抄本") { onOpenAppRequested() })
        menuCard.addView(divider)
        menuCard.addView(createMenuItem("临时隐藏微点") { onHideDotRequested() })

        val menuWidth = (160 * density).toInt()
        val estimatedMenuHeight = (92 * density).toInt()
        val sideOffset = (TOUCH_WIDTH_DP * density).toInt() + (6 * density).toInt()
        val menuY = (params.y - estimatedMenuHeight / 2 + params.height / 2)
            .coerceIn((56 * density).toInt(), dm.heightPixels - estimatedMenuHeight - (56 * density).toInt())

        val menuParams = WindowManager.LayoutParams(
            menuWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or if (store.dotSide == DotSide.RIGHT) Gravity.END else Gravity.START
            x = sideOffset
            y = menuY
        }

        menuCard.setOnTouchListener { _, motionEvent ->
            if (motionEvent.action == MotionEvent.ACTION_OUTSIDE) {
                dismissQuickMenu()
                scheduleIdleDim()
            }
            false
        }

        menuCard.alpha = 0f
        menuCard.scaleX = 0.92f
        menuCard.scaleY = 0.92f
        quickMenuView = menuCard

        try {
            windowManager.addView(menuCard, menuParams)
            menuCard.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            // 菜单展开后 5 秒未操作自动收起
            mainHandler.postDelayed({ dismissQuickMenu(); scheduleIdleDim() }, 5_000L)
        } catch (_: Exception) {
            quickMenuView = null
        }
    }

    private fun dismissQuickMenu() {
        val menu = quickMenuView ?: return
        quickMenuView = null
        try {
            windowManager.removeView(menu)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TOUCH_WIDTH_DP = 42
        private const val TOUCH_HEIGHT_DP = 52
        private const val LONG_PRESS_MS = 460L
        private const val IDLE_DIM_DELAY_MS = 3_000L
    }
}
