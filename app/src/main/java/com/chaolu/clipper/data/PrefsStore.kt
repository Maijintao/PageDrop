package com.chaolu.clipper.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class TargetType(val key: String, val displayName: String, val subtitle: String) {
    BUILTIN_MEMO("builtin_memo", "内置抄录本", "静默追加到本应用极简备忘录末尾"),
    LOCAL_FILE("local_file", "本地文档 (.md / .txt)", "静默追加到手机任意文本或 Obsidian 笔记末尾"),
    NOTION("notion", "Notion 页面", "通过官方 API 静默追加到指定页面末尾"),
    MCP("mcp", "MCP 远端服务", "通过 Streamable HTTP 调用 MCP Tool 写入"),
    APP_FORWARD("app_forward", "本机其他 App", "一键转发到系统备忘录、微信或其他笔记软件");

    companion object {
        fun fromKey(key: String?): TargetType = entries.firstOrNull { it.key == key } ?: BUILTIN_MEMO
    }
}

enum class AppendStyle(val key: String, val displayName: String) {
    PLAIN("plain", "纯文本换行"),
    BULLET("bullet", "列表 (- )"),
    QUOTE("quote", "引用 (> )"),
    TIMESTAMP("timestamp", "带时间 ([HH:mm])");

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

enum class PopupPosition(val key: String, val label: String) {
    FOLLOW("follow", "跟随选区"),
    TOP("top", "顶部"),
    BOTTOM("bottom", "底部"),
    RIGHT("right", "右侧");

    companion object {
        fun fromKey(key: String?): PopupPosition = entries.firstOrNull { it.key == key } ?: FOLLOW
    }
}

enum class PopupSize(val key: String, val label: String, val heightDp: Int, val textSp: Float, val hPadDp: Int) {
    COMPACT("compact", "紧凑", 36, 12f, 10),
    STANDARD("standard", "标准", 44, 14f, 14),
    LARGE("large", "大号", 52, 16f, 18);

    companion object {
        fun fromKey(key: String?): PopupSize = entries.firstOrNull { it.key == key } ?: STANDARD
    }
}

enum class PopupShape(val key: String, val label: String, val radiusDp: Float) {
    CAPSULE("capsule", "胶囊", 28f),
    ROUNDED("rounded", "圆角", 10f),
    SHARP("sharp", "直角", 2f);

    companion object {
        fun fromKey(key: String?): PopupShape = entries.firstOrNull { it.key == key } ?: CAPSULE
    }
}

data class ClipItem(
    val id: String,
    val text: String,
    val timestamp: Long
)

class PrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var activeTarget: TargetType
        get() = TargetType.fromKey(prefs.getString(KEY_ACTIVE_TARGET, TargetType.BUILTIN_MEMO.key))
        set(value) = prefs.edit().putString(KEY_ACTIVE_TARGET, value.key).apply()

    var appendStyle: AppendStyle
        get() = AppendStyle.fromKey(prefs.getString(KEY_APPEND_STYLE, AppendStyle.PLAIN.key))
        set(value) = prefs.edit().putString(KEY_APPEND_STYLE, value.key).apply()

