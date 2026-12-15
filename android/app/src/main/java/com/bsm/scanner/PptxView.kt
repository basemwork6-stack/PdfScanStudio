package com.bsm.scanner

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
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
import org.w3c.dom.Element
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.min

/**
 * Shows a PowerPoint file (.pptx) by drawing each slide into a PDF page: backgrounds, shapes with
 * their fills and outlines, pictures, text boxes (sizes, colours, bold, alignment, right-to-left)
 * and tables, at the positions they have on the slide.
 */
object PptxView {
    private const val EMU = 12700f   // EMU per point

    private class Xf(val x: Float, val y: Float, val w: Float, val h: Float)

    private class Ctx(val zip: ZipFile, val theme: Map<String, Int>, val typeface: Typeface)

    // ------------------------------------------------------------------ xml helpers
    private fun ZipFile.bytes(name: String): ByteArray? = getEntry(name.removePrefix("/"))?.let { e -> getInputStream(e).use { it.readBytes() } }

    private fun xml(b: ByteArray): Element = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
        .newDocumentBuilder().parse(b.inputStream()).documentElement

    private val Element.local: String get() = tagName.substringAfter(':')

    private fun Element.kids(name: String? = null): List<Element> {
        val out = ArrayList<Element>()
        val nl = childNodes
        for (i in 0 until nl.length) { val n = nl.item(i); if (n is Element && (name == null || n.local == name)) out += n }
        return out
    }

    private fun Element.kid(name: String): Element? = kids(name).firstOrNull()
    private fun Element.path(vararg names: String): Element? { var e: Element? = this; for (n in names) e = e?.kid(n); return e }
    private fun Element.att(name: String): String? = getAttribute(name).ifEmpty { null }

    private fun rels(zip: ZipFile, part: String): Map<String, String> {
        val dir = part.substringBeforeLast('/', "")
        val relPath = (if (dir.isEmpty()) "" else "$dir/") + "_rels/" + part.substringAfterLast('/') + ".rels"
        val b = zip.bytes(relPath) ?: return emptyMap()
        return xml(b).kids("Relationship").associate { r ->
            val t = r.att("Target") ?: ""
            (r.att("Id") ?: "") to if (t.startsWith("/")) t.removePrefix("/") else normalise("$dir/$t")
        }
    }

