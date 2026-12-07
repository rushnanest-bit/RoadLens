package com.roadlens.app.domain.util

import android.content.Context
import android.content.Intent
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Generates multi-page A4 PDF inspection reports via Android [PdfDocument]
 * and shares them securely through [FileProvider].
 * Strictly under 200 lines per project engineering rules.
 */
object ReportPdfExporter {

    fun writePdfReport(data: PdfReportDocumentData, outputStream: OutputStream) {
        // Pass 1 computes exact page count so every footer displays "Page X of Y" accurately.
        val measureHelper = ReportPdfCanvasHelper(document = null, data = data, totalPages = 0)
        renderAllSections(measureHelper, data)
        val totalPages = maxOf(1, measureHelper.pageNumber)

        val document = PdfDocument()
        try {
            val drawHelper = ReportPdfCanvasHelper(document = document, data = data, totalPages = totalPages)
            renderAllSections(drawHelper, data)
            document.writeTo(outputStream)
        } finally {
            document.close()
        }
    }

    private fun renderAllSections(helper: ReportPdfCanvasHelper, data: PdfReportDocumentData) {
        helper.startNewPage(firstPage = true)
        ReportPdfSummaryRenderer(helper).render(data)
        ReportPdfDetailRenderer(helper).render(data)
        helper.finishCurrentPage()
    }

    fun exportPdfFile(
        context: Context,
        data: PdfReportDocumentData,
        fileNamePrefix: String = "roadlens_inspection_report"
    ): File {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val safePrefix = fileNamePrefix.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "roadlens_inspection_report" }
        val file = File(exportDir, "${safePrefix}_${System.currentTimeMillis()}.pdf")
        FileOutputStream(file).use { writePdfReport(data, it) }
        return file
    }

    fun sharePdfReport(
        context: Context,
        data: PdfReportDocumentData,
        fileNamePrefix: String = "roadlens_inspection_report",
        subject: String = "RoadLens Road Inspection Report (PDF)"
    ) {
        val file = exportPdfFile(context, data, fileNamePrefix)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share Inspection PDF via"))
    }
}
