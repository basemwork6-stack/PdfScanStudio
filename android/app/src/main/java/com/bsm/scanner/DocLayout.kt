package com.bsm.scanner

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Layout-keeping PDF -> Word / Excel. Pure Kotlin (no Android, no PDF library): the PDF reader
 * fills [Page]s with positioned words, ruling lines, filled boxes and pictures (points, y down),
 * and this rebuilds paragraphs (alignment, indents, spacing, fonts, sizes, bold, colours, RTL),
 * tables (from ruling lines or from text columns, with merged cells), and pictures in place.
 */
object DocLayout {

    // ------------------------------------------------------------------ input model
    class Word(
        val text: String, val x0: Float, val y0: Float, val x1: Float, val y1: Float, val base: Float,
        val size: Float, val bold: Boolean, val italic: Boolean, val color: Int, val font: String, val hidden: Boolean = false,
    ) {
        fun copy(t: String) = Word(t, x0, y0, x1, y1, base, size, bold, italic, color, font, hidden)
        val cx get() = (x0 + x1) / 2
        val cy get() = (y0 + y1) / 2
        val arabic = hasArabic(text)
        val latin = text.any { it in 'A'..'Z' || it in 'a'..'z' }
    }

    class Rule(val x0: Float, val y0: Float, val x1: Float, val y1: Float, val color: Int = 0) {
        val horizontal get() = (x1 - x0) >= (y1 - y0)
    }

    class Fill(val x0: Float, val y0: Float, val x1: Float, val y1: Float, val color: Int)
    class Pic(val x0: Float, val y0: Float, val x1: Float, val y1: Float, val data: ByteArray, val ext: String)
    /** [holes]: places where the PDF draws letters it gives no text for (a font without a character map,
     *  common in accounting and report programs); text "" until read from the picture. */
    class Page(val w: Float, val h: Float, val words: List<Word>, val rules: List<Rule>, val fills: List<Fill>, val pics: List<Pic>,
               val holes: List<Word> = emptyList())

    fun hasArabic(s: CharSequence): Boolean = s.any { it in '؀'..'ۿ' || it in 'ݐ'..'ݿ' || it in 'ﭐ'..'﷿' || it in 'ﹰ'..'﻿' }

    // ------------------------------------------------------------------ lines
    class Line(val words: List<Word>) {   // words in visual order (left to right)
        val x0 = words.minOf { it.x0 }; val x1 = words.maxOf { it.x1 }
        val y0 = words.minOf { it.y0 }; val y1 = words.maxOf { it.y1 }
        val base = words.map { it.base }.sorted()[words.size / 2]
        val size = words.map { it.size }.sorted()[words.size / 2]
        fun cy() = (y0 + y1) / 2
        val rtl: Boolean = run {
            val a = words.sumOf { w -> w.text.count { hasArabic(it.toString()) } }
            val l = words.sumOf { w -> w.text.count { it in 'A'..'Z' || it in 'a'..'z' } }
            a > 0 && a * 2 >= l
        }
        /** Words in reading order. */
        val logical: List<Word> get() = logicalOrder(words, rtl)
        /** Parts of the line separated by big gaps (columns, tab stops). */
        fun segments(): List<List<Word>> {
            val out = ArrayList<ArrayList<Word>>()
            for (w in words) {
                val g = out.lastOrNull()
                if (g != null && w.x0 - g.last().x1 < max(1.6f * size, 10f)) g += w else out += arrayListOf(w)
            }
            return out
        }
    }

    /** Visual -> reading order: RTL lines read right to left, runs of Latin words keep left to right. */
    fun logicalOrder(visual: List<Word>, rtl: Boolean): List<Word> {
        if (!rtl) return visual
        val rev = visual.reversed()
        val out = ArrayList<Word>(rev.size)
        var i = 0
        fun ltr(w: Word) = !w.arabic && (w.latin || w.text.any { it.isDigit() })
        while (i < rev.size) {
            if (ltr(rev[i])) {
                var j = i
                while (j + 1 < rev.size && ltr(rev[j + 1])) j++
                val run = rev.subList(i, j + 1)
                if (run.any { it.latin }) {
                    val vis = run.reversed().toMutableList()   // left to right = reading order of the Latin run
                    // sentence punctuation drawn at the far left belongs after the run
                    val f = vis.first()
                    val p = f.text.takeWhile { it in ".,:;!?،؛" }
                    if (p.isNotEmpty() && p.length < f.text.length) {
                        vis[0] = f.copy(f.text.substring(p.length))
                        vis[vis.size - 1] = vis.last().copy(vis.last().text + p)
                    }
                    out.addAll(vis)
                } else out.addAll(run)
                i = j + 1
            } else { out += rev[i]; i++ }
        }
        return out
    }

    fun lines(words: List<Word>): List<Line> {
        val sorted = words.filter { it.text.isNotBlank() }.sortedWith(compareBy({ it.base }, { it.x0 }))
        val groups = ArrayList<ArrayList<Word>>()
        for (w in sorted) {
            val g = groups.lastOrNull { gr ->
                val b = gr.first().base
                abs(b - w.base) < 0.4f * min(w.size, gr.first().size).coerceAtLeast(2f)
            }
            if (g != null && groups.indexOf(g) >= groups.size - 3) g += w else groups += arrayListOf(w)
        }
        // words of one line that overlap (duplicates for fake bold) are dropped
        return groups.map { g ->
            val s = g.sortedBy { it.x0 }
            val clean = ArrayList<Word>()
            for (w in s) {
                val p = clean.lastOrNull()
                if (p != null && p.text == w.text && abs(p.x0 - w.x0) < w.size * 0.3f) continue
                clean += w
            }
            Line(clean)
        }.sortedBy { it.y0 }
    }

    // ------------------------------------------------------------------ tables
    class Cell(var r: Int, var c: Int, var rowSpan: Int = 1, var colSpan: Int = 1, val words: ArrayList<Word> = ArrayList(), var fill: Int? = null)
    class Table(val xs: List<Float>, val ys: List<Float>, val cells: List<Cell>, val ruled: Boolean, val rtl: Boolean,
                val virtX: Set<Float> = emptySet(), val virtY: Set<Float> = emptySet()) {
        val x0 get() = xs.first(); val x1 get() = xs.last(); val y0 get() = ys.first(); val y1 get() = ys.last()
        fun contains(w: Word) = w.cx > x0 - 1 && w.cx < x1 + 1 && w.cy > y0 - 1 && w.cy < y1 + 1
    }

    private fun cluster(vals: List<Float>, tol: Float): List<Float> {
        val s = vals.sorted()
        val out = ArrayList<ArrayList<Float>>()
        for (v in s) { val g = out.lastOrNull(); if (g != null && v - g.last() <= tol) g += v else out += arrayListOf(v) }
        return out.map { it.average().toFloat() }
    }

    /** Column boundaries from vertical whitespace that runs through all the words of a region. */
    private fun textColumns(words: List<Word>, x0: Float, x1: Float, minGap: Float): List<Float> {
        if (words.isEmpty()) return listOf(x0, x1)
        val step = 1f
        val n = ((x1 - x0) / step).toInt() + 1
        if (n <= 2) return listOf(x0, x1)
        val busy = BooleanArray(n)
        for (w in words) {
            val a = ((w.x0 - x0) / step).toInt().coerceIn(0, n - 1); val b = ((w.x1 - x0) / step).toInt().coerceIn(0, n - 1)
            for (i in a..b) busy[i] = true
        }
        val first = busy.indexOfFirst { it }; val last = busy.indexOfLast { it }
        val bounds = arrayListOf(x0)
        var i = first
        while (i <= last) {
            if (!busy[i]) {
                var j = i; while (j <= last && !busy[j]) j++
                if ((j - i) * step >= minGap) bounds += x0 + (i + j) / 2f * step
                i = j
            } else i++
        }
        bounds += x1
        return bounds
    }

    /** Right-to-left text: Arabic words at least as many as Latin ones (numbers don't count:
     *  a ledger is mostly numbers but still an Arabic table). */
    private fun rtlOf(ws: List<Word>): Boolean {
        val ar = ws.count { it.arabic }
        return ar > 0 && ar >= ws.count { w -> !w.arabic && w.text.any { it.isLetter() } }
    }

