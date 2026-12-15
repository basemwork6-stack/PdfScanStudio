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
                // a scan, or letters drawn without their text
                s.getText(doc).isBlank() || PdfExtract.page(doc, i, images = false).holes.isNotEmpty()
            }
        }
    } catch (_: Throwable) { false }

    /** Table lines drawn in a scan or photo (found at about 1600 px wide, enough for thin lines). */
    private fun ruleLines(b: Bitmap, k: Float, fills: MutableList<DocLayout.Fill>): List<DocLayout.Rule> {
        val s = minOf(1f, 1600f / b.width)
        val sb = if (s < 1f) Bitmap.createScaledBitmap(b, (b.width * s).toInt(), (b.height * s).toInt(), true) else b
        val w = sb.width; val h = sb.height
        val px = IntArray(w * h)
        sb.getPixels(px, 0, w, 0, 0, w, h)
        if (sb !== b) sb.recycle()
        for (i in px.indices) { val c = px[i]; px[i] = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8 }
        val bands = ArrayList<FloatArray>()
        val rules = DocLayout.findRules(px, w, h, k / s, bands)
        // the colour of each filled band (most common dark colour inside it)
        for (bd in bands) {
            val x0 = (bd[0] / s).toInt(); val y0 = (bd[1] / s).toInt(); val x1 = (bd[2] / s).toInt().coerceAtMost(b.width); val y1 = (bd[3] / s).toInt().coerceAtMost(b.height)
            val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
            var y = y0; while (y < y1) { var x = x0; while (x < x1) { val c = b.getPixel(x, y); rs += (c shr 16) and 255; gs += (c shr 8) and 255; bs += c and 255; x += 7 }; y += 3 }
            if (rs.isEmpty()) continue
            rs.sort(); gs.sort(); bs.sort()
            val i = rs.size / 3
            fills += DocLayout.Fill(bd[0] * k / s, bd[1] * k / s, bd[2] * k / s, bd[3] * k / s, (rs[i] shl 16) or (gs[i] shl 8) or bs[i])
        }
        return rules
    }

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
                if (page.holes.isEmpty() && page.words.none { it.text.isNotBlank() } && ocr) {
                    // a scan: read the words from the picture
                    val dpi = 180f
                    val bmp: Bitmap = PDFRenderer(doc).renderImageWithDPI(i, dpi, ImageType.RGB)
                    val k = 72f / dpi
                    val words: List<DocLayout.Word>; val rules: List<DocLayout.Rule>; val fills = ArrayList<DocLayout.Fill>()
                    try {
                        rules = ruleLines(bmp, k, fills)
                        // the table lines are taken out of the picture before reading it
                        words = Ocr.words(ctx, bmp, k, rules.map { r -> DocLayout.Rule(r.x0 / k, r.y0 / k, r.x1 / k, r.y1 / k) })
                    } finally { bmp.recycle() }
                    page = DocLayout.Page(page.w, page.h, words, page.rules + rules, page.fills + fills, page.pics)
                } else if (page.holes.isNotEmpty() && ocr) {
                    // letters the PDF draws without their text (report programs): read them from the
                    // picture, each in its own place, and keep everything else as it is
                    val dpi = 250f
                    val bmp: Bitmap = PDFRenderer(doc).renderImageWithDPI(i, dpi, ImageType.RGB)
                    val k = dpi / 72f
                    val texts = try {
                        Ocr.readBoxes(ctx, bmp, page.holes.map { h -> android.graphics.RectF(h.x0 * k, h.y0 * k, h.x1 * k, h.y1 * k) })
                    } finally { bmp.recycle() }
                    val add = page.holes.zip(texts).filter { it.second.isNotBlank() }.map { (h, t) ->
                        DocLayout.Word(t, h.x0, h.y0, h.x1, h.y1, h.base, h.size, h.bold, h.italic, h.color, h.font) }
                    page = DocLayout.Page(page.w, page.h, page.words + add, page.rules, page.fills, page.pics)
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
