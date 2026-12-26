package com.chaolu.clipper

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.chaolu.clipper.data.AppendStyle
import com.chaolu.clipper.data.ClipItem
import com.chaolu.clipper.data.PopupPosition
import com.chaolu.clipper.data.PopupShape
import com.chaolu.clipper.data.PopupSize
import com.chaolu.clipper.data.PrefsStore
import com.chaolu.clipper.data.TargetType
import com.chaolu.clipper.databinding.ActivityMainBinding
import com.chaolu.clipper.databinding.SheetSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: PrefsStore
    private lateinit var clipAdapter: ClipAdapter
    private var suppressSwitchCallback = false
    private var activeSheetBinding: SheetSettingsBinding? = null

    private val clipsUpdatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SelectionAccessibilityService.ACTION_CLIPS_UPDATED) {
                refreshClips()
            }
        }
    }

    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) bindLocalFileUri(uri)
    }

    private val createDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri != null) bindLocalFileUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = PrefsStore(this)

        applyInsets()
        setupClipList()
        setupHeroControls()

        ContextCompat.registerReceiver(
            this,
            clipsUpdatedReceiver,
            IntentFilter(SelectionAccessibilityService.ACTION_CLIPS_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        refreshMainUi()
    }

    override fun onResume() {
        super.onResume()
        refreshMainUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(clipsUpdatedReceiver)
        } catch (_: Exception) {
        }
    }

    private fun applyInsets() {
        val baseTop = binding.contentContainer.paddingTop
        val baseBottom = binding.contentContainer.paddingBottom
        val baseLeft = binding.contentContainer.paddingLeft
        val baseRight = binding.contentContainer.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.contentContainer.setPadding(
                baseLeft,
                baseTop + bars.top,
                baseRight,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupHeroControls() {
        binding.btnOpenSettings.setOnClickListener { showSettingsBottomSheet() }
        binding.rowActiveTarget.setOnClickListener { showSettingsBottomSheet() }

        binding.switchSilentBar.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            if (isChecked) {
                if (!isAccessibilityEnabled()) {
                    suppressSwitchCallback = true
                    binding.switchSilentBar.isChecked = false
                    suppressSwitchCallback = false
                    showAccessibilityGuideDialog()
                } else {
                    store.silentBarEnabled = true
                    refreshMainUi()
                    Toast.makeText(this, "静默划词浮窗已开启", Toast.LENGTH_SHORT).show()
                }
            } else {
                store.silentBarEnabled = false
                refreshMainUi()
                Toast.makeText(this, "已关闭静默划词浮窗", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showAccessibilityGuideDialog() {
        AlertDialog.Builder(this)
            .setTitle("开启静默划词浮窗")
            .setMessage("请在接下来的系统页面中，找到「已下载的应用 → 抄录 · 静默划词浮窗」并打开。\n\n开启后平时完全隐藏，仅在您选中任意文字时在上方自动浮现极简抄录栏。")
            .setPositiveButton("去开启") { _, _ ->
                store.silentBarEnabled = true
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (SelectionAccessibilityService.isServiceConnected) return true
        val expected = ComponentName(this, SelectionAccessibilityService::class.java).flattenToString()
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val component = splitter.next()
            if (component.equals(expected, ignoreCase = true) ||
                component.contains("SelectionAccessibilityService", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun showSettingsBottomSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = SheetSettingsBinding.inflate(layoutInflater)
        activeSheetBinding = sheet
        dialog.setContentView(sheet.root)
        dialog.setOnDismissListener { activeSheetBinding = null }

        // --- Popup customization ---
        sheet.btnPreviewPopup.setOnClickListener {
            if (!isAccessibilityEnabled() || !store.silentBarEnabled) {
                Toast.makeText(this, "请先在首页开启「静默划词浮窗」", Toast.LENGTH_SHORT).show()
            } else {
                sendBroadcast(
                    Intent(SelectionAccessibilityService.ACTION_PREVIEW_CAPSULE).setPackage(packageName)
                )
            }
        }

        val posMap = listOf(
            sheet.chipPosFollow to PopupPosition.FOLLOW,
            sheet.chipPosTop to PopupPosition.TOP,
            sheet.chipPosBottom to PopupPosition.BOTTOM,
            sheet.chipPosRight to PopupPosition.RIGHT
        )
        posMap.forEach { (view, pos) ->
            view.setOnClickListener {
                store.popupPosition = pos
                refreshSettingsSheet(sheet)
            }
        }

        sheet.seekOffsetY.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val dp = progress - 120
                sheet.tvOffsetYValue.text = if (dp > 0) "+$dp dp" else "$dp dp"
                if (fromUser) store.popupOffsetYDp = dp
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val sizeMap = listOf(
            sheet.chipSizeCompact to PopupSize.COMPACT,
            sheet.chipSizeStandard to PopupSize.STANDARD,
            sheet.chipSizeLarge to PopupSize.LARGE
        )
        sizeMap.forEach { (view, sz) ->
            view.setOnClickListener {
                store.popupSize = sz
                refreshSettingsSheet(sheet)
            }
        }

        val shapeMap = listOf(
            sheet.chipShapeCapsule to PopupShape.CAPSULE,
            sheet.chipShapeRounded to PopupShape.ROUNDED,
            sheet.chipShapeSharp to PopupShape.SHARP
        )
        shapeMap.forEach { (view, shape) ->
            view.setOnClickListener {
                store.popupShape = shape
                refreshSettingsSheet(sheet)
            }
        }

        sheet.chipPopupThemeToggle.setOnClickListener {
            store.popupDarkTheme = !store.popupDarkTheme
            refreshSettingsSheet(sheet)
        }

        sheet.seekDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sec = if (progress >= 19) 0 else progress + 2
                sheet.tvDurationValue.text = if (sec == 0) "常驻（手动关闭）" else "$sec 秒"
                if (fromUser) store.popupDurationSec = sec
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // --- Target selection ---
        sheet.cardTargetMemo.setOnClickListener {
            store.activeTarget = TargetType.BUILTIN_MEMO
            refreshSettingsSheet(sheet)
            refreshMainUi()
        }
        sheet.cardTargetLocalFile.setOnClickListener {
            store.activeTarget = TargetType.LOCAL_FILE
            refreshSettingsSheet(sheet)
            refreshMainUi()
            if (store.localFileUri.isBlank()) showLocalFileActionDialog()
        }
        sheet.btnConfigLocalFile.setOnClickListener { showLocalFileActionDialog() }

        sheet.cardTargetNotion.setOnClickListener {
            store.activeTarget = TargetType.NOTION
            refreshSettingsSheet(sheet)
            refreshMainUi()
            if (store.notionToken.isBlank() || store.notionPageId.isBlank()) showNotionDialog()
        }
        sheet.btnConfigNotion.setOnClickListener { showNotionDialog() }

        sheet.cardTargetMcp.setOnClickListener {
            store.activeTarget = TargetType.MCP
            refreshSettingsSheet(sheet)
            refreshMainUi()
            if (store.mcpUrl.isBlank()) showMcpDialog()
        }
        sheet.btnConfigMcp.setOnClickListener { showMcpDialog() }

        sheet.cardTargetAppForward.setOnClickListener {
            store.activeTarget = TargetType.APP_FORWARD
            refreshSettingsSheet(sheet)
            refreshMainUi()
        }
        sheet.btnConfigAppForward.setOnClickListener { showAppForwardPickerDialog() }

        val styleMap = listOf(
            sheet.chipStylePlain to AppendStyle.PLAIN,
            sheet.chipStyleBullet to AppendStyle.BULLET,
            sheet.chipStyleQuote to AppendStyle.QUOTE,
            sheet.chipStyleTime to AppendStyle.TIMESTAMP
        )
        styleMap.forEach { (view, style) ->
            view.setOnClickListener {
                store.appendStyle = style
                refreshSettingsSheet(sheet)
            }
        }

        sheet.switchProcessText.isChecked = store.processTextEnabled
        sheet.switchProcessText.setOnCheckedChangeListener { _, isChecked ->
            store.processTextEnabled = isChecked
            setProcessTextComponentEnabled(isChecked)
        }

        sheet.switchAutoReturn.isChecked = store.autoReturnAfterAppend
        sheet.switchAutoReturn.setOnCheckedChangeListener { _, isChecked ->
            store.autoReturnAfterAppend = isChecked
        }

        sheet.switchAutoSendChat.isChecked = store.autoSendInChat
        sheet.switchAutoSendChat.setOnCheckedChangeListener { _, isChecked ->
            store.autoSendInChat = isChecked
        }

        refreshSettingsSheet(sheet)
        dialog.show()
    }

    private fun refreshSettingsSheet(sheet: SheetSettingsBinding) {
        fun styleChip(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            tv.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.mono_white else R.color.mono_black
                )
            )
        }

        // Refresh popup customization UI
        val curPos = store.popupPosition
        styleChip(sheet.chipPosFollow, curPos == PopupPosition.FOLLOW)
        styleChip(sheet.chipPosTop, curPos == PopupPosition.TOP)
        styleChip(sheet.chipPosBottom, curPos == PopupPosition.BOTTOM)
        styleChip(sheet.chipPosRight, curPos == PopupPosition.RIGHT)

        val offsetDp = store.popupOffsetYDp
        sheet.seekOffsetY.progress = offsetDp + 120
        sheet.tvOffsetYValue.text = if (offsetDp > 0) "+$offsetDp dp" else "$offsetDp dp"

        val curSize = store.popupSize
        styleChip(sheet.chipSizeCompact, curSize == PopupSize.COMPACT)
        styleChip(sheet.chipSizeStandard, curSize == PopupSize.STANDARD)
        styleChip(sheet.chipSizeLarge, curSize == PopupSize.LARGE)

        val curShape = store.popupShape
        styleChip(sheet.chipShapeCapsule, curShape == PopupShape.CAPSULE)
        styleChip(sheet.chipShapeRounded, curShape == PopupShape.ROUNDED)
        styleChip(sheet.chipShapeSharp, curShape == PopupShape.SHARP)

        val isDarkPopup = store.popupDarkTheme
        sheet.chipPopupThemeToggle.text = if (isDarkPopup) "黑底白字" else "白底黑字"
        styleChip(sheet.chipPopupThemeToggle, isDarkPopup)

        val durationSec = store.popupDurationSec
        sheet.seekDuration.progress = if (durationSec <= 0) 19 else (durationSec - 2).coerceIn(0, 18)
        sheet.tvDurationValue.text = if (durationSec <= 0) "常驻（手动关闭）" else "$durationSec 秒"

        // Refresh targets
        val active = store.activeTarget
        fun styleCard(view: View, selected: Boolean) {
            view.setBackgroundResource(if (selected) R.drawable.bg_card_selected else R.drawable.bg_card_mono)
        }

        styleCard(sheet.cardTargetMemo, active == TargetType.BUILTIN_MEMO)
        styleCard(sheet.cardTargetLocalFile, active == TargetType.LOCAL_FILE)
        styleCard(sheet.cardTargetNotion, active == TargetType.NOTION)
        styleCard(sheet.cardTargetMcp, active == TargetType.MCP)
        styleCard(sheet.cardTargetAppForward, active == TargetType.APP_FORWARD)

        sheet.tvBadgeMemo.visibility = if (active == TargetType.BUILTIN_MEMO) View.VISIBLE else View.INVISIBLE
        sheet.tvLocalFileStatus.text = if (store.localFileUri.isNotBlank()) {
            "已绑定：${store.localFileName.ifBlank { "本地文档" }}"
        } else {
            "未绑定文件（支持 Obsidian 等本地笔记）"
        }
        sheet.tvNotionStatus.text = if (store.notionToken.isNotBlank() && store.notionPageId.isNotBlank()) {
            "已配置页面"
        } else {
            "未配置 Token 与页面 ID"
        }
        sheet.tvMcpStatus.text = if (store.mcpUrl.isNotBlank()) {
            "已配置：${store.mcpToolName}"
        } else {
            "未配置 Streamable HTTP Endpoint"
        }
        sheet.tvAppForwardStatus.text = if (store.forwardAppLabel.isNotBlank()) {
            "已指定：${store.forwardAppLabel}"
        } else {
            "默认唤起系统选择"
        }

        val currentStyle = store.appendStyle
        styleChip(sheet.chipStylePlain, currentStyle == AppendStyle.PLAIN)
        styleChip(sheet.chipStyleBullet, currentStyle == AppendStyle.BULLET)
        styleChip(sheet.chipStyleQuote, currentStyle == AppendStyle.QUOTE)
        styleChip(sheet.chipStyleTime, currentStyle == AppendStyle.TIMESTAMP)
    }

    private fun setProcessTextComponentEnabled(enabled: Boolean) {
        val component = ComponentName(this, ProcessTextActivity::class.java)
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
    }

    private fun showLocalFileActionDialog() {
        val options = arrayOf("选择已有 .md / .txt 文档", "新建一个抄录 .md 文档")
        AlertDialog.Builder(this)
            .setTitle("绑定本地文档")
            .setItems(options) { _, which ->
                if (which == 0) {
                    openDocLauncher.launch(arrayOf("text/*", "application/octet-stream"))
                } else {
                    createDocLauncher.launch("抄录笔记.md")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun bindLocalFileUri(uri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {
        }
        val fileName = queryFileName(uri) ?: "已绑定文档"
        store.localFileUri = uri.toString()
        store.localFileName = fileName
        store.activeTarget = TargetType.LOCAL_FILE
        Toast.makeText(this, "已绑定：$fileName", Toast.LENGTH_SHORT).show()
        activeSheetBinding?.let { refreshSettingsSheet(it) }
        refreshMainUi()
    }

    private fun queryFileName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun showNotionDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etToken = EditText(this).apply {
            hint = "Notion Integration Token (ntn_... / secret_...)"
            setText(store.notionToken)
            isSingleLine = true
        }
        val etPage = EditText(this).apply {
            hint = "目标页面链接或 Page ID"
            setText(store.notionPageId)
            isSingleLine = true
        }
        container.addView(etToken)
        container.addView(etPage)

        AlertDialog.Builder(this)
            .setTitle("配置 Notion 页面")
            .setMessage("请先在 Notion 目标页面右上角「Connect to」关联你的 Integration。")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                store.notionToken = etToken.text.toString()
                store.notionPageId = etPage.text.toString()
                store.activeTarget = TargetType.NOTION
                activeSheetBinding?.let { refreshSettingsSheet(it) }
                refreshMainUi()
                Toast.makeText(this, "Notion 配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMcpDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etUrl = EditText(this).apply {
            hint = "MCP Server URL (Streamable HTTP)"
            setText(store.mcpUrl)
            isSingleLine = true
        }
        val etToken = EditText(this).apply {
            hint = "Bearer Token（可选）"
            setText(store.mcpToken)
            isSingleLine = true
        }
        val etTool = EditText(this).apply {
            hint = "Tool 名称（如 append_note）"
            setText(store.mcpToolName)
            isSingleLine = true
        }
        val etArgKey = EditText(this).apply {
            hint = "文本参数字段名（默认 text）"
            setText(store.mcpTextArgKey)
            isSingleLine = true
        }
        val etExtraJson = EditText(this).apply {
            hint = "附加参数 JSON（可选，如 {\"page_id\":\"...\"}）"
            setText(store.mcpExtraArgsJson)
            isSingleLine = true
        }
        container.addView(etUrl)
        container.addView(etToken)
        container.addView(etTool)
        container.addView(etArgKey)
        container.addView(etExtraJson)

        AlertDialog.Builder(this)
            .setTitle("配置 MCP 远端服务")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                store.mcpUrl = etUrl.text.toString()
                store.mcpToken = etToken.text.toString()
                store.mcpToolName = etTool.text.toString().ifBlank { "append_note" }
                store.mcpTextArgKey = etArgKey.text.toString().ifBlank { "text" }
                store.mcpExtraArgsJson = etExtraJson.text.toString()
                store.activeTarget = TargetType.MCP
                activeSheetBinding?.let { refreshSettingsSheet(it) }
                refreshMainUi()
                Toast.makeText(this, "MCP 配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAppForwardPickerDialog() {
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = packageManager.queryIntentActivities(mainIntent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .distinctBy { it.activityInfo.packageName }
            .sortedBy { it.loadLabel(packageManager).toString().lowercase(Locale.getDefault()) }

        val labels = resolved.map { it.loadLabel(packageManager).toString() }
        if (labels.isEmpty()) {
            Toast.makeText(this, "未找到可选应用", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("选择追加目标应用（回到上次打开的页面）")
            .setItems(labels.toTypedArray()) { _, which ->
                val info = resolved[which]
                store.forwardPackageName = info.activityInfo.packageName
                store.forwardActivityName = ""
                store.forwardAppLabel = info.loadLabel(packageManager).toString()
                store.activeTarget = TargetType.APP_FORWARD
                activeSheetBinding?.let { refreshSettingsSheet(it) }
                refreshMainUi()
                Toast.makeText(
                    this,
                    "已绑定：${store.forwardAppLabel}（将自动换行追加到上次打开的页面）",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setupClipList() {
        clipAdapter = ClipAdapter(
            onClick = { item ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("抄录", item.text))
                Toast.makeText(this, "已复制该条抄录", Toast.LENGTH_SHORT).show()
            },
            onLongClick = { item ->
                AlertDialog.Builder(this)
                    .setTitle("操作该条抄录")
                    .setItems(arrayOf("复制", "发送到本机其他 App", "删除")) { _, which ->
                        when (which) {
                            0 -> {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("抄录", item.text))
                                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                            }
                            1 -> {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, item.text)
                                }
                                startActivity(Intent.createChooser(send, "发送到"))
                            }
                            2 -> {
                                store.deleteClip(item.id)
                                refreshClips()
                            }
                        }
                    }
                    .show()
            }
        )
        binding.rvClips.layoutManager = LinearLayoutManager(this)
        binding.rvClips.adapter = clipAdapter

        binding.btnCopyAll.setOnClickListener {
            val all = store.exportAllText()
            if (all.isBlank()) {
                Toast.makeText(this, "暂无抄录内容", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("抄录汇总", all))
                Toast.makeText(this, "已复制全部抄录", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClearAll.setOnClickListener {
            if (store.getClips().isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("清空内置抄录本？")
                .setMessage("清空后无法恢复")
                .setPositiveButton("清空") { _, _ ->
                    store.clearClips()
                    refreshClips()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun refreshMainUi() {
        val accEnabled = isAccessibilityEnabled()
        val isActive = accEnabled && store.silentBarEnabled

        suppressSwitchCallback = true
        binding.switchSilentBar.isChecked = isActive
        suppressSwitchCallback = false

        val white = ContextCompat.getColor(this, R.color.mono_white)
        val black = ContextCompat.getColor(this, R.color.mono_black)
        val grayLight = ContextCompat.getColor(this, R.color.mono_gray_light)
        val grayMid = ContextCompat.getColor(this, R.color.mono_gray_mid)
        val border = ContextCompat.getColor(this, R.color.mono_border)
        val darkDivider = ContextCompat.getColor(this, R.color.mono_gray_dark)

        if (isActive) {
            binding.heroCard.setBackgroundResource(R.drawable.bg_hero_active)
            binding.tvHeroTitle.setTextColor(white)
            binding.tvHeroSubtitle.setTextColor(grayLight)
            binding.tvHeroSubtitle.text = "平时完全隐藏 · 选中文字自动浮现"
            binding.heroDivider.setBackgroundColor(darkDivider)
            binding.tvTargetLabel.setTextColor(grayLight)
            binding.tvActiveTargetName.setTextColor(white)
            binding.tvTargetChevron.setTextColor(grayLight)
            binding.tvHeaderStatus.text = "● 静默运行中"
            binding.tvHeaderStatus.setTextColor(black)
        } else {
            binding.heroCard.setBackgroundResource(R.drawable.bg_hero_inactive)
            binding.tvHeroTitle.setTextColor(black)
            binding.tvHeroSubtitle.setTextColor(grayMid)
            binding.tvHeroSubtitle.text = if (!accEnabled) {
                "点击开关授予无障碍权限，实现划词自动浮现"
            } else {
                "已暂停，打开开关即可恢复静默划词"
            }
            binding.heroDivider.setBackgroundColor(border)
            binding.tvTargetLabel.setTextColor(grayMid)
            binding.tvActiveTargetName.setTextColor(black)
            binding.tvTargetChevron.setTextColor(grayMid)
            binding.tvHeaderStatus.text = "○ 未开启"
            binding.tvHeaderStatus.setTextColor(grayMid)
        }

        binding.tvActiveTargetName.text = when (store.activeTarget) {
            TargetType.BUILTIN_MEMO -> "内置抄录本"
            TargetType.LOCAL_FILE -> store.localFileName.ifBlank { "本地文档（未绑定）" }
            TargetType.NOTION -> "Notion 页面"
            TargetType.MCP -> "MCP · ${store.mcpToolName}"
            TargetType.APP_FORWARD -> store.forwardAppLabel.ifBlank { "本机备忘录 / 其他 App" }
        }

        refreshClips()
    }

    private fun refreshClips() {
        val clips = store.getClips()
        binding.tvMemoHeader.text = if (clips.isEmpty()) "抄录本" else "抄录本（${clips.size}）"
        if (clips.isEmpty()) {
            binding.tvEmptyClips.visibility = View.VISIBLE
            binding.rvClips.visibility = View.GONE
        } else {
            binding.tvEmptyClips.visibility = View.GONE
            binding.rvClips.visibility = View.VISIBLE
            clipAdapter.submit(clips)
        }
    }

    private class ClipAdapter(
        private val onClick: (ClipItem) -> Unit,
        private val onLongClick: (ClipItem) -> Unit
    ) : RecyclerView.Adapter<ClipAdapter.Holder>() {

        private val items = mutableListOf<ClipItem>()
        private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        fun submit(newItems: List<ClipItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_clip, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.tvText.text = item.text
            holder.tvTime.text = timeFormat.format(Date(item.timestamp))
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val tvText: TextView = view.findViewById(R.id.tvClipText)
            val tvTime: TextView = view.findViewById(R.id.tvClipTime)
        }
    }
}
