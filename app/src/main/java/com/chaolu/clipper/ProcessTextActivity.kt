package com.chaolu.clipper

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.chaolu.clipper.data.ClipDispatcher

/**
 * 系统选词菜单（ACTION_PROCESS_TEXT）与分享菜单（ACTION_SEND）透明接收页。
 * 直接将文字静默追加到当前指定页末尾并立刻退出，不打断阅读。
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
        val result = ClipDispatcher.appendToActivePage(appContext, text)
        if (result.isSuccess) {
            appContext.sendBroadcast(
                Intent(SelectionAccessibilityService.ACTION_CLIPS_UPDATED).setPackage(appContext.packageName)
            )
        }
        val message = result.fold(
            onSuccess = { it },
            onFailure = { "摘抄失败：${it.message ?: "未知错误"}" }
        )
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()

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
}