    var processTextEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROCESS_TEXT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PROCESS_TEXT_ENABLED, value).apply()

    var silentBarEnabled: Boolean
        get() = prefs.getBoolean(KEY_SILENT_BAR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SILENT_BAR_ENABLED, value).apply()

    // Popup customization
    var popupPosition: PopupPosition
        get() = PopupPosition.fromKey(prefs.getString(KEY_POPUP_POSITION, PopupPosition.FOLLOW.key))
        set(value) = prefs.edit().putString(KEY_POPUP_POSITION, value.key).apply()

    var popupSize: PopupSize
        get() = PopupSize.fromKey(prefs.getString(KEY_POPUP_SIZE, PopupSize.STANDARD.key))
        set(value) = prefs.edit().putString(KEY_POPUP_SIZE, value.key).apply()

    var popupShape: PopupShape
        get() = PopupShape.fromKey(prefs.getString(KEY_POPUP_SHAPE, PopupShape.CAPSULE.key))
        set(value) = prefs.edit().putString(KEY_POPUP_SHAPE, value.key).apply()

    var popupDarkTheme: Boolean
        get() = prefs.getBoolean(KEY_POPUP_DARK_THEME, false)
        set(value) = prefs.edit().putBoolean(KEY_POPUP_DARK_THEME, value).apply()

    /** Stay duration in seconds. 0 = persistent until manually dismissed; 2..20 = auto-hide seconds. */
    var popupDurationSec: Int
        get() = prefs.getInt(KEY_POPUP_DURATION_SEC, 8)
        set(value) = prefs.edit().putInt(KEY_POPUP_DURATION_SEC, value).apply()

    /** Vertical offset fine-tuning in dp (-120..+120). */
    var popupOffsetYDp: Int
        get() = prefs.getInt(KEY_POPUP_OFFSET_Y_DP, 0)
        set(value) = prefs.edit().putInt(KEY_POPUP_OFFSET_Y_DP, value.coerceIn(-120, 120)).apply()

    /** Automatically switch back to the reading app after appending to a local app's last page. */
    var autoReturnAfterAppend: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RETURN, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RETURN, value).apply()

    /** Optionally click Send button if target app is a chat app. */
    var autoSendInChat: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEND_CHAT, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SEND_CHAT, value).apply()

    var localFileUri: String
        get() = prefs.getString(KEY_LOCAL_FILE_URI, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LOCAL_FILE_URI, value).apply()

    var localFileName: String
        get() = prefs.getString(KEY_LOCAL_FILE_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LOCAL_FILE_NAME, value).apply()

    var notionToken: String
        get() = prefs.getString(KEY_NOTION_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_NOTION_TOKEN, value.trim()).apply()

    var notionPageId: String
        get() = prefs.getString(KEY_NOTION_PAGE_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_NOTION_PAGE_ID, value.trim()).apply()

    var mcpUrl: String
        get() = prefs.getString(KEY_MCP_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MCP_URL, value.trim()).apply()

    var mcpToken: String
        get() = prefs.getString(KEY_MCP_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MCP_TOKEN, value.trim()).apply()

    var mcpToolName: String
        get() = prefs.getString(KEY_MCP_TOOL_NAME, "append_note") ?: "append_note"
        set(value) = prefs.edit().putString(KEY_MCP_TOOL_NAME, value.trim()).apply()

    var mcpTextArgKey: String
        get() = prefs.getString(KEY_MCP_TEXT_ARG_KEY, "text") ?: "text"
        set(value) = prefs.edit().putString(KEY_MCP_TEXT_ARG_KEY, value.trim()).apply()

    var mcpExtraArgsJson: String
        get() = prefs.getString(KEY_MCP_EXTRA_ARGS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MCP_EXTRA_ARGS, value.trim()).apply()

    var forwardPackageName: String
        get() = prefs.getString(KEY_FORWARD_PKG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FORWARD_PKG, value).apply()

    var forwardActivityName: String
        get() = prefs.getString(KEY_FORWARD_ACTIVITY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FORWARD_ACTIVITY, value).apply()

    var forwardAppLabel: String
        get() = prefs.getString(KEY_FORWARD_LABEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FORWARD_LABEL, value).apply()

    fun getClips(): List<ClipItem> {
        val raw = prefs.getString(KEY_CLIPS_JSON, "[]") ?: "[]"
        val list = mutableListOf<ClipItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ClipItem(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        text = obj.optString("text", ""),
                        timestamp = obj.optLong("ts", System.currentTimeMillis())
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun addClip(text: String) {
        val list = getClips().toMutableList()
        list.add(ClipItem(id = UUID.randomUUID().toString(), text = text, timestamp = System.currentTimeMillis()))
        saveClips(list)
    }

    fun deleteClip(id: String) {
        val list = getClips().filterNot { it.id == id }
        saveClips(list)
    }

    fun clearClips() {
        saveClips(emptyList())
    }

    fun exportAllText(): String {
        return getClips().joinToString("\n\n") { it.text }
    }

    private fun saveClips(list: List<ClipItem>) {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("text", item.text)
            obj.put("ts", item.timestamp)
            arr.put(obj)
        }
        prefs.edit().putString(KEY_CLIPS_JSON, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "chaolu_prefs"
        private const val KEY_ACTIVE_TARGET = "active_target"
        private const val KEY_APPEND_STYLE = "append_style"
        private const val KEY_PROCESS_TEXT_ENABLED = "process_text_enabled"
        private const val KEY_SILENT_BAR_ENABLED = "silent_bar_enabled"
        private const val KEY_POPUP_POSITION = "popup_position"
        private const val KEY_POPUP_SIZE = "popup_size"
        private const val KEY_POPUP_SHAPE = "popup_shape"
        private const val KEY_POPUP_DARK_THEME = "popup_dark_theme"
        private const val KEY_POPUP_DURATION_SEC = "popup_duration_sec"
        private const val KEY_POPUP_OFFSET_Y_DP = "popup_offset_y_dp"
        private const val KEY_AUTO_RETURN = "auto_return_after_append"
        private const val KEY_AUTO_SEND_CHAT = "auto_send_in_chat"
        private const val KEY_LOCAL_FILE_URI = "local_file_uri"
        private const val KEY_LOCAL_FILE_NAME = "local_file_name"
        private const val KEY_NOTION_TOKEN = "notion_token"
        private const val KEY_NOTION_PAGE_ID = "notion_page_id"
        private const val KEY_MCP_URL = "mcp_url"
        private const val KEY_MCP_TOKEN = "mcp_token"
        private const val KEY_MCP_TOOL_NAME = "mcp_tool_name"
        private const val KEY_MCP_TEXT_ARG_KEY = "mcp_text_arg_key"
        private const val KEY_MCP_EXTRA_ARGS = "mcp_extra_args"
        private const val KEY_FORWARD_PKG = "forward_pkg"
        private const val KEY_FORWARD_ACTIVITY = "forward_activity"
        private const val KEY_FORWARD_LABEL = "forward_label"
        private const val KEY_CLIPS_JSON = "clips_json"
    }
}
