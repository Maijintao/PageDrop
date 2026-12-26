package com.chaolu.clipper

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.chaolu.clipper.data.ClipDispatcher
import com.chaolu.clipper.data.PopupPosition
import com.chaolu.clipper.data.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Universal silent system-level floating capsule toolbar + resume-last-page auto-append engine.
 *
 * When appending to a local app (Notes / WeChat / any app), this service:
 * 1. Resumes the target app's existing task directly to its last-opened page (never creating a new note).
 * 2. Locates the main body editable field (avoiding note title fields), moves cursor to the very end,
 *    and appends via ACTION_PASTE (preserving rich text) with ACTION_SET_TEXT fallback.
 * 3. Optionally clicks Send (if enabled for chat apps) and automatically returns to the reading app.
 */
class SelectionAccessibilityService : AccessibilityService() {

    private enum class TriggerMode {
        DIRECT_TEXT,
        TOOLBAR_COPY_NODE,
        CLIPBOARD_READY,
        PREVIEW
    }

    private data class ToolbarMatch(
        val copyNode: AccessibilityNodeInfo,
        val bounds: Rect
    )

    private data class PendingAppendJob(
        val targetPkg: String,
        val textToAppend: String,
        val sourceReadingPkg: String?,
        var attempts: Int = 0,
        var clickedBodyOnce: Boolean = false
    )

    private lateinit var windowManager: WindowManager
    private lateinit var store: PrefsStore
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var capsuleView: View? = null
    private var btnClip: TextView? = null
    private var btnForward: TextView? = null
    private var btnDismiss: TextView? = null
    private var div1: View? = null
    private var div2: View? = null

    private var triggerMode: TriggerMode = TriggerMode.DIRECT_TEXT
    private var currentSelectedText: String = ""
    private var currentCopyNode: AccessibilityNodeInfo? = null
    private var isClipping = false
    private var suppressSelfCopyClickUntil = 0L
    private var lastExternalPackage: String? = null
    private var pendingAppendJob: PendingAppendJob? = null

    private val autoHideRunnable = Runnable { hideCapsule() }
    private val toolbarScanRunnable = Runnable { scanForFloatingSelectionToolbar() }
    private val appendPollRunnable = Runnable { processPendingAppendJob() }

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_CAPSULE_FEEDBACK -> {
                    val success = intent.getBooleanExtra(ClipboardCaptureActivity.EXTRA_SUCCESS, false)
                    if (success) {
                        btnClip?.text = "✓ 已抄录"
                        mainHandler.postDelayed({
                            isClipping = false
                            hideCapsule()
                        }, 650L)
                    } else {
                        isClipping = false
                        hideCapsule()
                    }
                }

                ACTION_PREVIEW_CAPSULE -> {
                    if (!::store.isInitialized) store = PrefsStore(this@SelectionAccessibilityService)
                    triggerMode = TriggerMode.PREVIEW
                    currentSelectedText = "这是一条自定义浮窗预览示例"
                    currentCopyNode = null
                    hideCapsule(immediate = true)
                    showOrUpdateCapsule(Rect(), hasBounds = false, aboveToolbar = false)
                }

