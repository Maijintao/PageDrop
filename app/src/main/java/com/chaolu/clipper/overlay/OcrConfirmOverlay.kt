package com.chaolu.clipper.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.chaolu.clipper.R
import com.chaolu.clipper.data.NotePage
import kotlin.math.min

/**
 * 极简悬浮 OCR 确认与编辑小框。
 * - 支持自由删改识别结果与调整自然换行；
 * - 顶栏一键展开横向页签切换要保存的指定页；
 * - 点「确认抄录」静默保存，点「取消」/空白处/返回键则视为误触直接关闭。
 */
class OcrConfirmOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {

    private val density = context.resources.displayMetrics.density
    private var rootContainer: FrameLayout? = null
    private var editTextRef: EditText? = null
    private var isDismissing = false

    val isShowing: Boolean
        get() = rootContainer != null

    /**
     * 展示悬浮确认编辑小框。
     * @param initialText OCR 识别出的自然排版文本
     * @param pages 抄录本内全部指定页列表
     * @param selectedPageId 当前默认选中的指定页 ID
     * @param onConfirm 点击确认且文本非空时回调（传入编辑后文本与选中的页 ID）
     * @param onCancel 点击取消、空白处、返回键或清空文本后取消时回调
     */
    fun show(
        initialText: String,
        pages: List<NotePage>,
        selectedPageId: String,
        onConfirm: (editedText: String, chosenPageId: String) -> Unit,
        onCancel: () -> Unit
    ) {
        dismissInternal()
        isDismissing = false

        val themedContext = ContextThemeWrapper(context, R.style.Theme_ChaoLu)
        val dm = context.resources.displayMetrics
        val cardWidth = min(
            dm.widthPixels - (48 * density).toInt(),
            (468 * density).toInt()
        ).coerceAtLeast((260 * density).toInt())
        // 避开平板顶部居中分屏浮条，同时在弹起软键盘时保持卡片完整可见
        val topMargin = (dm.heightPixels * 0.14f).toInt().coerceAtLeast((84 * density).toInt())

        var chosenPageId = pages.firstOrNull { it.id == selectedPageId }?.id
            ?: pages.firstOrNull()?.id
            ?: ""

        var finished = false
        fun finishCancel(view: View?) {
            if (finished) return
            finished = true
            hideKeyboard(view)
            dismiss()
            onCancel()
        }

        // 根容器：柔和暗幕 + 点击空白关闭 + 返回键拦截
        val container = object : FrameLayout(themedContext) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    finishCancel(this)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.parseColor("#59000000"))
            // 默认由根容器持有焦点，避免打开弹窗就强行弹起软键盘遮挡视野
            isFocusableInTouchMode = true
            setOnClickListener { v -> finishCancel(v) }
        }

        // 主卡片：极简纯白圆角 + 细边框 + 柔和阴影
        val card = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
            elevation = 16f * density
            isClickable = true
            isFocusable = true
            val pad = (20 * density).toInt()
            setPadding(pad, (18 * density).toInt(), pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = 20f * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#E5E5E5"))
            }
        }

        // 顶栏：可点击切换指定页胶囊 + 实时字数
        val headerRow = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun currentTargetLabel(): String {
            val title = pages.firstOrNull { it.id == chosenPageId }?.title
                ?: pages.firstOrNull()?.title
                ?: "书摘"
            return "追加至 · $title ▾"
        }

        val tvTarget = TextView(themedContext).apply {
            text = currentTargetLabel()
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#111111"))
            paint.isFakeBoldText = true
            val padH = (10 * density).toInt()
            val padV = (5 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2F2F2"))
                cornerRadius = 999f * density
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (10 * density).toInt()
            }
        }

        val spacer = View(themedContext).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val tvCount = TextView(themedContext).apply {
            text = "${initialText.trim().length} 字"
            textSize = 12f
            setTextColor(Color.parseColor("#888888"))
        }

        headerRow.addView(tvTarget)
        headerRow.addView(spacer)
        headerRow.addView(tvCount)
        card.addView(headerRow)

        // 可展开的横向指定页签条
        if (pages.isNotEmpty()) {
            val switcherScroll = HorizontalScrollView(themedContext).apply {
                isHorizontalScrollBarEnabled = false
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    this.topMargin = (10 * density).toInt()
                }
            }
            val chipsRow = LinearLayout(themedContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val chipViews = mutableListOf<Pair<NotePage, TextView>>()

            fun refreshPageChips() {
                chipViews.forEach { (page, tv) ->
                    val selected = page.id == chosenPageId
                    tv.setTextColor(if (selected) Color.WHITE else Color.parseColor("#222222"))
                    tv.background = GradientDrawable().apply {
                        setColor(if (selected) Color.parseColor("#111111") else Color.parseColor("#F2F2F2"))
                        cornerRadius = 999f * density
                    }
                }
                tvTarget.text = currentTargetLabel()
            }

            pages.forEach { page ->
                val chip = TextView(themedContext).apply {
                    text = page.title
                    textSize = 12f
                    val padH = (12 * density).toInt()
                    val padV = (6 * density).toInt()
                    setPadding(padH, padV, padH, padV)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = (6 * density).toInt()
                    }
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        chosenPageId = page.id
                        refreshPageChips()
                        switcherScroll.visibility = View.GONE
                    }
                }
                chipViews.add(page to chip)
                chipsRow.addView(chip)
            }
            switcherScroll.addView(chipsRow)
            card.addView(switcherScroll)
            refreshPageChips()

            tvTarget.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                switcherScroll.visibility =
                    if (switcherScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        // 中部编辑区容器（舒朗自然流式排版）
        val editBox = FrameLayout(themedContext).apply {
            val padH = (14 * density).toInt()
            val padV = (12 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F7F7F7"))
                cornerRadius = 12f * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#EAEAEA"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                this.topMargin = (12 * density).toInt()
                this.bottomMargin = (16 * density).toInt()
            }
        }

        val editText = EditText(themedContext).apply {
            setText(initialText)
            setTextColor(Color.parseColor("#141414"))
            setHintTextColor(Color.parseColor("#999999"))
            hint = "轻点此处删改识别结果…"
            textSize = 15f
            setLineSpacing(0f, 1.55f)
            background = null
            gravity = Gravity.TOP or Gravity.START
            minLines = 3
            maxLines = 8
            isVerticalScrollBarEnabled = true
            setPadding(0, 0, 0, 0)
            setSelection(text?.length ?: 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val len = s?.toString()?.trim()?.length ?: 0
                    tvCount.text = "$len 字"
                }
            })
        }
        editTextRef = editText
        editBox.addView(
            editText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        card.addView(editBox)

        // 底部双按钮：左「取消」、右「确认抄录」
        val buttonRow = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnHeight = (44 * density).toInt()
        val gap = (10 * density).toInt()

        val btnCancel = TextView(themedContext).apply {
            text = "取消"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#111111"))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = 12f * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#DCDCDC"))
            }
            layoutParams = LinearLayout.LayoutParams(0, btnHeight, 1f).apply {
                marginEnd = gap
            }
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                finishCancel(v)
            }
        }

        val btnConfirm = TextView(themedContext).apply {
            text = "确认摘抄"
            textSize = 14f
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#111111"))
                cornerRadius = 12f * density
            }
            layoutParams = LinearLayout.LayoutParams(0, btnHeight, 1.35f)
            setOnClickListener { v ->
                if (finished) return@setOnClickListener
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val finalText = editText.text?.toString()?.trim().orEmpty()
                finished = true
                hideKeyboard(editText)
                dismiss()
                if (finalText.isEmpty()) {
                    onCancel()
                } else {
                    onConfirm(finalText, chosenPageId)
                }
            }
        }

        buttonRow.addView(btnCancel)
        buttonRow.addView(btnConfirm)
        card.addView(buttonRow)

        val cardLp = FrameLayout.LayoutParams(
            cardWidth,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            this.topMargin = topMargin
        }
        container.addView(card, cardLp)

        @Suppress("DEPRECATION")
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        rootContainer = container
        container.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f

        try {
            windowManager.addView(container, params)
            container.requestFocus()
            container.animate()
                .alpha(1f)
                .setDuration(150L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            card.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } catch (_: Exception) {
            dismissInternal()
            onCancel()
        }
    }

    /**
     * 淡出关闭悬浮确认框并释放引用。
     */
    fun dismiss() {
        val container = rootContainer ?: return
        if (isDismissing) return
        isDismissing = true
        hideKeyboard(editTextRef)
        container.animate().cancel()
        container.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction {
                dismissInternal()
                isDismissing = false
            }
            .start()
    }

    private fun dismissInternal() {
        val container = rootContainer
        rootContainer = null
        editTextRef = null
        if (container != null) {
            try {
                windowManager.removeView(container)
            } catch (_: Exception) {
            }
        }
    }

    private fun hideKeyboard(view: View?) {
        val target = view ?: return
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(target.windowToken, 0)
        } catch (_: Exception) {
        }
    }
}
