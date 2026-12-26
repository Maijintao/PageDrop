package com.chaolu.clipper.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 追加文本的排版格式。
 */
enum class AppendStyle(val key: String, val displayName: String) {
    PLAIN("plain", "纯文本"),
    BULLET("bullet", "列表"),
    QUOTE("quote", "引用"),
    TIMESTAMP("timestamp", "带时间");

    fun format(raw: String): String {
        val text = raw.trim()
        return when (this) {
            PLAIN -> text
            BULLET -> "- $text"
            QUOTE -> "> $text"
            TIMESTAMP -> {
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                "[$time] $text"
            }
        }
    }

    companion object {
        fun fromKey(key: String?): AppendStyle = entries.firstOrNull { it.key == key } ?: PLAIN
    }
}

/**
 * 侧边微点停靠的屏幕边缘。
 */
enum class DotSide(val key: String, val label: String) {
    RIGHT("right", "右侧"),
    LEFT("left", "左侧");

    companion object {
        fun fromKey(key: String?): DotSide = entries.firstOrNull { it.key == key } ?: RIGHT
    }
}

/**
 * 侧边微点视觉尺寸（触控热区始终 ≥ 42dp）。
 */
enum class DotSize(val key: String, val label: String, val visualDp: Int) {
    TINY("tiny", "极小", 14),
    STANDARD("standard", "标准", 18),
    COMFORT("comfort", "易点", 24);

    companion object {
        fun fromKey(key: String?): DotSize = entries.firstOrNull { it.key == key } ?: STANDARD
    }
}

/**
 * 侧边微点视觉配色风格。
 */
enum class DotStyle(val key: String, val label: String) {
    AUTO("auto", "极简环"),
    DARK("dark", "深黑点"),
    LIGHT("light", "纯白点");

    companion object {
        fun fromKey(key: String?): DotStyle = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/**
 * 抄录本内的一个指定页面（如「书摘」「纳瓦尔宝典」）。
 */
data class NotePage(
    val id: String,
    val title: String,
    val createdAt: Long
)

/**
 * 一条自然段落抄录记录，归属某一个指定页面。
 */
data class ClipItem(
    val id: String,
    val text: String,
    val timestamp: Long,
    val pageId: String = PrefsStore.DEFAULT_PAGE_ID
)

/**
 * 抄录应用纯净本地配置与多页面数据仓库。
 * 严格保留原有 SharedPreferences 键名，确保历史页面与抄录段落无损保留。
 */
class PrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var appendStyle: AppendStyle
        get() = AppendStyle.fromKey(prefs.getString(KEY_APPEND_STYLE, AppendStyle.PLAIN.key))
        set(value) = prefs.edit().putString(KEY_APPEND_STYLE, value.key).apply()

    var processTextEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROCESS_TEXT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PROCESS_TEXT_ENABLED, value).apply()

    /** 是否启用侧边微点。 */
    var edgeDotEnabled: Boolean
        get() = prefs.getBoolean(KEY_SILENT_BAR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SILENT_BAR_ENABLED, value).apply()

    /** 微点停靠边（默认右侧）。 */
    var dotSide: DotSide
        get() = DotSide.fromKey(prefs.getString(KEY_DOT_SIDE, DotSide.RIGHT.key))
        set(value) = prefs.edit().putString(KEY_DOT_SIDE, value.key).apply()

    /** 微点视觉尺寸（默认标准 18dp）。 */
    var dotSize: DotSize
        get() = DotSize.fromKey(prefs.getString(KEY_DOT_SIZE, DotSize.STANDARD.key))
        set(value) = prefs.edit().putString(KEY_DOT_SIZE, value.key).apply()

    /** 微点视觉风格（默认极简环）。 */
    var dotStyle: DotStyle
        get() = DotStyle.fromKey(prefs.getString(KEY_DOT_STYLE, DotStyle.AUTO.key))
        set(value) = prefs.edit().putString(KEY_DOT_STYLE, value.key).apply()

