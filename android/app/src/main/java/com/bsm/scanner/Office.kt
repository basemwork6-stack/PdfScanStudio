package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigDecimal
import java.math.MathContext
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Word / Excel support without any big library:
 *  - .docx / .xlsx  -> PDF (text, styles, tables, pictures; drawn with Android's PdfDocument)
 *  - PDF -> .docx / .xlsx (from the PDF's text layer)
 */
object Office {
    const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    val OPEN_MIMES = arrayOf(
        "application/pdf", MIME_DOCX, MIME_XLSX, "application/msword", "application/vnd.ms-excel", "image/*"
    )

    enum class Kind { PDF, DOCX, XLSX, OLD_OFFICE, IMAGE, OTHER }

    fun kindOf(ctx: Context, uri: Uri): Kind {
        val m = try { FileUtil.mime(ctx, uri) } catch (_: Exception) { "" }
        val n = try { FileUtil.displayName(ctx, uri).lowercase() } catch (_: Exception) { "" }
        return when {
            m == MIME_DOCX || n.endsWith(".docx") -> Kind.DOCX
            m == MIME_XLSX || n.endsWith(".xlsx") -> Kind.XLSX
            m == "application/msword" || m == "application/vnd.ms-excel" || n.endsWith(".doc") || n.endsWith(".xls") -> Kind.OLD_OFFICE
            m == "application/pdf" || n.endsWith(".pdf") -> Kind.PDF
            m.startsWith("image/") -> Kind.IMAGE
            else -> Kind.OTHER
        }
    }

    /** Converts a .docx or .xlsx at [uri] into a PDF file in the cache. */
    fun toPdf(ctx: Context, uri: Uri): File {
        val kind = kindOf(ctx, uri)
        if (kind == Kind.OLD_OFFICE) throw IllegalArgumentException(ctx.getString(R.string.old_office_unsupported))
        val src = FileUtil.copyToCache(ctx, uri, "office_${System.nanoTime()}.zip")
        val out = File(ctx.cacheDir, "office_${System.nanoTime()}.pdf")
        try {
            when (kind) {
                Kind.DOCX -> docxToPdf(src, out)
                Kind.XLSX -> xlsxToPdf(src, out)
                else -> throw IllegalArgumentException(ctx.getString(R.string.unsupported_file))
            }
        } finally { src.delete() }
        return out
    }

    // ------------------------------------------------------------------ shared helpers
    private fun parser(bytes: ByteArray): XmlPullParser =
        XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser().apply {
            setInput(ByteArrayInputStream(bytes), "UTF-8")
        }

    private fun XmlPullParser.attr(name: String): String? {
        for (i in 0 until attributeCount) if (getAttributeName(i) == name) return getAttributeValue(i)
        return null
    }

    private fun ZipFile.bytes(name: String): ByteArray? =
        getEntry(name.removePrefix("/"))?.let { e -> getInputStream(e).use { it.readBytes() } }

    private fun rels(zip: ZipFile, relsPath: String, baseDir: String): Map<String, String> {
        val b = zip.bytes(relsPath) ?: return emptyMap()
        val m = HashMap<String, String>()
        val p = parser(b)
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType == XmlPullParser.START_TAG && p.name == "Relationship") {
                val id = p.attr("Id") ?: continue
                val t = p.attr("Target") ?: continue
                m[id] = if (t.startsWith("/")) t.removePrefix("/") else normalise(baseDir + t)
            }
        }
        return m
    }

    private fun normalise(path: String): String {
        val parts = ArrayList<String>()
        for (s in path.split('/')) when (s) { "", "." -> {}; ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); else -> parts += s }
        return parts.joinToString("/")
    }

    private fun isRtl(s: CharSequence): Boolean {
        var r = 0; var l = 0
        for (c in s) {
            val d = Character.getDirectionality(c)
            if (d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) r++
            else if (d == Character.DIRECTIONALITY_LEFT_TO_RIGHT) l++
        }
        return r > l
    }

    private fun baseTypeface(): Typeface = try { FontUtil.typeface(FontUtil.CLAUDE) } catch (_: Exception) { Typeface.DEFAULT }

    /** Writes pages one after another, splitting long paragraphs between pages. */
    private class Pager(private val out: File, var pageW: Int = 595, var pageH: Int = 842, val margin: Int = 42) {
        private val pdf = PdfDocument()
        private var page: PdfDocument.Page? = null
        private var count = 0
        var y = 0f
        val contentW get() = pageW - 2 * margin
        val canvas: Canvas get() { if (page == null) newPage(); return page!!.canvas }

        fun newPage(w: Int = pageW, h: Int = pageH) {
            page?.let { pdf.finishPage(it) }
            pageW = w; pageH = h
            count++
            page = pdf.startPage(PdfDocument.PageInfo.Builder(w, h, count).create())
            y = margin.toFloat()
        }

        fun remaining() = pageH - margin - y
        fun atTop() = page == null || y <= margin + 0.5f

        fun ensure(h: Float) {
            if (page == null) newPage()
            if (h > remaining() && !atTop()) newPage()
        }

        fun drawLayout(l: StaticLayout, x: Float) {
            var line = 0
            while (line < l.lineCount) {
                if (page == null) newPage()
                val top = l.getLineTop(line)
                var end = line
                while (end < l.lineCount && l.getLineBottom(end) - top <= remaining()) end++
                if (end == line) {
                    if (!atTop()) { newPage(); continue }
                    end = line + 1
                }
                val bottom = l.getLineBottom(end - 1)
                val c = page!!.canvas
                c.save()
                c.translate(x, y - top)
                c.clipRect(0f, top.toFloat(), l.width.toFloat(), bottom.toFloat())
                l.draw(c)
                c.restore()
                y += (bottom - top)
                line = end
                if (line < l.lineCount) newPage()
            }
        }

        fun finish() {
            if (page == null) newPage()
            pdf.finishPage(page!!)
            FileOutputStream(out).use { pdf.writeTo(it) }
            pdf.close()
        }
    }

    private fun layout(text: CharSequence, paint: TextPaint, width: Int, align: Layout.Alignment, rtl: Boolean, justify: Boolean = false): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width))
            .setAlignment(align)
            .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setLineSpacing(0f, 1.15f)
            .setIncludePad(true)
            .apply { if (justify && android.os.Build.VERSION.SDK_INT >= 26) setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD) }
            .build()

    // ------------------------------------------------------------------ DOCX -> PDF
    private class Run(val text: String, val bold: Boolean, val italic: Boolean, val underline: Boolean, val sizePt: Float?, val color: Int?)
    private sealed class Block
    private class Para(val runs: List<Run>, val align: String?, val bidi: Boolean, val style: String?) : Block() {
        val plain: String get() = runs.joinToString("") { it.text }
    }
    private class Table(val rows: List<List<List<Para>>>, val bidi: Boolean) : Block()
    private class Img(val path: String) : Block()

    private class TableBuild(val rows: ArrayList<ArrayList<ArrayList<Para>>> = ArrayList(), var bidi: Boolean = false)

    private fun on(v: String?) = v == null || (v != "0" && v != "false" && v != "off")

    private fun parseDocx(zip: ZipFile): List<Block> {
        val doc = zip.bytes("word/document.xml") ?: throw IllegalArgumentException("not a Word document")
        val rel = rels(zip, "word/_rels/document.xml.rels", "word/")
        val blocks = ArrayList<Block>()
        val tables = ArrayDeque<TableBuild>()
        var runs = ArrayList<Run>()
        var pAlign: String? = null; var pBidi = false; var pStyle: String? = null
        val pImgs = ArrayList<String>()
        var inPPr = false; var inRPr = false; var inT = false; var inTblPr = false
        var rb = false; var ri = false; var ru = false; var rsz: Float? = null; var rcol: Int? = null
        var rtext = StringBuilder()
        val p = parser(doc)
        while (true) {
            val ev = p.next()
            if (ev == XmlPullParser.END_DOCUMENT) break
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "w:p" -> { runs = ArrayList(); pAlign = null; pBidi = false; pStyle = null; pImgs.clear() }
                    "w:pPr" -> inPPr = true
                    "w:jc" -> if (inPPr) pAlign = p.attr("w:val")
                    "w:bidi" -> if (inPPr) pBidi = on(p.attr("w:val"))
                    "w:pStyle" -> if (inPPr) pStyle = p.attr("w:val")
                    "w:r" -> { rb = false; ri = false; ru = false; rsz = null; rcol = null; rtext = StringBuilder() }
                    "w:rPr" -> inRPr = !inPPr
                    "w:b", "w:bCs" -> if (inRPr) rb = rb || on(p.attr("w:val"))
                    "w:i" -> if (inRPr) ri = on(p.attr("w:val"))
                    "w:u" -> if (inRPr) ru = p.attr("w:val").let { it != null && it != "none" }
                    "w:sz" -> if (inRPr) rsz = p.attr("w:val")?.toFloatOrNull()?.div(2f)
                    "w:color" -> if (inRPr) rcol = p.attr("w:val")?.takeIf { it.length == 6 && it != "auto" }
                        ?.let { try { Color.parseColor("#$it") } catch (_: Exception) { null } }
                    "w:t" -> inT = true
                    "w:tab" -> if (!inPPr) rtext.append('\t')
                    "w:br", "w:cr" -> if (!inPPr) rtext.append('\n')
                    "a:blip" -> p.attr("r:embed")?.let { rel[it] }?.let { pImgs += it }
                    "v:imagedata" -> p.attr("r:id")?.let { rel[it] }?.let { pImgs += it }
                    "w:tbl" -> tables.addLast(TableBuild())
                    "w:tblPr" -> inTblPr = true
                    "w:bidiVisual" -> if (inTblPr) tables.lastOrNull()?.bidi = on(p.attr("w:val"))
                    "w:tr" -> tables.lastOrNull()?.rows?.add(ArrayList())
                    "w:tc" -> tables.lastOrNull()?.rows?.lastOrNull()?.add(ArrayList())
                }
                XmlPullParser.TEXT -> if (inT) rtext.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "w:t" -> inT = false
                    "w:pPr" -> inPPr = false
                    "w:rPr" -> inRPr = false
                    "w:tblPr" -> inTblPr = false
                    "w:r" -> if (rtext.isNotEmpty()) runs += Run(rtext.toString(), rb, ri, ru, rsz, rcol)
                    "w:p" -> {
                        val para = Para(runs, pAlign, pBidi, pStyle)
                        val t = tables.lastOrNull()
                        if (t != null) {
                            t.rows.lastOrNull()?.lastOrNull()?.add(para)
                        } else {
                            blocks += para
                            for (i in pImgs) blocks += Img(i)
                        }
                    }
                    "w:tbl" -> {
                        val t = tables.removeLast()
                        val outer = tables.lastOrNull()
                        if (outer != null) {
                            // nested table: keep its text inside the outer cell
                            val cell = outer.rows.lastOrNull()?.lastOrNull()
                            for (r in t.rows) cell?.add(Para(listOf(Run(r.joinToString(" | ") { c -> c.joinToString(" ") { it.plain } }, false, false, false, null, null)), null, t.bidi, null))
                        } else blocks += Table(t.rows, t.bidi)
                    }
                }
            }
        }
        return blocks
    }

    private fun spanned(runs: List<Run>, baseBold: Boolean): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        for (r in runs) {
            val st = sb.length
            sb.append(r.text)
            val en = sb.length
            if (en == st) continue
            val bold = r.bold || baseBold
            val style = when { bold && r.italic -> Typeface.BOLD_ITALIC; bold -> Typeface.BOLD; r.italic -> Typeface.ITALIC; else -> -1 }
            if (style >= 0) sb.setSpan(StyleSpan(style), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (r.underline) sb.setSpan(UnderlineSpan(), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            r.sizePt?.let { sb.setSpan(AbsoluteSizeSpan(it.toInt().coerceIn(4, 96)), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            r.color?.let { sb.setSpan(ForegroundColorSpan(it), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        return sb
    }

    private fun headingSize(style: String?): Float? {
        val s = style?.lowercase() ?: return null
        return when {
            s == "title" -> 22f
            s.startsWith("heading1") || s == "1" -> 18f
            s.startsWith("heading2") || s == "2" -> 15f
            s.startsWith("heading3") || s == "3" -> 13f
            s.startsWith("heading") -> 12f
            else -> null
        }
    }

    fun docxToPdf(src: File, out: File) {
        ZipFile(src).use { zip ->
            val blocks = parseDocx(zip)
            val pager = Pager(out)
            val tf = baseTypeface()
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = tf; textSize = 11f; color = Color.BLACK }
            for (b in blocks) when (b) {
                is Para -> {
                    val h = headingSize(b.style)
                    val text = spanned(b.runs, h != null)
                    if (text.isBlank()) { pager.ensure(paint.textSize); pager.y += paint.textSize * 1.1f; continue }
                    val pp = TextPaint(paint).apply { if (h != null) textSize = h }
                    val rtl = b.bidi || isRtl(text)
                    val align = when (b.align) {
                        "center" -> Layout.Alignment.ALIGN_CENTER
                        "right", "end" -> if (rtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
                        "left", "start" -> if (rtl && b.align == "left") Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
                        else -> Layout.Alignment.ALIGN_NORMAL
                    }
                    if (h != null) pager.ensure(h * 3f)
                    pager.drawLayout(layout(text, pp, pager.contentW, align, rtl, b.align == "both"), pager.margin.toFloat())
                    pager.y += if (h != null) 6f else 4f
                }
                is Table -> drawTable(pager, b.rows.map { r -> r.map { c -> joinParas(c) } }, b.bidi, paint, 9.5f, null)
                is Img -> {
                    val data = zip.bytes(b.path) ?: continue
                    val bmp = decodeScaled(data, 1600) ?: continue
                    val maxH = (pager.pageH - 2 * pager.margin).toFloat()
                    var w = min(pager.contentW.toFloat(), bmp.width * 0.75f)
                    var hh = w * bmp.height / bmp.width
                    if (hh > maxH) { hh = maxH; w = hh * bmp.width / bmp.height }
                    pager.ensure(hh)
                    val x = pager.margin + (pager.contentW - w) / 2f
                    pager.canvas.drawBitmap(bmp, null, RectF(x, pager.y, x + w, pager.y + hh), Paint(Paint.FILTER_BITMAP_FLAG))
                    pager.y += hh + 6f
                    bmp.recycle()
                }
            }
            pager.finish()
        }
    }

    private fun joinParas(c: List<Para>): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        c.forEachIndexed { i, p -> if (i > 0) sb.append('\n'); sb.append(spanned(p.runs, false)) }
        return sb
    }

    private fun decodeScaled(data: ByteArray, maxSide: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        if (o.outWidth <= 0) return null
        var s = 1
        while (max(o.outWidth, o.outHeight) / s > maxSide) s *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = s })
    }

    /**
     * Draws a grid. [widths] null = equal columns. Rows that do not fit move to the next page;
     * the first row is repeated on new pages when [repeatHeader] is true.
     */
    private fun drawTable(
        pager: Pager, rows: List<List<CharSequence>>, rtl: Boolean, base: TextPaint, size: Float,
        widths: FloatArray?, repeatHeader: Boolean = false, headerBold: Boolean = false
    ) {
        val n = rows.maxOfOrNull { it.size } ?: return
        if (n == 0) return
        val w = widths ?: FloatArray(n) { pager.contentW.toFloat() / n }
        val pad = max(2f, size * 0.3f)
        val paint = TextPaint(base).apply { textSize = size }
        val bold = TextPaint(paint).apply { typeface = Typeface.create(paint.typeface, Typeface.BOLD) }
        val line = Paint().apply { color = 0xFF9E9E9E.toInt(); style = Paint.Style.STROKE; strokeWidth = 0.5f }
        val headFill = Paint().apply { color = 0xFFF1F1F1.toInt() }
        val total = w.sum()
        fun rowLayouts(r: List<CharSequence>, isHead: Boolean) = List(n) { i ->
            val t = r.getOrNull(i) ?: ""
            val cw = (w[i] - 2 * pad).toInt()
            // numbers and neutral text follow the table direction
            val cellRtl = if (rtl) isRtl(t) || t.none { it in 'A'..'Z' || it in 'a'..'z' } else isRtl(t)
            layout(t, if (isHead && headerBold) bold else paint, cw, Layout.Alignment.ALIGN_NORMAL, cellRtl)
        }
        fun drawRow(ls: List<StaticLayout>, isHead: Boolean) {
            val h = (ls.maxOf { it.height } + 2 * pad).coerceAtMost((pager.pageH - 2 * pager.margin).toFloat())
            pager.ensure(h)
            val c = pager.canvas
            val top = pager.y
            var x = if (rtl) pager.margin + pager.contentW.toFloat() else pager.margin.toFloat()
            if (isHead && headerBold) c.drawRect(if (rtl) x - total else x, top, if (rtl) x else x + total, top + h, headFill)
            for (i in 0 until n) {
                val cx = if (rtl) x - w[i] else x
                c.drawRect(cx, top, cx + w[i], top + h, line)
                c.save()
                c.clipRect(cx, top, cx + w[i], top + h)
                c.translate(cx + pad, top + pad)
                ls[i].draw(c)
                c.restore()
                x = if (rtl) x - w[i] else x + w[i]
            }
            pager.y += h
        }
        val header = if (repeatHeader && rows.isNotEmpty()) rowLayouts(rows[0], true) else null
        rows.forEachIndexed { ri, r ->
            val ls = rowLayouts(r, ri == 0)
            val h = ls.maxOf { it.height } + 2 * pad
            if (h > pager.remaining() && !pager.atTop()) {
                pager.newPage()
                if (header != null && ri > 0) drawRow(header, true)
            }
            drawRow(ls, ri == 0)
        }
        pager.y += 8f
    }

    // ------------------------------------------------------------------ XLSX -> PDF
    private class Sheet(val name: String, val cells: List<List<String>>, val rtl: Boolean)

    private fun colIndex(ref: String): Int {
        var c = 0
        for (ch in ref) { if (ch in 'A'..'Z') c = c * 26 + (ch - 'A' + 1) else if (ch in 'a'..'z') c = c * 26 + (ch - 'a' + 1) else break }
        return c - 1
    }

    private fun niceNumber(v: String): String {
        val d = v.toDoubleOrNull() ?: return v
        if (d.isNaN() || d.isInfinite()) return v
        return try { BigDecimal(d).round(MathContext(12)).stripTrailingZeros().toPlainString() } catch (_: Exception) { v }
    }

    private fun parseXlsx(zip: ZipFile): List<Sheet> {
        val shared = ArrayList<String>()
        zip.bytes("xl/sharedStrings.xml")?.let { b ->
            val p = parser(b)
            var cur: StringBuilder? = null; var inT = false; var inRPh = false
            while (p.next() != XmlPullParser.END_DOCUMENT) when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) { "si" -> cur = StringBuilder(); "t" -> inT = true; "rPh" -> inRPh = true }
                XmlPullParser.TEXT -> if (inT && !inRPh) cur?.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) { "si" -> { shared += cur?.toString() ?: ""; cur = null }; "t" -> inT = false; "rPh" -> inRPh = false }
            }
        }
        val rel = rels(zip, "xl/_rels/workbook.xml.rels", "xl/")
        val sheets = ArrayList<Pair<String, String>>()
        zip.bytes("xl/workbook.xml")?.let { b ->
            val p = parser(b)
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "sheet") {
                    val target = p.attr("r:id")?.let { rel[it] } ?: continue
                    if (p.attr("state") == "hidden" || p.attr("state") == "veryHidden") continue
                    sheets += Pair(p.attr("name") ?: "Sheet", target)
                }
            }
        }
        val result = ArrayList<Sheet>()
        for ((name, path) in sheets) {
            val b = zip.bytes(path) ?: continue
            val rows = java.util.TreeMap<Int, java.util.TreeMap<Int, String>>()
            var rtl = false
            val p = parser(b)
            var rowIdx = -1; var nextRow = 0
            var col = -1; var nextCol = 0; var type: String? = null
            var v: StringBuilder? = null; var inV = false; var inIsT = false
            while (p.next() != XmlPullParser.END_DOCUMENT) when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "sheetView" -> if (on(p.attr("rightToLeft")) && p.attr("rightToLeft") != null) rtl = true
                    "row" -> { rowIdx = p.attr("r")?.toIntOrNull()?.minus(1) ?: nextRow; nextRow = rowIdx + 1; nextCol = 0 }
                    "c" -> { col = p.attr("r")?.let { colIndex(it) } ?: nextCol; nextCol = col + 1; type = p.attr("t"); v = StringBuilder() }
                    "v" -> inV = true
                    "t" -> inIsT = true
                }
                XmlPullParser.TEXT -> if (inV || inIsT) v?.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "v" -> inV = false
                    "t" -> inIsT = false
                    "c" -> {
                        val raw = v?.toString() ?: ""
                        val text = when (type) {
                            "s" -> raw.trim().toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                            "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
                            "inlineStr", "str", "e" -> raw
                            else -> niceNumber(raw.trim())
                        }
                        if (text.isNotEmpty() && rowIdx >= 0 && col >= 0 && rowIdx < 20000 && col < 200)
                            rows.getOrPut(rowIdx) { java.util.TreeMap() }[col] = text
                        v = null
                    }
                }
            }
            if (rows.isEmpty()) continue
            val minCol = rows.values.minOf { it.firstKey() }
            val maxCol = rows.values.maxOf { it.lastKey() }
            val grid = rows.values.map { r -> List(maxCol - minCol + 1) { i -> r[minCol + i] ?: "" } }
            result += Sheet(name, grid, rtl || grid.take(20).flatten().count { isRtl(it) } > grid.take(20).flatten().count { it.isNotBlank() } / 2)
        }
        return result
    }

    fun xlsxToPdf(src: File, out: File) {
        ZipFile(src).use { zip ->
            val sheets = parseXlsx(zip)
            val pager = Pager(out)
            val base = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = baseTypeface(); color = Color.BLACK; textSize = 10f }
            if (sheets.isEmpty()) { pager.finish(); return }
            for (s in sheets) {
                val cols = s.cells.maxOf { it.size }
                val landscape = cols > 5
                pager.newPage(if (landscape) 842 else 595, if (landscape) 595 else 842)
                val title = TextPaint(base).apply { textSize = 13f; typeface = Typeface.create(base.typeface, Typeface.BOLD) }
                pager.drawLayout(layout(s.name, title, pager.contentW, Layout.Alignment.ALIGN_NORMAL, s.rtl || isRtl(s.name)), pager.margin.toFloat())
                pager.y += 4f
                // column widths from content
                val w = FloatArray(cols) { 24f }
                for (r in s.cells.take(500)) r.forEachIndexed { i, t ->
                    val longest = t.split('\n').maxOfOrNull { base.measureText(it) } ?: 0f
                    w[i] = max(w[i], min(200f, longest + 8f))
                }
                var size = 10f
                val total = w.sum()
                if (total > pager.contentW) {
                    val k = pager.contentW / total
                    for (i in w.indices) w[i] *= k
                    size = max(5f, 10f * k)
                }
                drawTable(pager, s.cells, s.rtl, base, size, w, repeatHeader = true, headerBold = true)
            }
            pager.finish()
        }
    }

    // ------------------------------------------------------------------ PDF -> DOCX / XLSX
    private fun esc(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) when {
            c == '&' -> sb.append("&amp;")
            c == '<' -> sb.append("&lt;")
            c == '>' -> sb.append("&gt;")
            c == '"' -> sb.append("&quot;")
            c.code < 0x20 && c != '\t' && c != '\n' && c != '\r' -> {}
            c in '￾'..'￿' -> {}
            else -> sb.append(c)
        }
        return sb.toString()
    }

    private fun zipOut(out: File, files: Map<String, String>) {
        ZipOutputStream(FileOutputStream(out)).use { z ->
            for ((n, c) in files) {
                z.putNextEntry(ZipEntry(n))
                z.write(c.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
    }

    /** Text of each page as lines of words (empty list for pages without a text layer). */
    private fun pdfLines(pdf: File, progress: (Int, Int) -> Unit): List<List<List<WordCollector.Word>>> =
        PDDocument.load(pdf).use { doc ->
            val n = doc.numberOfPages
            List(n) { i -> progress(i, n); try { WordCollector.pageLines(doc, i) } catch (_: Exception) { emptyList() } }
        }

    /** Returns false when the PDF has no text at all (a scanned document). */
    fun pdfToDocx(pdf: File, out: File, progress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
        val pages = pdfLines(pdf, progress)
        if (pages.all { it.isEmpty() }) return false
        val body = StringBuilder()
        pages.forEachIndexed { pi, lines ->
            if (pi > 0) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            var lastBottom = -1f
            for (ws in lines) {
                val text = ws.joinToString(" ") { it.text }.trim()
                if (text.isEmpty()) continue
                val top = ws.minOf { it.box.top }
                val h = ws.maxOf { it.box.height() }
                // blank line where the PDF had a gap
                if (lastBottom >= 0 && top - lastBottom > h * 1.2f) body.append("<w:p/>")
                lastBottom = ws.maxOf { it.box.bottom }
                val sz = (h * 1.6f).toInt().coerceIn(16, 72)  // half-points
                val rtl = isRtl(text)
                body.append("<w:p><w:pPr>")
                if (rtl) body.append("<w:bidi/><w:jc w:val=\"right\"/>")
                body.append("<w:spacing w:after=\"40\"/></w:pPr><w:r><w:rPr>")
                if (rtl) body.append("<w:rtl/>")
                body.append("<w:sz w:val=\"$sz\"/><w:szCs w:val=\"$sz\"/></w:rPr><w:t xml:space=\"preserve\">")
                body.append(esc(text)).append("</w:t></w:r></w:p>")
            }
        }
        writeDocx(body.toString(), out)
        return true
    }

    private fun writeDocx(body: String, out: File) {
        val document = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body>$body<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1134" w:right="1134" w:bottom="1134" w:left="1134" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr></w:body></w:document>"""
        zipOut(out, linkedMapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
            "word/document.xml" to document,
        ))
    }

    /** A simple Word file: a bold title then one paragraph per item. */
    fun textToDocx(title: String, paras: List<String>, out: File) {
        val body = StringBuilder()
        fun para(t: String, bold: Boolean, sz: Int) {
            val rtl = isRtl(t)
            body.append("<w:p><w:pPr>")
            if (rtl) body.append("<w:bidi/><w:jc w:val=\"right\"/>")
            body.append("<w:spacing w:after=\"160\"/></w:pPr><w:r><w:rPr>")
            if (bold) body.append("<w:b/><w:bCs/>")
            if (rtl) body.append("<w:rtl/>")
            body.append("<w:sz w:val=\"$sz\"/><w:szCs w:val=\"$sz\"/></w:rPr><w:t xml:space=\"preserve\">").append(esc(t)).append("</w:t></w:r></w:p>")
        }
        para(title, true, 32)
        for (p in paras) if (p.isNotBlank()) para(p.trim(), false, 24)
        writeDocx(body.toString(), out)
    }

    private fun colName(i: Int): String {
        var n = i + 1; val sb = StringBuilder()
        while (n > 0) { val r = (n - 1) % 26; sb.insert(0, ('A' + r)); n = (n - 1) / 26 }
        return sb.toString()
    }

    /** Splits a text line into cells where the words are far apart. */
    private fun cells(ws: List<WordCollector.Word>, rtl: Boolean): List<Pair<Float, String>> {
        val sorted = ws.sortedBy { it.box.left }
        val groups = ArrayList<ArrayList<WordCollector.Word>>()
        for (w in sorted) {
            val g = groups.lastOrNull()
            val gap = if (g == null) Float.MAX_VALUE else w.box.left - g.last().box.right
            if (g != null && gap < max(w.box.height(), 4f) * 1.0f) g += w else groups += arrayListOf(w)
        }
        val res = groups.map { g ->
            val ordered = if (rtl) g.reversed() else g
            Pair(g.first().box.left, ordered.joinToString(" ") { it.text })
        }
        return if (rtl) res.reversed() else res
    }

    /** Each PDF page becomes a sheet; columns follow the horizontal gaps between words. */
    fun pdfToXlsx(pdf: File, out: File, progress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
        val pages = pdfLines(pdf, progress)
        if (pages.all { it.isEmpty() }) return false
        val files = linkedMapOf<String, String>()
        val sheetsXml = StringBuilder(); val relsXml = StringBuilder(); val types = StringBuilder()
        var sheetNo = 0
        pages.forEachIndexed { pi, lines ->
            if (lines.isEmpty() && pages.size > 1) return@forEachIndexed
            sheetNo++
            val allText = lines.flatten().joinToString(" ") { it.text }
            val rtl = isRtl(allText)
            // column anchors: cluster the x positions of cell starts
            val rows = lines.map { cells(it, isRtl(it.joinToString(" ") { w -> w.text })) }
            val anchors = ArrayList<Float>()
            for (r in rows) for ((x, _) in r) if (anchors.none { kotlin.math.abs(it - x) < 12f }) anchors += x
            anchors.sort()
            val sb = StringBuilder()
            rows.forEachIndexed { ri, r ->
                sb.append("<row r=\"${ri + 1}\">")
                val used = HashSet<Int>()
                for ((x, t) in r) {
                    var ci = anchors.indexOfFirst { kotlin.math.abs(it - x) < 12f }.coerceAtLeast(0)
                    if (rtl) ci = anchors.size - 1 - ci
                    while (ci in used) ci++
                    used += ci
                    val ref = colName(ci) + (ri + 1)
                    val num = t.replace(",", "").trim()
                    if (num.matches(Regex("-?\\d+(\\.\\d+)?")) && num.length < 15)
                        sb.append("<c r=\"$ref\"><v>$num</v></c>")
                    else sb.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(t)}</t></is></c>")
                }
                sb.append("</row>")
            }
            files["xl/worksheets/sheet$sheetNo.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0"${if (rtl) " rightToLeft=\"1\"" else ""}/></sheetViews><sheetData>$sb</sheetData></worksheet>"""
            sheetsXml.append("<sheet name=\"${esc("Page ${pi + 1}")}\" sheetId=\"$sheetNo\" r:id=\"rId$sheetNo\"/>")
            relsXml.append("<Relationship Id=\"rId$sheetNo\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet$sheetNo.xml\"/>")
            types.append("<Override PartName=\"/xl/worksheets/sheet$sheetNo.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
        }
        val stylesId = sheetNo + 1
        relsXml.append("<Relationship Id=\"rId$stylesId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>")
        val all = linkedMapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>$types</Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>$sheetsXml</sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$relsXml</Relationships>""",
            "xl/styles.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/></cellXfs></styleSheet>""",
        )
        all.putAll(files)
        zipOut(out, all)
        return true
    }

    /** Plain text of the whole PDF (for the summary). */
    fun pdfText(pdf: File): String = PDDocument.load(pdf).use { doc ->
        com.tom_roush.pdfbox.text.PDFTextStripper().apply { sortByPosition = true }.getText(doc)
    }
}
