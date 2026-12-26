package com.chaolu.clipper.data

import android.content.Context

/**
 * 纯净本地摘抄本写入器：按当前排版格式追加至内置指定页末尾。
 */
object ClipDispatcher {

    fun appendToActivePage(
        context: Context,
        rawText: String,
        pageId: String? = null
    ): Result<String> {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) {
            return Result.failure(IllegalArgumentException("内容为空"))
        }
        val store = PrefsStore(context)
        val formatted = store.appendStyle.format(cleaned)
        val targetPage = if (!pageId.isNullOrBlank()) {
            store.getPages().firstOrNull { it.id == pageId } ?: store.getActivePage()
        } else {
            store.getActivePage()
        }
        store.activePageId = targetPage.id
        store.addClipToPage(targetPage.id, formatted)
        return Result.success("已追加至「${targetPage.title}」末尾")
    }
}