    /** 微点垂直位置占屏幕高度比例（0.12..0.88）。 */
    var dotYFraction: Float
        get() = prefs.getFloat(KEY_DOT_Y_FRACTION, 0.48f).coerceIn(0.12f, 0.88f)
        set(value) = prefs.edit().putFloat(KEY_DOT_Y_FRACTION, value.coerceIn(0.12f, 0.88f)).apply()

    /** 微点闲置半透明百分比（15..85）。 */
    var dotIdleAlphaPercent: Int
        get() = prefs.getInt(KEY_DOT_IDLE_ALPHA, 38).coerceIn(15, 85)
        set(value) = prefs.edit().putInt(KEY_DOT_IDLE_ALPHA, value.coerceIn(15, 85)).apply()

    /** 识别完成后是否弹出悬浮小框供用户核对删改，点确认后再保存。 */
    var ocrConfirmBeforeSync: Boolean
        get() = prefs.getBoolean(KEY_OCR_CONFIRM_BEFORE_SYNC, true)
        set(value) = prefs.edit().putBoolean(KEY_OCR_CONFIRM_BEFORE_SYNC, value).apply()

    /** 是否智能合并 OCR 同一自然段内的硬折行。 */
    var smartMergeOcrLines: Boolean
        get() = prefs.getBoolean(KEY_SMART_MERGE_OCR, true)
        set(value) = prefs.edit().putBoolean(KEY_SMART_MERGE_OCR, value).apply()

    /** 当前激活的指定页 ID（默认指向「书摘」页）。 */
    var activePageId: String
        get() {
            val saved = prefs.getString(KEY_ACTIVE_PAGE_ID, DEFAULT_PAGE_ID) ?: DEFAULT_PAGE_ID
            val pages = getPages()
            return if (pages.any { it.id == saved }) saved else pages.first().id
        }
        set(value) = prefs.edit().putString(KEY_ACTIVE_PAGE_ID, value).apply()

