package com.chaolu.clipper

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.chaolu.clipper.data.ClipDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 1-frame transparent focus helper to read ClipboardManager safely on Android 10-16.
 * Used when clipping from custom-rendered apps (like X/Twitter, Chrome, PDF readers)
 * where text is copied via the app's own Copy button.
 */
class ClipboardCaptureActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_CLIP
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
        } else {
            null
        }

        if (text.isNullOrEmpty()) {
            Toast.makeText(applicationContext, "未读取到剪贴板文字", Toast.LENGTH_SHORT).show()
            sendFeedback(false)
            finishQuietly()
            return
        }

        val appContext = applicationContext
        appScope.launch {
            val result = if (mode == MODE_FORWARD) {
                ClipDispatcher.forwardDirect(appContext, text)
            } else {
                ClipDispatcher.dispatch(appContext, text)
            }
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    appContext.sendBroadcast(
                        Intent(SelectionAccessibilityService.ACTION_CLIPS_UPDATED).setPackage(appContext.packageName)
                    )
                    sendFeedback(true)
                    if (mode == MODE_CLIP) {
                        Toast.makeText(appContext, result.getOrNull() ?: "已抄录", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    sendFeedback(false)
                    Toast.makeText(
                        appContext,
                        "抄录失败：${result.exceptionOrNull()?.message ?: "未知错误"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        finishQuietly()
    }

    private fun sendFeedback(success: Boolean) {
        applicationContext.sendBroadcast(
            Intent(SelectionAccessibilityService.ACTION_CAPSULE_FEEDBACK)
                .setPackage(applicationContext.packageName)
                .putExtra(EXTRA_SUCCESS, success)
        )
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_SUCCESS = "success"
        const val MODE_CLIP = "clip"
        const val MODE_FORWARD = "forward"

        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
