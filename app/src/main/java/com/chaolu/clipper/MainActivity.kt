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
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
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
import com.chaolu.clipper.data.DotSide
import com.chaolu.clipper.data.DotSize
import com.chaolu.clipper.data.DotStyle
import com.chaolu.clipper.data.NotePage
import com.chaolu.clipper.data.PrefsStore
import com.chaolu.clipper.databinding.ActivityMainBinding
import com.chaolu.clipper.databinding.SheetSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 摘抄主界面（v3.4 纯净内置多页书摘版）。
 * 完全离线、零外部跳转，专注极简书摘管理与微点排版设置。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: PrefsStore
    private lateinit var clipAdapter: ClipAdapter
    private var suppressSwitchCallback = false

    private val clipsUpdatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SelectionAccessibilityService.ACTION_CLIPS_UPDATED) {
                refreshMainUi()
            }
        }
    }

    private val exportPageLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri != null) exportActivePageToUri(uri)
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
        if (isAccessibilityEnabled()) {
            notifyDotRefresh()
        }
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
        binding.rowActivePage.setOnClickListener { showCreatePageDialog() }

        binding.btnTryCapture.setOnClickListener {
            if (!isAccessibilityEnabled()) {
                showAccessibilityGuideDialog()
                return@setOnClickListener
            }
            if (!store.edgeDotEnabled) {
                store.edgeDotEnabled = true
                notifyDotRefresh()
                refreshMainUi()
            }
            sendBroadcast(
                Intent(SelectionAccessibilityService.ACTION_TRIGGER_CAPTURE).setPackage(packageName)
            )
        }

        binding.switchEdgeDot.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            if (isChecked) {
                if (!isAccessibilityEnabled()) {
                    suppressSwitchCallback = true
                    binding.switchEdgeDot.isChecked = false
                    suppressSwitchCallback = false
                    showAccessibilityGuideDialog()
                } else {
                    store.edgeDotEnabled = true
                    notifyDotRefresh()
                    refreshMainUi()
                    Toast.makeText(this, "侧边微点已显示", Toast.LENGTH_SHORT).show()
                }
            } else {
                store.edgeDotEnabled = false
                notifyDotRefresh()
                refreshMainUi()
                Toast.makeText(this, "已隐藏侧边微点", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun notifyDotRefresh() {
        sendBroadcast(
            Intent(SelectionAccessibilityService.ACTION_REFRESH_DOT).setPackage(packageName)
        )
    }

    private fun showAccessibilityGuideDialog() {
        AlertDialog.Builder(this)
            .setTitle("开启侧边微点框选")
            .setMessage("请在接下来的系统页面中，找到「已下载的应用 → 摘抄 · 侧边微点框选」并打开。\n\n开启后屏幕边缘会出现一颗极简微点。在任意 App 中点击微点框选文字，纯离线识别后直接保存至内置摘抄本。")
            .setPositiveButton("去开启") { _, _ ->
                store.edgeDotEnabled = true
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

    // -------------------------------------------------------------------------
    // 多页面页签栏与页面管理
    // -------------------------------------------------------------------------
    private fun renderPageTabs() {
        val container = binding.pagesTabContainer
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val pages = store.getPages()
        val activeId = store.activePageId

        pages.forEach { page ->
            val selected = page.id == activeId
            val tab = TextView(this).apply {
                text = page.title
                textSize = 13f
                gravity = Gravity.CENTER
                val padH = (14 * density).toInt()
                val padV = (7 * density).toInt()
                setPadding(padH, padV, padH, padV)
                setBackgroundResource(
                    if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (selected) R.color.mono_white else R.color.mono_black
                    )
                )
                paint.isFakeBoldText = selected
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                setOnClickListener {
                    store.activePageId = page.id
                    refreshMainUi()
                }
                setOnLongClickListener {
                    showPageOptionsDialog(page)
                    true
                }
            }
            container.addView(tab)
        }

        val btnAdd = TextView(this).apply {
            text = "+ 新建页"
            textSize = 12f
            gravity = Gravity.CENTER
            val padH = (12 * density).toInt()
            val padV = (7 * density).toInt()
            setPadding(padH, padV, padH, padV)
            setBackgroundResource(R.drawable.bg_btn_outline)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.mono_black))
            setOnClickListener { showCreatePageDialog() }
        }
        container.addView(btnAdd)
    }

    private fun showCreatePageDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply {
            hint = "如：纳瓦尔宝典、灵感摘录"
            isSingleLine = true
        }
        container.addView(etName)

        AlertDialog.Builder(this)
            .setTitle("新建摘抄页")
            .setView(container)
            .setPositiveButton("创建并切换") { _, _ ->
                val title = etName.text.toString().trim()
                if (title.isEmpty()) {
                    Toast.makeText(this, "页面名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val page = store.createPage(title)
                refreshMainUi()
                Toast.makeText(this, "已切换至「${page.title}」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPageOptionsDialog(page: NotePage) {
        val options = arrayOf("重命名此页", "删除此页")
        AlertDialog.Builder(this)
            .setTitle(page.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRenamePageDialog(page)
                    1 -> {
                        val isLast = store.getPages().size <= 1
                        AlertDialog.Builder(this)
                            .setTitle(if (isLast) "清空「${page.title}」？" else "删除「${page.title}」？")
                            .setMessage(if (isLast) "仅剩一页，将清空本页所有段落" else "删除后本页内所有段落将一并移除")
                            .setPositiveButton(if (isLast) "清空" else "删除") { _, _ ->
                                store.deletePage(page.id)
                                refreshMainUi()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showRenamePageDialog(page: NotePage) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etName = EditText(this).apply {
            setText(page.title)
            setSelection(text.length)
            isSingleLine = true
        }
        container.addView(etName)

        AlertDialog.Builder(this)
            .setTitle("重命名页面")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                store.renamePage(page.id, etName.text.toString())
                refreshMainUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportActivePageToUri(uri: Uri) {
        val page = store.getActivePage()
        val body = store.exportPageText(page.id)
        val markdown = "# ${page.title}\n\n$body\n"
        try {
            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(markdown.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            Toast.makeText(this, "已导出「${page.title}.md」", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // -------------------------------------------------------------------------
    // 微点与排版设置抽屉（极简纯净）
    // -------------------------------------------------------------------------
    private fun showSettingsBottomSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = SheetSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)

        sheet.chipDotSideRight.setOnClickListener {
            store.dotSide = DotSide.RIGHT
            notifyDotRefresh()
            refreshSettingsSheet(sheet)
        }
        sheet.chipDotSideLeft.setOnClickListener {
            store.dotSide = DotSide.LEFT
            notifyDotRefresh()
            refreshSettingsSheet(sheet)
        }

        val dotSizeMap = listOf(
            sheet.chipDotSizeTiny to DotSize.TINY,
            sheet.chipDotSizeStandard to DotSize.STANDARD,
            sheet.chipDotSizeComfort to DotSize.COMFORT
        )
        dotSizeMap.forEach { (view, size) ->
            view.setOnClickListener {
                store.dotSize = size
                notifyDotRefresh()
                refreshSettingsSheet(sheet)
            }
        }

        val dotStyleMap = listOf(
            sheet.chipDotStyleAuto to DotStyle.AUTO,
            sheet.chipDotStyleDark to DotStyle.DARK,
            sheet.chipDotStyleLight to DotStyle.LIGHT
        )
        dotStyleMap.forEach { (view, style) ->
            view.setOnClickListener {
                store.dotStyle = style
                notifyDotRefresh()
                refreshSettingsSheet(sheet)
            }
        }

        sheet.seekDotAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (progress + 15).coerceIn(15, 85)
                sheet.tvDotAlphaValue.text = "$pct%"
                if (fromUser) {
                    store.dotIdleAlphaPercent = pct
                    notifyDotRefresh()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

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

        sheet.switchOcrConfirm.isChecked = store.ocrConfirmBeforeSync
        sheet.switchOcrConfirm.setOnCheckedChangeListener { _, isChecked ->
            store.ocrConfirmBeforeSync = isChecked
        }

        sheet.switchSmartMerge.isChecked = store.smartMergeOcrLines
        sheet.switchSmartMerge.setOnCheckedChangeListener { _, isChecked ->
            store.smartMergeOcrLines = isChecked
        }

        sheet.switchProcessText.isChecked = store.processTextEnabled
        sheet.switchProcessText.setOnCheckedChangeListener { _, isChecked ->
            store.processTextEnabled = isChecked
            setProcessTextComponentEnabled(isChecked)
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

        styleChip(sheet.chipDotSideRight, store.dotSide == DotSide.RIGHT)
        styleChip(sheet.chipDotSideLeft, store.dotSide == DotSide.LEFT)

        val size = store.dotSize
        styleChip(sheet.chipDotSizeTiny, size == DotSize.TINY)
        styleChip(sheet.chipDotSizeStandard, size == DotSize.STANDARD)
        styleChip(sheet.chipDotSizeComfort, size == DotSize.COMFORT)

        val dStyle = store.dotStyle
        styleChip(sheet.chipDotStyleAuto, dStyle == DotStyle.AUTO)
        styleChip(sheet.chipDotStyleDark, dStyle == DotStyle.DARK)
        styleChip(sheet.chipDotStyleLight, dStyle == DotStyle.LIGHT)

        val alphaPct = store.dotIdleAlphaPercent
        sheet.seekDotAlpha.progress = (alphaPct - 15).coerceIn(0, 70)
        sheet.tvDotAlphaValue.text = "$alphaPct%"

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

    // -------------------------------------------------------------------------
    // 抄录段落列表（正序自然流式排版）
    // -------------------------------------------------------------------------
    private fun setupClipList() {
        clipAdapter = ClipAdapter(
            onClick = { item -> showEditClipDialog(item) },
            onLongClick = { item -> showClipOptionsDialog(item) }
        )
        binding.rvClips.layoutManager = LinearLayoutManager(this)
        binding.rvClips.adapter = clipAdapter

        binding.btnCopyAll.setOnClickListener {
            val page = store.getActivePage()
            val all = store.exportPageText(page.id)
            if (all.isBlank()) {
                Toast.makeText(this, "本页暂无内容", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(page.title, all))
                Toast.makeText(this, "已复制「${page.title}」整页内容", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnExportPage.setOnClickListener {
            val page = store.getActivePage()
            if (store.getClipsForPage(page.id).isEmpty()) {
                Toast.makeText(this, "本页暂无内容可导出", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            exportPageLauncher.launch("${page.title}.md")
        }

        binding.btnClearAll.setOnClickListener {
            val page = store.getActivePage()
            if (store.getClipsForPage(page.id).isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("清空「${page.title}」？")
                .setMessage("清空后无法恢复")
                .setPositiveButton("清空") { _, _ ->
                    store.clearPageClips(page.id)
                    refreshMainUi()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun showEditClipDialog(item: ClipItem) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val et = EditText(this).apply {
            setText(item.text)
            textSize = 15f
            setLineSpacing(0f, 1.5f)
            minLines = 3
            maxLines = 10
            setSelection(text.length)
        }
        container.addView(et)

        AlertDialog.Builder(this)
            .setTitle("编辑段落")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val updated = et.text.toString().trim()
                if (updated.isNotEmpty()) {
                    store.updateClipText(item.id, updated)
                    refreshMainUi()
                }
            }
            .setNeutralButton("复制") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("摘抄", item.text))
                Toast.makeText(this, "已复制该段", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showClipOptionsDialog(item: ClipItem) {
        AlertDialog.Builder(this)
            .setTitle("操作该段落")
            .setItems(arrayOf("复制", "编辑", "移至其他页", "分享", "删除")) { _, which ->
                when (which) {
                    0 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("摘抄", item.text))
                        Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                    }
                    1 -> showEditClipDialog(item)
                    2 -> showMoveClipDialog(item)
                    3 -> {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, item.text)
                        }
                        startActivity(Intent.createChooser(send, "分享到"))
                    }
                    4 -> {
                        store.deleteClip(item.id)
                        refreshMainUi()
                    }
                }
            }
            .show()
    }

    private fun showMoveClipDialog(item: ClipItem) {
        val pages = store.getPages().filterNot { it.id == item.pageId }
        if (pages.isEmpty()) {
            Toast.makeText(this, "请先点击「+ 新建页」创建其他页面", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("移至指定页")
            .setItems(pages.map { it.title }.toTypedArray()) { _, which ->
                val target = pages[which]
                store.moveClipToPage(item.id, target.id)
                refreshMainUi()
                Toast.makeText(this, "已移至「${target.title}」", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun refreshMainUi() {
        val accEnabled = isAccessibilityEnabled()
        val isActive = accEnabled && store.edgeDotEnabled

        suppressSwitchCallback = true
        binding.switchEdgeDot.isChecked = isActive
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
            binding.tvHeroSubtitle.text = "纯离线 OCR · 轻点${store.dotSide.label}微点框选"
            binding.heroDivider.setBackgroundColor(darkDivider)
            binding.tvPageLabel.setTextColor(grayLight)
            binding.tvActivePageName.setTextColor(white)
            binding.tvPageHint.setTextColor(grayLight)
            binding.btnTryCapture.setBackgroundResource(R.drawable.bg_chip_unselected)
            binding.btnTryCapture.setTextColor(black)
            binding.tvHeaderStatus.text = "● 侧边微点运行中"
            binding.tvHeaderStatus.setTextColor(black)
        } else {
            binding.heroCard.setBackgroundResource(R.drawable.bg_hero_inactive)
            binding.tvHeroTitle.setTextColor(black)
            binding.tvHeroSubtitle.setTextColor(grayMid)
            binding.tvHeroSubtitle.text = if (!accEnabled) {
                "点击开关授予无障碍权限，启用边缘微点框选"
            } else {
                "微点已隐藏，打开开关或点击下拉磁贴恢复"
            }
            binding.heroDivider.setBackgroundColor(border)
            binding.tvPageLabel.setTextColor(grayMid)
            binding.tvActivePageName.setTextColor(black)
            binding.tvPageHint.setTextColor(grayMid)
            binding.btnTryCapture.setBackgroundResource(R.drawable.bg_btn_outline)
            binding.btnTryCapture.setTextColor(black)
            binding.tvHeaderStatus.text = "○ 未开启"
            binding.tvHeaderStatus.setTextColor(grayMid)
        }

        val activePage = store.getActivePage()
        binding.tvActivePageName.text = activePage.title

        renderPageTabs()
        refreshClips(activePage)
    }

    private fun refreshClips(activePage: NotePage) {
        val clips = store.getClipsForPage(activePage.id)
        binding.tvMemoHeader.text = if (clips.isEmpty()) {
            activePage.title
        } else {
            "${activePage.title}（${clips.size} 段）"
        }
        if (clips.isEmpty()) {
            binding.emptyPageCard.visibility = View.VISIBLE
            binding.rvClips.visibility = View.GONE
        } else {
            binding.emptyPageCard.visibility = View.GONE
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
