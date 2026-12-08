package com.roadlens.app.domain.util

import android.content.Context
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import java.io.File
import java.io.OutputStream

/**
 * Generates multi-page A4 PDF inspection reports via Android [PdfDocument]
 * and shares them securely through [FileProvider].
 * Strictly under 150 lines per project engineering rules.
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
        val file = ExportFileHelper.createExportFile(context, fileNamePrefix, "pdf")
        return ExportFileHelper.writeBinarySafely(file) { out ->
            writePdfReport(data, out)
        }
    }

    fun sharePdfReport(
        context: Context,
        data: PdfReportDocumentData,
        fileNamePrefix: String = "roadlens_inspection_report",
        subject: String = "RoadLens Road Inspection Report (PDF)"
    ) {
        val file = exportPdfFile(context, data, fileNamePrefix)
        ExportFileHelper.shareExportFile(
            context = context,
            file = file,
            mimeType = "application/pdf",
            subject = subject,
            chooserTitle = "Share Inspection PDF via"
        )
    }
}