    // -------------------------------------------------------------------------
    // 多页面管理
    // -------------------------------------------------------------------------
    fun getPages(): List<NotePage> {
        val raw = prefs.getString(KEY_PAGES_JSON, "") ?: ""
        val list = mutableListOf<NotePage>()
        if (raw.isNotBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() }
                    val title = obj.optString("title", "").ifBlank { DEFAULT_PAGE_TITLE }
                    val createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    list.add(NotePage(id = id, title = title, createdAt = createdAt))
                }
            } catch (_: Exception) {
            }
        }
        if (list.isEmpty()) {
            val defaultPage = NotePage(
                id = DEFAULT_PAGE_ID,
                title = DEFAULT_PAGE_TITLE,
                createdAt = System.currentTimeMillis()
            )
            list.add(defaultPage)
            savePages(list)
        }
        return list
    }

    fun getActivePage(): NotePage {
        val pages = getPages()
        val id = prefs.getString(KEY_ACTIVE_PAGE_ID, DEFAULT_PAGE_ID) ?: DEFAULT_PAGE_ID
        return pages.firstOrNull { it.id == id } ?: pages.first()
    }

    fun createPage(rawTitle: String): NotePage {
        val title = rawTitle.trim().ifBlank { "新页面" }
        val pages = getPages().toMutableList()
        val page = NotePage(
            id = UUID.randomUUID().toString(),
            title = title,
            createdAt = System.currentTimeMillis()
        )
        pages.add(page)
        savePages(pages)
        activePageId = page.id
        return page
    }

    fun renamePage(pageId: String, rawTitle: String) {
        val title = rawTitle.trim()
        if (title.isEmpty()) return
        val pages = getPages().map { page ->
            if (page.id == pageId) page.copy(title = title) else page
        }
        savePages(pages)
    }

    fun deletePage(pageId: String) {
        val pages = getPages().toMutableList()
        if (pages.size <= 1) {
            clearPageClips(pages.first().id)
            return
        }
        pages.removeAll { it.id == pageId }
        savePages(pages)
        val remainingClips = getClips().filterNot { it.pageId == pageId }
        saveClips(remainingClips)
        if (activePageId == pageId || pages.none { it.id == activePageId }) {
            activePageId = pages.first().id
        }
    }

    private fun savePages(list: List<NotePage>) {
        val arr = JSONArray()
        for (page in list) {
            arr.put(
                JSONObject().apply {
                    put("id", page.id)
                    put("title", page.title)
                    put("createdAt", page.createdAt)
                }
            )
        }
        prefs.edit().putString(KEY_PAGES_JSON, arr.toString()).apply()
    }

    // -------------------------------------------------------------------------
    // 抄录段落管理（按时间正序自然追加到页面末尾）
    // -------------------------------------------------------------------------
    fun getClips(): List<ClipItem> {
        val raw = prefs.getString(KEY_CLIPS_JSON, "[]") ?: "[]"
        val list = mutableListOf<ClipItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val pageId = obj.optString("pageId", DEFAULT_PAGE_ID).ifBlank { DEFAULT_PAGE_ID }
                list.add(
                    ClipItem(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        text = obj.optString("text", ""),
                        timestamp = obj.optLong("ts", System.currentTimeMillis()),
                        pageId = pageId
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    /** 按时间戳正序返回指定页面下的所有抄录段落，确保新内容追加在末尾。 */
    fun getClipsForPage(pageId: String): List<ClipItem> {
        val validIds = getPages().map { it.id }.toSet()
        val fallbackId = getPages().first().id
        return getClips()
            .filter { clip ->
                val resolvedPageId = if (clip.pageId in validIds) clip.pageId else fallbackId
                resolvedPageId == pageId
            }
            .sortedBy { it.timestamp }
    }

    fun addClipToPage(pageId: String, text: String) {
        val list = getClips().toMutableList()
        val targetId = if (getPages().any { it.id == pageId }) pageId else activePageId
        list.add(
            ClipItem(
                id = UUID.randomUUID().toString(),
                text = text,
                timestamp = System.currentTimeMillis(),
                pageId = targetId
            )
        )
        saveClips(list)
    }

    fun updateClipText(id: String, newText: String) {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        val list = getClips().map { item ->
            if (item.id == id) item.copy(text = trimmed) else item
        }
        saveClips(list)
    }

    fun moveClipToPage(id: String, targetPageId: String) {
        val list = getClips().map { item ->
            if (item.id == id) item.copy(pageId = targetPageId) else item
        }
        saveClips(list)
    }

    fun deleteClip(id: String) {
        val list = getClips().filterNot { it.id == id }
        saveClips(list)
    }

    fun clearPageClips(pageId: String) {
        val list = getClips().filterNot { it.pageId == pageId }
        saveClips(list)
    }

    fun exportPageText(pageId: String): String {
        return getClipsForPage(pageId).joinToString("\n\n") { it.text }
    }

    private fun saveClips(list: List<ClipItem>) {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("text", item.text)
            obj.put("ts", item.timestamp)
            obj.put("pageId", item.pageId)
            arr.put(obj)
        }
        prefs.edit().putString(KEY_CLIPS_JSON, arr.toString()).apply()
    }

    companion object {
        const val DEFAULT_PAGE_ID = "default_book_clips"
        const val DEFAULT_PAGE_TITLE = "书摘"

        private const val PREFS_NAME = "chaolu_prefs"
        private const val KEY_ACTIVE_PAGE_ID = "active_page_id"
        private const val KEY_PAGES_JSON = "note_pages_json"
        private const val KEY_APPEND_STYLE = "append_style"
        private const val KEY_PROCESS_TEXT_ENABLED = "process_text_enabled"
        private const val KEY_SILENT_BAR_ENABLED = "silent_bar_enabled"
        private const val KEY_DOT_SIDE = "dot_side"
        private const val KEY_DOT_SIZE = "dot_size"
        private const val KEY_DOT_STYLE = "dot_style"
        private const val KEY_DOT_Y_FRACTION = "dot_y_fraction"
        private const val KEY_DOT_IDLE_ALPHA = "dot_idle_alpha_percent"
        private const val KEY_OCR_CONFIRM_BEFORE_SYNC = "ocr_confirm_before_sync"
        private const val KEY_SMART_MERGE_OCR = "smart_merge_ocr_lines"
        private const val KEY_CLIPS_JSON = "clips_json"
    }
}