                ACTION_APPEND_TO_APP -> {
                    val targetPkg = intent.getStringExtra(EXTRA_TARGET_PKG).orEmpty()
                    val text = intent.getStringExtra(EXTRA_APPEND_TEXT).orEmpty()
                    if (targetPkg.isNotBlank() && text.isNotBlank()) {
                        startResumeAndAppendToApp(targetPkg, text)
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = PrefsStore(this)
        isServiceConnected = true
        val filter = IntentFilter().apply {
            addAction(ACTION_CAPSULE_FEEDBACK)
            addAction(ACTION_PREVIEW_CAPSULE)
            addAction(ACTION_APPEND_TO_APP)
        }
        ContextCompat.registerReceiver(
            this,
            controlReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!::store.isInitialized) store = PrefsStore(this)

        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName && !pkg.startsWith("com.android.systemui")) {
            if (pendingAppendJob == null) {
                lastExternalPackage = pkg
            }
        }

        // If an auto-append job is in progress and target app just came to foreground, run immediately
        val job = pendingAppendJob
        if (job != null) {
            if (pkg == job.targetPkg &&
                (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            ) {
                mainHandler.removeCallbacks(appendPollRunnable)
                mainHandler.postDelayed(appendPollRunnable, 220L)
            }
            return
        }

        if (!store.silentBarEnabled) {
            hideCapsule()
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                handleDirectSelection(event)
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!isClipping && triggerMode != TriggerMode.PREVIEW) {
                    scheduleToolbarScan()
                }
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                handleCopyClickFallback(event)
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (capsuleView != null && !isClipping &&
                    triggerMode != TriggerMode.CLIPBOARD_READY &&
                    triggerMode != TriggerMode.PREVIEW
                ) {
                    hideCapsule()
                }
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (!isClipping && triggerMode != TriggerMode.PREVIEW) {
                    scheduleToolbarScan()
                    if (pkg != null && pkg != packageName && capsuleView != null &&
                        triggerMode == TriggerMode.DIRECT_TEXT
                    ) {
                        hideCapsule()
                    }
                }
            }

            else -> Unit
        }
    }

    override fun onInterrupt() {
        hideCapsule()
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceConnected = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(controlReceiver)
        } catch (_: Exception) {
        }
        hideCapsule(immediate = true)
    }

    // -------------------------------------------------------------------------
    // Resume Last-Opened Page & Auto-Append to End Engine
    // -------------------------------------------------------------------------
    private fun startResumeAndAppendToApp(targetPkg: String, textToAppend: String) {
        hideCapsule(immediate = true)
        isClipping = false

        val activePkg = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (_: Exception) {
            null
        }
        val sourcePkg = when {
            !activePkg.isNullOrBlank() && activePkg != packageName && activePkg != targetPkg -> activePkg
            !lastExternalPackage.isNullOrBlank() && lastExternalPackage != targetPkg -> lastExternalPackage
            else -> null
        }

        val launch = packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
            // Only FLAG_ACTIVITY_NEW_TASK: resumes the existing background task at its exact last-opened page!
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        if (launch == null) {
            Toast.makeText(applicationContext, "未找到目标应用，请重新选择", Toast.LENGTH_SHORT).show()
            return
        }

        pendingAppendJob = PendingAppendJob(
            targetPkg = targetPkg,
            textToAppend = textToAppend,
            sourceReadingPkg = sourcePkg
        )

        try {
            startActivity(launch)
        } catch (e: Exception) {
            pendingAppendJob = null
            Toast.makeText(applicationContext, "无法切回目标应用：${e.message}", Toast.LENGTH_SHORT).show()
            return
        }

        mainHandler.removeCallbacks(appendPollRunnable)
        mainHandler.postDelayed(appendPollRunnable, 480L)
    }

    private fun processPendingAppendJob() {
        val job = pendingAppendJob ?: return
        job.attempts++

        val targetRoot = findWindowRootForPackage(job.targetPkg)
        if (targetRoot == null) {
            if (job.attempts < 10) {
                mainHandler.postDelayed(appendPollRunnable, 280L)
            } else {
                finishAppendJob(job, success = false, message = "目标应用未就绪，已将内容放入剪贴板")
            }
            return
        }

        val editNode = findBestBodyEditableNode(targetRoot)
        if (editNode == null) {
            if (!job.clickedBodyOnce) {
                // Some notes apps (e.g. Xiaomi Notes / Obsidian) open in read mode until the body is tapped once
                val bodyCandidate = findReadModeBodyNode(targetRoot)
                if (bodyCandidate != null) {
                    job.clickedBodyOnce = true
                    performClickOnNodeOrParent(bodyCandidate)
                    mainHandler.postDelayed(appendPollRunnable, 420L)
                    return
                }
            }
            if (job.attempts < 8) {
                mainHandler.postDelayed(appendPollRunnable, 300L)
            } else {
                // Fallback: copy to clipboard so user can paste immediately on the already-resumed page
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("抄录", job.textToAppend))
                finishAppendJob(job, success = false, message = "当前页未检测到输入框，已复制到剪贴板")
            }
            return
        }

        // Found the main body EditText / chat input! Now append cleanly at the very end.
        val isHint = try {
            editNode.isShowingHintText
        } catch (_: Exception) {
            false
        }
        val existingText = if (isHint) "" else (editNode.text?.toString() ?: "")
        val textToPaste = if (existingText.isNotEmpty() && !existingText.endsWith("\n")) {
            "\n${job.textToAppend}"
        } else {
            job.textToAppend
        }

        // Prepare clipboard with the exact text to append
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("抄录", textToPaste))

        // Focus & move cursor to the very end
        if (!editNode.isFocused) {
            editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val endPos = existingText.length
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, endPos)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, endPos)
        }
        editNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)

        // Wait briefly for cursor/focus to settle, then paste at end
        mainHandler.postDelayed({
            val pasted = try {
                editNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (_: Exception) {
                false
            }

            var finalOk = pasted
            if (!pasted) {
                // Fallback to ACTION_SET_TEXT appending to existing content
                val merged = existingText + textToPaste
                val setArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged)
                }
                finalOk = try {
                    editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
                } catch (_: Exception) {
                    false
                }
            }

            if (finalOk && store.autoSendInChat) {
                mainHandler.postDelayed({
                    findWindowRootForPackage(job.targetPkg)?.let { root ->
                        clickSendButtonIfPresent(root)
                    }
                    finishAppendJob(job, success = true, message = "已追加并发送")
                }, 160L)
            } else {
                finishAppendJob(
                    job,
                    success = finalOk,
                    message = if (finalOk) "已追加到上次页面末尾" else "未能自动写入，已复制到剪贴板"
                )
            }
        }, 160L)
    }

    private fun finishAppendJob(job: PendingAppendJob, success: Boolean, message: String) {
        pendingAppendJob = null
        mainHandler.removeCallbacks(appendPollRunnable)
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()

        if (success && store.autoReturnAfterAppend && !job.sourceReadingPkg.isNullOrBlank()) {
            val returnPkg = job.sourceReadingPkg
            mainHandler.postDelayed({
                try {
                    val backIntent = packageManager.getLaunchIntentForPackage(returnPkg)?.apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    if (backIntent != null) {
                        startActivity(backIntent)
                    }
                } catch (_: Exception) {
                }
            }, 400L)
        }
    }

    private fun findWindowRootForPackage(targetPkg: String): AccessibilityNodeInfo? {
        try {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() == targetPkg) {
                return active
            }
        } catch (_: Exception) {
        }

        val allWindows = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return null

        for (win in allWindows) {
            val root = win.root ?: continue
            if (root.packageName?.toString() == targetPkg) {
                return root
            }
        }
        return null
    }

    /**
     * Picks the note body or chat input box rather than a note title field:
     * scores editable nodes by height (body is tallest) and vertical position (bottom-most).
     */
    private fun findBestBodyEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val editables = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 220) {
            val node = queue.removeFirst()
            visited++
            val cls = node.className?.toString().orEmpty()
            val isEdit = node.isEditable || cls.contains("EditText", ignoreCase = true)
            if (isEdit && node.isVisibleToUser && node.isEnabled) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty && rect.width() > 40 && rect.height() > 20) {
                    editables.add(node to rect)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        if (editables.isEmpty()) return null
        if (editables.size == 1) return editables[0].first

        // Filter out top search bars or single-line note titles when a larger/lower body exists
        return editables.maxByOrNull { (_, rect) ->
            // Strongly favor taller body fields, then lower (chat input / body below title)
            rect.height() * 3L + rect.bottom
        }?.first
    }

    private fun findReadModeBodyNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screenHeight = resources.displayMetrics.heightPixels
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: Pair<AccessibilityNodeInfo, Int>? = null
        var visited = 0
        while (queue.isNotEmpty() && visited < 180) {
            val node = queue.removeFirst()
            visited++
            if (node.isVisibleToUser && node.isClickable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val area = rect.width() * rect.height()
                if (rect.top > screenHeight * 0.15 && rect.height() > screenHeight * 0.25) {
                    if (best == null || area > best.second) {
                        best = node to area
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return best?.first
    }

    private fun clickSendButtonIfPresent(root: AccessibilityNodeInfo): Boolean {
        for (kw in SEND_LABELS) {
            val found = try {
                root.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                null
            }
            if (!found.isNullOrEmpty()) {
                for (node in found) {
                    val label = getNodeLabel(node)
                    if (node.isVisibleToUser && SEND_LABELS.any { it.equals(label, ignoreCase = true) }) {
                        if (performClickOnNodeOrParent(node)) return true
                    }
                }
            }
        }
        return false
    }

    // -------------------------------------------------------------------------
    // Layer 1: Native text selection event
    // -------------------------------------------------------------------------
    private fun handleDirectSelection(event: AccessibilityEvent) {
        val from = event.fromIndex
        val to = event.toIndex
        if (from < 0 || to < 0 || from == to) {
            if (!isClipping && triggerMode == TriggerMode.DIRECT_TEXT) {
                hideCapsule()
            }
            return
        }

        val fullText = extractEventFullText(event) ?: return
        val start = min(from, to).coerceIn(0, fullText.length)
        val end = max(from, to).coerceIn(0, fullText.length)
        if (start >= end) return

        val selected = fullText.substring(start, end).trim()
        if (selected.isEmpty()) return

        triggerMode = TriggerMode.DIRECT_TEXT
        currentSelectedText = selected
        currentCopyNode = null

        val anchorRect = Rect()
        val hasBounds = try {
            val source = event.source
            if (source != null) {
                source.getBoundsInScreen(anchorRect)
                !anchorRect.isEmpty
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        mainHandler.post {
            showOrUpdateCapsule(anchorRect, hasBounds, aboveToolbar = false)
        }
    }

    private fun extractEventFullText(event: AccessibilityEvent): String? {
        if (event.text.isNotEmpty()) {
            val joined = event.text.joinToString("")
            if (joined.isNotEmpty()) return joined
        }
        return try {
            event.source?.text?.toString()
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Layer 2: Universal floating selection toolbar detector (X, Chrome, Compose, WebView)
    // -------------------------------------------------------------------------
    private fun scheduleToolbarScan() {
        mainHandler.removeCallbacks(toolbarScanRunnable)
        mainHandler.postDelayed(toolbarScanRunnable, 80L)
    }

    private fun scanForFloatingSelectionToolbar() {
        if (isClipping || !store.silentBarEnabled || pendingAppendJob != null) return
        if (capsuleView != null && (triggerMode == TriggerMode.DIRECT_TEXT ||
                triggerMode == TriggerMode.CLIPBOARD_READY ||
                triggerMode == TriggerMode.PREVIEW)
        ) {
            return
        }

        val match = findSelectionToolbarAcrossWindows()
        if (match != null) {
            triggerMode = TriggerMode.TOOLBAR_COPY_NODE
            currentCopyNode = match.copyNode
            currentSelectedText = ""
            showOrUpdateCapsule(match.bounds, hasBounds = true, aboveToolbar = true)
        } else if (capsuleView != null && triggerMode == TriggerMode.TOOLBAR_COPY_NODE) {
            hideCapsule()
        }
    }

    private fun findSelectionToolbarAcrossWindows(): ToolbarMatch? {
        val density = resources.displayMetrics.density
        val maxPopupHeight = (190 * density).toInt()
        val maxBarHeight = (115 * density).toInt()

        val allWindows = try {
            windows
        } catch (_: Exception) {
            null
        } ?: return null

        for (win in allWindows) {
            if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                win.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) {
                continue
            }
            val root = win.root ?: continue
            if (root.packageName?.toString() == packageName) continue

            val winRect = Rect()
            win.getBoundsInScreen(winRect)
            val isCompactFloatingWindow = winRect.height() in 1..maxPopupHeight

            val match = findCopyToolbarInTree(root, isCompactFloatingWindow, maxBarHeight)
            if (match != null) return match
        }
        return null
    }

    private fun findCopyToolbarInTree(
        root: AccessibilityNodeInfo,
        isCompactFloatingWindow: Boolean,
        maxBarHeight: Int
    ): ToolbarMatch? {
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        for (keyword in COPY_EXACT_LABELS) {
            val found = try {
                root.findAccessibilityNodeInfosByText(keyword)
            } catch (_: Exception) {
                null
            }
            if (!found.isNullOrEmpty()) {
                for (node in found) {
                    val label = getNodeLabel(node)
                    if (COPY_EXACT_LABELS.any { it.equals(label, ignoreCase = true) }) {
                        candidates.add(node)
                    }
                }
            }
        }

        for (copyNode in candidates) {
            if (!copyNode.isVisibleToUser) continue
            val nodeRect = Rect()
            copyNode.getBoundsInScreen(nodeRect)
            if (nodeRect.isEmpty || nodeRect.height() <= 0 || nodeRect.height() > maxBarHeight) continue

            if (isCompactFloatingWindow) {
                val barRect = Rect()
                root.getBoundsInScreen(barRect)
                return ToolbarMatch(copyNode, if (!barRect.isEmpty) barRect else nodeRect)
            }

            var container: AccessibilityNodeInfo? = copyNode.parent
            var depth = 0
            while (container != null && depth < 3) {
                val cRect = Rect()
                container.getBoundsInScreen(cRect)
                if (!cRect.isEmpty && cRect.height() <= maxBarHeight && hasSelectionSibling(container)) {
                    return ToolbarMatch(copyNode, cRect)
                }
                container = container.parent
                depth++
            }
        }
        return null
    }

    private fun hasSelectionSibling(container: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(container)
        var visited = 0
        while (queue.isNotEmpty() && visited < 24) {
            val cur = queue.removeFirst()
            visited++
            val label = getNodeLabel(cur)
            if (label.isNotEmpty() && SIBLING_TOOLBAR_LABELS.any { label.equals(it, ignoreCase = true) }) {
                return true
            }
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun getNodeLabel(node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) return t
        return node.contentDescription?.toString()?.trim().orEmpty()
    }

    // -------------------------------------------------------------------------
    // Layer 3: Manual "Copy" click fallback
    // -------------------------------------------------------------------------
    private fun handleCopyClickFallback(event: AccessibilityEvent) {
        if (System.currentTimeMillis() < suppressSelfCopyClickUntil) return
        if (isClipping || pendingAppendJob != null) return
        if (event.packageName?.toString() == packageName) return

        val label = event.text.joinToString("").trim()
            .ifEmpty { event.contentDescription?.toString()?.trim().orEmpty() }
            .ifEmpty { getNodeLabel(event.source) }

        if (COPY_EXACT_LABELS.any { it.equals(label, ignoreCase = true) }) {
            triggerMode = TriggerMode.CLIPBOARD_READY
            currentCopyNode = null
            currentSelectedText = ""
            mainHandler.postDelayed({
                if (!isClipping && pendingAppendJob == null) {
                    showOrUpdateCapsule(Rect(), hasBounds = false, aboveToolbar = false)
                }
            }, 140L)
        }
    }

    // -------------------------------------------------------------------------
    // Dynamic Customized Floating Capsule UI
    // -------------------------------------------------------------------------
    private fun computeWindowLayoutParams(
        anchorRect: Rect,
        hasBounds: Boolean,
        aboveToolbar: Boolean
    ): WindowManager.LayoutParams {
        val dm = resources.displayMetrics
        val density = dm.density
        val screenHeight = dm.heightPixels
        val topSafe = (44 * density).toInt()
        val bottomSafe = screenHeight - (96 * density).toInt()
        val offsetYPx = (store.popupOffsetYDp * density).toInt()
        val sideMargin = (14 * density).toInt()

        val pos = store.popupPosition
        val gravity: Int
        val xPos: Int
        val yPos: Int

        when (pos) {
            PopupPosition.TOP -> {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                xPos = 0
                yPos = ((64 * density).toInt() + offsetYPx).coerceIn(topSafe, bottomSafe)
            }

            PopupPosition.BOTTOM -> {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                xPos = 0
                yPos = ((88 * density).toInt() - offsetYPx).coerceIn((36 * density).toInt(), screenHeight - topSafe)
            }

            PopupPosition.RIGHT -> {
                gravity = Gravity.TOP or Gravity.END
                xPos = sideMargin
                val base = if (hasBounds && !anchorRect.isEmpty) {
                    anchorRect.centerY()
                } else {
                    (screenHeight * 0.42f).toInt()
                }
                yPos = (base + offsetYPx).coerceIn(topSafe, bottomSafe)
            }

            PopupPosition.FOLLOW -> {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                xPos = 0
                val baseY = if (hasBounds && !anchorRect.isEmpty) {
                    val gap = if (aboveToolbar) (56 * density).toInt() else (106 * density).toInt()
                    val above = anchorRect.top - gap
                    if (above >= topSafe) {
                        above
                    } else {
                        (anchorRect.bottom + (14 * density).toInt()).coerceAtMost(bottomSafe)
                    }
                } else {
                    (screenHeight * 0.24f).toInt()
                }
                yPos = (baseY + offsetYPx).coerceIn(topSafe, bottomSafe)
            }
        }

        val heightPx = (store.popupSize.heightDp * density).toInt()
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            this.x = xPos
            this.y = yPos
        }
    }

    private fun applyCustomAppearance(root: View) {
        val density = resources.displayMetrics.density
        val size = store.popupSize
        val shape = store.popupShape
        val isDark = store.popupDarkTheme

        val bgColor = if (isDark) Color.BLACK else Color.WHITE
        val borderColor = if (isDark) Color.parseColor("#333333") else Color.parseColor("#E0E0E0")
        val primaryText = if (isDark) Color.WHITE else Color.BLACK
        val secondaryText = if (isDark) Color.parseColor("#E0E0E0") else Color.parseColor("#222222")
        val mutedText = if (isDark) Color.parseColor("#999999") else Color.parseColor("#777777")
        val dividerColor = if (isDark) Color.parseColor("#2E2E2E") else Color.parseColor("#E8E8E8")

        val bg = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = shape.radiusDp * density
            setStroke((1 * density).toInt().coerceAtLeast(1), borderColor)
        }
        root.background = bg

        val hPadPx = (size.hPadDp * density).toInt()
        val dismissWidthPx = ((size.heightDp - 8) * density).toInt().coerceAtLeast((30 * density).toInt())

        btnClip?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size.textSp)
            setTextColor(primaryText)
            setPadding(hPadPx, 0, hPadPx, 0)
        }
        btnForward?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, (size.textSp - 1f).coerceAtLeast(11f))
            setTextColor(secondaryText)
            setPadding((hPadPx * 0.85f).toInt(), 0, (hPadPx * 0.85f).toInt(), 0)
        }
        btnDismiss?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size.textSp + 2f)
            setTextColor(mutedText)
            layoutParams = LinearLayout.LayoutParams(dismissWidthPx, LinearLayout.LayoutParams.MATCH_PARENT)
        }
        div1?.setBackgroundColor(dividerColor)
        div2?.setBackgroundColor(dividerColor)
    }

    private fun showOrUpdateCapsule(
        anchorRect: Rect,
        hasBounds: Boolean,
        aboveToolbar: Boolean
    ) {
        val params = computeWindowLayoutParams(anchorRect, hasBounds, aboveToolbar)
        val existing = capsuleView
        if (existing != null) {
            applyCustomAppearance(existing)
            updateCapsuleLabels()
            try {
                windowManager.updateViewLayout(existing, params)
            } catch (_: Exception) {
            }
            resetAutoHideTimer()
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.view_selection_capsule, null)
        btnClip = view.findViewById(R.id.btnCapsuleClip)
        btnForward = view.findViewById(R.id.btnCapsuleForward)
        btnDismiss = view.findViewById(R.id.btnCapsuleDismiss)
        div1 = view.findViewById(R.id.divCapsule1)
        div2 = view.findViewById(R.id.divCapsule2)

        applyCustomAppearance(view)
        updateCapsuleLabels()

        btnClip?.setOnClickListener { v ->
            if (isClipping) return@setOnClickListener
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            executeCapsuleAction(isForward = false)
        }

        btnForward?.setOnClickListener { v ->
            if (isClipping) return@setOnClickListener
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            executeCapsuleAction(isForward = true)
        }

        btnDismiss?.setOnClickListener {
            hideCapsule()
        }

        view.setOnTouchListener { _, motionEvent ->
            if (motionEvent.action == MotionEvent.ACTION_OUTSIDE &&
                !isClipping &&
                store.popupDurationSec > 0
            ) {
                hideCapsule()
            }
            false
        }

        view.alpha = 0f
        view.translationY = 12f
        capsuleView = view

        try {
            windowManager.addView(view, params)
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(140L)
                .start()
            resetAutoHideTimer()
        } catch (_: Exception) {
            capsuleView = null
        }
    }

    private fun executeCapsuleAction(isForward: Boolean) {
        when (triggerMode) {
            TriggerMode.PREVIEW -> {
                btnClip?.text = "✓ 预览正常"
                mainHandler.postDelayed({ hideCapsule() }, 600L)
            }

            TriggerMode.DIRECT_TEXT -> {
                val text = currentSelectedText
                if (text.isBlank()) {
                    hideCapsule()
                    return
                }
                if (isForward) {
                    hideCapsule(immediate = true)
                    val appCtx = applicationContext
                    serviceScope.launch {
                        val res = ClipDispatcher.forwardDirect(appCtx, text)
                        if (res.isFailure) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    appCtx,
                                    res.exceptionOrNull()?.message ?: "追加失败",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                } else {
                    isClipping = true
                    btnClip?.text = "…"
                    mainHandler.removeCallbacks(autoHideRunnable)
                    val appCtx = applicationContext
                    serviceScope.launch {
                        val result = ClipDispatcher.dispatch(appCtx, text)
                        withContext(Dispatchers.Main) {
                            if (result.isSuccess) {
                                btnClip?.text = "✓ 已抄录"
                                appCtx.sendBroadcast(
                                    Intent(ACTION_CLIPS_UPDATED).setPackage(appCtx.packageName)
                                )
                                mainHandler.postDelayed({
                                    isClipping = false
                                    hideCapsule()
                                }, 650L)
                            } else {
                                isClipping = false
                                Toast.makeText(
                                    appCtx,
                                    "抄录失败：${result.exceptionOrNull()?.message ?: "未知错误"}",
                                    Toast.LENGTH_SHORT
                                ).show()
                                hideCapsule()
                            }
                        }
                    }
                }
            }

            TriggerMode.TOOLBAR_COPY_NODE -> {
                isClipping = true
                btnClip?.text = "…"
                mainHandler.removeCallbacks(autoHideRunnable)
                suppressSelfCopyClickUntil = System.currentTimeMillis() + 1200L

                val clicked = performClickOnNodeOrParent(currentCopyNode)
                if (!clicked) {
                    isClipping = false
                    Toast.makeText(applicationContext, "请先点「复制」再点抄录", Toast.LENGTH_SHORT).show()
                    hideCapsule()
                    return
                }

                mainHandler.postDelayed({
                    launchClipboardCapture(isForward)
                }, 180L)
            }

            TriggerMode.CLIPBOARD_READY -> {
                isClipping = true
                btnClip?.text = "…"
                mainHandler.removeCallbacks(autoHideRunnable)
                launchClipboardCapture(isForward)
            }
        }
    }

    private fun performClickOnNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 3) {
            if (cur.isClickable) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            depth++
        }
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun launchClipboardCapture(isForward: Boolean) {
        if (isForward) {
            isClipping = false
            hideCapsule(immediate = true)
        }
        val intent = Intent(this, ClipboardCaptureActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(
                ClipboardCaptureActivity.EXTRA_MODE,
                if (isForward) ClipboardCaptureActivity.MODE_FORWARD else ClipboardCaptureActivity.MODE_CLIP
            )
        }
        startActivity(intent)
    }

    private fun updateCapsuleLabels() {
        btnClip?.text = when (triggerMode) {
            TriggerMode.CLIPBOARD_READY -> "抄录刚复制"
            TriggerMode.PREVIEW -> "抄录预览"
            else -> "抄录"
        }
        val forwardLabel = store.forwardAppLabel.takeIf { it.isNotBlank() }?.take(4) ?: "备忘录"
        btnForward?.text = forwardLabel
    }

    private fun resetAutoHideTimer() {
        mainHandler.removeCallbacks(autoHideRunnable)
        val durationSec = store.popupDurationSec
        if (durationSec > 0) {
            mainHandler.postDelayed(autoHideRunnable, durationSec * 1000L)
        }
    }

    private fun hideCapsule(immediate: Boolean = false) {
        mainHandler.removeCallbacks(autoHideRunnable)
        val view = capsuleView ?: return
        capsuleView = null
        btnClip = null
        btnForward = null
        btnDismiss = null
        div1 = null
        div2 = null
        currentCopyNode = null
        if (triggerMode == TriggerMode.PREVIEW) {
            triggerMode = TriggerMode.DIRECT_TEXT
        }

        if (immediate) {
            safeRemoveView(view)
        } else {
            view.animate()
                .alpha(0f)
                .translationY(-8f)
                .setDuration(110L)
                .withEndAction { safeRemoveView(view) }
                .start()
        }
    }

    private fun safeRemoveView(view: View) {
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_CLIPS_UPDATED = "com.chaolu.clipper.ACTION_CLIPS_UPDATED"
        const val ACTION_CAPSULE_FEEDBACK = "com.chaolu.clipper.ACTION_CAPSULE_FEEDBACK"
        const val ACTION_PREVIEW_CAPSULE = "com.chaolu.clipper.ACTION_PREVIEW_CAPSULE"
        const val ACTION_APPEND_TO_APP = "com.chaolu.clipper.ACTION_APPEND_TO_APP"
        const val EXTRA_TARGET_PKG = "target_pkg"
        const val EXTRA_APPEND_TEXT = "append_text"

        private val COPY_EXACT_LABELS = setOf("复制", "Copy", "拷贝")
        private val SEND_LABELS = setOf("发送", "Send")
        private val SIBLING_TOOLBAR_LABELS = setOf(
            "全选", "Select all", "剪切", "Cut", "分享", "Share",
            "搜索", "Search", "翻译", "Translate", "朗读", "粘贴", "Paste",
            "问 Grok", "Ask Grok", "隐藏", "AI 写作"
        )

        @Volatile
        var isServiceConnected: Boolean = false
            private set
    }
}
