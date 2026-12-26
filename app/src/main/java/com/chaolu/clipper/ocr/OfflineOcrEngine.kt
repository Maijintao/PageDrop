package com.chaolu.clipper.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 端侧纯离线中文 OCR 引擎。
 * 特性：
 * - 按需懒加载 + 空闲 45 秒自动释放模型内存，平时零模型常驻开销；
 * - 端侧轻量图像预处理（放大、灰底/暗底对比度增强、四周补白）提升识别准确度；
 * - 跨 TextBlock 统一按视觉行合并，彻底解决中文首行缩进被硬断行的问题，输出自然流式排版。
 */
class OfflineOcrEngine {

    private data class VisualLine(
        val rect: Rect,
        val text: String
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var recognizer: TextRecognizer? = null

    private val idleReleaseRunnable = Runnable {
        release()
    }

    /**
     * 对裁剪后的局部 Bitmap 执行预处理与离线文字识别。
     */
    suspend fun recognize(bitmap: Bitmap, smartMergeLines: Boolean): Result<String> {
        if (bitmap.isRecycled || bitmap.width <= 4 || bitmap.height <= 4) {
            return Result.failure(IllegalArgumentException("选区图像无效"))
        }

        val prepared = preprocessForOcr(bitmap)
        val shouldRecyclePrepared = prepared !== bitmap
        val client = getOrCreateRecognizer()
        val image = InputImage.fromBitmap(prepared, 0)

        return try {
            suspendCancellableCoroutine { continuation ->
                client.process(image)
                    .addOnSuccessListener { visionText ->
                        scheduleIdleRelease()
                        val formatted = formatVisionText(visionText, smartMergeLines)
                        if (continuation.isActive) {
                            continuation.resume(Result.success(formatted))
                        }
                    }
                    .addOnFailureListener { error ->
                        scheduleIdleRelease()
                        if (continuation.isActive) {
                            continuation.resume(Result.failure(error))
                        }
                    }
            }
        } finally {
            if (shouldRecyclePrepared && !prepared.isRecycled) {
                prepared.recycle()
            }
        }
    }

    /**
     * 立即释放 OCR 识别器及其占用的端侧模型内存。
     */
    fun release() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        synchronized(lock) {
            try {
                recognizer?.close()
            } catch (_: Exception) {
            }
            recognizer = null
        }
    }

