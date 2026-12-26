package com.chaolu.clipper

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.chaolu.clipper.data.ClipDispatcher
import com.chaolu.clipper.data.PrefsStore
import com.chaolu.clipper.ocr.OfflineOcrEngine
import com.chaolu.clipper.overlay.EdgeDotController
import com.chaolu.clipper.overlay.FloatingFeedbackBanner
import com.chaolu.clipper.overlay.OcrConfirmOverlay
import com.chaolu.clipper.overlay.RegionCaptureOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 抄录核心无障碍服务（v3.3 纯净内置离线版）。
 * 平时不订阅任何窗口事件、零后台唤醒；仅承担：
 * 1. 挂载并管理屏幕边缘极简微点；
 * 2. 点击微点后静默截屏 → 局部框选 → 端侧纯离线中文 OCR；
 * 3. 弹出悬浮确认编辑小框（可关闭）→ 零跳转保存至内置指定页末尾。
 */
class SelectionAccessibilityService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private lateinit var store: PrefsStore
    private lateinit var ocrEngine: OfflineOcrEngine
    private lateinit var edgeDotController: EdgeDotController
    private lateinit var regionOverlay: RegionCaptureOverlay
    private lateinit var ocrConfirmOverlay: OcrConfirmOverlay
    private lateinit var feedbackBanner: FloatingFeedbackBanner

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var isCapturing = false

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!::store.isInitialized) store = PrefsStore(this@SelectionAccessibilityService)
            when (intent?.action) {
                ACTION_REFRESH_DOT -> syncEdgeDotState()
                ACTION_TRIGGER_CAPTURE -> {
                    if (!isCapturing && !regionOverlay.isShowing && !ocrConfirmOverlay.isShowing) {
                        startRegionCapture()
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = PrefsStore(this)
        ocrEngine = OfflineOcrEngine()
        feedbackBanner = FloatingFeedbackBanner(this, windowManager)
        regionOverlay = RegionCaptureOverlay(this, windowManager)
        ocrConfirmOverlay = OcrConfirmOverlay(this, windowManager)
        edgeDotController = EdgeDotController(
            context = this,
            windowManager = windowManager,
            store = store,
            onCaptureRequested = { startRegionCapture() },
            onOpenAppRequested = { openMainApp() },
            onHideDotRequested = {
                store.edgeDotEnabled = false
                edgeDotController.remove()
                feedbackBanner.show("已隐藏微点，可在下拉磁贴或首页恢复")
            }
        )

        isServiceConnected = true
        val filter = IntentFilter().apply {
            addAction(ACTION_REFRESH_DOT)
            addAction(ACTION_TRIGGER_CAPTURE)
        }
        ContextCompat.registerReceiver(
            this,
            controlReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        syncEdgeDotState()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 纯净离线模式：不订阅、不处理任何外部应用窗口事件
    }

    override fun onInterrupt() {
        regionOverlay.dismiss()
        ocrConfirmOverlay.dismiss()
        feedbackBanner.hide(immediate = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceConnected = false
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        try {
            unregisterReceiver(controlReceiver)
        } catch (_: Exception) {
        }
        if (::edgeDotController.isInitialized) edgeDotController.remove()
        if (::regionOverlay.isInitialized) regionOverlay.dismiss()
        if (::ocrConfirmOverlay.isInitialized) ocrConfirmOverlay.dismiss()
        if (::feedbackBanner.isInitialized) feedbackBanner.hide(immediate = true)
        if (::ocrEngine.isInitialized) ocrEngine.release()
    }

    private fun syncEdgeDotState() {
        if (!::edgeDotController.isInitialized) return
        if (store.edgeDotEnabled) {
            edgeDotController.show()
        } else {
            edgeDotController.remove()
        }
    }

    private fun openMainApp() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------------------
    // 静默截屏 → 局部框选 → 端侧纯离线 OCR → 确认保存
    // -------------------------------------------------------------------------
    private fun startRegionCapture() {
        if (isCapturing || regionOverlay.isShowing || ocrConfirmOverlay.isShowing) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            feedbackBanner.show("系统版本低于 Android 11，暂不支持静默截屏", isError = true)
            return
        }

        isCapturing = true
        // 截屏前先隐藏微点与浮标，避免自身入镜
        edgeDotController.setTemporarilyHidden(true)
        feedbackBanner.hide(immediate = true)

        mainHandler.postDelayed({
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val softwareBitmap = toSoftwareBitmap(screenshot)
                            if (softwareBitmap == null) {
                                abortCapture("截屏解码失败，请重试")
                                return
                            }
                            regionOverlay.show(
                                screenshot = softwareBitmap,
                                onRegionCropped = { cropped -> handleCroppedBitmap(cropped) },
                                onCancelled = { finishCaptureSession() }
                            )
                        }

                        override fun onFailure(errorCode: Int) {
                            val tip = if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                "当前页面受系统安全保护，禁止截屏"
                            } else {
                                "截屏失败（错误码 $errorCode），请稍后重试"
                            }
                            abortCapture(tip)
                        }
                    }
                )
            } catch (e: Exception) {
                abortCapture("无法触发截屏：${e.message ?: "未知错误"}")
            }
        }, 55L)
    }

    private fun toSoftwareBitmap(result: ScreenshotResult): Bitmap? {
        val hwBuffer = result.hardwareBuffer
        return try {
            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, result.colorSpace) ?: return null
            val copy = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
            hwBitmap.recycle()
            copy
        } catch (_: Exception) {
            null
        } finally {
            try {
                hwBuffer.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun abortCapture(message: String) {
        finishCaptureSession()
        feedbackBanner.show(message, isError = true)
    }

    private fun finishCaptureSession() {
        isCapturing = false
        if (store.edgeDotEnabled) {
            edgeDotController.setTemporarilyHidden(false)
        }
    }

    private fun handleCroppedBitmap(cropped: Bitmap) {
        serviceScope.launch {
            val ocrResult = try {
                withContext(Dispatchers.Default) {
                    ocrEngine.recognize(cropped, store.smartMergeOcrLines)
                }
            } finally {
                if (!cropped.isRecycled) {
                    cropped.recycle()
                }
            }

            val recognizedText = ocrResult.getOrNull()?.trim().orEmpty()
            if (ocrResult.isFailure || recognizedText.isEmpty()) {
                withContext(Dispatchers.Main) {
                    regionOverlay.dismiss()
                    finishCaptureSession()
                    val err = ocrResult.exceptionOrNull()?.message
                    feedbackBanner.show(
                        if (!err.isNullOrBlank()) "识别失败：$err" else "未识别到清晰文字",
                        isError = true
                    )
                }
                return@launch
            }

            if (store.ocrConfirmBeforeSync) {
                withContext(Dispatchers.Main) {
                    regionOverlay.dismiss()
                    ocrConfirmOverlay.show(
                        initialText = recognizedText,
                        pages = store.getPages(),
                        selectedPageId = store.activePageId,
                        onConfirm = { editedText, chosenPageId ->
                            finishCaptureSession()
                            saveRecognizedText(editedText, chosenPageId)
                        },
                        onCancel = { finishCaptureSession() }
                    )
                }
            } else {
                withContext(Dispatchers.Main) {
                    regionOverlay.dismiss()
                    finishCaptureSession()
                    saveRecognizedText(recognizedText, store.activePageId)
                }
            }
        }
    }

    private fun saveRecognizedText(text: String, pageId: String) {
        val result = ClipDispatcher.appendToActivePage(applicationContext, text, pageId)
        if (result.isSuccess) {
            applicationContext.sendBroadcast(
                Intent(ACTION_CLIPS_UPDATED).setPackage(packageName)
            )
            feedbackBanner.show("✓ ${result.getOrNull() ?: "已保存"}")
        } else {
            feedbackBanner.show(
                result.exceptionOrNull()?.message ?: "保存失败",
                isError = true
            )
        }
    }

    companion object {
        const val ACTION_CLIPS_UPDATED = "com.chaolu.clipper.ACTION_CLIPS_UPDATED"
        const val ACTION_REFRESH_DOT = "com.chaolu.clipper.ACTION_REFRESH_DOT"
        const val ACTION_TRIGGER_CAPTURE = "com.chaolu.clipper.ACTION_TRIGGER_CAPTURE"

        @Volatile
        var isServiceConnected: Boolean = false
            private set
    }
}
