package com.chaolu.clipper.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object ClipDispatcher {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun dispatch(context: Context, rawText: String): Result<String> {
        val store = PrefsStore(context)
        val formatted = store.appendStyle.format(rawText)

        return when (store.activeTarget) {
            TargetType.BUILTIN_MEMO -> {
                store.addClip(formatted)
                Result.success("已抄录到内置抄录本")
            }

            TargetType.LOCAL_FILE -> appendToLocalFile(context, store, formatted)
            TargetType.NOTION -> appendToNotion(store, rawText.trim(), formatted)
            TargetType.MCP -> callMcpTool(store, formatted)
            TargetType.APP_FORWARD -> forwardToApp(context, store, formatted)
        }
    }

    suspend fun forwardDirect(context: Context, rawText: String): Result<String> {
        val store = PrefsStore(context)
        val formatted = store.appendStyle.format(rawText)
        return forwardToApp(context, store, formatted)
    }

    private fun appendToLocalFile(
        context: Context,
        store: PrefsStore,
        formatted: String
    ): Result<String> {
        val uriStr = store.localFileUri
        if (uriStr.isBlank()) {
            return Result.failure(IllegalStateException("请先在应用内绑定本地 .md / .txt 文件"))
        }
        val uri = Uri.parse(uriStr)
        val contentToAppend = "$formatted\n\n"

        return try {
            context.contentResolver.openOutputStream(uri, "wa")?.use { out ->
                out.write(contentToAppend.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return Result.failure(IllegalStateException("无法打开目标文件，请重新绑定"))
            val name = store.localFileName.ifBlank { "本地文档" }
            Result.success("已追加到 $name")
        } catch (_: Exception) {
            // Fallback for OEM document providers that do not support "wa" append mode
            try {
                val existing = context.contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                } ?: ""
                val separator = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
                val merged = existing + separator + contentToAppend
                context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(merged.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: return Result.failure(IllegalStateException("无法写入目标文件"))
                val name = store.localFileName.ifBlank { "本地文档" }
                Result.success("已追加到 $name")
            } catch (e: Exception) {
                Result.failure(IllegalStateException("写入失败：${e.message}"))
            }
        }
    }

    private fun appendToNotion(
        store: PrefsStore,
        rawText: String,
        formatted: String
    ): Result<String> {
        val token = store.notionToken
        val pageId = extractNotionPageId(store.notionPageId)
        if (token.isBlank() || pageId.isBlank()) {
            return Result.failure(IllegalStateException("请先在应用内填写 Notion Token 和页面 ID"))
        }

        val blockType = when (store.appendStyle) {
            AppendStyle.BULLET -> "bulleted_list_item"
            AppendStyle.QUOTE -> "quote"
            AppendStyle.PLAIN, AppendStyle.TIMESTAMP -> "paragraph"
        }

        val blockContentText = when (store.appendStyle) {
            AppendStyle.BULLET, AppendStyle.QUOTE -> rawText
            AppendStyle.PLAIN, AppendStyle.TIMESTAMP -> formatted
        }

        val richTextArray = JSONArray()
        blockContentText.chunked(1900).forEach { chunk ->
            richTextArray.put(
                JSONObject().apply {
                    put("type", "text")
                    put("text", JSONObject().put("content", chunk))
                }
            )
        }

        val blockObj = JSONObject().apply {
            put("object", "block")
            put("type", blockType)
            put(blockType, JSONObject().put("rich_text", richTextArray))
        }

        val bodyJson = JSONObject().put("children", JSONArray().put(blockObj)).toString()
        val request = Request.Builder()
            .url("https://api.notion.com/v1/blocks/$pageId/children")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Notion-Version", "2022-06-28")
            .addHeader("Content-Type", "application/json")
            .patch(bodyJson.toRequestBody(jsonMediaType))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Result.success("已追加到 Notion 页面")
                } else {
                    val errBody = response.body?.string().orEmpty()
                    val detail = try {
                        JSONObject(errBody).optString("message", "HTTP ${response.code}")
                    } catch (_: Exception) {
                        "HTTP ${response.code}"
                    }
                    Result.failure(IllegalStateException("Notion 接口报错：$detail"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("网络请求失败：${e.message}"))
        }
    }

    private fun callMcpTool(store: PrefsStore, formatted: String): Result<String> {
        val url = store.mcpUrl
        val toolName = store.mcpToolName
        if (url.isBlank() || toolName.isBlank()) {
            return Result.failure(IllegalStateException("请先配置 MCP Endpoint 和 Tool 名称"))
        }

        return try {
            // Step 1: MCP Streamable HTTP initialize handshake
            val initPayload = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "initialize")
                put(
                    "params",
                    JSONObject().apply {
                        put("protocolVersion", "2025-03-26")
                        put("capabilities", JSONObject())
                        put(
                            "clientInfo",
                            JSONObject().apply {
                                put("name", "ChaoLu")
                                put("version", "1.0.0")
                            }
                        )
                    }
                )
            }

            val initReqBuilder = Request.Builder()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json, text/event-stream")
                .post(initPayload.toString().toRequestBody(jsonMediaType))

            if (store.mcpToken.isNotBlank()) {
                initReqBuilder.addHeader("Authorization", "Bearer ${store.mcpToken}")
            }

            var sessionId: String? = null
            httpClient.newCall(initReqBuilder.build()).execute().use { initRes ->
                if (!initRes.isSuccessful) {
                    return Result.failure(IllegalStateException("MCP 初始化失败 (HTTP ${initRes.code})"))
                }
                sessionId = initRes.header("Mcp-Session-Id")
            }

            // Step 2: Build tools/call arguments
            val argsObj = if (store.mcpExtraArgsJson.isNotBlank()) {
                try {
                    JSONObject(store.mcpExtraArgsJson)
                } catch (_: Exception) {
                    JSONObject()
                }
            } else {
                JSONObject()
            }
            val textKey = store.mcpTextArgKey.ifBlank { "text" }
            argsObj.put(textKey, formatted)

            val callPayload = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", 2)
                put("method", "tools/call")
                put(
                    "params",
                    JSONObject().apply {
                        put("name", toolName)
                        put("arguments", argsObj)
                    }
                )
            }

            val callReqBuilder = Request.Builder()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json, text/event-stream")
                .post(callPayload.toString().toRequestBody(jsonMediaType))

            if (store.mcpToken.isNotBlank()) {
                callReqBuilder.addHeader("Authorization", "Bearer ${store.mcpToken}")
            }
            if (!sessionId.isNullOrBlank()) {
                callReqBuilder.addHeader("Mcp-Session-Id", sessionId!!)
            }

            httpClient.newCall(callReqBuilder.build()).execute().use { callRes ->
                val rawBody = callRes.body?.string().orEmpty()
                if (!callRes.isSuccessful) {
                    return Result.failure(IllegalStateException("MCP 调用失败 (HTTP ${callRes.code})"))
                }
                val parsed = parseJsonRpcPayload(rawBody)
                val rpcError = parsed?.optJSONObject("error")
                if (rpcError != null) {
                    val errMsg = rpcError.optString("message", "Tool 调用出错")
                    return Result.failure(IllegalStateException("MCP 报错：$errMsg"))
                }
                Result.success("已通过 MCP 追加写入")
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("MCP 请求异常：${e.message}"))
        }
    }

    private suspend fun forwardToApp(
        context: Context,
        store: PrefsStore,
        formatted: String
    ): Result<String> {
        return withContext(Dispatchers.Main) {
            val targetPkg = store.forwardPackageName
            if (targetPkg.isBlank()) {
                return@withContext Result.failure(
                    IllegalStateException("请先在「目标与设置」中选择本机应用（如备忘录）")
                )
            }

            if (com.chaolu.clipper.SelectionAccessibilityService.isServiceConnected) {
                val intent = Intent(com.chaolu.clipper.SelectionAccessibilityService.ACTION_APPEND_TO_APP)
                    .setPackage(context.packageName)
                    .putExtra(com.chaolu.clipper.SelectionAccessibilityService.EXTRA_TARGET_PKG, targetPkg)
                    .putExtra(com.chaolu.clipper.SelectionAccessibilityService.EXTRA_APPEND_TEXT, formatted)
                context.sendBroadcast(intent)
                val label = store.forwardAppLabel.ifBlank { "目标应用" }
                Result.success("正在追加至 $label 上次页面…")
            } else {
                // Fallback without accessibility: resume last-opened task (never create new note) & copy to clipboard
                try {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("抄录", formatted))
                    val launch = context.packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    } ?: return@withContext Result.failure(IllegalStateException("无法打开目标应用"))
                    context.startActivity(launch)
                    Result.success("已复制并切回上次页面，请直接粘贴")
                } catch (e: Exception) {
                    Result.failure(IllegalStateException("无法打开目标应用：${e.message}"))
                }
            }
        }
    }

    private fun parseJsonRpcPayload(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            return try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                null
            }
        }
        // Handle Streamable HTTP SSE format ("data: {...}")
        val dataLines = trimmed.lines()
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it.startsWith("{") }
        val lastJson = dataLines.lastOrNull() ?: return null
        return try {
            JSONObject(lastJson)
        } catch (_: Exception) {
            null
        }
    }

    fun extractNotionPageId(input: String): String {
        val cleaned = input.trim()
        if (cleaned.isEmpty()) return ""
        // Match UUID with dashes or 32-char hex string (common in Notion URLs)
        val uuidRegex = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        uuidRegex.find(cleaned)?.let { return it.value }

        val hex32Regex = Regex("[0-9a-fA-F]{32}")
        val match = hex32Regex.findAll(cleaned).lastOrNull()?.value ?: return cleaned
        return "${match.substring(0, 8)}-${match.substring(8, 12)}-${match.substring(12, 16)}-${match.substring(16, 20)}-${match.substring(20, 32)}"
    }
}