    private fun getOrCreateRecognizer(): TextRecognizer {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        return synchronized(lock) {
            recognizer ?: TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            ).also { recognizer = it }
        }
    }

    private fun scheduleIdleRelease() {
        mainHandler.removeCallbacks(idleReleaseRunnable)
        mainHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS)
    }

    /**
     * 端侧轻量图像预处理：
     * 1. 小选区双线性放大（上限长边 2200px）；
     * 2. 自动检测灰底/暗底并增强对比度为白底黑字；
     * 3. 四周补白边距，避免边缘字符笔画残缺导致误识别。
     */
    private fun preprocessForOcr(src: Bitmap): Bitmap {
        return try {
            val minDim = min(src.width, src.height)
            val maxDim = max(src.width, src.height)
            val rawScale = if (minDim < 260 || src.height < 320) 2.0f else 1.0f
            val clampedScale = if (maxDim * rawScale > 2200f) {
                2200f / maxDim.toFloat()
            } else {
                rawScale
            }

            val targetW = (src.width * clampedScale).roundToInt().coerceAtLeast(1)
            val targetH = (src.height * clampedScale).roundToInt().coerceAtLeast(1)
            val pad = OCR_WHITE_PADDING_PX
            val outW = targetW + pad * 2
            val outH = targetH + pad * 2

            val avgLuma = sampleAverageLuma(src)
            val isDarkBg = avgLuma < 105f
            val colorMatrix = if (isDarkBg) {
                // 暗底白字：反相并适度增强对比度
                val s = -1.35f
                val t = 280f
                ColorMatrix(
                    floatArrayOf(
                        s, 0f, 0f, 0f, t,
                        0f, s, 0f, 0f, t,
                        0f, 0f, s, 0f, t,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            } else {
                // 灰底护眼/亮底黑字：温和拉高对比度，把浅灰背景提亮为纯白、文字压深黑
                val s = 1.45f
                val t = -35f
                ColorMatrix(
                    floatArrayOf(
                        s, 0f, 0f, 0f, t,
                        0f, s, 0f, 0f, t,
                        0f, 0f, s, 0f, t,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            }

            val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            canvas.drawColor(Color.WHITE)

            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(colorMatrix)
            }
            val destRect = Rect(pad, pad, pad + targetW, pad + targetH)
            canvas.drawBitmap(src, null, destRect, paint)
            output
        } catch (_: Exception) {
            src
        }
    }

    /**
     * 在原图上均匀采样 5×5 个像素点，快速估算平均背景亮度。
     */
    private fun sampleAverageLuma(bitmap: Bitmap): Float {
        var total = 0f
        var count = 0
        val w = bitmap.width
        val h = bitmap.height
        for (ix in 1..5) {
            for (iy in 1..5) {
                val x = (w * ix / 6).coerceIn(0, w - 1)
                val y = (h * iy / 6).coerceIn(0, h - 1)
                val px = bitmap.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                total += 0.299f * r + 0.587f * g + 0.114f * b
                count++
            }
        }
        return if (count > 0) total / count else 255f
    }

    /**
     * 跨 TextBlock 展平所有视觉行并执行自然段落合并。
     * 核心原则：默认无缝合并为自然段落，仅在明确换段信号时插入换行符 \n。
     */
    private fun formatVisionText(visionText: Text, smartMergeLines: Boolean): String {
        val rawLines = visionText.textBlocks
            .flatMap { it.lines }
            .mapNotNull { line ->
                val txt = line.text.trim()
                val box = line.boundingBox
                if (txt.isEmpty() || box == null) null else VisualLine(Rect(box), txt)
            }
        if (rawLines.isEmpty()) {
            return cleanNaturalTypography(visionText.text)
        }

        // 第一步：将垂直高度重叠的碎片合并为同一视觉行（从左至右拼接）
        val mergedVisualLines = mergeSameRowFragments(rawLines)
        if (!smartMergeLines) {
            return cleanNaturalTypography(mergedVisualLines.joinToString("\n") { it.text })
        }
        if (mergedVisualLines.size == 1) {
            return cleanNaturalTypography(mergedVisualLines.first().text)
        }

        // 第二步：统计全局几何参考值，用于精准识别换段与首行缩进
        val sortedHeights = mergedVisualLines.map { it.rect.height().coerceAtLeast(1) }.sorted()
        val medianH = sortedHeights[sortedHeights.size / 2].toFloat()
        val minLeft = mergedVisualLines.minOf { it.rect.left }
        val maxRight = mergedVisualLines.maxOf { it.rect.right }
        val totalWidth = (maxRight - minLeft).toFloat()

        val result = StringBuilder()
        for (i in mergedVisualLines.indices) {
            val cur = mergedVisualLines[i]
            if (i == 0) {
                result.append(cur.text)
                continue
            }

            val prev = mergedVisualLines[i - 1]
            val gap = (cur.rect.top - prev.rect.bottom).toFloat()
            val curIndent = (cur.rect.left - minLeft).toFloat()
            val prevRightSpace = (maxRight - prev.rect.right).toFloat()
            val prevEndsSentence = prev.text.last() in SENTENCE_END_PUNCTUATION

            val isLargeGap = gap > medianH * 1.05f
            val isListOrHeadingStart = LIST_OR_HEADING_REGEX.containsMatchIn(cur.text)
            val isParagraphBreakAfterSentence = prevEndsSentence && (
                curIndent > medianH * 1.15f ||
                    (totalWidth > medianH * 8f && prevRightSpace > medianH * 2.5f)
                )

            if (isLargeGap || isListOrHeadingStart || isParagraphBreakAfterSentence) {
                result.append('\n').append(cur.text)
            } else {
                appendJoinedWithoutBreak(result, prev.text, cur.text)
            }
        }

        return cleanNaturalTypography(result.toString())
    }

    /**
     * 合并处于同一水平高度的文字碎片（防止 ML Kit 将单行中文首行缩进或标点拆开）。
     */
    private fun mergeSameRowFragments(lines: List<VisualLine>): List<VisualLine> {
        val sorted = lines.sortedWith(compareBy<VisualLine> { it.rect.top }.thenBy { it.rect.left })
        val groups = mutableListOf<MutableList<VisualLine>>()

        for (line in sorted) {
            val matchedGroup = groups.lastOrNull { group ->
                val ref = group.first().rect
                val overlap = min(ref.bottom, line.rect.bottom) - max(ref.top, line.rect.top)
                val minH = min(ref.height(), line.rect.height()).coerceAtLeast(1)
                overlap >= minH * 0.5f
            }
            if (matchedGroup != null) {
                matchedGroup.add(line)
            } else {
                groups.add(mutableListOf(line))
            }
        }

        return groups.map { group ->
            val ordered = group.sortedBy { it.rect.left }
            val unionRect = Rect(ordered.first().rect)
            val sb = StringBuilder(ordered.first().text)
            for (i in 1 until ordered.size) {
                val prevTxt = ordered[i - 1].text
                val cur = ordered[i]
                unionRect.union(cur.rect)
                appendJoinedWithoutBreak(sb, prevTxt, cur.text)
            }
            VisualLine(unionRect, sb.toString())
        }.sortedBy { it.rect.top }
    }

    private fun appendJoinedWithoutBreak(target: StringBuilder, prev: String, cur: String) {
        if (prev.isEmpty()) {
            target.append(cur)
            return
        }
        val prevLast = prev.last()
        val curFirst = cur.first()
        when {
            // 中文字符或中文标点相邻直接无缝拼接
            isCjkOrCjkPunct(prevLast) || isCjkOrCjkPunct(curFirst) -> {
                target.append(cur)
            }
            // 英文单词断行处理连字符
            prevLast == '-' && prev.length >= 2 && prev[prev.length - 2].isLetter() -> {
                target.deleteCharAt(target.length - 1)
                target.append(cur)
            }
            // 拉丁字符或数字换行补单个空格
            else -> {
                target.append(' ').append(cur)
            }
        }
    }

    /**
     * 清理 OCR 常见的多余空格与标点间距问题，保持自然的中文流式阅读排版。
     */
    private fun cleanNaturalTypography(input: String): String {
        return input
            .lines()
            .joinToString("\n") { line ->
                line
                    // 收敛连续半角/全角空格
                    .replace(Regex("[ \\t\\u3000]{2,}"), " ")
                    // 去掉中文字符与中文标点之间的误识别空格
                    .replace(
                        Regex("(?<=[\\u4E00-\\u9FFF\\u3000-\\u303F\\uFF00-\\uFFEF]) +(?=[\\u4E00-\\u9FFF\\u3000-\\u303F\\uFF00-\\uFFEF])"),
                        ""
                    )
                    // 规范中文语境下的半角逗号/分号/感叹号/问号
                    .replace(Regex("(?<=[\\u4E00-\\u9FFF]) *, *(?=[\\u4E00-\\u9FFF])"), "，")
                    .replace(Regex("(?<=[\\u4E00-\\u9FFF]) *; *(?=[\\u4E00-\\u9FFF])"), "；")
                    .replace(Regex("(?<=[\\u4E00-\\u9FFF]) *!"), "！")
                    .replace(Regex("(?<=[\\u4E00-\\u9FFF]) *\\?"), "？")
                    .trim()
            }
            .trim()
    }

    private fun isCjkOrCjkPunct(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0x3000..0x303F) ||
            (code in 0xFF00..0xFFEF)
    }

    companion object {
        // 识别完成后空闲 45 秒自动释放模型内存
        private const val IDLE_RELEASE_MS = 45_000L
        private const val OCR_WHITE_PADDING_PX = 24
        private val SENTENCE_END_PUNCTUATION = setOf('。', '！', '？', '!', '?', '”', '’', '』', '】', '…')
        private val LIST_OR_HEADING_REGEX = Regex("^([-•·*]|\\d+[.、)]|[（(]\\d+[）)]|第[一二三四五六七八九十百千\\d]+[章节回])")
    }
}