    private fun normalise(path: String): String {
        val parts = ArrayList<String>()
        for (s in path.split('/')) when (s) { "", "." -> {}; ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); else -> parts += s }
        return parts.joinToString("/")
    }

    // ------------------------------------------------------------------ colours
    private fun theme(zip: ZipFile, master: String?): Map<String, Int> {
        val m = HashMap<String, Int>()
        val t = master?.let { rels(zip, it).values.firstOrNull { p -> p.contains("theme/") } } ?: "ppt/theme/theme1.xml"
        val root = zip.bytes(t)?.let { xml(it) } ?: return m
        val scheme = root.path("themeElements", "clrScheme") ?: return m
        for (c in scheme.kids()) {
            val v = c.kid("srgbClr")?.att("val") ?: c.kid("sysClr")?.att("lastClr") ?: continue
            m[c.local] = parse(v)
        }
        m["tx1"] = m["dk1"] ?: Color.BLACK; m["bg1"] = m["lt1"] ?: Color.WHITE
        m["tx2"] = m["dk2"] ?: Color.DKGRAY; m["bg2"] = m["lt2"] ?: Color.LTGRAY
        return m
    }

    private fun parse(hex: String): Int = try { (0xFF000000.toInt()) or hex.toInt(16) } catch (_: Exception) { Color.BLACK }

    /** Colour of a fill element (solidFill etc.), with lumMod/lumOff/alpha applied roughly. */
    private fun colour(fill: Element?, c: Ctx): Int? {
        val e = fill?.kids()?.firstOrNull() ?: return null
        var col = when (e.local) {
            "srgbClr" -> parse(e.att("val") ?: return null)
            "schemeClr" -> c.theme[e.att("val") ?: ""] ?: Color.BLACK
            "sysClr" -> parse(e.att("lastClr") ?: "000000")
            "prstClr" -> when (e.att("val")) { "white" -> Color.WHITE; "red" -> Color.RED; "blue" -> Color.BLUE; else -> Color.BLACK }
            else -> return null
        }
        for (m in e.kids()) {
            val v = (m.att("val")?.toFloatOrNull() ?: continue) / 100000f
            col = when (m.local) {
                "lumMod" -> Color.rgb((Color.red(col) * v).toInt().coerceIn(0, 255), (Color.green(col) * v).toInt().coerceIn(0, 255), (Color.blue(col) * v).toInt().coerceIn(0, 255))
                "lumOff" -> Color.rgb((Color.red(col) + 255 * v).toInt().coerceIn(0, 255), (Color.green(col) + 255 * v).toInt().coerceIn(0, 255), (Color.blue(col) + 255 * v).toInt().coerceIn(0, 255))
                "tint" -> Color.rgb((255 - (255 - Color.red(col)) * v).toInt(), (255 - (255 - Color.green(col)) * v).toInt(), (255 - (255 - Color.blue(col)) * v).toInt())
                "shade" -> Color.rgb((Color.red(col) * v).toInt(), (Color.green(col) * v).toInt(), (Color.blue(col) * v).toInt())
                "alpha" -> (col and 0xFFFFFF) or ((255 * v).toInt().coerceIn(0, 255) shl 24)
                else -> col
            }
        }
        return col
    }

    private fun solid(parent: Element?, c: Ctx): Int? = parent?.kid("solidFill")?.let { colour(it, c) }

    // ------------------------------------------------------------------ placeholders
    private class Holder(val xf: Xf?, val sp: Element)

    private fun placeholders(zip: ZipFile, part: String?): List<Pair<Element, Holder>> {
        if (part == null) return emptyList()
        val root = zip.bytes(part)?.let { xml(it) } ?: return emptyList()
        val tree = root.path("cSld", "spTree") ?: return emptyList()
        return tree.kids("sp").mapNotNull { sp ->
            val ph = sp.path("nvSpPr", "nvPr", "ph") ?: return@mapNotNull null
            ph to Holder(xfrm(sp.path("spPr", "xfrm")), sp)
        }
    }

    private fun matchHolder(ph: Element, list: List<Pair<Element, Holder>>): Holder? {
        val type = ph.att("type") ?: "body"; val idx = ph.att("idx")
        fun norm(t: String) = when (t) { "ctrTitle" -> "title"; "subTitle" -> "body"; else -> t }
        return list.firstOrNull { (p, _) -> idx != null && p.att("idx") == idx }?.second
            ?: list.firstOrNull { (p, _) -> norm(p.att("type") ?: "body") == norm(type) }?.second
    }

    private fun xfrm(e: Element?): Xf? {
        val off = e?.kid("off") ?: return null; val ext = e.kid("ext") ?: return null
        return Xf((off.att("x")?.toFloatOrNull() ?: 0f) / EMU, (off.att("y")?.toFloatOrNull() ?: 0f) / EMU,
            (ext.att("cx")?.toFloatOrNull() ?: 0f) / EMU, (ext.att("cy")?.toFloatOrNull() ?: 0f) / EMU)
    }

    // ------------------------------------------------------------------ main
    fun toPdf(src: File, out: File) {
        ZipFile(src).use { zip ->
            val pres = xml(zip.bytes("ppt/presentation.xml") ?: throw IllegalArgumentException("not a presentation"))
            val sz = pres.kid("sldSz")
            val pw = (sz?.att("cx")?.toFloatOrNull() ?: 9144000f) / EMU
            val ph = (sz?.att("cy")?.toFloatOrNull() ?: 6858000f) / EMU
            val presRels = rels(zip, "ppt/presentation.xml")
            val slides = pres.kid("sldIdLst")?.kids("sldId")?.mapNotNull { presRels[it.att("r:id") ?: ""] } ?: emptyList()
            val tf = try { FontUtil.typeface(FontUtil.CLAUDE) } catch (_: Exception) { Typeface.DEFAULT }
            val doc = PdfDocument()
            try {
                // pages are drawn at a fixed size, keeping the slide's proportions
                val k = min(842f / pw, 842f / ph).coerceAtMost(1f).let { if (pw > 842f || ph > 842f) it else 1f }
                for ((i, part) in slides.withIndex()) {
                    val page = doc.startPage(PdfDocument.PageInfo.Builder((pw * k).toInt(), (ph * k).toInt(), i + 1).create())
                    val cv = page.canvas
                    cv.save(); cv.scale(k, k)
                    try { drawSlide(zip, part, pw, ph, cv, tf) } catch (e: Exception) { android.util.Log.w("BSM", "slide ${i + 1}", e) }
                    cv.restore()
                    doc.finishPage(page)
                }
                if (slides.isEmpty()) doc.finishPage(doc.startPage(PdfDocument.PageInfo.Builder(pw.toInt(), ph.toInt(), 1).create()))
                FileOutputStream(out).use { doc.writeTo(it) }
            } finally { doc.close() }
        }
    }

    private fun drawSlide(zip: ZipFile, part: String, pw: Float, ph: Float, cv: Canvas, tf: Typeface) {
        val root = xml(zip.bytes(part) ?: return)
        val sr = rels(zip, part)
        val layout = sr.values.firstOrNull { it.contains("slideLayouts/") }
        val master = layout?.let { rels(zip, it).values.firstOrNull { p -> p.contains("slideMasters/") } }
        val c = Ctx(zip, theme(zip, master), tf)
        val layHolders = placeholders(zip, layout); val masHolders = placeholders(zip, master)

        // background: slide, then layout, then master
        cv.drawColor(Color.WHITE)
        for (p in listOf(part, layout, master)) {
            if (p == null) continue
            val r = zip.bytes(p)?.let { xml(it) } ?: continue
            val bg = r.path("cSld", "bg") ?: continue
            val pr = bg.kid("bgPr")
            val col = solid(pr, c) ?: bg.kid("bgRef")?.let { colour(it, c) }
            if (col != null) { cv.drawColor(col); break }
            val blip = pr?.path("blipFill", "blip")?.att("r:embed")
            if (blip != null) { drawImage(zip, rels(zip, p)[blip], RectF(0f, 0f, pw, ph), cv); break }
        }
        // the master's and layout's own pictures and shapes (logos, bars) under the slide
        for (p in listOf(master, layout)) {
            if (p == null) continue
            if (p == layout && root.att("showMasterSp") == "0") continue
            val r = zip.bytes(p)?.let { xml(it) } ?: continue
            val tree = r.path("cSld", "spTree") ?: continue
            drawTree(tree, rels(zip, p), c, cv, emptyList(), emptyList(), decoOnly = true)
        }
        val tree = root.path("cSld", "spTree") ?: return
        drawTree(tree, sr, c, cv, layHolders, masHolders, decoOnly = false)
    }

    private fun drawTree(tree: Element, rel: Map<String, String>, c: Ctx, cv: Canvas,
                         lay: List<Pair<Element, Holder>>, mas: List<Pair<Element, Holder>>, decoOnly: Boolean) {
        for (e in tree.kids()) {
            when (e.local) {
                "sp" -> {
                    val ph = e.path("nvSpPr", "nvPr", "ph")
                    if (decoOnly && ph != null) continue   // empty placeholders of the layout are not shown
                    val inherit = ph?.let { matchHolder(it, lay) ?: matchHolder(it, mas) }
                    val masterHolder = ph?.let { matchHolder(it, mas) }
                    val xf = xfrm(e.path("spPr", "xfrm")) ?: inherit?.xf ?: masterHolder?.xf ?: continue
                    drawShape(e, xf, c, cv, ph, inherit?.sp ?: masterHolder?.sp)
                }
                "pic" -> {
                    val xf = xfrm(e.path("spPr", "xfrm")) ?: continue
                    val id = e.path("blipFill", "blip")?.att("r:embed") ?: continue
                    drawImage(c.zip, rel[id], RectF(xf.x, xf.y, xf.x + xf.w, xf.y + xf.h), cv)
                }
                "grpSp" -> {
                    val g = e.path("grpSpPr", "xfrm")
                    val off = xfrm(g); val ch = g?.let { gx ->
                        val o = gx.kid("chOff"); val x = gx.kid("chExt")
                        if (o == null || x == null) null else Xf((o.att("x")?.toFloatOrNull() ?: 0f) / EMU, (o.att("y")?.toFloatOrNull() ?: 0f) / EMU,
                            (x.att("cx")?.toFloatOrNull() ?: 1f) / EMU, (x.att("cy")?.toFloatOrNull() ?: 1f) / EMU)
                    }
                    cv.save()
                    if (off != null && ch != null && ch.w > 0 && ch.h > 0) {
                        cv.translate(off.x, off.y); cv.scale(off.w / ch.w, off.h / ch.h); cv.translate(-ch.x, -ch.y)
                    }
                    drawTree(e, rel, c, cv, lay, mas, decoOnly)
                    cv.restore()
                }
                "graphicFrame" -> {
                    if (decoOnly) continue
                    val xf = xfrm(e.kid("xfrm")) ?: continue
                    val tbl = e.path("graphic", "graphicData", "tbl") ?: continue
                    drawTable(tbl, xf, c, cv)
                }
            }
        }
    }

    private fun drawImage(zip: ZipFile, path: String?, r: RectF, cv: Canvas) {
        val b = path?.let { zip.bytes(it) } ?: return
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1
        while (max(o.outWidth, o.outHeight) / s > 2000) s *= 2
        val bmp = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return
        cv.drawBitmap(bmp, null, r, Paint(Paint.FILTER_BITMAP_FLAG))
        bmp.recycle()
    }

    private fun drawShape(sp: Element, xf: Xf, c: Ctx, cv: Canvas, ph: Element?, inherited: Element?) {
        val spPr = sp.kid("spPr")
        val geom = spPr?.kid("prstGeom")?.att("prst") ?: "rect"
        val r = RectF(xf.x, xf.y, xf.x + xf.w, xf.y + xf.h)
        val fill = if (spPr?.kid("noFill") != null) null else solid(spPr, c) ?: sp.path("style", "fillRef")?.takeIf { spPr?.kid("noFill") == null && ph == null }?.let { colour(it, c) }
        val ln = spPr?.kid("ln")
        val lineCol = if (ln?.kid("noFill") != null) null else solid(ln, c) ?: sp.path("style", "lnRef")?.takeIf { ph == null && ln?.kid("noFill") == null }?.let { colour(it, c) }
        val lw = (ln?.att("w")?.toFloatOrNull() ?: 9525f) / EMU
        fun shape(p: Paint) = when (geom) {
            "ellipse" -> cv.drawOval(r, p)
            "roundRect" -> cv.drawRoundRect(r, min(r.width(), r.height()) * 0.17f, min(r.width(), r.height()) * 0.17f, p)
            "line", "straightConnector1" -> cv.drawLine(r.left, r.top, r.right, r.bottom, p)
            else -> cv.drawRect(r, p)
        }
        if (fill != null && geom != "line" && geom != "straightConnector1") shape(Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill })
        if (lineCol != null) shape(Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lineCol; style = Paint.Style.STROKE; strokeWidth = max(0.5f, lw) })
        val body = sp.kid("txBody") ?: return
        val type = ph?.att("type")
        val defSize = when (type) { "title", "ctrTitle" -> 36f; "subTitle" -> 22f; null -> 18f; else -> 20f }
        val bullets = ph != null && (type == null || type == "body" || type == "obj")
        drawText(body, r, c, cv, defSize, bullets, inherited?.kid("txBody"), type == "title" || type == "ctrTitle")
    }

    private fun drawText(body: Element, r: RectF, c: Ctx, cv: Canvas, defSize: Float, bullets: Boolean, inherited: Element?, titleLike: Boolean) {
        val bp = body.kid("bodyPr")
        val ib = inherited?.kid("bodyPr")
        val l = (bp?.att("lIns") ?: ib?.att("lIns"))?.toFloatOrNull()?.div(EMU) ?: 7.2f
        val rr = (bp?.att("rIns") ?: ib?.att("rIns"))?.toFloatOrNull()?.div(EMU) ?: 7.2f
        val t = (bp?.att("tIns") ?: ib?.att("tIns"))?.toFloatOrNull()?.div(EMU) ?: 3.6f
        val b = (bp?.att("bIns") ?: ib?.att("bIns"))?.toFloatOrNull()?.div(EMU) ?: 3.6f
        val anchor = bp?.att("anchor") ?: ib?.att("anchor") ?: if (titleLike) "ctr" else "t"
        val scale = bp?.kid("normAutofit")?.att("fontScale")?.toFloatOrNull()?.div(100000f) ?: 1f
        val w = max(1, (r.width() - l - rr).toInt())
        val layouts = ArrayList<StaticLayout>()
        val inhLvl = inherited?.path("lstStyle", "lvl1pPr")
        for (p in body.kids("p")) {
            val ppr = p.kid("pPr")
            val sb = SpannableStringBuilder()
            val lvl = ppr?.att("lvl")?.toIntOrNull() ?: 0
            val rtl = ppr?.att("rtl") == "1"
            var firstSize = 0f
            for (run in p.kids()) {
                val text = when (run.local) { "r", "fld" -> run.kid("t")?.textContent ?: ""; "br" -> "\n"; else -> continue }
                val rp = run.kid("rPr")
                val st = sb.length
                sb.append(text)
                val en = sb.length
                if (en == st) continue
                val size = ((rp?.att("sz") ?: p.kid("endParaRPr")?.att("sz") ?: inhLvl?.kid("defRPr")?.att("sz"))?.toFloatOrNull()?.div(100f) ?: defSize) * scale
                if (firstSize == 0f) firstSize = size
                sb.setSpan(AbsoluteSizeSpan(size.toInt().coerceIn(4, 200)), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val bold = rp?.att("b") == "1"; val italic = rp?.att("i") == "1"
                val style = when { bold && italic -> Typeface.BOLD_ITALIC; bold -> Typeface.BOLD; italic -> Typeface.ITALIC; else -> -1 }
                if (style >= 0) sb.setSpan(StyleSpan(style), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (rp?.att("u") != null && rp.att("u") != "none") sb.setSpan(UnderlineSpan(), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                (solid(rp, c) ?: solid(inhLvl?.kid("defRPr"), c))?.let { sb.setSpan(ForegroundColorSpan(it), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            }
            val noBullet = ppr?.kid("buNone") != null
            val bu = ppr?.kid("buChar")?.att("char")
            if (sb.isNotBlank() && !noBullet && (bu != null || bullets)) {
                sb.insert(0, (bu ?: "•") + " ")
                sb.setSpan(AbsoluteSizeSpan((if (firstSize > 0) firstSize else defSize).toInt()), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (sb.isEmpty()) sb.append(" ").setSpan(AbsoluteSizeSpan(((p.kid("endParaRPr")?.att("sz")?.toFloatOrNull()?.div(100f)) ?: defSize).toInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val algn = ppr?.att("algn") ?: inhLvl?.att("algn") ?: if (titleLike && anchor == "ctr" && bp == null) "ctr" else null
            val isRtl = rtl || hasRtl(sb)
            val al = when (algn) {
                "ctr" -> Layout.Alignment.ALIGN_CENTER
                "r" -> if (isRtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
                "l" -> if (isRtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
                else -> Layout.Alignment.ALIGN_NORMAL
            }
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = c.typeface; textSize = defSize * scale; color = c.theme["tx1"] ?: Color.BLACK }
            val indent = lvl * 24f
            layouts += StaticLayout.Builder.obtain(sb, 0, sb.length, paint, max(1, (w - indent).toInt()))
                .setAlignment(al)
                .setTextDirection(if (isRtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setLineSpacing(0f, 1f).setIncludePad(false).build()
        }
        val total = layouts.sumOf { it.height }.toFloat()
        val avail = r.height() - t - b
        var y = when (anchor) { "ctr" -> r.top + t + (avail - total) / 2; "b" -> r.bottom - b - total; else -> r.top + t }
        cv.save()
        for (sl in layouts) {
            cv.save(); cv.translate(r.left + l, y); sl.draw(cv); cv.restore()
            y += sl.height
        }
        cv.restore()
    }

    private fun hasRtl(s: CharSequence): Boolean = s.any {
        val d = Character.getDirectionality(it)
        d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    }

    private fun drawTable(tbl: Element, xf: Xf, c: Ctx, cv: Canvas) {
        val cols = tbl.kid("tblGrid")?.kids("gridCol")?.map { (it.att("w")?.toFloatOrNull() ?: 0f) / EMU } ?: return
        val rtl = tbl.kid("tblPr")?.att("rtl") == "1"
        val line = Paint().apply { color = 0xFF999999.toInt(); style = Paint.Style.STROKE; strokeWidth = 0.75f }
        var y = xf.y
        for ((ri, tr) in tbl.kids("tr").withIndex()) {
            val h = (tr.att("h")?.toFloatOrNull() ?: 370840f) / EMU
            var ci = 0
            var x = if (rtl) xf.x + xf.w else xf.x
            for (tc in tr.kids("tc")) {
                val span = tc.att("gridSpan")?.toIntOrNull() ?: 1
                if (tc.att("hMerge") == "1" || tc.att("vMerge") == "1") { val ww = cols.drop(ci).take(span).sum(); x += if (rtl) -ww else ww; ci += span; continue }
                val cw = cols.drop(ci).take(span).sum()
                val cr = if (rtl) RectF(x - cw, y, x, y + h) else RectF(x, y, x + cw, y + h)
                val fill = solid(tc.kid("tcPr"), c) ?: if (ri == 0) c.theme["accent1"] else if (ri % 2 == 0) 0xFFE9EBF5.toInt() else 0xFFCFD5EA.toInt()
                cv.drawRect(cr, Paint().apply { color = fill ?: Color.WHITE })
                cv.drawRect(cr, line)
                tc.kid("txBody")?.let { drawText(it, cr, c, cv, 14f, false, null, false) }
                x += if (rtl) -cw else cw
                ci += span
            }
            y += h
        }
    }
}
