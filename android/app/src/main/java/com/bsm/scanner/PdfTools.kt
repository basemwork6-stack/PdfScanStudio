package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.PDResources
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Offline PDF tools: images, long image, PowerPoint, extract, compress, lock / unlock, watermark. */
object PdfTools {

    private fun <T> withSource(pdf: File, block: (PdfSource) -> T): T {
        val s = PdfSource(pdf)
        try { return block(s) } finally { s.close() }
    }

    /** Every page as a JPEG (about 150 dpi); returns the saved files' Uris. */
    fun toImages(ctx: Context, pdf: File, base: String, progress: (Int, Int) -> Unit): List<Uri> = withSource(pdf) { s ->
        val n = s.pageCount
        (0 until n).map { i ->
            progress(i, n)
            val b = s.renderDpi(i, 150, 3000)
            val f = File(ctx.cacheDir, "img_${System.nanoTime()}.jpg")
            FileUtil.saveBitmap(flatten(b), f, quality = 90)
            b.recycle()
            FileUtil.saveToPublic(ctx, f, "${base}_${i + 1}.jpg", "image/jpeg").also { f.delete() }
        }
    }

    private fun flatten(b: Bitmap): Bitmap {
        if (!b.hasAlpha()) return b
        val o = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(o).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        return o
    }

    /** All pages stacked into one tall JPEG. */
    fun longImage(ctx: Context, pdf: File, out: File, progress: (Int, Int) -> Unit) = withSource(pdf) { s ->
        val n = s.pageCount
        val sizes = (0 until n).map { s.size(it) }
        val gap = 12
        // keep the picture within ~24 MP so it works on every phone
        val ratioSum = sizes.sumOf { (it.second / it.first).toDouble() }
        var width = 1080
        val maxPixels = 24_000_000.0
        if (width * width * ratioSum > maxPixels) width = max(320, sqrt(maxPixels / ratioSum).toInt())
        val heights = sizes.map { (width * it.second / it.first).toInt() }
        val total = heights.sum() + gap * (n - 1)
        val big = Bitmap.createBitmap(width, max(1, total), Bitmap.Config.RGB_565)
        val c = Canvas(big)
        c.drawColor(0xFFE0E0E0.toInt())
        var y = 0
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        for (i in 0 until n) {
            progress(i, n)
            val b = s.render(i, max(width, heights[i]))
            c.drawRect(0f, y.toFloat(), width.toFloat(), (y + heights[i]).toFloat(), Paint().apply { color = Color.WHITE })
            c.drawBitmap(b, null, android.graphics.Rect(0, y, width, y + heights[i]), p)
            b.recycle()
            y += heights[i] + gap
        }
        FileOutputStream(out).use { big.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        big.recycle()
    }

    /** PowerPoint file with one slide per page (the page as a picture). */
    fun toPptx(pdf: File, out: File, progress: (Int, Int) -> Unit) = withSource(pdf) { s ->
        val n = s.pageCount
        val (w0, h0) = s.size(0)
        val cx = 12192000L                       // 13.33 in wide
        val cy = (cx * h0 / w0).toLong().coerceIn(914400L, 51206400L)
        val zip = ZipOutputStream(FileOutputStream(out))
        fun put(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray(Charsets.UTF_8)); zip.closeEntry() }
        val slideTypes = StringBuilder(); val presRels = StringBuilder(); val sldIds = StringBuilder()
        for (i in 0 until n) {
            progress(i, n)
            val b = flatten(s.render(i, 2000))
            zip.putNextEntry(ZipEntry("ppt/media/image${i + 1}.jpg"))
            b.compress(Bitmap.CompressFormat.JPEG, 85, zip)
            zip.closeEntry()
            val (pw, ph) = s.size(i)
            // fit the page inside the slide
            val k = min(cx.toDouble() / pw, cy.toDouble() / ph)
            val iw = (pw * k).toLong(); val ih = (ph * k).toLong()
            val ox = (cx - iw) / 2; val oy = (cy - ih) / 2
            b.recycle()
            put("ppt/slides/slide${i + 1}.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr><p:pic><p:nvPicPr><p:cNvPr id="2" name="Page ${i + 1}"/><p:cNvPicPr><a:picLocks noChangeAspect="1"/></p:cNvPicPr><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rId2"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="$ox" y="$oy"/><a:ext cx="$iw" cy="$ih"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic></p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>""")
            put("ppt/slides/_rels/slide${i + 1}.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/image${i + 1}.jpg"/></Relationships>""")
            slideTypes.append("<Override PartName=\"/ppt/slides/slide${i + 1}.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>")
            presRels.append("<Relationship Id=\"rId${i + 2}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide\" Target=\"slides/slide${i + 1}.xml\"/>")
            sldIds.append("<p:sldId id=\"${256 + i}\" r:id=\"rId${i + 2}\"/>")
        }
        val themeRel = n + 2
        put("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="jpg" ContentType="image/jpeg"/><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/><Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/><Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/><Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>$slideTypes</Types>""")
        put("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/></Relationships>""")
        put("ppt/presentation.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst><p:sldIdLst>$sldIds</p:sldIdLst><p:sldSz cx="$cx" cy="$cy"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""")
        put("ppt/_rels/presentation.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/>$presRels<Relationship Id="rId$themeRel" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="theme/theme1.xml"/></Relationships>""")
        val emptyTree = """<p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr></p:spTree></p:cSld>"""
        put("ppt/slideMasters/slideMaster1.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">$emptyTree<p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/><p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst></p:sldMaster>""")
        put("ppt/slideMasters/_rels/slideMaster1.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/></Relationships>""")
        put("ppt/slideLayouts/slideLayout1.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldLayout xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" type="blank" preserve="1">$emptyTree<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>""")
        put("ppt/slideLayouts/_rels/slideLayout1.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/></Relationships>""")
        put("ppt/theme/theme1.xml", THEME)
        zip.close()
    }

