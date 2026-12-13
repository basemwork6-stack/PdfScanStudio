package com.bsm.scanner

import android.graphics.RectF
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition

/** Collects every word of a page with its box (points, y down, display space) and its line number. */
class WordCollector : PDFTextStripper() {
    class Word(val text: String, val box: RectF, val line: Int)
    val words = ArrayList<Word>()
    private var line = 0

    init { sortByPosition = true }

    override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
        if (text != null && textPositions != null && textPositions.isNotEmpty()) {
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (tp in textPositions) {
                val h = maxOf(tp.heightDir, tp.fontSizeInPt * 0.7f, 2f)
                l = minOf(l, tp.xDirAdj); r = maxOf(r, tp.xDirAdj + tp.widthDirAdj)
                t = minOf(t, tp.yDirAdj - h); b = maxOf(b, tp.yDirAdj + h * 0.25f)
            }
            words += Word(text, RectF(l, t, r, b), line)
        }
        super.writeString(text, textPositions)
    }

    override fun writeLineSeparator() {
        line++
        super.writeLineSeparator()
    }

    companion object {
        /** All words of a page grouped into text lines (top to bottom). */
        fun pageLines(doc: PDDocument, pageIndex: Int): List<List<Word>> {
            val c = WordCollector()
            c.startPage = pageIndex + 1
            c.endPage = pageIndex + 1
            c.getText(doc)
            return c.words.groupBy { it.line }.toSortedMap().values.map { it.toList() }
        }

        /** Text of the words touched by [region] (points), one output line per text line. */
        fun textIn(doc: PDDocument, pageIndex: Int, region: RectF): String {
            val c = WordCollector()
            c.startPage = pageIndex + 1
            c.endPage = pageIndex + 1
            c.getText(doc)
            val hit = c.words.filter { RectF.intersects(it.box, region) }
            return hit.groupBy { it.line }.toSortedMap().values.joinToString("\n") { ws -> ws.joinToString(" ") { it.text } }
        }
    }
}
