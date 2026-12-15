package com.bsm.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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

    /** The page drawn without its text (pictures, lines, colours only), as JPEG. */
    fun renderNoText(doc: PDDocument, index: Int, dpi: Float): ByteArray {
        val r = object : PDFRenderer(doc) {
            override fun createPageDrawer(parameters: PageDrawerParameters): PageDrawer = object : PageDrawer(parameters) {
                override fun showFontGlyph(textRenderingMatrix: Matrix?, font: PDFont?, code: Int, displacement: Vector?) {}
                override fun showType3Glyph(textRenderingMatrix: Matrix?, font: PDType3Font?, code: Int, displacement: Vector?) {}
            }
        }
        val b = r.renderImageWithDPI(index, dpi, ImageType.RGB)
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.RGB_565)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        val bo = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 82, bo)
        b.recycle(); out.recycle()
        return bo.toByteArray()
    }
}
