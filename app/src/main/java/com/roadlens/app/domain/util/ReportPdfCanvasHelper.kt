package com.roadlens.app.domain.util

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument

/**
 * Shared A4 dimensions, restrained RoadLens palette, Roboto typography scale,
 * text wrapping, badge drawing, and page lifecycle helpers for [ReportPdfExporter].
 * Strictly under 200 lines per project engineering rules.
 */
internal class ReportPdfCanvasHelper(
    private val document: PdfDocument?,
    private val data: PdfReportDocumentData,
    private val totalPages: Int
) {
    companion object {
        const val PAGE_WIDTH = 595
        const val PAGE_HEIGHT = 842
        const val MARGIN_X = 38f
        const val CONTENT_WIDTH = PAGE_WIDTH - (MARGIN_X * 2)
        const val BOTTOM_LIMIT = PAGE_HEIGHT - 46f
    }

    val brandNavy = Color.rgb(11, 31, 58)
    val brandTeal = Color.rgb(14, 165, 164)
    val textDark = Color.rgb(15, 23, 42)
    val textMuted = Color.rgb(71, 85, 105)
    val surfaceSoft = Color.rgb(248, 250, 252)
    val zebraBg = Color.rgb(248, 250, 252)
    val headerRowBg = Color.rgb(238, 242, 247)
    val borderLight = Color.rgb(203, 213, 225)

    val brandTagPaint = roboto(Color.rgb(94, 234, 212), 11.5f, bold = true)
    val titlePaint = roboto(Color.WHITE, 22f, bold = true)
    val contTitlePaint = roboto(Color.WHITE, 13.5f, bold = true)
    val subtitlePaint = roboto(Color.rgb(226, 232, 240), 9.5f)
    val sectionPaint = roboto(brandNavy, 13.5f, bold = true)
    val thPaint = roboto(brandNavy, 10f, bold = true)
    val boldBodyPaint = roboto(textDark, 10f, bold = true)
    val bodyPaint = roboto(textDark, 10f)
    val metaPaint = roboto(textMuted, 9f)
    val metaLabelPaint = roboto(textDark, 9f, bold = true)
    val footerPaint = roboto(textMuted, 8.5f)
    val kpiNumPaint = roboto(brandNavy, 22f, bold = true)
    val kpiLabelPaint = roboto(textMuted, 8.5f, bold = true)
    val pillPaint = roboto(Color.WHITE, 8f, bold = true)

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = borderLight
        strokeWidth = 0.8f
    }
    val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = borderLight
        strokeWidth = 0.7f
    }

    var pageNumber = 0
        private set
    private var currentPage: PdfDocument.Page? = null
    var canvas: Canvas? = null
        private set
    var y = 0f

    fun startNewPage(firstPage: Boolean) {
        finishCurrentPage()
        pageNumber += 1
        if (document != null) {
            val page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create())
            currentPage = page
            canvas = page.canvas
        }
        val bannerHeight = if (firstPage) 94f else 48f
        fillPaint.color = brandNavy
        canvas?.drawRect(0f, 0f, PAGE_WIDTH.toFloat(), bannerHeight, fillPaint)
        fillPaint.color = brandTeal
        canvas?.drawRect(0f, bannerHeight, PAGE_WIDTH.toFloat(), bannerHeight + 2.5f, fillPaint)

        val brandTag = ReportPdfDemoOverlayHelper.brandTagText(data.isDemo)
        val bannerTitle = ReportPdfDemoOverlayHelper.bannerTitle(data)
        if (firstPage) {
            canvas?.drawText(brandTag, MARGIN_X, 25f, brandTagPaint)
            drawRightAligned("Generated: ${data.generatedAtText}", PAGE_WIDTH - MARGIN_X, 25f, subtitlePaint)
            canvas?.drawText(truncate(bannerTitle, titlePaint, CONTENT_WIDTH), MARGIN_X, 51f, titlePaint)
            canvas?.drawText(truncate(data.subtitle, subtitlePaint, CONTENT_WIDTH), MARGIN_X, 68f, subtitlePaint)
            canvas?.drawText(ReportPdfDemoOverlayHelper.scopeLineText(data), MARGIN_X, 82f, subtitlePaint)
            y = 116f
        } else {
            val contHeader = ReportPdfDemoOverlayHelper.continuationHeader(data)
            canvas?.drawText(truncate(contHeader, contTitlePaint, CONTENT_WIDTH - 65f), MARGIN_X, 29f, contTitlePaint)
            drawRightAligned("Continued", PAGE_WIDTH - MARGIN_X, 29f, subtitlePaint)
            y = 68f
        }
    }

    fun finishCurrentPage() {
        val page = currentPage ?: return
        val c = page.canvas
        c.drawLine(MARGIN_X, PAGE_HEIGHT - 34f, PAGE_WIDTH - MARGIN_X, PAGE_HEIGHT - 34f, linePaint)
        c.drawText(ReportPdfDemoOverlayHelper.footerText(data.isDemo), MARGIN_X, PAGE_HEIGHT - 19f, footerPaint)
        drawRightAligned("Page $pageNumber of $totalPages", PAGE_WIDTH - MARGIN_X, PAGE_HEIGHT - 19f, footerPaint)
        if (data.isDemo) ReportPdfDemoOverlayHelper.drawWatermark(c, PAGE_WIDTH, PAGE_HEIGHT)
        document?.finishPage(page)
        currentPage = null
        canvas = null
    }

    fun ensureSpace(neededHeight: Float, onPageBreak: (() -> Unit)? = null): Boolean {
        if (y + neededHeight <= BOTTOM_LIMIT) return false
        startNewPage(firstPage = false)
        onPageBreak?.invoke()
        return true
    }

    fun drawSectionHeading(title: String, minBodyHeight: Float) {
        ensureSpace(22f + minBodyHeight)
        canvas?.drawText(title, MARGIN_X, y, sectionPaint)
        fillPaint.color = brandTeal
        canvas?.drawRect(MARGIN_X, y + 5f, MARGIN_X + 28f, y + 7.5f, fillPaint)
        y += 20f
    }

    fun drawRightAligned(text: String, rightX: Float, baselineY: Float, p: Paint) {
        canvas?.drawText(text, rightX - p.measureText(text), baselineY, p)
    }

    fun drawBadge(label: String, x: Float, baselineY: Float, bgColor: Int, fgColor: Int, maxWidth: Float = 68f) {
        val clipped = truncate(label, pillPaint, maxWidth - 10f)
        val w = (pillPaint.measureText(clipped) + 10f).coerceAtMost(maxWidth)
        fillPaint.color = bgColor
        canvas?.drawRoundRect(x, baselineY - 10f, x + w, baselineY + 3.5f, 3.5f, 3.5f, fillPaint)
        pillPaint.color = fgColor
        canvas?.drawText(clipped, x + 5f, baselineY - 0.5f, pillPaint)
    }

    fun wrapText(text: String, p: Paint, maxWidth: Float, maxLines: Int = 6): List<String> {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return emptyList()
        if (p.measureText(clean) <= maxWidth) return listOf(clean)
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        var overflowed = false
        for (word in clean.split(' ')) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (p.measureText(candidate) <= maxWidth) {
                current = StringBuilder(candidate)
            } else {
                if (current.isNotEmpty()) {
                    lines += current.toString()
                    if (lines.size >= maxLines) { overflowed = true; break }
                }
                current = StringBuilder(truncate(word, p, maxWidth))
            }
        }
        if (!overflowed && current.isNotEmpty()) {
            if (lines.size < maxLines) lines += current.toString() else overflowed = true
        }
        if (overflowed && lines.size == maxLines) {
            lines[maxLines - 1] = truncate(lines[maxLines - 1] + "...", p, maxWidth)
        }
        return lines
    }

    fun truncate(text: String, p: Paint, maxWidth: Float): String {
        if (p.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && p.measureText(text.substring(0, end) + "...") > maxWidth) end--
        return text.substring(0, end) + "..."
    }

    fun severityColors(severity: String): Pair<Int, Int> = when (severity.uppercase()) {
        "CRITICAL" -> Color.rgb(254, 226, 226) to Color.rgb(185, 28, 28)
        "HIGH" -> Color.rgb(255, 237, 213) to Color.rgb(194, 65, 12)
        "MEDIUM" -> Color.rgb(254, 243, 199) to Color.rgb(180, 83, 9)
        "LOW" -> Color.rgb(219, 234, 254) to Color.rgb(29, 78, 216)
        else -> Color.rgb(241, 245, 249) to textMuted
    }

    fun statusColors(status: String): Pair<Int, Int> = when (status.uppercase()) {
        "CONFIRMED", "COMPLETED" -> Color.rgb(204, 251, 241) to Color.rgb(15, 118, 110)
        "PENDING", "ACTIVE", "PAUSED" -> Color.rgb(254, 243, 199) to Color.rgb(180, 83, 9)
        "DISMISSED" -> Color.rgb(226, 232, 240) to Color.rgb(51, 65, 85)
        else -> Color.rgb(241, 245, 249) to textMuted
    }

    private fun roboto(colorInt: Int, sizeSp: Float, bold: Boolean = false): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorInt
        textSize = sizeSp
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }
}
