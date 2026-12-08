package com.roadlens.app.domain.util

import com.roadlens.app.domain.util.ReportPdfCanvasHelper.Companion.CONTENT_WIDTH
import com.roadlens.app.domain.util.ReportPdfCanvasHelper.Companion.MARGIN_X
import com.roadlens.app.domain.util.ReportPdfCanvasHelper.Companion.PAGE_WIDTH

/**
 * Renders Sections 4–5 of the RoadLens PDF report:
 * Defect Details table and Review & Audit History table with repeating headers,
 * generous row padding, wrapped values, and orphan prevention.
 * Strictly under 200 lines per project engineering rules.
 */
internal class ReportPdfDetailRenderer(private val h: ReportPdfCanvasHelper) {

    fun render(data: PdfReportDocumentData) {
        renderDefectsSection(data.defects)
        renderAuditHistorySection(data.auditEntries)
    }

    private fun renderDefectsSection(defects: List<PdfDefectRow>) {
        val firstRowH = defects.firstOrNull()?.let { computeDefectLayout(it).rowH + 24f } ?: 34f
        h.drawSectionHeading("4. DEFECT DETAILS (${defects.size})", firstRowH)
        if (defects.isEmpty()) {
            drawEmptyMessage("No road defects recorded in this inspection scope.")
            return
        }
        drawDefectTableHeader()
        defects.forEachIndexed { idx, defect ->
            val layout = computeDefectLayout(defect)
            h.ensureSpace(layout.rowH) { drawDefectTableHeader() }
            val c = h.canvas
            if (idx % 2 == 1) {
                h.fillPaint.color = h.zebraBg
                c?.drawRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + layout.rowH, h.fillPaint)
            }
            val baseY = h.y + 17f
            c?.drawText(h.truncate("#${defect.eventId}", h.boldBodyPaint, 34f), MARGIN_X + 8f, baseY, h.boldBodyPaint)
            layout.classLines.forEachIndexed { lineIdx, line ->
                c?.drawText(line, MARGIN_X + 46f, baseY + lineIdx * 13f, h.boldBodyPaint)
            }
            val (sevBg, sevFg) = h.severityColors(defect.severityText)
            h.drawBadge(defect.severityText, MARGIN_X + 188f, baseY, sevBg, sevFg, maxWidth = 64f)
            val (stBg, stFg) = h.statusColors(defect.reviewStatus)
            h.drawBadge(defect.reviewStatus, MARGIN_X + 258f, baseY, stBg, stFg, maxWidth = 70f)
            h.drawRightAligned(defect.confidenceText, MARGIN_X + 368f, baseY, h.boldBodyPaint)
            layout.gpsLines.forEachIndexed { lineIdx, line ->
                c?.drawText(line, MARGIN_X + 378f, baseY + lineIdx * 12f, h.metaPaint)
            }

            var subY = baseY + layout.topHeight + 2f
            for (line in layout.contextLines) {
                c?.drawText(line, MARGIN_X + 46f, subY, h.metaPaint)
                subY += 12f
            }
            for (line in layout.relabelLines) {
                c?.drawText(line, MARGIN_X + 46f, subY, h.metaPaint)
                subY += 12f
            }
            for (line in layout.evidenceLines) {
                c?.drawText(line, MARGIN_X + 46f, subY, h.metaPaint)
                subY += 12f
            }
            for (line in layout.noteLines) {
                c?.drawText(line, MARGIN_X + 46f, subY, h.bodyPaint)
                subY += 13.5f
            }
            c?.drawLine(MARGIN_X, h.y + layout.rowH, PAGE_WIDTH - MARGIN_X, h.y + layout.rowH, h.linePaint)
            h.y += layout.rowH
        }
        h.y += 18f
    }

    private fun computeDefectLayout(defect: PdfDefectRow): DefectRowLayout {
        val classLines = h.wrapText(defect.effectiveClassification, h.boldBodyPaint, 136f, maxLines = 2)
        val gpsLabel = if (defect.gpsText == "N/A") {
            "Unlocated (Acc: ${defect.gpsAccuracyText})"
        } else {
            "${defect.gpsText} (${defect.locationSource}, Acc: ${defect.gpsAccuracyText})"
        }
        val gpsLines = h.wrapText(gpsLabel, h.metaPaint, 133f, maxLines = 3)
        val topHeight = maxOf(classLines.size * 13f, gpsLines.size * 12f, 13f)

        val contextMeta = "${defect.sessionLabel}  •  ${defect.capturedAtText}  •  Reviewed: ${defect.reviewedAtText}"
        val contextLines = h.wrapText(contextMeta, h.metaPaint, CONTENT_WIDTH - 54f, maxLines = 2)
        val relabelLines = if (defect.isRelabelled || defect.reviewerClass.isNotBlank()) {
            val parts = listOfNotNull(
                if (defect.isRelabelled) "AI Original: ${defect.originalAiClassification}" else null,
                defect.reviewerClass.takeIf { it.isNotBlank() }?.let { "Reviewer Class: $it" }
            )
            h.wrapText(parts.joinToString("  •  "), h.metaPaint, CONTENT_WIDTH - 54f, maxLines = 2)
        } else {
            emptyList()
        }
        val evRef = defect.evidenceReference.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        val evidenceLines = h.wrapText(
            "Evidence: ${defect.evidenceAvailability}$evRef",
            h.metaPaint,
            CONTENT_WIDTH - 54f,
            maxLines = 2
        )
        val noteLines = if (defect.notes.isNotBlank()) {
            h.wrapText("Note: ${defect.notes}", h.bodyPaint, CONTENT_WIDTH - 54f, maxLines = 5)
        } else {
            emptyList()
        }
        val rowH = 8f + topHeight + 2f +
            (contextLines.size + relabelLines.size + evidenceLines.size) * 12f +
            noteLines.size * 13.5f + 8f
        return DefectRowLayout(classLines, gpsLines, topHeight, contextLines, relabelLines, evidenceLines, noteLines, rowH)
    }

    private fun drawDefectTableHeader() {
        val headerH = 24f
        h.fillPaint.color = h.headerRowBg
        h.canvas?.drawRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + headerH, h.fillPaint)
        val baseY = h.y + 15.5f
        h.canvas?.drawText("ID", MARGIN_X + 8f, baseY, h.thPaint)
        h.canvas?.drawText("Defect Type & Context", MARGIN_X + 46f, baseY, h.thPaint)
        h.canvas?.drawText("Severity", MARGIN_X + 188f, baseY, h.thPaint)
        h.canvas?.drawText("Status", MARGIN_X + 258f, baseY, h.thPaint)
        h.drawRightAligned("Conf.", MARGIN_X + 368f, baseY, h.thPaint)
        h.canvas?.drawText("GPS / Source", MARGIN_X + 378f, baseY, h.thPaint)
        h.canvas?.drawLine(MARGIN_X, h.y + headerH, PAGE_WIDTH - MARGIN_X, h.y + headerH, h.linePaint)
        h.y += headerH
    }

    private fun renderAuditHistorySection(auditEntries: List<PdfAuditEntry>) {
        val firstRowH = auditEntries.firstOrNull()?.let { computeAuditRowHeight(it) + 24f } ?: 34f
        h.drawSectionHeading("5. REVIEW & AUDIT HISTORY (${auditEntries.size})", firstRowH)
        if (auditEntries.isEmpty()) {
            drawEmptyMessage("No review or audit actions recorded for detections in this scope.")
            return
        }
        drawAuditTableHeader()
        auditEntries.forEachIndexed { idx, entry ->
            val timeLines = h.wrapText(entry.timestampText, h.metaPaint, 92f, maxLines = 2)
            val defectLines = h.wrapText(entry.defectLabel, h.boldBodyPaint, 88f, maxLines = 2)
            val detailLines = h.wrapText(entry.description, h.bodyPaint, 140f, maxLines = 6).ifEmpty { listOf(entry.title) }
            val reviewerLines = h.wrapText(entry.reviewerLabel.ifBlank { "—" }, h.metaPaint, 65f, maxLines = 2)
            val rowH = 8f + maxOf(timeLines.size * 12f, defectLines.size * 13f, detailLines.size * 13.5f, reviewerLines.size * 12f, 16f) + 8f

            h.ensureSpace(rowH) { drawAuditTableHeader() }
            val c = h.canvas
            if (idx % 2 == 1) {
                h.fillPaint.color = h.zebraBg
                c?.drawRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + rowH, h.fillPaint)
            }
            val baseY = h.y + 17f
            timeLines.forEachIndexed { i, line -> c?.drawText(line, MARGIN_X + 8f, baseY + i * 12f, h.metaPaint) }
            defectLines.forEachIndexed { i, line -> c?.drawText(line, MARGIN_X + 106f, baseY + i * 13f, h.boldBodyPaint) }
            val (actBg, actFg) = h.statusColors(entry.actionType)
            h.drawBadge(entry.actionType, MARGIN_X + 200f, baseY, actBg, actFg, maxWidth = 92f)
            detailLines.forEachIndexed { i, line -> c?.drawText(line, MARGIN_X + 298f, baseY + i * 13.5f, h.bodyPaint) }
            reviewerLines.forEachIndexed { i, line -> c?.drawText(line, MARGIN_X + 446f, baseY + i * 12f, h.metaPaint) }
            c?.drawLine(MARGIN_X, h.y + rowH, PAGE_WIDTH - MARGIN_X, h.y + rowH, h.linePaint)
            h.y += rowH
        }
    }

    private fun computeAuditRowHeight(entry: PdfAuditEntry): Float {
        val timeLines = h.wrapText(entry.timestampText, h.metaPaint, 92f, maxLines = 2).size
        val defectLines = h.wrapText(entry.defectLabel, h.boldBodyPaint, 88f, maxLines = 2).size
        val detailLines = h.wrapText(entry.description, h.bodyPaint, 140f, maxLines = 6).ifEmpty { listOf(entry.title) }.size
        val reviewerLines = h.wrapText(entry.reviewerLabel.ifBlank { "—" }, h.metaPaint, 65f, maxLines = 2).size
        return 8f + maxOf(timeLines * 12f, defectLines * 13f, detailLines * 13.5f, reviewerLines * 12f, 16f) + 8f
    }

    private fun drawAuditTableHeader() {
        val headerH = 24f
        h.fillPaint.color = h.headerRowBg
        h.canvas?.drawRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + headerH, h.fillPaint)
        val baseY = h.y + 15.5f
        h.canvas?.drawText("Timestamp", MARGIN_X + 8f, baseY, h.thPaint)
        h.canvas?.drawText("Defect", MARGIN_X + 106f, baseY, h.thPaint)
        h.canvas?.drawText("Action", MARGIN_X + 200f, baseY, h.thPaint)
        h.canvas?.drawText("Details & Notes", MARGIN_X + 298f, baseY, h.thPaint)
        h.canvas?.drawText("Reviewer", MARGIN_X + 446f, baseY, h.thPaint)
        h.canvas?.drawLine(MARGIN_X, h.y + headerH, PAGE_WIDTH - MARGIN_X, h.y + headerH, h.linePaint)
        h.y += headerH
    }

    private fun drawEmptyMessage(message: String) {
        h.ensureSpace(42f)
        h.fillPaint.color = h.surfaceSoft
        h.canvas?.drawRoundRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + 32f, 6f, 6f, h.fillPaint)
        h.canvas?.drawRoundRect(MARGIN_X, h.y, PAGE_WIDTH - MARGIN_X, h.y + 32f, 6f, 6f, h.strokePaint)
        h.canvas?.drawText(message, MARGIN_X + 12f, h.y + 19.5f, h.metaPaint)
        h.y += 46f
    }

    private data class DefectRowLayout(
        val classLines: List<String>, val gpsLines: List<String>, val topHeight: Float,
        val contextLines: List<String>, val relabelLines: List<String>,
        val evidenceLines: List<String>, val noteLines: List<String>, val rowH: Float
    )
}