    private val THEME = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="BSM"><a:themeElements><a:clrScheme name="BSM"><a:dk1><a:srgbClr val="000000"/></a:dk1><a:lt1><a:srgbClr val="FFFFFF"/></a:lt1><a:dk2><a:srgbClr val="44546A"/></a:dk2><a:lt2><a:srgbClr val="E7E6E6"/></a:lt2><a:accent1><a:srgbClr val="B3121B"/></a:accent1><a:accent2><a:srgbClr val="ED7D31"/></a:accent2><a:accent3><a:srgbClr val="A5A5A5"/></a:accent3><a:accent4><a:srgbClr val="FFC000"/></a:accent4><a:accent5><a:srgbClr val="5B9BD5"/></a:accent5><a:accent6><a:srgbClr val="70AD47"/></a:accent6><a:hlink><a:srgbClr val="0563C1"/></a:hlink><a:folHlink><a:srgbClr val="954F72"/></a:folHlink></a:clrScheme><a:fontScheme name="BSM"><a:majorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:majorFont><a:minorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:minorFont></a:fontScheme><a:fmtScheme name="BSM"><a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst><a:lnStyleLst><a:ln w="6350"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="12700"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="19050"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst><a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""

    /** New PDF with only the pages in [indices] (0-based, in that order). */
    fun extractPages(pdf: File, indices: List<Int>, out: File) {
        PDDocument.load(pdf).use { src ->
            PDDocument().use { dst ->
                for (i in indices) dst.importPage(src.getPage(i))
                dst.save(out)
            }
        }
    }

