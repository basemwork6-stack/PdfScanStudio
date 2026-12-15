package com.bsm.scanner

import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.text.Normalizer
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Reads positioned words (with font, size, bold, colour), ruling lines, filled boxes and pictures from PDF pages. */
object PdfExtract {

    fun page(doc: PDDocument, index: Int, images: Boolean = true): DocLayout.Page {
        val p = doc.getPage(index)
        val cb = p.cropBox
        val rot = ((p.rotation % 360) + 360) % 360
        val (w, h) = if (rot == 90 || rot == 270) cb.height to cb.width else cb.width to cb.height
        val g = GfxCollector(p, images)
        var holes: List<DocLayout.Word> = emptyList()
        if (rot == 0) try { g.processPage(p) } catch (_: Throwable) {}
        val words = try {
            // table lines between letters also separate words (cells written without spaces)
            val s = StyledStripper(g.rules.filter { !it.horizontal && it.x1 - it.x0 <= 3f })
            s.startPage = index + 1; s.endPage = index + 1
            s.getText(doc)
            holes = if (rot == 0) s.holeWords else emptyList()
            s.words
        } catch (_: Throwable) { arrayListOf() }
        return DocLayout.Page(w, h, words, g.rules, g.fills, g.pics, holes)
    }

    private val boldName = Regex("(?i)bold|black|heavy|semibold|demi|extrabold")
    private val italicName = Regex("(?i)italic|oblique")

    private class Ch(val tp: TextPosition, val color: Int, val mode: Int) {
        val x0 = tp.xDirAdj; val x1 = tp.xDirAdj + tp.widthDirAdj; val base = tp.yDirAdj
        val u: String = tp.unicode ?: ""
        // the scale of the full text matrix includes the page transform (Chrome PDFs draw at 0.75)
        val size: Float = abs(tp.yScale).let { if (it in 2f..300f) it else tp.fontSizeInPt.let { f -> if (f < 2f || f > 300f) tp.heightDir / 0.7f else f } }.coerceIn(3f, 200f)
        val arabic = DocLayout.hasArabic(u)
        val mark = u.isNotEmpty() && u.all { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
        /** Stretch glyphs (kashida) some programs map to control characters: they join letters, no text. */
        val kashida = u.isNotEmpty() && u.all { it.code < 0x20 || it == '\u0640' }
    }

    /**
     * Collects every drawn character with its colour and mode, then builds words itself from the
     * positions: Arabic words are read right to left, so the text comes out in reading order
     * whatever order the PDF stored it in.
     */
    private class StyledStripper(private val walls: List<DocLayout.Rule> = emptyList()) : PDFTextStripper() {
        val chars = ArrayList<Ch>()