    private fun tablesOf(page: Page, lines: List<Line>): List<Table> {
        val hs = page.rules.filter { it.horizontal && it.y1 - it.y0 <= 3f && it.x1 - it.x0 >= 4f }
        val vs = page.rules.filter { !it.horizontal && it.x1 - it.x0 <= 3f && it.y1 - it.y0 >= 4f }
        val all = hs + vs
        if (all.isEmpty()) return borderless(page, lines, emptyList())
        // connected groups of touching lines
        val parent = IntArray(all.size) { it }
        fun find(i: Int): Int { var x = i; while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }; return x }
        val tol = 3f
        for (i in all.indices) for (j in i + 1 until all.size) {
            val a = all[i]; val b = all[j]
            if (a.x0 - tol <= b.x1 && b.x0 - tol <= a.x1 && a.y0 - tol <= b.y1 && b.y0 - tol <= a.y1) parent[find(i)] = find(j)
        }
        val groups = all.indices.groupBy { find(it) }.values.map { ids -> ids.map { all[it] } }
        val tables = ArrayList<Table>()
        val avg = lines.map { it.size }.average().toFloat().takeIf { !it.isNaN() } ?: 10f
        for (g in groups) {
            val gh = g.filter { it.horizontal }; val gv = g.filter { !it.horizontal }
            if (gh.size < 2) continue
            val bx0 = g.minOf { it.x0 }; val bx1 = g.maxOf { it.x1 }
            val by0 = g.minOf { it.y0 }; val by1 = g.maxOf { it.y1 }
            if (bx1 - bx0 < 30f || by1 - by0 < 8f) continue
            var ys = cluster(gh.map { (it.y0 + it.y1) / 2 }, 2.5f)
            if (ys.size < 2) continue
            val inside = page.words.filter { it.cx in bx0..bx1 && it.cy in by0..by1 }
            var xs: List<Float>
            val ruledCols = gv.size >= 2
            if (ruledCols) {
                xs = cluster(gv.map { (it.x0 + it.x1) / 2 } + listOf(bx0, bx1), 2.5f)
                // column lines that run past the last (or first) row line: a table cut by the page
                // end, or a ledger with no line under its last row; their text is a row too
                if (by1 - ys.last() > 4f) ys = ys + by1
                if (ys.first() - by0 > 4f) ys = listOf(by0) + ys
            } else {
                // only horizontal rules: needs row-like bands and text columns
                if (ys.size < 3) continue
                val rowsOk = (0 until ys.size - 1).count { ys[it + 1] - ys[it] < avg * 3.2f } >= (ys.size - 1) * 0.6f
                if (!rowsOk) continue
                xs = textColumns(inside, bx0, bx1, avg * 1.2f)
                if (xs.size < 3) continue
            }
            if (xs.size < 2) continue
            // columns and rows the program drew without a line: a clear gap in the text of a column
            // (number | name), and text lines inside a tall row (ledgers draw no line under each row)
            val virtX = HashSet<Float>(); val virtY = HashSet<Float>()
            if (ruledCols) {
                val sizeIn = inside.map { it.size }.sorted().let { if (it.isEmpty()) avg else it[it.size / 2] }
                val extraX = ArrayList<Float>()
                for (c in 0 until xs.size - 1) {
                    val ws = inside.filter { it.cx > xs[c] && it.cx < xs[c + 1] }
                    if (ws.size < 4) continue
                    val inner = textColumns(ws, xs[c], xs[c + 1], sizeIn * 1.1f).drop(1).dropLast(1)
                    for (x in inner) {
                        val left = ws.filter { it.x1 < x }.map { (it.cy / sizeIn).toInt() }.toSet()
                        val right = ws.filter { it.x0 > x }.map { (it.cy / sizeIn).toInt() }.toSet()
                        if (left.size >= 3 && right.size >= 3) extraX += x
                    }
                }
                if (extraX.isNotEmpty()) { xs = (xs + extraX).sorted(); virtX += extraX }
                val ls = lines(inside)
                val extraY = ArrayList<Float>()
                for (r in 0 until ys.size - 1) {
                    // a row break only where several columns change line together; a stray bit of
                    // text in one column (a smudge read as a word) sits in whichever row it falls
                    val band = ls.filter { it.cy() > ys[r] && it.cy() < ys[r + 1] }.sortedBy { it.y0 }
                        .filter { l -> l.words.map { w -> xs.indexOfLast { it <= w.cx } }.toSet().size >= 2 }
                    for (k in 1 until band.size) {
                        val a = band[k - 1]; val b = band[k]
                        if (b.y0 - a.y1 < -1f && b.cy() - a.cy() < (a.y1 - a.y0) * 0.6f) continue
                        extraY += if (b.y0 > a.y1) (a.y1 + b.y0) / 2 else (a.cy() + b.cy()) / 2
                    }
                }
                if (extraY.isNotEmpty()) { ys = (ys + extraY).sorted(); virtY += extraY }
            }
            val nr = ys.size - 1; val nc = xs.size - 1
            // a frame around a block of text (or the whole page) is not a table
            if (nr * nc == 1) {
                val ls = lines.count { it.y0 >= by0 && it.y1 <= by1 }
                if (ls > 3 || (bx1 - bx0) * (by1 - by0) > page.w * page.h * 0.3f) continue
            }
            fun straddles(x: Float, ya: Float, yb: Float) = inside.any { it.x0 < x - 1 && it.x1 > x + 1 && it.cy > ya && it.cy < yb }
            // a word box much taller than the text (an OCR blob over two rows) does not join rows
            val hMed = inside.map { it.y1 - it.y0 }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
            fun straddlesY(y: Float, xa: Float, xb: Float) = inside.any { it.y0 < y - 1 && it.y1 > y + 1 && it.cx > xa && it.cx < xb && (hMed <= 0f || it.y1 - it.y0 < hMed * 1.7f) }
            fun vCovered(x: Float, ya: Float, yb: Float) = if (x in virtX) !straddles(x, ya, yb) else gv.filter { abs((it.x0 + it.x1) / 2 - x) < 3f }
                .sumOf { (min(it.y1, yb) - max(it.y0, ya)).coerceAtLeast(0f).toDouble() } >= (yb - ya) * 0.5f
            fun hCovered(y: Float, xa: Float, xb: Float) = if (y in virtY) !straddlesY(y, xa, xb) else gh.filter { abs((it.y0 + it.y1) / 2 - y) < 3f }
                .sumOf { (min(it.x1, xb) - max(it.x0, xa)).coerceAtLeast(0f).toDouble() } >= (xb - xa) * 0.5f
            // owner[r][c] = index of the cell covering grid square r,c
            val owner = Array(nr) { IntArray(nc) { -1 } }
            val cells = ArrayList<Cell>()
            for (r in 0 until nr) for (c in 0 until nc) {
                if (owner[r][c] >= 0) continue
                var cs = 1
                if (ruledCols) while (c + cs < nc && !vCovered(xs[c + cs], ys[r], ys[r + 1])) cs++
                var rs = 1
                if (ruledCols) while (r + rs < nr && !hCovered(ys[r + rs], xs[c], xs[c + cs])) rs++
                val cell = Cell(r, c, rs, cs)
                for (rr in r until r + rs) for (cc in c until c + cs) owner[rr][cc] = cells.size
                cells += cell
            }
            val t = Table(xs, ys, cells, true, rtlOf(inside), virtX, virtY)
            for (w in inside) {
                val c = xs.indexOfLast { it <= w.cx }.coerceIn(0, nc - 1)
                val r = ys.indexOfLast { it <= w.cy }.coerceIn(0, nr - 1)
                cells[owner[r][c]].words += w
            }
            for (cell in cells) {
                val cx0 = xs[cell.c]; val cx1 = xs[cell.c + cell.colSpan]; val cy0 = ys[cell.r]; val cy1 = ys[cell.r + cell.rowSpan]
                page.fills.firstOrNull { f -> f.x0 <= cx0 + 2 && f.x1 >= cx1 - 2 && f.y0 <= cy0 + 2 && f.y1 >= cy1 - 2 && (f.x1 - f.x0) * (f.y1 - f.y0) < (cx1 - cx0) * (cy1 - cy0) * 4 }
                    ?.let { cell.fill = it.color }
            }
            tables += t
        }
        return tables + borderless(page, lines, tables)
    }

    /** Tables without lines: 3+ consecutive lines whose words sit in the same columns. */
    private fun borderless(page: Page, lines: List<Line>, ruled: List<Table>): List<Table> {
        val free = if (ruled.isEmpty()) lines else lines(lines.flatMap { it.words }.filter { w -> ruled.none { t -> t.contains(w) } })
        val out = ArrayList<Table>()
        var i = 0
        while (i < free.size) {
            var j = i
            while (j < free.size && free[j].segments().size >= 2 &&
                (j == i || free[j].y0 - free[j - 1].y1 < free[j].size * 2.2f)) j++
            if (j - i >= 3 || (j - i == 2 && free[i].segments().size >= 3 && free[i + 1].segments().size >= 3)) {
                val run = free.subList(i, j)
                val words = run.flatMap { it.words }
                val x0 = run.minOf { it.x0 } - 2; val x1 = run.maxOf { it.x1 } + 2
                val size = run.map { it.size }.average().toFloat()
                val xs = textColumns(words, x0, x1, size * 1.2f)
                val multi = run.count { l -> l.words.map { w -> xs.indexOfLast { it <= w.cx } }.toSet().size >= 2 }
                if (xs.size >= 3 && multi >= run.size * 0.6f) {
                    val ys = ArrayList<Float>()
                    ys += run.first().y0 - 2
                    for (k in 0 until run.size - 1) ys += (run[k].y1 + run[k + 1].y0) / 2
                    ys += run.last().y1 + 2
                    val nc = xs.size - 1
                    val cells = ArrayList<Cell>()
                    for (r in run.indices) for (c in 0 until nc) cells += Cell(r, c)
                    for ((r, l) in run.withIndex()) for (w in l.words) {
                        val c = xs.indexOfLast { it <= w.cx }.coerceIn(0, nc - 1)
                        cells[r * nc + c].words += w
                    }
                    out += Table(xs, ys, cells, false, rtlOf(words))
                    i = j; continue
                }
            }
            i = max(j, i + 1)
        }
        return out
    }

    // ------------------------------------------------------------------ blocks
    private sealed class Block { abstract val y0: Float; abstract val y1: Float }
    private class Para(val lines: List<Line>) : Block() {
        override val y0 = lines.first().y0; override val y1 = lines.last().y1
        val rtl = lines.count { it.rtl } * 2 >= lines.size && lines.any { it.rtl }
        val size = lines.first().size
    }
    private class TBlock(val t: Table) : Block() { override val y0 = t.y0; override val y1 = t.y1 }
    private class PicBlock(val p: Pic) : Block() { override val y0 = p.y0; override val y1 = p.y1 }
    private class RuleBlock(val r: Rule) : Block() { override val y0 = r.y0; override val y1 = r.y1 }

    private fun styleKey(w: Word) = "${w.bold}|${w.size.roundToInt()}"

    /** Joins lines into paragraphs where the text clearly continues. */
    private fun paragraphs(lines: List<Line>, left: Float, right: Float): List<Para> {
        val out = ArrayList<ArrayList<Line>>()
        for (l in lines) {
            val g = out.lastOrNull()
            val p = g?.last()
            val cont = p != null && l.segments().size == 1 && p.segments().size == 1 &&
                abs(l.size - p.size) < p.size * 0.12f &&
                l.y0 - p.y1 < p.size * 0.9f && l.y0 > p.y0 &&
                l.rtl == p.rtl &&
                styleKey(l.words.first()) == styleKey(p.words.first()) &&
                // the previous line ran to the far edge
                (if (p.rtl) p.x0 - left < p.size * 3f else right - p.x1 < p.size * 3f) &&
                abs(if (p.rtl) l.x1 - p.x1 else l.x0 - p.x0) < p.size * 4f
            if (cont) g!! += l else out += arrayListOf(l)
        }
        return out.map { Para(it) }
    }

    // ------------------------------------------------------------------ helpers
    fun esc(s: String): String {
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

    private fun hex(c: Int) = String.format("%06X", c and 0xFFFFFF)
    private fun tw(pt: Float) = (pt * 20).roundToInt()
    private fun emu(pt: Float) = (pt * 12700).toLong()

    private val knownFonts = mapOf(
        "timesnewroman" to "Times New Roman", "arial" to "Arial", "couriernew" to "Courier New", "calibri" to "Calibri",
        "cambria" to "Cambria", "tahoma" to "Tahoma", "verdana" to "Verdana", "segoeui" to "Segoe UI",
        "traditionalarabic" to "Traditional Arabic", "simplifiedarabic" to "Simplified Arabic", "arabictypesetting" to "Arabic Typesetting",
        "sakkalmajalla" to "Sakkal Majalla", "andalus" to "Andalus", "aldhabi" to "Aldhabi", "dejavusans" to "DejaVu Sans",
        "dejavuserif" to "DejaVu Serif", "liberationsans" to "Liberation Sans", "liberationserif" to "Liberation Serif",
        "helvetica" to "Arial", "times" to "Times New Roman", "courier" to "Courier New", "symbol" to "Symbol",
    )

    /** "ABCDEF+TimesNewRomanPS-BoldMT" -> "Times New Roman". */
    fun fontName(raw: String): String {
        var n = raw.substringAfter('+')
        n = n.substringBefore(',').substringBefore('-')
        n = n.replace(Regex("(PSMT|PS|MT)$"), "")
        val key = n.lowercase().replace(" ", "")
        knownFonts[key]?.let { return it }
        if (n.isBlank()) return "Arial"
        if (!n.contains(' ')) n = n.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")
        // the weight is set on the text itself, not in the font name
        n = n.replace(Regex("(\\s+(Bold|Italic|Oblique|Regular|Book|Roman|Semi\\s?Bold|Demi\\s?Bold|Extra\\s?Bold|Black|Heavy|Medium|Light|Thin))+$", RegexOption.IGNORE_CASE), "")
        return knownFonts[n.lowercase().replace(" ", "")] ?: n.ifBlank { "Arial" }
    }

    private fun runsXml(words: List<Word>, rtlPara: Boolean, sb: StringBuilder) {
        // consecutive words with the same look become one run
        var i = 0
        while (i < words.size) {
            val w = words[i]
            var j = i
            val txt = StringBuilder(w.text)
            while (j + 1 < words.size) {
                val n = words[j + 1]
                if (n.bold != w.bold || n.italic != w.italic || n.color != w.color || abs(n.size - w.size) > 0.6f ||
                    fontName(n.font) != fontName(w.font) || n.arabic != w.arabic && (n.latin || w.latin)) break
                txt.append(' ').append(n.text); j++
            }
            if (j + 1 < words.size) txt.append(' ')
            val f = esc(fontName(w.font))
            val sz = (w.size * 2).roundToInt().coerceIn(8, 144)
            sb.append("<w:r><w:rPr><w:rFonts w:ascii=\"$f\" w:hAnsi=\"$f\" w:cs=\"$f\"/>")
            if (w.bold) sb.append("<w:b/><w:bCs/>")
            if (w.italic) sb.append("<w:i/><w:iCs/>")
            if ((w.color and 0xFFFFFF) != 0) sb.append("<w:color w:val=\"${hex(w.color)}\"/>")
            sb.append("<w:sz w:val=\"$sz\"/><w:szCs w:val=\"$sz\"/>")
            if (w.arabic) sb.append("<w:rtl/>")
            // dates and codes like 2026-12-15 keep their left-to-right order inside right-to-left text
            var t = txt.toString()
            if (rtlPara && !w.arabic && t.any { it.isDigit() }) t = "\u200E$t\u200E"
            sb.append("</w:rPr><w:t xml:space=\"preserve\">").append(esc(t)).append("</w:t></w:r>")
            i = j + 1
        }
    }

    /** One paragraph; [left]/[right] are the edges of the text area it sits in (page margins or a cell). */
    private fun paraXml(p: Para, left: Float, right: Float, before: Float, pageBreak: Boolean, sb: StringBuilder, extraRuns: String = "") {
        val first = p.lines.first()
        val size = p.size
        val tol = max(size * 0.8f, 4f)
        val ls = p.lines
        val lx = ls.minOf { it.x0 }; val rx = ls.maxOf { it.x1 }
        val gapL = first.x0 - left; val gapR = right - first.x1
        val multi = ls.size > 1
        val align: String
        var indL = 0f; var indR = 0f; var firstLine = 0f
        val centered = ls.all { l -> abs((l.x0 - left) - (right - l.x1)) < tol * 1.5f } && gapL > tol * 2 && gapR > tol * 2
        if (centered) align = "center"
        else if (p.rtl) {
            if (!multi && gapL < tol && gapR > tol * 3) { align = "left" }
            else {
                align = if (multi && ls.dropLast(1).all { it.x0 - left < tol * 1.5f }) "both" else "right"
                indR = (right - ls.drop(if (multi) 1 else 0).maxOf { it.x1 }).coerceAtLeast(0f)
                firstLine = (ls.drop(if (multi) 1 else 0).maxOf { it.x1 } - first.x1)
                if (align == "both") indL = (lx - left).coerceAtLeast(0f).let { if (it < tol * 1.5f) 0f else it }
            }
        } else {
            if (!multi && gapR < tol && gapL > tol * 3) { align = "right" }
            else {
                align = if (multi && ls.dropLast(1).all { right - it.x1 < tol * 1.5f }) "both" else "left"
                indL = (ls.drop(if (multi) 1 else 0).minOf { it.x0 } - left).coerceAtLeast(0f)
                firstLine = first.x0 - ls.drop(if (multi) 1 else 0).minOf { it.x0 }
                if (align == "both") indR = (right - rx).coerceAtLeast(0f).let { if (it < tol * 1.5f) 0f else it }
            }
        }
        if (indL < 2f) indL = 0f; if (indR < 2f) indR = 0f
        if (abs(firstLine) < 2f) firstLine = 0f
        sb.append("<w:p><w:pPr>")
        if (pageBreak) sb.append("<w:pageBreakBefore/>")
        // tab stops for lines with columns
        val segs = if (ls.size == 1) first.segments() else emptyList()
        if (segs.size > 1) {
            sb.append("<w:tabs>")
            for (s in segs.drop(if (p.rtl) 0 else 1).let { if (p.rtl) it.dropLast(1) else it }) {
                val pos = if (p.rtl) right - s.maxOf { it.x1 } - indR else s.minOf { it.x0 } - left - indL
                sb.append("<w:tab w:val=\"${if (p.rtl) "right" else "left"}\" w:pos=\"${tw(pos)}\"/>".replace("w:val=\"right\"", "w:val=\"start\""))
            }
            sb.append("</w:tabs>")
        }
        // line height from the distance between baselines
        val lineRule = if (multi) {
            val d = (1 until ls.size).map { ls[it].base - ls[it - 1].base }.average().toFloat()
            "<w:spacing w:before=\"${tw(before)}\" w:after=\"0\" w:line=\"${tw(d)}\" w:lineRule=\"exact\"/>"
        } else "<w:spacing w:before=\"${tw(before)}\" w:after=\"0\" w:line=\"240\" w:lineRule=\"auto\"/>"
        if (p.rtl) sb.append("<w:bidi/>")
        sb.append(lineRule)
        // in a right-to-left paragraph Word's left/right mean start/end: start is the right side
        val (wl, wr) = if (p.rtl) indR to indL else indL to indR
        if (wl > 0 || wr > 0 || firstLine != 0f) {
            sb.append("<w:ind w:left=\"${tw(wl)}\" w:right=\"${tw(wr)}\"")
            if (firstLine > 0) sb.append(" w:firstLine=\"${tw(firstLine)}\"") else if (firstLine < 0) sb.append(" w:hanging=\"${tw(-firstLine)}\"")
            sb.append("/>")
        }
        val jc = if (!p.rtl) align else when (align) { "right" -> "left"; "left" -> "right"; else -> align }
        sb.append("<w:jc w:val=\"$jc\"/>")
        sb.append("</w:pPr>").append(extraRuns)
        for ((li, l) in ls.withIndex()) {
            if (li > 0) { /* soft join: Word re-wraps the paragraph */ }
            val segsL = if (ls.size == 1 && segs.size > 1) segs else listOf(l.words)
            val ordered = if (p.rtl) segsL.reversed() else segsL
            for ((si, s) in ordered.withIndex()) {
                if (si > 0) sb.append("<w:r><w:tab/></w:r>")
                runsXml(logicalOrder(s, l.rtl), p.rtl, sb)
            }
            if (li < ls.size - 1) sb.append("<w:r><w:t xml:space=\"preserve\"> </w:t></w:r>")
        }
        sb.append("</w:p>")
    }

    private fun picXml(id: Int, rid: String, w: Float, h: Float, anchor: Pic?, behind: Boolean): String {
        val cx = emu(w); val cy = emu(h)
        val graphic = "<a:graphic xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
            "<pic:pic xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><pic:nvPicPr><pic:cNvPr id=\"$id\" name=\"image$id\"/><pic:cNvPicPr/></pic:nvPicPr>" +
            "<pic:blipFill><a:blip r:embed=\"$rid\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
            "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic>"
        return if (anchor == null)
            "<w:r><w:drawing><wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\"><wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:docPr id=\"$id\" name=\"Picture $id\"/><wp:cNvGraphicFramePr/>$graphic</wp:inline></w:drawing></w:r>"
        else "<w:r><w:drawing><wp:anchor distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\" simplePos=\"0\" relativeHeight=\"${id + 10}\" behindDoc=\"${if (behind) 1 else 0}\" locked=\"0\" layoutInCell=\"1\" allowOverlap=\"1\">" +
            "<wp:simplePos x=\"0\" y=\"0\"/><wp:positionH relativeFrom=\"page\"><wp:posOffset>${emu(anchor.x0)}</wp:posOffset></wp:positionH>" +
            "<wp:positionV relativeFrom=\"page\"><wp:posOffset>${emu(anchor.y0)}</wp:posOffset></wp:positionV>" +
            "<wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:effectExtent l=\"0\" t=\"0\" r=\"0\" b=\"0\"/><wp:wrapNone/><wp:docPr id=\"$id\" name=\"Picture $id\"/><wp:cNvGraphicFramePr/>$graphic</wp:anchor></w:drawing></w:r>"
    }

    private fun cellParas(cell: Cell, cx0: Float, cx1: Float, cy0: Float, sb: StringBuilder) {
        val ls = lines(cell.words)
        if (ls.isEmpty()) { sb.append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\"/></w:pPr></w:p>"); return }
        var prev = cy0 + 1.5f
        for (p in paragraphs(ls, cx0 + 3, cx1 - 3)) {
            paraXml(p, cx0 + 3, cx1 - 3, (p.y0 - prev - p.size * 0.25f).coerceIn(0f, 30f), false, sb)
            prev = p.y1
        }
    }

    private fun tableXml(t: Table, before: Float, pageBreak: Boolean, sb: StringBuilder) {
        if (pageBreak || before > 4f) sb.append("<w:p><w:pPr>${if (pageBreak) "<w:pageBreakBefore/>" else ""}<w:spacing w:before=\"0\" w:after=\"0\" w:line=\"${tw(max(before, 1f)).coerceAtLeast(20)}\" w:lineRule=\"exact\"/></w:pPr></w:p>")
        val nc = t.xs.size - 1; val nr = t.ys.size - 1
        val cols = (0 until nc).map { t.xs[it + 1] - t.xs[it] }
        // columns are written left to right as they look: phone apps (WPS and others) do not all
        // honour right-to-left tables, and the look must not depend on that
        val order = (0 until nc).toList()
        sb.append("<w:tbl><w:tblPr><w:bidiVisual w:val=\"0\"/>")
        sb.append("<w:tblW w:w=\"${tw(t.x1 - t.x0)}\" w:type=\"dxa\"/><w:tblLayout w:type=\"fixed\"/>")
        val b = if (t.ruled) "single\" w:sz=\"4\" w:space=\"0\" w:color=\"000000" else "nil"
        sb.append("<w:tblBorders><w:top w:val=\"$b\"/><w:left w:val=\"$b\"/><w:bottom w:val=\"$b\"/><w:right w:val=\"$b\"/><w:insideH w:val=\"$b\"/><w:insideV w:val=\"$b\"/></w:tblBorders>")
        sb.append("<w:tblCellMar><w:left w:w=\"40\" w:type=\"dxa\"/><w:right w:w=\"40\" w:type=\"dxa\"/></w:tblCellMar></w:tblPr><w:tblGrid>")
        for (c in order) sb.append("<w:gridCol w:w=\"${tw(cols[c])}\"/>")
        sb.append("</w:tblGrid>")
        val byPos = HashMap<Long, Cell>()
        for (cell in t.cells) for (r in cell.r until cell.r + cell.rowSpan) for (c in cell.c until cell.c + cell.colSpan) byPos[r * 1000L + c] = cell
        for (r in 0 until nr) {
            // at least the original height: a wider substitute font grows the row instead of hiding text
            sb.append("<w:tr><w:trPr><w:cantSplit/><w:trHeight w:val=\"${tw(t.ys[r + 1] - t.ys[r])}\" w:hRule=\"atLeast\"/></w:trPr>")
            var k = 0
            while (k < order.size) {
                val c = order[k]
                val cell = byPos[r * 1000L + c]!!
                // the visual run of grid columns this cell covers, in writing order
                val span = cell.colSpan
                val w = (cell.c until cell.c + span).sumOf { cols[it].toDouble() }.toFloat()
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"${tw(w)}\" w:type=\"dxa\"/>")
                if (span > 1) sb.append("<w:gridSpan w:val=\"$span\"/>")
                if (cell.rowSpan > 1) sb.append(if (cell.r == r) "<w:vMerge w:val=\"restart\"/>" else "<w:vMerge/>")
                if (t.ruled && (t.virtX.isNotEmpty() || t.virtY.isNotEmpty())) {
                    // edges the original did not draw stay invisible
                    val top = t.ys[r] in t.virtY; val bottom = t.ys[r + 1] in t.virtY
                    val left = t.xs[cell.c] in t.virtX; val right = t.xs[cell.c + span] in t.virtX
                    if (top || bottom || left || right) {
                        sb.append("<w:tcBorders>")
                        if (top) sb.append("<w:top w:val=\"nil\"/>")
                        if (left) sb.append("<w:left w:val=\"nil\"/>")
                        if (bottom) sb.append("<w:bottom w:val=\"nil\"/>")
                        if (right) sb.append("<w:right w:val=\"nil\"/>")
                        sb.append("</w:tcBorders>")
                    }
                }
                cell.fill?.let { sb.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"${hex(it)}\"/>") }
                sb.append("<w:vAlign w:val=\"center\"/></w:tcPr>")
                if (cell.r == r) cellParas(cell, t.xs[cell.c], t.xs[cell.c + span], t.ys[r], sb)
                else sb.append("<w:p/>")
                sb.append("</w:tc>")
                k += span
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
    }

    // ------------------------------------------------------------------ Word
    fun toDocx(pages: List<Page>, out: File) {
        val body = StringBuilder()
        val media = LinkedHashMap<String, ByteArray>()
        val rels = StringBuilder()
        var picId = 1
        val first = pages.firstOrNull() ?: Page(595f, 842f, emptyList(), emptyList(), emptyList(), emptyList())
        // margins from where things are on the pages
        val allX0 = ArrayList<Float>(); val allX1 = ArrayList<Float>(); val allY0 = ArrayList<Float>(); val allY1 = ArrayList<Float>()
        for (p in pages) for (w in p.words) if (!w.hidden) { allX0 += w.x0; allX1 += p.w - w.x1; allY0 += w.y0; allY1 += p.h - w.y1 }
        val mL = (allX0.minOrNull() ?: 56f).coerceIn(14f, 90f) - 2
        val mR = (allX1.minOrNull() ?: 56f).coerceIn(14f, 90f) - 2
        val mT = (allY0.minOrNull() ?: 56f).coerceIn(14f, 90f) - 4
        val mB = (allY1.minOrNull() ?: 56f).coerceIn(14f, 72f) - 4
        for ((pi, page) in pages.withIndex()) {
            val visible = page.words.filter { !it.hidden }
            val hiddenText = visible.isEmpty() && page.words.isNotEmpty()
            val words = if (hiddenText) page.words else visible
            // a picture that covers the page behind invisible (OCR) text is the scan itself: keep the text
            val pics = page.pics.filter { pc ->
                val big = (pc.x1 - pc.x0) * (pc.y1 - pc.y0) > page.w * page.h * 0.6f
                !(hiddenText && big)
            }
            val ls = lines(words)
            val tables = tablesOf(Page(page.w, page.h, words, page.rules, page.fills, pics), ls)
            val freeLines = if (tables.isEmpty()) ls else lines(words.filter { w -> tables.none { t -> t.contains(w) } })
            val left = mL; val right = page.w - mR
            val blocks = ArrayList<Block>()
            blocks += paragraphs(freeLines, left, right)
            blocks += tables.map { TBlock(it) }
            // lines across the page that are not part of a table (under a letterhead, between sections)
            for (r in page.rules) {
                if (!r.horizontal || r.x1 - r.x0 < 40f) continue
                val my = (r.y0 + r.y1) / 2
                if (tables.any { t -> my > t.y0 - 3 && my < t.y1 + 3 && r.x0 > t.x0 - 3 && r.x1 < t.x1 + 3 }) continue
                if (blocks.any { b -> b is RuleBlock && abs(b.r.y0 - r.y0) < 2 }) continue
                blocks += RuleBlock(r)
            }
            // pictures beside text float at their place; others take their own line
            val anchored = ArrayList<Pic>()
            for (pc in pics) {
                val overlaps = ls.any { l -> l.y1 > pc.y0 + 2 && l.y0 < pc.y1 - 2 }
                if (overlaps) anchored += pc else blocks += PicBlock(pc)
            }
            blocks.sortBy { it.y0 }
            var prev = mT
            var anchorRuns = StringBuilder()
            for (pc in anchored) {
                val rid = "rIdImg$picId"; val name = "image$picId.${pc.ext}"
                media["word/media/$name"] = pc.data
                rels.append("<Relationship Id=\"$rid\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$name\"/>")
                val behind = words.any { w -> w.cx in pc.x0..pc.x1 && w.cy in pc.y0..pc.y1 }
                anchorRuns.append(picXml(picId, rid, pc.x1 - pc.x0, pc.y1 - pc.y0, pc, behind))
                picId++
            }
            if (blocks.isEmpty()) {
                body.append("<w:p><w:pPr>${if (pi > 0) "<w:pageBreakBefore/>" else ""}</w:pPr>$anchorRuns</w:p>")
                continue
            }
            for ((bi, b) in blocks.withIndex()) {
                val pb = pi > 0 && bi == 0
                val gap = (b.y0 - prev).coerceAtLeast(0f)
                when (b) {
                    is Para -> {
                        // Word puts the first line's text a little below the paragraph top
                        val lead = b.size * 0.22f
                        paraXml(b, left, right, (gap - lead).coerceAtLeast(0f), pb, body, anchorRuns.toString())
                        anchorRuns = StringBuilder()
                    }
                    is TBlock -> {
                        if (anchorRuns.isNotEmpty()) { body.append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/></w:pPr>$anchorRuns</w:p>"); anchorRuns = StringBuilder() }
                        tableXml(b.t, gap, pb, body)
                    }
                    is RuleBlock -> {
                        val r = b.r
                        val sz = ((r.y1 - r.y0) * 8).roundToInt().coerceIn(2, 96)
                        body.append("<w:p><w:pPr>${if (pb) "<w:pageBreakBefore/>" else ""}<w:pBdr><w:top w:val=\"single\" w:sz=\"$sz\" w:space=\"0\" w:color=\"${hex(r.color)}\"/></w:pBdr>")
                        body.append("<w:spacing w:before=\"${tw(gap)}\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/>")
                        body.append("<w:ind w:left=\"${tw((r.x0 - left).coerceAtLeast(0f))}\" w:right=\"${tw((right - r.x1).coerceAtLeast(0f))}\"/></w:pPr>$anchorRuns</w:p>")
                        anchorRuns = StringBuilder()
                    }
                    is PicBlock -> {
                        val pc = b.p
                        val rid = "rIdImg$picId"; val name = "image$picId.${pc.ext}"
                        media["word/media/$name"] = pc.data
                        rels.append("<Relationship Id=\"$rid\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$name\"/>")
                        val cxp = (pc.x0 + pc.x1) / 2
                        val jc = when {
                            abs(cxp - (left + right) / 2) < 20f -> "center"
                            pc.x0 - left < right - pc.x1 -> "left"
                            else -> "right"
                        }
                        val ind = if (jc == "left") pc.x0 - left else if (jc == "right") right - pc.x1 else 0f
                        body.append("<w:p><w:pPr>${if (pb) "<w:pageBreakBefore/>" else ""}<w:spacing w:before=\"${tw(gap)}\" w:after=\"0\"/>")
                        if (ind > 2) body.append("<w:ind w:${if (jc == "left") "left" else "right"}=\"${tw(ind)}\"/>")
                        body.append("<w:jc w:val=\"$jc\"/></w:pPr>").append(anchorRuns)
                        anchorRuns = StringBuilder()
                        body.append(picXml(picId, rid, pc.x1 - pc.x0, pc.y1 - pc.y0, null, false)).append("</w:p>")
                        picId++
                    }
                }
                prev = max(prev, b.y1)
            }
        }
        val sect = "<w:sectPr><w:pgSz w:w=\"${tw(first.w)}\" w:h=\"${tw(first.h)}\"/>" +
            "<w:pgMar w:top=\"${tw(mT)}\" w:right=\"${tw(mR)}\" w:bottom=\"${tw(mB)}\" w:left=\"${tw(mL)}\" w:header=\"0\" w:footer=\"0\" w:gutter=\"0\"/>" +
            "</w:sectPr>"
        writeDocx(body, sect, rels, media, out)
    }

    private fun writeDocx(body: CharSequence, sect: String, rels: CharSequence, media: Map<String, ByteArray>, out: File) {
        val ns = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" " +
            "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" " +
            "xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\""
        val doc = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<w:document $ns><w:body>$body$sect</w:body></w:document>"
        val styles = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Arial\" w:hAnsi=\"Arial\" w:cs=\"Arial\"/><w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/></w:rPr></w:rPrDefault>" +
            "<w:pPrDefault><w:pPr><w:spacing w:after=\"0\" w:line=\"240\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>" +
            "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/></w:style>" +
            "<w:style w:type=\"table\" w:default=\"1\" w:styleId=\"TableNormal\"><w:name w:val=\"Normal Table\"/><w:tblPr><w:tblCellMar><w:left w:w=\"40\" w:type=\"dxa\"/><w:right w:w=\"40\" w:type=\"dxa\"/></w:tblCellMar></w:tblPr></w:style></w:styles>"
        val exts = media.keys.map { it.substringAfterLast('.') }.toSet()
        val files = LinkedHashMap<String, ByteArray>()
        files["[Content_Types].xml"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            exts.joinToString("") { "<Default Extension=\"$it\" ContentType=\"image/${if (it == "jpg") "jpeg" else it}\"/>" } +
            "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
            "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/></Types>").toByteArray()
        files["_rels/.rels"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>").toByteArray()
        files["word/_rels/document.xml.rels"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rIdStyles\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>$rels</Relationships>").toByteArray()
        files["word/document.xml"] = doc.toByteArray()
        files["word/styles.xml"] = styles.toByteArray()
        files.putAll(media)
        zip(out, files)
    }

    // ------------------------------------------------------------------ lines in a picture
    /**
     * Table lines in a scanned page or photo: long thin dark runs, horizontal and vertical.
     * [lum] is the grey image (0..255) of [w] x [h] pixels; [k] turns pixels into points.
     */
    fun findRules(lum: IntArray, w: Int, h: Int, k: Float, bands: MutableList<FloatArray>? = null): List<Rule> {
        if (w < 50 || h < 50) return emptyList()
        // paper brightness per 32 px block, so shadows and uneven light do not count as ink
        val bs = 32; val bw = (w + bs - 1) / bs; val bh = (h + bs - 1) / bs
        val paper = IntArray(bw * bh)
        for (by in 0 until bh) for (bx in 0 until bw) {
            var m = 0
            var y = by * bs; while (y < min(h, by * bs + bs)) { var x = bx * bs; while (x < min(w, bx * bs + bs)) { m = max(m, lum[y * w + x]); x += 2 }; y += 2 }
            paper[by * bw + bx] = m
        }
        val dark = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val p = paper[(y / bs) * bw + x / bs]
            dark[y * w + x] = p > 60 && lum[y * w + x] < p * 0.86f
        }
        val out = ArrayList<Rule>()
        fun collect(horizontal: Boolean) {
            val n = if (horizontal) h else w; val len = if (horizontal) w else h
            val minLen = if (horizontal) w / 9 else h / 22
            // runs per scan line: start, end
            val runs = ArrayList<IntArray>()   // line, a, b
            for (i in 0 until n) {
                var j = 0
                while (j < len) {
                    if (!(if (horizontal) dark[i * w + j] else dark[j * w + i])) { j++; continue }
                    var e = j; var gap = 0; var last = j
                    while (e < len && gap <= 2) { if (if (horizontal) dark[i * w + e] else dark[e * w + i]) { last = e; gap = 0 } else gap++; e++ }
                    if (last - j >= minLen) runs += intArrayOf(i, j, last)
                    j = e
                }
            }
            // neighbouring scan lines with overlapping runs make one line; thick bands are not lines
            val used = BooleanArray(runs.size)
            for (a in runs.indices) {
                if (used[a]) continue
                used[a] = true
                var l0 = runs[a][0]; var l1 = l0; var s0 = runs[a][1]; var s1 = runs[a][2]
                var grew = true
                while (grew) {
                    grew = false
                    for (b in a + 1 until runs.size) {
                        if (used[b]) continue
                        val r = runs[b]
                        if (r[0] > l1 + 1) break
                        if (r[0] >= l0 - 1 && r[2] > s0 && r[1] < s1) { used[b] = true; l1 = max(l1, r[0]); s0 = min(s0, r[1]); s1 = max(s1, r[2]); grew = true }
                    }
                }
                if (l1 - l0 > 7) {
                    // a filled band (a coloured header row): its edges are table lines
                    if (horizontal && l1 - l0 < h / 6 && s1 - s0 > w / 4) {
                        out += Rule(s0 * k, l0 * k, s1 * k, (l0 + 1) * k); out += Rule(s0 * k, l1 * k, s1 * k, (l1 + 1) * k)
                        bands?.add(floatArrayOf(s0.toFloat(), l0.toFloat(), s1.toFloat(), (l1 + 1).toFloat()))
                    }
                    continue
                }
                out += if (horizontal) Rule(s0 * k, l0 * k, s1 * k, (l1 + 1) * k) else Rule(l0 * k, s0 * k, (l1 + 1) * k, s1 * k)
            }
        }
        collect(true); collect(false)
        return out
    }

    // ------------------------------------------------------------------ exact layout
    /** Pieces of text placed at their own spot: one per line part (columns stay apart). */
    class Spot(val words: List<Word>, val rtl: Boolean) {
        val x0 = words.minOf { it.x0 }; val x1 = words.maxOf { it.x1 }
        val y0 = words.minOf { it.y0 }; val y1 = words.maxOf { it.y1 }
        val base = words.map { it.base }.sorted()[words.size / 2]
        val size = words.map { it.size }.sorted()[words.size / 2]
        val hidden = words.all { it.hidden }
    }

    fun spots(page: Page): List<Spot> {
        val visible = page.words.filter { !it.hidden }
        val words = if (visible.isEmpty()) page.words else visible
        return lines(words).flatMap { l -> l.segments().map { s -> Spot(logicalOrder(s, l.rtl), l.rtl) } }
    }

    /** Word boxes of a page whose text is invisible (OCR): the caller paints them out of the background. */
    fun eraseBoxes(page: Page): List<FloatArray> =
        if (page.words.any { !it.hidden }) emptyList()
        else page.words.map { floatArrayOf(it.x0 - 1.5f, min(it.y0, it.base - it.size * 0.8f) - 1.5f, it.x1 + 1.5f, max(it.y1, it.base + it.size * 0.25f) + 1.5f) }

    /**
     * Word file that looks like the PDF: each page's drawing (without its text) is the background,
     * and the text sits on top in frames at the same places, still editable.
     */
    fun toDocxExact(pages: List<Page>, backgrounds: List<ByteArray?>, out: File) {
        val body = StringBuilder()
        val media = LinkedHashMap<String, ByteArray>()
        val rels = StringBuilder()
        val first = pages.firstOrNull() ?: Page(595f, 842f, emptyList(), emptyList(), emptyList(), emptyList())
        for ((pi, page) in pages.withIndex()) {
            for (s in spots(page)) {
                val slack = s.size * 1.5f + (s.x1 - s.x0) * 0.12f
                val w = (s.x1 - s.x0) + slack
                val x = if (s.rtl) s.x1 - w + 1 else s.x0 - 1
                val y = s.base - s.size * 0.95f
                val lh = s.size * 1.2f
                body.append("<w:p><w:pPr><w:framePr w:w=\"${tw(w)}\" w:h=\"${tw(lh)}\" w:hRule=\"atLeast\" w:wrap=\"around\" w:hAnchor=\"page\" w:vAnchor=\"page\" ")
                body.append("w:x=\"${tw(x.coerceAtLeast(0f))}\" w:y=\"${tw(y.coerceAtLeast(0f))}\"/>")
                if (s.rtl) body.append("<w:bidi/>")
                body.append("<w:spacing w:before=\"0\" w:after=\"0\" w:line=\"${tw(lh)}\" w:lineRule=\"exact\"/>")
                // in a right-to-left paragraph "left" is the start, which is the right side
                body.append("<w:jc w:val=\"left\"/></w:pPr>")
                runsXml(s.words, s.rtl, body)
                body.append("</w:p>")
            }
            val bg = backgrounds.getOrNull(pi)
            body.append("<w:p><w:pPr>${if (pi > 0) "<w:pageBreakBefore/>" else ""}<w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/></w:pPr>")
            if (bg != null) {
                val id = pi + 1; val rid = "rIdBg$id"; val name = "page$id.jpg"
                media["word/media/$name"] = bg
                rels.append("<Relationship Id=\"$rid\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$name\"/>")
                body.append(picXml(id, rid, page.w, page.h, Pic(0f, 0f, page.w, page.h, bg, "jpg"), true))
            }
            body.append("</w:p>")
        }
        val sect = "<w:sectPr><w:pgSz w:w=\"${tw(first.w)}\" w:h=\"${tw(first.h)}\"/>" +
            "<w:pgMar w:top=\"0\" w:right=\"0\" w:bottom=\"0\" w:left=\"0\" w:header=\"0\" w:footer=\"0\" w:gutter=\"0\"/></w:sectPr>"
        writeDocx(body, sect, rels, media, out)
    }

    /** PowerPoint: one slide per page, the page drawing as background and text boxes on top. */
    fun toPptx(pages: List<Page>, backgrounds: List<ByteArray?>, out: File) {
        val files = LinkedHashMap<String, ByteArray>()
        fun put(name: String, text: String) { files[name] = text.toByteArray() }
        val first = pages.firstOrNull() ?: Page(595f, 842f, emptyList(), emptyList(), emptyList(), emptyList())
        val cx = emu(first.w).coerceIn(914400L, 51206400L); val cy = emu(first.h).coerceIn(914400L, 51206400L)
        val slideTypes = StringBuilder(); val presRels = StringBuilder(); val sldIds = StringBuilder()
        val nsP = "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\""
        val grp = "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>"
        for ((i, page) in pages.withIndex()) {
            val n = i + 1
            // pages of another size are scaled into the slide
            val k = min(cx.toDouble() / emu(page.w), cy.toDouble() / emu(page.h))
            fun e(pt: Float) = (emu(pt) * k).toLong()
            val ox = (cx - e(page.w)) / 2; val oy = (cy - e(page.h)) / 2
            val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<p:sld $nsP><p:cSld><p:spTree>$grp")
            var id = 2
            val srels = StringBuilder("<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout\" Target=\"../slideLayouts/slideLayout1.xml\"/>")
            backgrounds.getOrNull(i)?.let { bg ->
                files["ppt/media/page$n.jpg"] = bg
                srels.append("<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/page$n.jpg\"/>")
                sb.append("<p:pic><p:nvPicPr><p:cNvPr id=\"${id++}\" name=\"Page $n\"/><p:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></p:cNvPicPr><p:nvPr/></p:nvPicPr>")
                sb.append("<p:blipFill><a:blip r:embed=\"rId2\"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x=\"$ox\" y=\"$oy\"/><a:ext cx=\"${e(page.w)}\" cy=\"${e(page.h)}\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:pic>")
            }
            for (s in spots(page)) {
                val slack = s.size * 1.5f + (s.x1 - s.x0) * 0.12f
                val w = (s.x1 - s.x0) + slack
                val x = if (s.rtl) s.x1 - w + 1 else s.x0 - 1
                val y = s.base - s.size * 0.95f
                sb.append("<p:sp><p:nvSpPr><p:cNvPr id=\"${id++}\" name=\"Text $id\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>")
                sb.append("<p:spPr><a:xfrm><a:off x=\"${ox + e(x)}\" y=\"${oy + e(y)}\"/><a:ext cx=\"${e(w)}\" cy=\"${e(s.size * 1.2f)}\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>")
                sb.append("<p:txBody><a:bodyPr wrap=\"none\" lIns=\"0\" tIns=\"0\" rIns=\"0\" bIns=\"0\" anchor=\"t\"><a:noAutofit/></a:bodyPr><a:lstStyle/><a:p>")
                sb.append("<a:pPr algn=\"${if (s.rtl) "r" else "l"}\"${if (s.rtl) " rtl=\"1\"" else ""}><a:lnSpc><a:spcPct val=\"100000\"/></a:lnSpc></a:pPr>")
                for ((wi, wd) in s.words.withIndex()) {
                    val t = wd.text + if (wi < s.words.size - 1) " " else ""
                    val f = esc(fontName(wd.font))
                    val sz = (wd.size * k * 100).roundToInt().coerceIn(100, 400000)
                    sb.append("<a:r><a:rPr lang=\"${if (wd.arabic) "ar-SA" else "en-US"}\" sz=\"$sz\" b=\"${if (wd.bold) 1 else 0}\" i=\"${if (wd.italic) 1 else 0}\" dirty=\"0\">")
                    sb.append("<a:solidFill><a:srgbClr val=\"${hex(wd.color)}\"/></a:solidFill><a:latin typeface=\"$f\"/><a:cs typeface=\"$f\"/></a:rPr><a:t>${esc(t)}</a:t></a:r>")
                }
                sb.append("</a:p></p:txBody></p:sp>")
            }
            sb.append("</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>")
            put("ppt/slides/slide$n.xml", sb.toString())
            put("ppt/slides/_rels/slide$n.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">$srels</Relationships>")
            slideTypes.append("<Override PartName=\"/ppt/slides/slide$n.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>")
            presRels.append("<Relationship Id=\"rId${n + 1}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide\" Target=\"slides/slide$n.xml\"/>")
            sldIds.append("<p:sldId id=\"${255 + n}\" r:id=\"rId${n + 1}\"/>")
        }
        val themeRel = pages.size + 2
        val x = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
        val relNs = "xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\""
        val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        put("[Content_Types].xml", "$x<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>" +
            "<Override PartName=\"/ppt/presentation.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml\"/><Override PartName=\"/ppt/slideMasters/slideMaster1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml\"/>" +
            "<Override PartName=\"/ppt/slideLayouts/slideLayout1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml\"/><Override PartName=\"/ppt/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>$slideTypes</Types>")
        put("_rels/.rels", "$x<Relationships $relNs><Relationship Id=\"rId1\" Type=\"$R/officeDocument\" Target=\"ppt/presentation.xml\"/></Relationships>")
        put("ppt/presentation.xml", "$x<p:presentation $nsP><p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst><p:sldIdLst>$sldIds</p:sldIdLst><p:sldSz cx=\"$cx\" cy=\"$cy\"/><p:notesSz cx=\"6858000\" cy=\"9144000\"/></p:presentation>")
        put("ppt/_rels/presentation.xml.rels", "$x<Relationships $relNs><Relationship Id=\"rId1\" Type=\"$R/slideMaster\" Target=\"slideMasters/slideMaster1.xml\"/>$presRels<Relationship Id=\"rId$themeRel\" Type=\"$R/theme\" Target=\"theme/theme1.xml\"/></Relationships>")
        val emptyTree = "<p:cSld><p:spTree>$grp</p:spTree></p:cSld>"
        put("ppt/slideMasters/slideMaster1.xml", "$x<p:sldMaster $nsP>$emptyTree<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/><p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst></p:sldMaster>")
        put("ppt/slideMasters/_rels/slideMaster1.xml.rels", "$x<Relationships $relNs><Relationship Id=\"rId1\" Type=\"$R/slideLayout\" Target=\"../slideLayouts/slideLayout1.xml\"/><Relationship Id=\"rId2\" Type=\"$R/theme\" Target=\"../theme/theme1.xml\"/></Relationships>")
        put("ppt/slideLayouts/slideLayout1.xml", "$x<p:sldLayout $nsP type=\"blank\" preserve=\"1\">$emptyTree<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>")
        put("ppt/slideLayouts/_rels/slideLayout1.xml.rels", "$x<Relationships $relNs><Relationship Id=\"rId1\" Type=\"$R/slideMaster\" Target=\"../slideMasters/slideMaster1.xml\"/></Relationships>")
        put("ppt/theme/theme1.xml", PPTX_THEME)
        zip(out, files)
    }

    // ------------------------------------------------------------------ Excel
    private fun colName(i: Int): String {
        var n = i + 1; val sb = StringBuilder()
        while (n > 0) { val r = (n - 1) % 26; sb.insert(0, ('A' + r)); n = (n - 1) / 26 }
        return sb.toString()
    }

    /** "١٬٢٣٤٫٥" / "1,234.50" -> 1234.5 when the whole text is a number. */
    fun number(t: String): String? {
        val s = t.trim().map { c ->
            when (c) { in '٠'..'٩' -> '0' + (c - '٠'); in '۰'..'۹' -> '0' + (c - '۰'); '٫' -> '.'; '٬' -> ','; else -> c }
        }.joinToString("").replace(" ", "").let { m ->
            // 310,504.45 also read as 310.504,45 or 310,504,45 (OCR mixes up the marks):
            // groups of three, then two digits at the end = thousands and decimals
            val g = Regex("(-?\\d{1,3})((?:[.,]\\d{3})+)[.,](\\d{1,2})").matchEntire(m)
            if (g != null) g.groupValues[1] + g.groupValues[2].replace(".", "").replace(",", "") + "." + g.groupValues[3]
            else m.replace(",", "")
        }
        if (s.length in 1..15 && s.matches(Regex("-?\\d+(\\.\\d+)?")) && !(s.length > 1 && s.startsWith("0") && !s.startsWith("0."))) return s
        return null
    }

    private class XCell(val text: String, val bold: Boolean, val border: Boolean, val fill: Int?)

    fun toXlsx(pages: List<Page>, out: File, sheetName: (Int) -> String = { "Sheet1" }) {
        val files = LinkedHashMap<String, ByteArray>()
        val sheets = StringBuilder(); val wbRels = StringBuilder(); val types = StringBuilder()
        val fills = LinkedHashMap<Int, Int>()   // colour -> fill id
        val xfs = LinkedHashMap<String, Int>()  // "bold|border|fill|numFmt" -> style id
        xfs["false|false|-1|0|false"] = 0
        fun style(c: XCell): Int {
            val f = c.fill?.let { col -> fills.getOrPut(col and 0xFFFFFF) { fills.size + 2 } } ?: -1
            // numbers keep the look they had: 1,250,000 / 1,173.91
            val t = c.text.trim()
            val fmt = if (number(t) == null) 0 else when {
                t.contains(',') && Regex("\\.\\d\\d$").containsMatchIn(t) -> 4
                t.contains(',') -> 3
                Regex("\\.\\d\\d$").containsMatchIn(t) -> 2
                else -> 0
            }
            // wrap only text that had several lines: wrapped single lines grow rows that phone viewers don't resize
            return xfs.getOrPut("${c.bold}|${c.border}|$f|$fmt|${c.text.contains('\n')}") { xfs.size }
        }
        // every page goes into ONE sheet (phone viewers often show only the first sheet),
        // one empty row between pages; headers repeated at the top of later pages are dropped
        val visible = pages.map { p -> p.words.filter { !it.hidden }.ifEmpty { p.words } }
        val allWords = visible.flatten()
        val rtl = rtlOf(allWords)
        val rows = ArrayList<MutableMap<Int, XCell>>()
        val merges = ArrayList<String>()
        val widths = HashMap<Int, Float>()
        var firstSigs: Set<String>? = null
        fun sig(m: Map<Int, XCell>) = m.entries.filter { it.value.text.isNotBlank() }.sortedBy { it.key }.joinToString("\u0001") { "${it.key}:${it.value.text.trim()}" }
        for ((pi, page) in pages.withIndex()) {
            val words = visible[pi]
            if (words.isEmpty()) continue
            val ls = lines(words)
            val tables = tablesOf(Page(page.w, page.h, words, page.rules, page.fills, page.pics), ls)
            val pRows = ArrayList<MutableMap<Int, XCell>>()
            val pMerges = ArrayList<IntArray>()   // r0, c0, r1, c1 (page rows)
            data class Item(val y: Float, val line: Line?, val table: Table?)
            // words outside every table keep their lines (a line that touches a table keeps its other words)
            val freeLines = lines(words.filter { w -> tables.none { t -> t.contains(w) } })
            val items = freeLines.map { Item(it.y0, it, null) } + tables.map { Item(it.y0, null, it) }
            // free lines: columns from where their parts start (RTL: where they end)
            val anchors = cluster(freeLines.flatMap { l -> l.segments().map { s -> if (rtl) s.maxOf { it.x1 } else s.minOf { it.x0 } } }, 10f)
                .let { if (rtl) it.sortedDescending() else it }
            for (it in items.sortedBy { it.y }) {
                if (it.line != null) {
                    val m = HashMap<Int, XCell>()
                    for (s in it.line.segments()) {
                        val key = if (rtl) s.maxOf { w -> w.x1 } else s.minOf { w -> w.x0 }
                        var ci = anchors.indices.minByOrNull { k -> abs(anchors[k] - key) } ?: 0
                        while (m.containsKey(ci)) ci++
                        val txt = logicalOrder(s, it.line.rtl).joinToString(" ") { w -> w.text }
                        m[ci] = XCell(txt, s.count { w -> w.bold } * 2 > s.size, false, null)
                    }
                    pRows += m
                } else {
                    val t = it.table!!
                    val nc = t.xs.size - 1
                    val base = pRows.size
                    repeat(t.ys.size - 1) { pRows += HashMap() }
                    fun col(c: Int) = if (rtl) nc - 1 - c else c
                    for (c in 0 until nc) {
                        val w = t.xs[c + 1] - t.xs[c]
                        val k = col(c); widths[k] = max(widths[k] ?: 0f, w)
                    }
                    for (cell in t.cells) {
                        val cl = lines(cell.words)
                        val txt = cl.joinToString("\n") { l -> l.logical.joinToString(" ") { w -> w.text } }
                        val c0 = if (rtl) col(cell.c + cell.colSpan - 1) else cell.c
                        val bold = cell.words.isNotEmpty() && cell.words.count { w -> w.bold } * 2 >= cell.words.size
                        for (r in cell.r until cell.r + cell.rowSpan) for (c in c0 until c0 + cell.colSpan) {
                            val prev = pRows[base + r][c]
                            // never let an empty square of a merged cell wipe out text
                            if (prev != null && prev.text.isNotEmpty() && !(r == cell.r && c == c0)) continue
                            pRows[base + r][c] = XCell(if (r == cell.r && c == c0) txt else "", bold, t.ruled, cell.fill)
                        }
                        if (cell.colSpan > 1 || cell.rowSpan > 1)
                            pMerges += intArrayOf(base + cell.r, c0, base + cell.r + cell.rowSpan - 1, c0 + cell.colSpan - 1)
                    }
                }
            }
            // later pages: skip the rows at the top that repeat page 1 (title, table header)
            var skip = 0
            val fs = firstSigs
            if (fs == null) firstSigs = pRows.map { sig(it) }.filter { it.isNotEmpty() }.toSet()
            else while (skip < pRows.size && (pRows[skip].isEmpty() || sig(pRows[skip]) in fs)) skip++
            if (skip >= pRows.size) skip = 0   // the whole page repeats page 1: keep it
            if (rows.isNotEmpty() && skip == 0) rows += HashMap()   // a table that continues stays joined
            val off = rows.size - skip
            for (r in skip until pRows.size) rows += pRows[r]
            for (mg in pMerges) if (mg[0] >= skip)
                merges += "${colName(mg[1])}${mg[0] + off + 1}:${colName(mg[3])}${mg[2] + off + 1}"
        }
        val sb = StringBuilder()
        for ((ri, m) in rows.withIndex()) {
            if (m.isEmpty()) { sb.append("<row r=\"${ri + 1}\"/>"); continue }
            sb.append("<row r=\"${ri + 1}\">")
            for (ci in m.keys.sorted()) {
                val c = m[ci]!!
                val ref = colName(ci) + (ri + 1)
                val s = style(c)
                val st = if (s != 0) " s=\"$s\"" else ""
                val num = number(c.text)
                when {
                    c.text.isEmpty() -> sb.append("<c r=\"$ref\"$st/>")
                    num != null -> sb.append("<c r=\"$ref\"$st><v>$num</v></c>")
                    else -> sb.append("<c r=\"$ref\"$st t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(c.text)}</t></is></c>")
                }
            }
            sb.append("</row>")
        }
        // column widths: table columns, else from the text
        val maxCol = rows.flatMap { it.keys }.maxOrNull() ?: 0
        val cols = StringBuilder("<cols>")
        for (ci in 0..maxCol) {
            val chars = widths[ci]?.let { it / 5.2f + 1 } ?: (rows.mapNotNull { it[ci]?.text?.lines()?.maxOfOrNull { l -> l.length } }.maxOrNull()?.toFloat()?.plus(2) ?: 10f)
            cols.append("<col min=\"${ci + 1}\" max=\"${ci + 1}\" width=\"${chars.coerceIn(6f, 70f)}\" customWidth=\"1\"/>")
        }
        cols.append("</cols>")
        val mergeXml = if (merges.isEmpty()) "" else "<mergeCells count=\"${merges.size}\">" + merges.joinToString("") { "<mergeCell ref=\"$it\"/>" } + "</mergeCells>"
        // printing or "export to PDF" fits the width of the table on the paper
        val wide = maxCol >= 6
        val page = "<pageMargins left=\"0.4\" right=\"0.4\" top=\"0.5\" bottom=\"0.5\" header=\"0.3\" footer=\"0.3\"/>" +
            "<pageSetup paperSize=\"9\" orientation=\"${if (wide) "landscape" else "portrait"}\" fitToWidth=\"1\" fitToHeight=\"0\"/>"
        val data = if (rows.isEmpty()) "<sheetData/>" else "$cols<sheetData>$sb</sheetData>$mergeXml$page"
        files["xl/worksheets/sheet1.xml"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
            "<sheetPr><pageSetUpPr fitToPage=\"1\"/></sheetPr><sheetViews><sheetView workbookViewId=\"0\"${if (rtl) " rightToLeft=\"1\"" else ""}/></sheetViews>$data</worksheet>").toByteArray()
        sheets.append("<sheet name=\"${esc(sheetName(0))}\" sheetId=\"1\" r:id=\"rId1\"/>")
        wbRels.append("<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>")
        types.append("<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
        val n = 1
        // styles: fonts 0 normal / 1 bold; borders 0 none / 1 thin; fills 0,1 required + colours
        val fillXml = StringBuilder("<fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill>")
        for ((col, _) in fills) fillXml.append("<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF${hex(col)}\"/><bgColor indexed=\"64\"/></patternFill></fill>")
        val xfXml = StringBuilder()
        for ((k, _) in xfs) {
            val (bold, border, f, fmt, wrap) = k.split("|")
            val fid = f.toInt().coerceAtLeast(0)
            xfXml.append("<xf numFmtId=\"$fmt\"${if (fmt != "0") " applyNumberFormat=\"1\"" else ""} fontId=\"${if (bold == "true") 1 else 0}\" fillId=\"$fid\" borderId=\"${if (border == "true") 1 else 0}\" xfId=\"0\"" +
                (if (bold == "true") " applyFont=\"1\"" else "") + (if (fid > 0) " applyFill=\"1\"" else "") + (if (border == "true") " applyBorder=\"1\"" else "") +
                (if (border == "true" || fid > 0 || wrap == "true") " applyAlignment=\"1\"><alignment vertical=\"center\"${if (wrap == "true") " wrapText=\"1\"" else " shrinkToFit=\"1\""}/></xf>" else "/>"))
        }
        val styles = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
            "<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Arial\"/></font><font><b/><sz val=\"11\"/><name val=\"Arial\"/></font></fonts>" +
            "<fills count=\"${fills.size + 2}\">$fillXml</fills>" +
            "<borders count=\"2\"><border><left/><right/><top/><bottom/><diagonal/></border>" +
            "<border><left style=\"thin\"><color auto=\"1\"/></left><right style=\"thin\"><color auto=\"1\"/></right><top style=\"thin\"><color auto=\"1\"/></top><bottom style=\"thin\"><color auto=\"1\"/></bottom><diagonal/></border></borders>" +
            "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs><cellXfs count=\"${xfs.size}\">$xfXml</cellXfs>" +
            "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles></styleSheet>"
        val stylesId = n + 1
        wbRels.append("<Relationship Id=\"rId$stylesId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>")
        val all = LinkedHashMap<String, ByteArray>()
        all["[Content_Types].xml"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
            "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>$types</Types>").toByteArray()
        all["_rels/.rels"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>").toByteArray()
        all["xl/workbook.xml"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>$sheets</sheets></workbook>").toByteArray()
        all["xl/_rels/workbook.xml.rels"] = ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">$wbRels</Relationships>").toByteArray()
        all["xl/styles.xml"] = styles.toByteArray()
        all.putAll(files)
        zip(out, all)
    }

    val PPTX_THEME = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="BSM"><a:themeElements><a:clrScheme name="BSM"><a:dk1><a:srgbClr val="000000"/></a:dk1><a:lt1><a:srgbClr val="FFFFFF"/></a:lt1><a:dk2><a:srgbClr val="44546A"/></a:dk2><a:lt2><a:srgbClr val="E7E6E6"/></a:lt2><a:accent1><a:srgbClr val="B3121B"/></a:accent1><a:accent2><a:srgbClr val="ED7D31"/></a:accent2><a:accent3><a:srgbClr val="A5A5A5"/></a:accent3><a:accent4><a:srgbClr val="FFC000"/></a:accent4><a:accent5><a:srgbClr val="5B9BD5"/></a:accent5><a:accent6><a:srgbClr val="70AD47"/></a:accent6><a:hlink><a:srgbClr val="0563C1"/></a:hlink><a:folHlink><a:srgbClr val="954F72"/></a:folHlink></a:clrScheme><a:fontScheme name="BSM"><a:majorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:majorFont><a:minorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:minorFont></a:fontScheme><a:fmtScheme name="BSM"><a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst><a:lnStyleLst><a:ln w="6350"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="12700"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="19050"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst><a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""

    private fun zip(out: File, files: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(out)).use { z ->
            for ((name, data) in files) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
        }
    }
}