    /**
     * Shrinks the pictures inside the PDF (text stays text). [level] 0 = light, 1 = medium, 2 = strong.
     */
    fun compress(pdf: File, out: File, level: Int, progress: (Int, Int) -> Unit) {
        val maxSide = intArrayOf(2000, 1500, 1000)[level]
        val quality = floatArrayOf(0.75f, 0.6f, 0.45f)[level]
        PDDocument.load(pdf).use { doc ->
            val seen = HashSet<Any>()
            val n = doc.numberOfPages
            fun shrink(res: PDResources?, depth: Int) {
                if (res == null || depth > 4) return
                for (name in res.xObjectNames.toList()) {
                    val x = try { res.getXObject(name) } catch (_: Exception) { null } ?: continue
                    if (x is PDFormXObject) { shrink(x.resources, depth + 1); continue }
                    if (x !is PDImageXObject) continue
                    if (!seen.add(x.cosObject)) continue
                    try {
                        if (x.isStencil || x.cosObject.containsKey(COSName.SMASK) || x.cosObject.containsKey(COSName.MASK)) continue
                        if (x.width * x.height < 200 * 200) continue
                        val bmp = x.image ?: continue
                        val k = min(1f, maxSide.toFloat() / max(bmp.width, bmp.height))
                        val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true) else bmp
                        val jpg = JPEGFactory.createFromImage(doc, flatten(small), quality)
                        res.put(name, jpg)
                    } catch (_: Throwable) {}
                }
            }
            for (i in 0 until n) { progress(i, n); shrink(doc.getPage(i).resources, 0) }
            doc.save(out)
        }
    }

    fun isEncrypted(pdf: File): Boolean = try {
        PDDocument.load(pdf).use { it.isEncrypted }
    } catch (e: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) { true }

    /** Protects the PDF with a password (AES). */
    fun lock(pdf: File, out: File, password: String) {
        PDDocument.load(pdf).use { doc ->
            val policy = StandardProtectionPolicy(password, password, AccessPermission())
            policy.encryptionKeyLength = 128
            policy.isPreferAES = true
            doc.protect(policy)
            doc.save(out)
        }
    }

    /** Opens a protected PDF with [password] and saves it without protection. Throws on a wrong password. */
    fun unlock(pdf: File, password: String, out: File) {
        PDDocument.load(pdf, password).use { doc ->
            doc.isAllSecurityToBeRemoved = true
            doc.save(out)
        }
    }

    /** Diagonal text watermark on every page. [opacity] 0..1, [size] 0.5..2 (relative). */
    fun watermark(pdf: File, out: File, text: String, color: Int, opacity: Float, size: Float, progress: (Int, Int) -> Unit) {
        PDDocument.load(pdf).use { doc ->
            val n = doc.numberOfPages
            var cache: Triple<Int, Int, Bitmap>? = null
            for (i in 0 until n) {
                progress(i, n)
                val page = doc.getPage(i)
                val (wd, hd) = PdfOps.displaySize(page)
                val k = 1400f / max(wd, hd)
                val w = max(1, (wd * k).toInt()); val h = max(1, (hd * k).toInt())
                val bmp = cache?.takeIf { it.first == w && it.second == h }?.third ?: watermarkBitmap(w, h, text, color, opacity, size).also {
                    cache?.third?.recycle(); cache = Triple(w, h, it)
                }
                PdfOps.stamp(doc, page, bmp)
            }
            doc.save(out)
        }
    }

    fun watermarkBitmap(w: Int, h: Int, text: String, color: Int, opacity: Float, size: Float): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val diag = sqrt((w * w + h * h).toDouble()).toFloat()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; alpha = (opacity * 255).toInt().coerceIn(10, 255)
            typeface = Typeface.create(FontUtil.typeface(FontUtil.CLAUDE), Typeface.BOLD)
            textSize = diag / max(6, text.length + 2) * 1.3f * size
        }
        val maxW = (diag * 0.85f).toInt()
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxW).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        c.save()
        c.translate(w / 2f, h / 2f)
        c.rotate(-Math.toDegrees(Math.atan2(h.toDouble(), w.toDouble())).toFloat())
        c.translate(-maxW / 2f, -layout.height / 2f)
        layout.draw(c)
        c.restore()
        return bmp
    }

    // ---------------------------------------------------------------- camera helpers
    /** Puts the two sides of an ID card on one A4 page (150 dpi). */
    fun idCardPage(front: Bitmap, back: Bitmap?): Bitmap {
        val pw = 1240; val ph = 1754
        val page = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val c = Canvas(page)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val cardW = pw * 0.62f
        fun put(b: Bitmap, top: Float) {
            val h = cardW * b.height / b.width
            val l = (pw - cardW) / 2
            c.drawBitmap(b, null, android.graphics.RectF(l, top, l + cardW, top + h), p)
        }
        put(front, ph * 0.10f)
        back?.let { put(it, ph * 0.52f) }
        return page
    }

    /** Splits a photo of an open book into its two pages, in reading order. */
    fun splitBook(b: Bitmap, rtl: Boolean): List<Bitmap> {
        val half = b.width / 2
        val left = Bitmap.createBitmap(b, 0, 0, half, b.height)
        val right = Bitmap.createBitmap(b, half, 0, b.width - half, b.height)
        return if (rtl) listOf(right, left) else listOf(left, right)
    }

    /** Writes the date and time in the bottom corner. */
    fun timestamp(b: Bitmap, text: String): Bitmap {
        val o = b.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(o)
        val ts = o.width * 0.035f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = ts; color = 0xFFFF8F00.toInt(); typeface = Typeface.DEFAULT_BOLD; setShadowLayer(ts * 0.12f, 0f, 0f, Color.BLACK) }
        val x = o.width - p.measureText(text) - ts
        c.drawText(text, x, o.height - ts, p)
        return o
    }
}
