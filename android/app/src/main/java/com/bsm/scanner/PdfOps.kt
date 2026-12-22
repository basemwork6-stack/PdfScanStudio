package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/** Thread-safe wrapper around PdfRenderer (only one page may be open at a time). */
class PdfSource(val file: File) {
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(pfd)
    val pageCount: Int get() = renderer.pageCount
    private val lock = Any()

    /** Page size in points (rotation applied). */
    fun size(i: Int): Pair<Float, Float> = synchronized(lock) {
        renderer.openPage(i).use { Pair(it.width.toFloat(), it.height.toFloat()) }
    }

    /** Renders page [i] so that its longest side is [maxSide] px. */
    fun render(i: Int, maxSide: Int): Bitmap = synchronized(lock) {
        renderer.openPage(i).use { p ->
            val s = maxSide / max(p.width, p.height).toFloat()
            val w = max(1, (p.width * s).toInt()); val h = max(1, (p.height * s).toInt())
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    /** Renders at a given resolution in DPI. */
    fun renderDpi(i: Int, dpi: Int, maxSide: Int = 7000): Bitmap {
        val (w, h) = size(i)
        val side = (max(w, h) / 72f * dpi).toInt().coerceAtMost(maxSide)
        return render(i, side)
    }

    fun close() = synchronized(lock) {
        try { renderer.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
    }
}

object PdfOps {
    const val RENDER_SIDE = 2400

    private fun norm(r: Int) = ((r % 360) + 360) % 360

    /** Matrix mapping "display space" (rotated page, origin bottom-left, y up, points) to PDF user space. */
    private fun displayToUser(cb: PDRectangle, rotation: Int): Matrix {
        val x0 = cb.lowerLeftX; val y0 = cb.lowerLeftY; val w = cb.width; val h = cb.height
        return when (norm(rotation)) {
            90 -> Matrix(0f, 1f, -1f, 0f, x0 + w, y0)
            180 -> Matrix(-1f, 0f, 0f, -1f, x0 + w, y0 + h)
            270 -> Matrix(0f, -1f, 1f, 0f, x0, y0 + h)
            else -> Matrix(1f, 0f, 0f, 1f, x0, y0)
        }
    }

    fun displaySize(page: PDPage): Pair<Float, Float> {
        val cb = page.cropBox
        return if (norm(page.rotation) % 180 == 90) Pair(cb.height, cb.width) else Pair(cb.width, cb.height)
    }

    /**
     * A picture with transparency. The colour of its edges is carried on under the transparent part: viewers mix
     * neighbouring pixels when they scale it, and black there would show as a thin grey outline.
     */
    private fun lossless(doc: PDDocument, b: Bitmap): PDImageXObject {
        val w = b.width; val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val alpha = ByteArray(w * h) { (px[it] ushr 24).toByte() }
        val filled = BooleanArray(w * h) { alpha[it].toInt() != 0 }
        repeat(2) {
            val old = filled.copyOf()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (old[i]) continue
                val from = when {
                    x > 0 && old[i - 1] -> i - 1
                    x < w - 1 && old[i + 1] -> i + 1
                    y > 0 && old[i - w] -> i - w
                    y < h - 1 && old[i + w] -> i + w
                    else -> continue
                }
                px[i] = px[from]; filled[i] = true
            }
        }
        val rgb = ByteArray(w * h * 3)
        for (i in px.indices) {
            rgb[i * 3] = (px[i] shr 16).toByte(); rgb[i * 3 + 1] = (px[i] shr 8).toByte(); rgb[i * 3 + 2] = px[i].toByte()
        }
        fun packed(data: ByteArray) = java.io.ByteArrayInputStream(java.io.ByteArrayOutputStream().also { o ->
            java.util.zip.DeflaterOutputStream(o).use { it.write(data) }
        }.toByteArray())
        val img = PDImageXObject(doc, packed(rgb), COSName.FLATE_DECODE, w, h, 8, PDDeviceRGB.INSTANCE)
        if (alpha.any { it.toInt() != -1 })
            img.cosObject.setItem(COSName.SMASK, PDImageXObject(doc, packed(alpha), COSName.FLATE_DECODE, w, h, 8, PDDeviceGray.INSTANCE))
        return img
    }

    /** Draws an overlay bitmap (covering the whole rendered page) on top of the page content. */
    fun stamp(doc: PDDocument, page: PDPage, ov: Bitmap, photo: Boolean = false) {
        val w = ov.width; val h = ov.height
        val px = IntArray(w * h)
        ov.getPixels(px, 0, w, 0, 0, w, h)
        var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) if ((px[row + x] ushr 24) != 0) {
                if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y
            }
        }
        if (r < 0) return
        r++; b++
        val sub = Bitmap.createBitmap(ov, l, t, r - l, b - t)
        val img = if (photo) JPEGFactory.createFromImage(doc, sub, 0.9f) else lossless(doc, sub)
        val (wd, hd) = displaySize(page)
        val sx = wd / w; val sy = hd / h
        val m = displayToUser(page.cropBox, page.rotation)
        PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.transform(m)
            cs.drawImage(img, l * sx, hd - b * sy, (r - l) * sx, (b - t) * sy)
        }
    }

    /** Sets the crop box from a normalised rect (0..1, y down) in display space. */
    fun applyCrop(page: PDPage, n: RectF) {
        val (wd, hd) = displaySize(page)
        val m = displayToUser(page.cropBox, page.rotation)
        val pts = listOf(
            m.transformPoint(n.left * wd, (1 - n.top) * hd),
            m.transformPoint(n.right * wd, (1 - n.bottom) * hd)
        )
        val x0 = min(pts[0].x, pts[1].x); val x1 = max(pts[0].x, pts[1].x)
        val y0 = min(pts[0].y, pts[1].y); val y1 = max(pts[0].y, pts[1].y)
        val rect = PDRectangle(x0, y0, x1 - x0, y1 - y0)
        page.cropBox = rect
    }

    /**
     * Writes the edited document. [overlayFor] returns the page's overlay (with texts burned in) or null.
     */
    fun export(src: File, pages: List<PageState>, out: File, overlayFor: (PageState) -> Bitmap?) {
        PDDocument.load(src).use { doc ->
            val all = (0 until doc.numberOfPages).map { doc.getPage(it) }
            for (ps in pages) {
                val page = all[ps.origIndex]
                overlayFor(ps)?.let { ov ->
                    if (ps.flat) {
                        page.setContents(com.tom_roush.pdfbox.pdmodel.common.PDStream(doc))
                        page.resources = com.tom_roush.pdfbox.pdmodel.PDResources()
                        page.annotations = emptyList()
                    }
                    stamp(doc, page, ov, ps.flat); ov.recycle()
                }
                ps.crop?.let { applyCrop(page, it) }
                if (ps.rotation != 0) page.rotation = norm(page.rotation + ps.rotation)
            }
            val keep = pages.map { all[it.origIndex] }
            if (keep != all) {
                // pin inherited attributes before re-parenting pages
                for (p in all) {
                    p.mediaBox = p.mediaBox
                    p.cropBox = p.cropBox
                    p.resources = p.resources
                    p.rotation = p.rotation
                }
                val tree = doc.pages
                for (p in all) tree.remove(p)
                for (p in keep) tree.add(p)
            }
            doc.save(out)
        }
    }

    /** Burns movable texts into a copy of the overlay (creating one if needed). */
    fun overlayWithTexts(base: Bitmap?, w: Int, h: Int, texts: List<TextItem>): Bitmap? {
        if (base == null && texts.isEmpty()) return null
        val out = base?.copy(Bitmap.Config.ARGB_8888, true) ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (texts.isNotEmpty()) {
            val c = Canvas(out)
            for (t in texts) t.draw(c)
        }
        return out
    }

    enum class PageSize { FIT, A4, LETTER }

    sealed class MergeItem {
        abstract val uri: Uri
        class Image(override val uri: Uri, var rotation: Int = 0, var cropped: File? = null) : MergeItem()
        class Pdf(override val uri: Uri) : MergeItem()
    }

    /** Builds one PDF from images and PDFs, in order. */
    fun merge(
        ctx: Context, items: List<MergeItem>, out: File, size: PageSize, margin: Float, quality: Int,
        progress: (Int) -> Unit
    ) {
        val opened = ArrayList<PDDocument>()
        try {
            PDDocument().use { doc ->
                val merger = PDFMergerUtility()
                items.forEachIndexed { idx, it ->
                    progress(idx)
                    when (it) {
                        is MergeItem.Pdf -> {
                            val f = FileUtil.copyToCache(ctx, it.uri, "merge_$idx.pdf")
                            val d = PDDocument.load(f)
                            opened += d
                            merger.appendDocument(doc, d)
                        }
                        is MergeItem.Image -> {
                            var bmp = (it.cropped?.let { f -> FileUtil.decodeImage(ctx, Uri.fromFile(f)) }
                                ?: FileUtil.decodeImage(ctx, it.uri)) ?: return@forEachIndexed
                            if (it.rotation != 0) {
                                val m = android.graphics.Matrix().apply { postRotate(it.rotation.toFloat()) }
                                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                            }
                            addImagePage(doc, bmp, size, margin, quality)
                            bmp.recycle()
                        }
                    }
                }
                doc.save(out)
            }
        } finally {
            opened.forEach { try { it.close() } catch (_: Exception) {} }
        }
    }

    fun addImagePage(doc: PDDocument, bmp: Bitmap, size: PageSize, margin: Float, quality: Int) {
        val img = if (bmp.hasAlpha()) {
            val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(bmp, 0f, 0f, null) }
            JPEGFactory.createFromImage(doc, flat, quality / 100f)
        } else JPEGFactory.createFromImage(doc, bmp, quality / 100f)
        val landscape = bmp.width > bmp.height
        val rect = when (size) {
            PageSize.A4 -> if (landscape) PDRectangle(842f, 595f) else PDRectangle(595f, 842f)
            PageSize.LETTER -> if (landscape) PDRectangle(792f, 612f) else PDRectangle(612f, 792f)
            PageSize.FIT -> {
                val wPt = if (landscape) 842f else 595f
                PDRectangle(wPt + 2 * margin, wPt * bmp.height / bmp.width + 2 * margin)
            }
        }
        val page = PDPage(rect)
        doc.addPage(page)
        val aw = rect.width - 2 * margin; val ah = rect.height - 2 * margin
        val s = min(aw / bmp.width, ah / bmp.height)
        val dw = bmp.width * s; val dh = bmp.height * s
        PDPageContentStream(doc, page).use { cs ->
            cs.drawImage(img, (rect.width - dw) / 2, (rect.height - dh) / 2, dw, dh)
        }
    }

    fun print(ctx: Context, file: File, name: String) {
        val pm = ctx.getSystemService(Context.PRINT_SERVICE) as PrintManager
        pm.print(name, object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?, newAttributes: PrintAttributes, cancellationSignal: CancellationSignal?,
                callback: LayoutResultCallback, extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) { callback.onLayoutCancelled(); return }
                callback.onLayoutFinished(
                    PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), true
                )
            }

            override fun onWrite(
                pages: Array<out PageRange>?, destination: ParcelFileDescriptor, cancellationSignal: CancellationSignal?,
                callback: WriteResultCallback
            ) {
                try {
                    file.inputStream().use { inp -> FileOutputStream(destination.fileDescriptor).use { inp.copyTo(it) } }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback.onWriteFailed(e.message)
                }
            }
        }, null)
    }
}