        init {
            sortByPosition = true; suppressDuplicateOverlappingText = false
            // the text stripper ignores colours by default
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColor())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorN())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor())
            addOperator(com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor())
        }

        override fun processTextPosition(text: TextPosition) {
            val gs = graphicsState
            val col = try { gs.nonStrokingColor.toRGB() } catch (_: Throwable) { 0 }
            val mode = try { gs.textState.renderingMode } catch (_: Throwable) { RenderingMode.FILL }
            chars += Ch(text, col, when (mode) { RenderingMode.NEITHER, RenderingMode.NEITHER_CLIP -> 1; RenderingMode.FILL_STROKE, RenderingMode.FILL_STROKE_CLIP -> 2; else -> 0 })
        }

        /** Letters drawn with no text behind them (see [DocLayout.Page.holes]). */
        private class Hole(val x0: Float, val x1: Float, val base: Float, val size: Float, val color: Int, val blank: Boolean)
        private val holes = ArrayList<Hole>()

        override fun showGlyph(m: com.tom_roush.pdfbox.util.Matrix, font: com.tom_roush.pdfbox.pdmodel.font.PDFont, code: Int, unicode: String?, disp: com.tom_roush.pdfbox.util.Vector) {
            // the text stripper drops these silently (only simple fonts fall back to the code)
            if (font !is com.tom_roush.pdfbox.pdmodel.font.PDSimpleFont) try {
                if (font.toUnicode(code) == null) {
                    val mode = graphicsState.textState.renderingMode
                    if (mode != RenderingMode.NEITHER && mode != RenderingMode.NEITHER_CLIP) {
                        val cb = currentPage.cropBox
                        val size = m.scalingFactorY
                        val x = m.translateX - cb.lowerLeftX
                        val wd = disp.x * m.scalingFactorX
                        val col = try { graphicsState.nonStrokingColor.toRGB() } catch (_: Throwable) { 0 }
                        // a glyph with no outline is a space
                        val blank = try { font.getHeight(code) < 1f } catch (_: Throwable) { false }
                        if (size in 2f..300f) holes += Hole(x, x + max(wd, size * 0.1f), cb.upperRightY - m.translateY, size, col, blank)
                    }
                }
            } catch (_: Throwable) {}
            super.showGlyph(m, font, code, unicode, disp)
        }

        /** The holes joined into words: letters close together on one baseline, split at spaces and table lines. */
        val holeWords: List<DocLayout.Word> get() {
            val lines = ArrayList<ArrayList<Hole>>()
            for (c in holes.sortedWith(compareBy({ it.base }, { it.x0 }))) {
                val l = lines.lastOrNull { l -> abs(l[0].base - c.base) < 0.3f * min(l[0].size, c.size) }
                if (l != null) l += c else lines += arrayListOf(c)
            }
            val out = ArrayList<DocLayout.Word>()
            fun emit(g: List<Hole>) {
                if (g.isEmpty()) return
                val size = g.map { it.size }.sorted()[g.size / 2]
                val base = g.map { it.base }.sorted()[g.size / 2]
                out += DocLayout.Word("", g.minOf { it.x0 }, base - size * 0.85f, g.maxOf { it.x1 }, base + size * 0.25f, base,
                    size, false, false, g.groupBy { it.color }.maxByOrNull { it.value.size }!!.key, "")
            }
            for (l in lines) {
                l.sortBy { it.x0 }
                var cur = ArrayList<Hole>()
                for (c in l) {
                    if (c.blank) { emit(cur); cur = ArrayList(); continue }
                    val p = cur.lastOrNull()
                    val wall = p != null && walls.any { r -> val x = (r.x0 + r.x1) / 2; x > p.x1 - 1f && x < c.x0 + 1f && r.y0 < c.base && r.y1 > c.base - c.size * 0.5f }
                    if (p != null && (wall || c.x0 - p.x1 > 0.3f * c.size)) { emit(cur); cur = ArrayList() }
                    cur += c
                }
                emit(cur)
            }
            return out
        }

        val words: List<DocLayout.Word> get() {
            // drop the copies some programs draw for fake bold / shadows
            val seen = HashSet<String>()
            // control characters are stretch glyphs (kashida) in some PDFs: not text, not spaces
            val cs = chars.filter { c -> c.u.isNotEmpty() && seen.add("${c.u}|${(c.x0 * 2).toInt()}|${(c.base * 2).toInt()}") }
            // lines by baseline
            val lines = ArrayList<ArrayList<Ch>>()
            for (c in cs.sortedWith(compareBy({ it.base }, { it.x0 }))) {
                val l = lines.lastOrNull { l -> abs(l[0].base - c.base) < 0.3f * min(l[0].size, c.size) }
                if (l != null && lines.indexOf(l) >= lines.size - 4) l += c else lines += arrayListOf(c)
            }
            val out = ArrayList<DocLayout.Word>()
            for (l in lines) {
                l.sortBy { it.x0 }
                // with real space characters, only clearly wide gaps split words (justified text stretches letters)
                val spaced = l.count { it.u.isBlank() && !it.kashida } >= 1
                val lsize = l.map { it.size }.sorted()[l.size / 2]
                val split = if (spaced) 0.55f * lsize else gapThreshold(l, lsize)
                var cur = ArrayList<Ch>()
                val lineRtl = l.any { it.arabic } && l.count { it.arabic } >= l.count { c -> c.u.any { it.isLetter() } && !c.arabic }
                fun wall(a: Ch, b: Ch) = walls.any { r -> val x = (r.x0 + r.x1) / 2
                    x > a.x1 - 1f && x < b.x0 + 1f && r.y0 < a.base && r.y1 > a.base - a.size * 0.5f }
                for (c in l) {
                    if (c.kashida) { if (cur.isNotEmpty()) cur += c; continue }
                    if (c.u.isBlank()) { if (cur.isNotEmpty()) { out += word(cur, lineRtl); cur = ArrayList() }; continue }
                    val p = cur.lastOrNull { !it.mark }
                    // where Arabic meets digits or Latin letters, even a small gap starts a new word
                    val scriptChange = p != null && !c.mark && ((p.arabic != c.arabic && (ltrChar(p) || ltrChar(c)) && c.x0 - p.x1 > 0.06f * lsize) ||
                        // an amount right against a currency code (8,474,336.52SAR): two cells
                        (digitChar(p) != digitChar(c) && latinChar(p) != latinChar(c) && (latinChar(p) || latinChar(c)) && c.x0 - p.x1 > 0.1f * lsize))
                    if (p != null && !c.mark && (scriptChange || wall(p, c) || c.x0 - p.x1 > split * min(p.size, c.size) / lsize || abs(c.size - p.size) > 0.3f * p.size)) { out += word(cur, lineRtl); cur = ArrayList() }
                    cur += c
                }
                if (cur.isNotEmpty()) out += word(cur, lineRtl)
            }
            return out
        }

        /** Letter gaps vs word gaps of a line without space characters (justified text spreads letters too). */
        private fun gapThreshold(l: List<Ch>, size: Float): Float {
            val base = 0.17f * size
            val bases = l.filter { !it.mark && !it.kashida && it.u.isNotBlank() }
            val g = (1 until bases.size).map { bases[it].x0 - bases[it - 1].x1 }.filter { it > 0.03f * size }.sorted()
            if (g.size < 4) return base
            var best = -1.0; var cut = -1
            for (k in 1 until g.size) {
                val a = g.subList(0, k); val b = g.subList(k, g.size)
                val ma = a.average(); val mb = b.average()
                val v = a.size.toDouble() * b.size * (mb - ma) * (mb - ma)
                if (v > best) { best = v; cut = k }
            }
            val low = g.subList(0, cut); val high = g.subList(cut, g.size)
            if (high.average() < low.average() * 1.8 || low.average() < 0.08 * size) return base
            return max(base, (low.last() + high.first()) / 2)
        }

        private fun digitChar(c: Ch) = c.u.isNotEmpty() && c.u.all { it.isDigit() || it in ".,٫٬" }
        private fun latinChar(c: Ch) = c.u.any { it.isLetter() && !DocLayout.hasArabic(it.toString()) }
        private fun ltrChar(c: Ch) = c.u.any { it.isDigit() || (it.isLetter() && !DocLayout.hasArabic(it.toString())) }

        /** Digits and Latin words inside Arabic text are written left to right: put them back in that order. */
        private fun fixRuns(text: String): String {
            fun strong(ch: Char) = ch.isDigit() || (ch.isLetter() && !DocLayout.hasArabic(ch.toString()))
            val sb = StringBuilder(); var i = 0
            while (i < text.length) {
                if (!strong(text[i])) { sb.append(text[i]); i++; continue }
                var j = i
                // a run: strong left-to-right characters, with . , : / - between them
                while (j + 1 < text.length && (strong(text[j + 1]) || (text[j + 1] in ".,:/-_%" && j + 2 < text.length && strong(text[j + 2])))) j++
                sb.append(text.substring(i, j + 1).reversed()); i = j + 1
            }
            return sb.toString()
        }

        private val open = "([{<«"; private val close = ")]}>»"
        private fun mirror(ch: Char) = open.indexOf(ch).let { i -> if (i >= 0) close[i] else close.indexOf(ch).let { j -> if (j >= 0) open[j] else ch } }

        /**
         * Brackets in right-to-left text are drawn mirrored, so the PDF holds the shape seen, not the
         * character typed. Turn them back, except inside left-to-right runs (Latin, numbers).
         */
        private fun brackets(t: String, arabicWord: Boolean, lineRtl: Boolean): String {
            if (!lineRtl || t.none { it in open || it in close }) return t
            fun strong(ch: Char?) = ch != null && (ch.isDigit() || (ch.isLetter() && !DocLayout.hasArabic(ch.toString())))
            if (arabicWord) {
                // some programs store the typed character, others the mirrored shape: only fix words
                // whose brackets read backwards (a closing one first, or an opening one at the end)
                var depth = 0; var wrong = t.last() in open
                for (ch in t) { if (ch in open) depth++ else if (ch in close) { if (depth == 0) wrong = true else depth-- } }
                if (!wrong) return t
                return t.mapIndexed { i, ch ->
                    if ((ch in open || ch in close) && !(strong(t.getOrNull(i - 1)) && strong(t.getOrNull(i + 1)))) mirror(ch) else ch
                }.joinToString("")
            }
            // a Latin / number word: brackets at its edges belong to the right-to-left sentence
            val lead = t.takeWhile { it in open || it in close }; val trail = t.takeLastWhile { it in open || it in close }
            if (lead.isEmpty() && trail.isEmpty() || lead.length == t.length) return t
            val mid = t.substring(lead.length, t.length - trail.length)
            return trail.reversed().map { mirror(it) }.joinToString("") + mid + lead.reversed().map { mirror(it) }.joinToString("")
        }

        private fun word(all: List<Ch>, lineRtl: Boolean): DocLayout.Word {
            val cs = all.filter { !it.kashida }.ifEmpty { all }
            val rtl = cs.any { it.arabic }
            val ordered: List<Ch> = if (!rtl) cs else {
                // right to left; each mark (harakat, tanween) follows the letter it sits on
                val bases = cs.filter { !it.mark }.asReversed()
                val marks = cs.filter { it.mark }
                val attach = HashMap<Ch, ArrayList<Ch>>()
                for (m in marks) {
                    val mc = (m.x0 + m.x1) / 2
                    val b = bases.minByOrNull { b -> if (mc >= b.x0 && mc <= b.x1) 0f else min(abs(mc - b.x0), abs(mc - b.x1)) + 1f }
                    if (b != null) attach.getOrPut(b) { ArrayList() } += m
                }
                // a letter drawn with no width (some programs place ز or ر of a ligature this way)
                // sits where the next letter starts: it is read after that letter
                val bl = ArrayList(bases)
                var i = 0
                while (i < bl.size - 1) {
                    val c = bl[i]; val n = bl[i + 1]
                    if (c.arabic && c.x1 - c.x0 < 0.02f * c.size && n.x1 - n.x0 >= 0.02f * n.size && abs(c.x0 - n.x1) < 0.15f * c.size) { bl[i] = n; bl[i + 1] = c; i += 2 } else i++
                }
                bl.flatMap { listOf(it) + (attach[it] ?: emptyList()) }
            }
            var text = Normalizer.normalize(ordered.joinToString("") { it.u }, Normalizer.Form.NFKC)
            if (rtl) text = fixRuns(text)
            text = brackets(text, rtl, lineRtl)
            val size = cs.map { it.size }.sorted()[cs.size / 2]
            val x0 = all.minOf { it.x0 }; val x1 = all.maxOf { it.x1 }
            val base = cs.map { it.base }.sorted()[cs.size / 2]
            val c0 = cs.firstOrNull { it.u.isNotBlank() } ?: cs[0]
            val font = c0.tp.font
            val name = try { font.name ?: "" } catch (_: Throwable) { "" }
            val desc = try { font.fontDescriptor } catch (_: Throwable) { null }
            val bold = boldName.containsMatchIn(name) || (desc != null && (desc.isForceBold || desc.fontWeight >= 600f)) || c0.mode == 2
            val italic = italicName.containsMatchIn(name) || (desc != null && desc.isItalic)
            return DocLayout.Word(text.trim(), x0, base - size * 0.8f, x1, base + size * 0.22f, base, size, bold, italic, c0.color, name, c0.mode == 1)
        }
    }

    /** Collects straight lines, thin and filled rectangles, and pictures, in display coordinates. */
    private class GfxCollector(page: PDPage, private val images: Boolean) : PDFGraphicsStreamEngine(page) {
        val rules = ArrayList<DocLayout.Rule>()
        val fills = ArrayList<DocLayout.Fill>()
        val pics = ArrayList<DocLayout.Pic>()
        private val cb = page.cropBox
        private val pageArea = cb.width * cb.height
        private val segs = ArrayList<FloatArray>()
        private val rects = ArrayList<FloatArray>()
        private var cx = 0f; private var cy = 0f; private var sx = 0f; private var sy = 0f
        private val seen = IdentityHashMap<Any, Pair<ByteArray, String>?>()

        private fun dx(x: Float) = x - cb.lowerLeftX
        private fun dy(y: Float) = cb.upperRightY - y

        override fun appendRectangle(p0: PPoint, p1: PPoint, p2: PPoint, p3: PPoint) {
            val xs = floatArrayOf(p0.fx(), p1.fx(), p2.fx(), p3.fx()); val ys = floatArrayOf(p0.fy(), p1.fy(), p2.fy(), p3.fy())
            rects += floatArrayOf(dx(xs.min()), dy(ys.max()), dx(xs.max()), dy(ys.min()))
            cx = p0.fx(); cy = p0.fy(); sx = cx; sy = cy
        }

        override fun drawImage(pdImage: PDImage) {
            if (!images) return
            val m = graphicsState.currentTransformationMatrix
            val px = floatArrayOf(m.translateX, m.translateX + m.scaleX, m.translateX + m.shearX, m.translateX + m.scaleX + m.shearX)
            val py = floatArrayOf(m.translateY, m.translateY + m.shearY, m.translateY + m.scaleY, m.translateY + m.shearY + m.scaleY)
            val x0 = dx(px.min()); val x1 = dx(px.max()); val y0 = dy(py.max()); val y1 = dy(py.min())
            if (x1 - x0 < 6f || y1 - y0 < 6f) return
            if (pdImage !is PDImageXObject || pdImage.isStencil) return
            val enc = seen.getOrPut(pdImage.cosObject) { try { PdfShim.encodeImage(pdImage) } catch (_: Throwable) { null } } ?: return
            pics += DocLayout.Pic(x0, y0, x1, y1, enc.first, enc.second)
        }

        override fun clip(windingRule: Winding) {}
        override fun moveTo(x: Float, y: Float) { cx = x; cy = y; sx = x; sy = y }
        override fun lineTo(x: Float, y: Float) { segs += floatArrayOf(cx, cy, x, y); cx = x; cy = y }
        override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) { cx = x3; cy = y3 }
        override fun getCurrentPoint(): PPoint = PdfShim.point(cx, cy)
        override fun closePath() { if (cx != sx || cy != sy) segs += floatArrayOf(cx, cy, sx, sy); cx = sx; cy = sy }
        override fun endPath() { segs.clear(); rects.clear() }

        private fun width(): Float {
            val m = graphicsState.currentTransformationMatrix
            return max(0.3f, graphicsState.lineWidth * max(abs(m.scaleX), abs(m.scaleY)))
        }

        override fun strokePath() {
            val lw = width()
            val col = try { graphicsState.strokingColor.toRGB() } catch (_: Throwable) { 0 }
            for (s in segs) addLine(dx(s[0]), dy(s[1]), dx(s[2]), dy(s[3]), lw, col)
            for (r in rects) {
                addLine(r[0], r[1], r[2], r[1], lw, col); addLine(r[0], r[3], r[2], r[3], lw, col)
                addLine(r[0], r[1], r[0], r[3], lw, col); addLine(r[2], r[1], r[2], r[3], lw, col)
            }
            endPath()
        }

        private fun addLine(x0: Float, y0: Float, x1: Float, y1: Float, lw: Float, col: Int) {
            if (lw > 4f || (col and 0xFFFFFF) == 0xFFFFFF) return
            if (abs(y0 - y1) < 1f && abs(x1 - x0) > 3f) rules += DocLayout.Rule(min(x0, x1), y0 - lw / 2, max(x0, x1), y0 + lw / 2, col)
            else if (abs(x0 - x1) < 1f && abs(y1 - y0) > 3f) rules += DocLayout.Rule(x0 - lw / 2, min(y0, y1), x0 + lw / 2, max(y0, y1), col)
        }

        override fun fillPath(windingRule: Winding) {
            val col = try { graphicsState.nonStrokingColor.toRGB() } catch (_: Throwable) { 0 }
            for (r in rects) addBox(r[0], r[1], r[2], r[3], col)
            // closed axis-aligned paths drawn with lines (some programs draw cells this way)
            if (segs.size in 3..5) {
                val xs = segs.flatMap { listOf(it[0], it[2]) }; val ys = segs.flatMap { listOf(it[1], it[3]) }
                val axis = segs.all { abs(it[0] - it[2]) < 0.5f || abs(it[1] - it[3]) < 0.5f }
                if (axis) addBox(dx(xs.min()), dy(ys.max()), dx(xs.max()), dy(ys.min()), col)
            }
            endPath()
        }

        private fun addBox(x0: Float, y0: Float, x1: Float, y1: Float, col: Int) {
            val w = x1 - x0; val h = y1 - y0
            if ((col and 0xFFFFFF) == 0xFFFFFF && (h <= 2.5f || w <= 2.5f)) return
            if (h <= 2.5f && w > 3f) rules += DocLayout.Rule(x0, y0, x1, y1, col)
            else if (w <= 2.5f && h > 3f) rules += DocLayout.Rule(x0, y0, x1, y1, col)
            else if (w > 3f && h > 3f && (col and 0xFFFFFF) != 0xFFFFFF && w * h < pageArea * 0.7f) fills += DocLayout.Fill(x0, y0, x1, y1, col)
        }

        override fun fillAndStrokePath(windingRule: Winding) {
            val keepS = ArrayList(segs); val keepR = ArrayList(rects)
            fillPath(windingRule)
            segs.addAll(keepS); rects.addAll(keepR)
            strokePath()
        }

        override fun shadingFill(shadingName: COSName?) {}
    }
}
