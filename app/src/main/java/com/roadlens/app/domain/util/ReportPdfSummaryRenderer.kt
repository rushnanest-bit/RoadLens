package com.roadlens.app.domain.util

import android.graphics.Color
import com.roadlens.app.domain.util.ReportPdfCanvasHelper.Companion.CONTENT_WIDTH
import com.roadlens.app.domain.util.ReportPdfCanvasHelper.Companion.MARGIN_X
import com.roadlens.app.domain.util.ReportPdfCanvasHelper.Companion.PAGE_WIDTH

/**
 * Renders Sections 1–3 of the RoadLens PDF report:
 * Report Overview, Detection Summary (KPIs + severity distribution), and Inspection Sessions table.
 * Strictly under 200 lines per project engineering rules.
 */
internal class ReportPdfSummaryRenderer(private val h: ReportPdfCanvasHelper) {

    fun render(data: PdfReportDocumentData) {
        renderOverviewSection(data)
        renderDetectionSummarySection(data.summary)
        renderSessionsSection(data.sessions)
    }

    private fun renderOverviewSection(data: PdfReportDocumentData) {
        val singleSession = if (data.isSingleSession) data.sessions.firstOrNull() else null
        val rows = buildList {
            addAll(ReportPdfDemoOverlayHelper.buildDemoOverviewRows(data))
            add(("Report Type" to if (data.isSingleSession) "Single-Session Inspection" else "Fleet-Wide Inspection") to ("Generated" to data.generatedAtText))
            if (singleSession != null) {
                add(("Session ID" to singleSession.sessionId) to ("Vehicle / Route" to "${singleSession.vehicleLabel} (${singleSession.routeLabel})"))
                add(("Route Path" to singleSession.routePath) to ("Status" to singleSession.status))
                add(("Started" to singleSession.startedAtText) to ("Ended" to singleSession.endedAtText))
                add(("Duration" to singleSession.durationText) to ("Distance" to singleSession.formattedDistance))
                add(("Frames" to "${singleSession.totalAnalyzedFrames}") to ("Valid GPS Fixes" to "${singleSession.validGpsFixCount}"))
                add(("Findings / km" to singleSession.findingsPerKmText) to ("Active / Dismissed" to "${singleSession.activeDefectCount} / ${singleSession.dismissedDefectCount}"))
                add(("Operator(s)" to singleSession.operatorLabel.ifBlank { "Not provided" }) to ("Audit Actions" to "${data.summary.totalAuditActions}"))
            } else {
                add(("Sessions Covered" to "${data.summary.totalSessions}") to ("Total Audit Actions" to "${data.summary.totalAuditActions}"))
                add(("Total Distance" to data.summary.formattedTotalDistance) to ("Total Duration" to data.summary.formattedTotalDuration))
                add(("Analyzed Frames" to "${data.summary.totalAnalyzedFrames}") to ("Valid GPS Fixes" to "${data.summary.totalValidGpsFixes}"))
                add(("Findings / km" to data.summary.overallFindingsPerKmText) to ("Operator(s)" to data.operatorSummary.ifBlank { "Not provided" }))
            }
            if (data.inspectionWindowText.isNotBlank()) add(("Window" to data.inspectionWindowText) to ("" to ""))
            if (data.telemetrySummary.isNotBlank()) add(("Telemetry" to data.telemetrySummary) to ("" to ""))
        }

        val wrappedRows = rows.map { (left, right) ->
            val leftMaxW = if (right.first.isBlank()) CONTENT_WIDTH - 122f else 160f
            val leftMaxLines = if (right.first.isBlank()) 3 else 2
            val leftLines = h.wrapText(left.second, h.metaPaint, leftMaxW, maxLines = leftMaxLines).ifEmpty { listOf("") }
            val rightLines = if (right.first.isNotBlank()) {
                h.wrapText(right.second, h.metaPaint, 134f, maxLines = 2).ifEmpty { listOf("") }
            } else {
                emptyList()
            }
            Triple(left.first to leftLines, right.first to rightLines, maxOf(leftLines.size, rightLines.size))
        }

        val lineH = 12f
        val rowGap = 6f
        val bodyH = wrappedRows.sumOf { (it.third * lineH + rowGap).toDouble() }.toFloat() - rowGap
        val cardHeight = 24f + bodyH
        h.drawSectionHeading("1. REPORT OVERVIEW", cardHeight)
        val c = h.canvas
        h.fillPaint.color = h.surfaceSoft
        c?.drawRoundRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + cardHeight, 6f, 6f, h.fillPaint)
        c?.drawRoundRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + cardHeight, 6f, 6f, h.strokePaint)

        var rowY = h.y + 19f
        val leftLabelX = MARGIN_X + 12f
        val leftValX = MARGIN_X + 102f
        val rightLabelX = MARGIN_X + 272f
        val rightValX = MARGIN_X + 372f
        for ((left, right, lineCount) in wrappedRows) {
            c?.drawText("${left.first}:", leftLabelX, rowY, h.metaLabelPaint)
            left.second.forEachIndexed { idx, line -> c?.drawText(line, leftValX, rowY + idx * lineH, h.metaPaint) }
            if (right.first.isNotBlank()) {
                c?.drawText("${right.first}:", rightLabelX, rowY, h.metaLabelPaint)
                right.second.forEachIndexed { idx, line -> c?.drawText(line, rightValX, rowY + idx * lineH, h.metaPaint) }
            }
            rowY += lineCount * lineH + rowGap
        }
        h.y += cardHeight + 16f
    }

    private fun renderDetectionSummarySection(s: PdfReportSummary) {
        h.drawSectionHeading("2. DETECTION SUMMARY", 150f)
        val c = h.canvas
        val gap = 10f
        val cardW = (CONTENT_WIDTH - gap * 3f) / 4f
        val cardH = 68f
        val cards = listOf(
            Triple("${s.totalDefects}", "TOTAL DETECTIONS", "${s.activeDefects} active" to h.brandNavy),
            Triple("${s.confirmedCount}", "CONFIRMED", "Verified defects" to Color.rgb(15, 118, 110)),
            Triple("${s.pendingCount}", "PENDING REVIEW", "Awaiting triage" to Color.rgb(180, 83, 9)),
            Triple("${s.dismissedCount}", "DISMISSED", "Excluded logs" to Color.rgb(51, 65, 85))
        )
        cards.forEachIndexed { index, (num, label, subPair) ->
            val x = MARGIN_X + index * (cardW + gap)
            h.fillPaint.color = Color.WHITE
            c?.drawRoundRect(x, h.y, x + cardW, h.y + cardH, 6f, 6f, h.fillPaint)
            c?.drawRoundRect(x, h.y, x + cardW, h.y + cardH, 6f, 6f, h.strokePaint)
            h.fillPaint.color = subPair.second
            c?.drawRect(x + 1f, h.y + 1f, x + cardW - 1f, h.y + 4.5f, h.fillPaint)
            h.kpiNumPaint.color = subPair.second
            c?.drawText(num, x + 12f, h.y + 30f, h.kpiNumPaint)
            c?.drawText(h.truncate(label, h.kpiLabelPaint, cardW - 24f), x + 12f, h.y + 45f, h.kpiLabelPaint)
            c?.drawText(h.truncate(subPair.first, h.metaPaint, cardW - 24f), x + 12f, h.y + 58f, h.metaPaint)
        }
        h.y += cardH + 10f

        val boxW = (CONTENT_WIDTH - gap) / 2f
        val boxH = 68f
        h.fillPaint.color = h.surfaceSoft
        c?.drawRoundRect(MARGIN_X, h.y, MARGIN_X + boxW, h.y + boxH, 6f, 6f, h.fillPaint)
        c?.drawRoundRect(MARGIN_X, h.y, MARGIN_X + boxW, h.y + boxH, 6f, 6f, h.strokePaint)
        c?.drawText("SEVERITY BREAKDOWN", MARGIN_X + 12f, h.y + 20f, h.thPaint)
        val severities = listOf("Crit: ${s.criticalCount}" to "CRITICAL", "High: ${s.highCount}" to "HIGH", "Med: ${s.mediumCount}" to "MEDIUM", "Low: ${s.lowCount}" to "LOW")
        var pillX = MARGIN_X + 12f
        for ((text, key) in severities) {
            val (bg, fg) = h.severityColors(key)
            h.drawBadge(text, pillX, h.y + 39f, bg, fg, maxWidth = 54f)
            pillX += 56f
        }
        c?.drawText("Unassigned severity: ${s.unassignedSeverityCount}", MARGIN_X + 12f, h.y + 56f, h.metaPaint)

        val rightBoxX = MARGIN_X + boxW + gap
        c?.drawRoundRect(rightBoxX, h.y, rightBoxX + boxW, h.y + boxH, 6f, 6f, h.fillPaint)
        c?.drawRoundRect(rightBoxX, h.y, rightBoxX + boxW, h.y + boxH, 6f, 6f, h.strokePaint)
        c?.drawText("ACTIVE DEFECT MIX & AUDIT", rightBoxX + 12f, h.y + 20f, h.thPaint)
        c?.drawText(
            h.truncate("Potholes: ${s.potholes}   |   Cracks: ${s.cracks}   |   Other: ${s.otherDefects}", h.bodyPaint, boxW - 24f),
            rightBoxX + 12f,
            h.y + 39f,
            h.bodyPaint
        )
        c?.drawText(h.truncate("Audit actions: ${s.totalAuditActions}   |   Density: ${s.overallFindingsPerKmText}", h.metaPaint, boxW - 24f), rightBoxX + 12f, h.y + 56f, h.metaPaint)
        h.y += boxH + 16f
    }

    private fun renderSessionsSection(sessions: List<PdfSessionRow>) {
        if (sessions.isEmpty()) {
            h.drawSectionHeading("3. INSPECTION SESSIONS (0)", 42f)
            h.ensureSpace(42f)
            h.fillPaint.color = h.surfaceSoft
            h.canvas?.drawRoundRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + 32f, 6f, 6f, h.fillPaint)
            h.canvas?.drawRoundRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + 32f, 6f, 6f, h.strokePaint)
            h.canvas?.drawText("No inspection sessions recorded in this scope.", MARGIN_X + 12f, h.y + 19.5f, h.metaPaint)
            h.y += 46f
            return
        }
        h.drawSectionHeading("3. INSPECTION SESSIONS (${sessions.size})", 74f)
        drawSessionTableHeader()
        sessions.forEachIndexed { idx, session ->
            val routeMeta = "${session.routePath}  •  Ended: ${session.endedAtText}  •  Operator: ${session.operatorLabel.ifBlank { "Not provided" }}"
            val telemetryMeta = "Duration: ${session.durationText.ifBlank { "N/A" }}  •  Distance: ${session.formattedDistance.ifBlank { "0 m" }}  •  Frames: ${session.totalAnalyzedFrames}  •  GPS Fixes: ${session.validGpsFixCount}  •  Dismissed: ${session.dismissedDefectCount}  •  Findings/km: ${session.findingsPerKmText}"
            val titleLines = h.wrapText("${session.vehicleLabel} (${session.routeLabel})", h.boldBodyPaint, 146f, maxLines = 2)
            val metaLines = h.wrapText(routeMeta, h.metaPaint, CONTENT_WIDTH - 16f, maxLines = 2) +
                h.wrapText(telemetryMeta, h.metaPaint, CONTENT_WIDTH - 16f, maxLines = 2)
            val rowH = 8f + titleLines.size * 13f + metaLines.size * 12f + 8f
            h.ensureSpace(rowH) { drawSessionTableHeader() }
            val c = h.canvas
            if (idx % 2 == 1) { h.fillPaint.color = h.zebraBg; c?.drawRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + rowH, h.fillPaint) }
            val baseY = h.y + 17f
            titleLines.forEachIndexed { lineIdx, line -> c?.drawText(line, MARGIN_X + 8f, baseY + lineIdx * 13f, h.boldBodyPaint) }
            val (stBg, stFg) = h.statusColors(session.status)
            h.drawBadge(session.status, MARGIN_X + 160f, baseY, stBg, stFg, maxWidth = 66f)
            c?.drawText(h.truncate(session.startedAtText, h.metaPaint, 102f), MARGIN_X + 232f, baseY, h.metaPaint)
            h.drawRightAligned("${session.activeDefectCount}", MARGIN_X + 372f, baseY, h.boldBodyPaint)
            h.drawRightAligned("${session.potholeCount}", MARGIN_X + 422f, baseY, h.bodyPaint)
            h.drawRightAligned("${session.crackCount}", MARGIN_X + 468f, baseY, h.bodyPaint)
            h.drawRightAligned("${session.snapshotCount}", PAGE_WIDTH - MARGIN_X - 8f, baseY, h.bodyPaint)
            var metaY = baseY + titleLines.size * 13f
            metaLines.forEach { line -> c?.drawText(line, MARGIN_X + 8f, metaY, h.metaPaint); metaY += 12f }
            c?.drawLine(MARGIN_X, h.y + rowH, PAGE_WIDTH - MARGIN_X, h.y + rowH, h.linePaint)
            h.y += rowH
        }
        h.y += 16f
    }

    private fun drawSessionTableHeader() {
        val headerH = 24f
        h.fillPaint.color = h.headerRowBg
        h.canvas?.drawRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + headerH, h.fillPaint)
        val baseY = h.y + 15.5f
        h.canvas?.drawText("Vehicle & Route", MARGIN_X + 8f, baseY, h.thPaint)
        h.canvas?.drawText("Status", MARGIN_X + 160f, baseY, h.thPaint)
        h.canvas?.drawText("Started", MARGIN_X + 232f, baseY, h.thPaint)
        h.drawRightAligned("Active", MARGIN_X + 372f, baseY, h.thPaint)
        h.drawRightAligned("Potholes", MARGIN_X + 422f, baseY, h.thPaint)
        h.drawRightAligned("Cracks", MARGIN_X + 468f, baseY, h.thPaint)
        h.drawRightAligned("Photos", PAGE_WIDTH - MARGIN_X - 8f, baseY, h.thPaint)
        h.canvas?.drawLine(MARGIN_X, h.y + headerH, PAGE_WIDTH - MARGIN_X, h.y + headerH, h.linePaint)
        h.y += headerH
    }
}
