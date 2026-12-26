package com.chaolu.clipper.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView

/**
 * 极简底部胶囊状态浮标（不抢焦点、不拦截触摸）。
 * 替代生硬的系统 Toast，提供更细腻的抄录反馈体验。
 */
class FloatingFeedbackBanner(
    private val context: Context,
    private val windowManager: WindowManager
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private var bannerView: TextView? = null
    private val hideRunnable = Runnable { hide() }

    /**
     * 展示一条状态提示胶囊。
     */
    fun show(message: String, durationMs: Long = 2_000L, isError: Boolean = false) {
        mainHandler.post {
            mainHandler.removeCallbacks(hideRunnable)
            val view = bannerView ?: createBannerView().also { created ->
                bannerView = created
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = (78 * density).toInt()
                }
                created.alpha = 0f
                created.translationY = 18f * density
                try {
                    windowManager.addView(created, params)
                } catch (_: Exception) {
                    bannerView = null
                    return@post
                }
            }

            view.text = message
            view.background = GradientDrawable().apply {
                setColor(if (isError) Color.parseColor("#E8262626") else Color.parseColor("#EC0F0F0F"))
                cornerRadius = 999f * density
                setStroke(
                    (1 * density).toInt().coerceAtLeast(1),
                    if (isError) Color.parseColor("#66FF8A80") else Color.parseColor("#33FFFFFF")
                )
            }
            view.setTextColor(if (isError) Color.parseColor("#FFD2CE") else Color.WHITE)

            view.animate().cancel()
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(170L)
                .setInterpolator(DecelerateInterpolator())
                .start()

            mainHandler.postDelayed(hideRunnable, durationMs)
        }
    }

    /**
     * 立即隐藏并移除浮标。
     */
    fun hide(immediate: Boolean = false) {
        mainHandler.removeCallbacks(hideRunnable)
        val view = bannerView ?: return
        if (immediate) {
            bannerView = null
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
            return
        }
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(12f * density)
            .setDuration(160L)
            .withEndAction {
                if (bannerView === view) {
                    bannerView = null
                }
                try {
                    windowManager.removeView(view)
                } catch (_: Exception) {
                }
            }
            .start()
    }

    private fun createBannerView(): TextView {
        return TextView(context).apply {
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (context.resources.displayMetrics.widthPixels * 0.78f).toInt()
            gravity = Gravity.CENTER
            elevation = 10f * density
            val padH = (18 * density).toInt()
            val padV = (10 * density).toInt()
            setPadding(padH, padV, padH, padV)
        }
    }
}
