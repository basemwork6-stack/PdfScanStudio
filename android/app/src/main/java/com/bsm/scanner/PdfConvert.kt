package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import java.io.File

/**
 * PDF -> Word / Excel / PowerPoint that keeps the look of the pages.
 *  - "exact": each page's drawing is the background and the text sits on top at the same place (still editable).
 *  - flowing: paragraphs, tables, pictures and styles rebuilt as a normal editable document.
 * Pages without text (scans) are read with OCR first when the language files are there.
 */
object PdfConvert {
    enum class Kind(val ext: String) { DOCX("docx"), XLSX("xlsx"), PPTX("pptx") }

    /** True when some page has no text, so OCR would help. */
    fun needsOcr(pdf: File): Boolean = try {
        PDDocument.load(pdf).use { doc ->
            (0 until doc.numberOfPages).any { i ->
                val s = com.tom_roush.pdfbox.text.PDFTextStripper().apply { startPage = i + 1; endPage = i + 1 }
                s.getText(doc).isBlank()
            }
        }
    } catch (_: Throwable) { false }

    /** Returns false when nothing could be read from the file. */
    fun run(ctx: Context, pdf: File, out: File, kind: Kind, exact: Boolean, progress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
        PDDocument.load(pdf).use { doc ->
            val n = doc.numberOfPages
            val pages = ArrayList<DocLayout.Page>()
            val bgs = ArrayList<ByteArray?>()
            val ocr = Ocr.ready(ctx)
            val withBg = kind == Kind.PPTX || (kind == Kind.DOCX && exact)
            for (i in 0 until n) {
                progress(i, n)
                var page = PdfExtract.page(doc, i, images = !withBg)
                if (page.words.none { it.text.isNotBlank() } && ocr) {
                    // a scan: read the words from the picture
                    val dpi = 220f
                    val bmp: Bitmap = PDFRenderer(doc).renderImageWithDPI(i, dpi, ImageType.RGB)
                    val words = try { Ocr.words(ctx, bmp, 72f / dpi) } finally { bmp.recycle() }
                    page = DocLayout.Page(page.w, page.h, words, page.rules, page.fills, page.pics)
                }
                pages += page
                if (withBg) bgs += try { PdfShim.renderNoText(doc, i, 150f, DocLayout.eraseBoxes(page)) } catch (_: Throwable) { null }
            }
            progress(n, n)
            val hasText = pages.any { p -> p.words.isNotEmpty() }
            when (kind) {
                Kind.DOCX -> {
                    if (!hasText && pages.all { it.pics.isEmpty() } && !exact) return false
                    if (exact) DocLayout.toDocxExact(pages, bgs, out) else DocLayout.toDocx(pages, out)
                }
                Kind.XLSX -> { if (!hasText) return false; DocLayout.toXlsx(pages, out) }
                Kind.PPTX -> DocLayout.toPptx(pages, bgs, out)
            }
            return true
        }
    }
}
