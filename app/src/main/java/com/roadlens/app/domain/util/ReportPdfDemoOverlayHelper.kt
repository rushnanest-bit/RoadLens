package com.roadlens.app.domain.util

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Shared Demo Mode labels, Overview disclosure rows, and post-content translucent watermark
 * rendering for [ReportPdfCanvasHelper] and [ReportPdfSummaryRenderer].
 * Strictly under 100 lines per project engineering rules.
 */
internal object ReportPdfDemoOverlayHelper {

    private val watermarkTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(26, 180, 83, 9)
        textSize = 42f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    private val watermarkSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(30, 180, 83, 9)
        textSize = 14f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }

    fun brandTagText(isDemo: Boolean): String =
        if (isDemo) "ROADLENS • DEMO MODE" else "ROADLENS"

    fun bannerTitle(data: PdfReportDocumentData): String =
        if (data.isDemo) {
            data.title.ifBlank {
                if (data.isSingleSession) "RoadLens Demo Session Inspection Report" else "RoadLens Demo Fleet Inspection Report"
            }
        } else {
            if (data.isSingleSession) "Session Inspection Report" else "Fleet Inspection Report"
        }

    fun continuationHeader(data: PdfReportDocumentData): String {
        val title = bannerTitle(data)
        return if (data.isDemo) "ROADLENS • DEMO MODE  |  $title" else "ROADLENS  |  $title"
    }

    fun scopeLineText(data: PdfReportDocumentData): String {
        val base = if (data.isSingleSession) "Scope: Single Inspection Session" else "Scope: Consolidated Fleet Summary"
        return if (data.isDemo) "$base  |  Data Mode: DEMO" else base
    }

    fun footerText(isDemo: Boolean): String =
        if (isDemo) {
            "ROADLENS [DEMO]  •  Demonstration Data Only (Not Official Inspection Records)"
        } else {
            "ROADLENS  •  Automated Road Distress Inspection Report"
        }

    fun buildDemoOverviewRows(data: PdfReportDocumentData): List<Pair<Pair<String, String>, Pair<String, String>>> {
        if (!data.isDemo) return emptyList()
        val disclosure = data.demoDisclosure.ifBlank { DemoExportLabeling.DEMO_DISCLOSURE }
        return listOf(
            ("Data Mode" to "DEMO - Demonstration Data") to ("Evidentiary Use" to "Not Official / Training Only"),
            ("Disclosure" to disclosure) to ("" to "")
        )
    }

    fun drawWatermark(canvas: Canvas, pageWidth: Int, pageHeight: Int) {
        canvas.save()
        try {
            canvas.translate(pageWidth / 2f, pageHeight / 2f)
            canvas.rotate(-32f)
            canvas.drawText("DEMONSTRATION DATA", 0f, -4f, watermarkTitlePaint)
            canvas.drawText("NOT OFFICIAL INSPECTION RECORDS", 0f, 18f, watermarkSubPaint)
        } finally {
            canvas.restore()
        }
    }
}
