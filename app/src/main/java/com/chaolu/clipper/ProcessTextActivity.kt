package com.chaolu.clipper

import android.app.Activity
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
 * Transparent activity invoked directly from Android's floating text selection toolbar
 * (ACTION_PROCESS_TEXT) or Share menu (ACTION_SEND).
 * Appends the selected text silently and finishes immediately without leaving the reading app.
 */
class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val text = extractSelectedText(intent)?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(applicationContext, "未获取到选中文字", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val appContext = applicationContext
        appScope.launch {
            val result = ClipDispatcher.dispatch(appContext, text)
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    appContext.sendBroadcast(
                        Intent(SelectionAccessibilityService.ACTION_CLIPS_UPDATED).setPackage(appContext.packageName)
                    )
                }
                val message = result.fold(
                    onSuccess = { it },
                    onFailure = { "抄录失败：${it.message ?: "未知错误"}" }
                )
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }
        }

        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun extractSelectedText(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            else -> null
        }
    }

    companion object {
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
