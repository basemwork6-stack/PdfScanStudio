package com.bsm.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType3Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.rendering.PageDrawer
import com.tom_roush.pdfbox.rendering.PageDrawerParameters
import com.tom_roush.pdfbox.util.Matrix
import com.tom_roush.pdfbox.util.Vector
import java.io.ByteArrayOutputStream

/** Android side of the PDF reading (the same code runs against desktop PDFBox in tests). */
typealias PPoint = android.graphics.PointF
typealias Winding = android.graphics.Path.FillType
fun PPoint.fx() = x
fun PPoint.fy() = y

object PdfShim {
    fun point(x: Float, y: Float) = PPoint(x, y)

    /** A picture of the PDF as JPEG (photos, kept as they are) or PNG. */
    fun encodeImage(img: PDImageXObject): Pair<ByteArray, String>? {
        if (img.suffix == "jpg" && img.colorSpace?.numberOfComponents != 4) {
            img.createInputStream(listOf(COSName.DCT_DECODE.name)).use { return it.readBytes() to "jpg" }
        }
        var b = img.image ?: return null
        val side = maxOf(b.width, b.height)
        if (side > 2400) b = Bitmap.createScaledBitmap(b, b.width * 2400 / side, b.height * 2400 / side, true)
        val bo = ByteArrayOutputStream()
        val png = b.hasAlpha()
        b.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, if (png) 100 else 90, bo)
        return bo.toByteArray() to (if (png) "png" else "jpg")
    }

    /**
     * The page drawn without its text (pictures, lines, colours only), as JPEG. Boxes in [erase]
     * (points: x0, y0, x1, y1) are painted over with the paper colour around them, for scans whose
     * text is part of the picture.
     */
    fun renderNoText(doc: PDDocument, index: Int, dpi: Float, erase: List<FloatArray> = emptyList()): ByteArray {
        val r = object : PDFRenderer(doc) {
            override fun createPageDrawer(parameters: PageDrawerParameters): PageDrawer = object : PageDrawer(parameters) {
                override fun showFontGlyph(textRenderingMatrix: Matrix?, font: PDFont?, code: Int, displacement: Vector?) {}
                override fun showType3Glyph(textRenderingMatrix: Matrix?, font: PDType3Font?, code: Int, displacement: Vector?) {}
            }
        }
        val b = r.renderImageWithDPI(index, dpi, ImageType.RGB)
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.RGB_565)
        val cv = Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        if (erase.isNotEmpty()) {
            val k = dpi / 72f
            val paint = Paint()
            for (r in erase) {
                val l = (r[0] * k).toInt().coerceIn(0, b.width - 1); val t = (r[1] * k).toInt().coerceIn(0, b.height - 1)
                val rr = (r[2] * k).toInt().coerceIn(l + 1, b.width); val bb = (r[3] * k).toInt().coerceIn(t + 1, b.height)
                paint.color = paperColour(b, l, t, rr, bb)
                cv.drawRect(l.toFloat(), t.toFloat(), rr.toFloat(), bb.toFloat(), paint)
            }
        }
        val bo = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 82, bo)
        b.recycle(); out.recycle()
        return bo.toByteArray()
    }

    /** The most common light colour just outside a box: the paper behind the words. */
    private fun paperColour(b: Bitmap, l: Int, t: Int, r: Int, bt: Int): Int {
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        fun take(x: Int, y: Int) {
            if (x < 0 || y < 0 || x >= b.width || y >= b.height) return
            val c = b.getPixel(x, y); rs += Color.red(c); gs += Color.green(c); bs += Color.blue(c)
        }
        val stepX = maxOf(1, (r - l) / 24); val stepY = maxOf(1, (bt - t) / 8)
        for (x in l until r step stepX) { take(x, t - 2); take(x, bt + 1) }
        for (y in t until bt step stepY) { take(l - 2, y); take(r + 1, y) }
        if (rs.isEmpty()) return Color.WHITE
        rs.sort(); gs.sort(); bs.sort()
        // upper part of the spread: ink of neighbouring words is darker than the paper
        val i = rs.size * 3 / 4
        return Color.rgb(rs[i], gs[i], bs[i])
    }
}
