package com.bsm.scanner

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Enhance the quality / resolution of an image or every page of a PDF. */
class EnhanceActivity : BaseActivity() {
    companion object { const val EXTRA_URI = "uri" }

    private var uri: Uri? = null
    private var isPdf = false
    private var srcPreview: Bitmap? = null
    private var outPreview: Bitmap? = null
    private lateinit var preview: ImageView
    private lateinit var busy: View
    private var previewJob: Job? = null

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) load(u) }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_enhance)
        setupToolbar(findViewById<MaterialToolbar>(R.id.toolbar))
        preview = findViewById(R.id.preview)
        busy = findViewById(R.id.busy)
        findViewById<View>(R.id.pick).setOnClickListener { pick.launch(arrayOf("application/pdf", "image/*")) }
        findViewById<View>(R.id.process).setOnClickListener { process() }
        preview.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> srcPreview?.let { preview.setImageBitmap(it) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> outPreview?.let { preview.setImageBitmap(it) }
            }
            true
        }
        val refresh = { updatePreview() }
        for (id in intArrayOf(R.id.scaleGroup, R.id.sharpGroup)) {
            findViewById<MaterialButtonToggleGroup>(id).addOnButtonCheckedListener { _, _, checked -> if (checked) refresh() }
        }
        for (id in intArrayOf(R.id.autoContrast, R.id.docMode, R.id.gray, R.id.bw)) {
            findViewById<MaterialSwitch>(id).setOnCheckedChangeListener { _, _ -> refresh() }
        }
        val u: Uri? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_URI)
        if (u != null) load(u)
        findViewById<View>(R.id.hint).visibility = View.GONE
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menu.add(0, 1, 0, R.string.choose_file).setIcon(R.drawable.ic_folder_open)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == 1) { pick.launch(arrayOf("application/pdf", "image/*")); return true }
        return super.onOptionsItemSelected(item)
    }

    private fun options(forPdf: Boolean): Enhance.Options {
        val scale = when (findViewById<MaterialButtonToggleGroup>(R.id.scaleGroup).checkedButtonId) {
            R.id.scale1 -> 1; R.id.scale3 -> 3; else -> 2
        }
        val sharp = when (findViewById<MaterialButtonToggleGroup>(R.id.sharpGroup).checkedButtonId) {
            R.id.sharp0 -> 0; R.id.sharp2 -> 2; else -> 1
        }
        return Enhance.Options(
            scale = if (forPdf) 1 else scale,
            sharpen = sharp,
            autoContrast = findViewById<MaterialSwitch>(R.id.autoContrast).isChecked,
            document = findViewById<MaterialSwitch>(R.id.docMode).isChecked,
            grayscale = findViewById<MaterialSwitch>(R.id.gray).isChecked,
            blackWhite = findViewById<MaterialSwitch>(R.id.bw).isChecked,
        )
    }

    private fun scaleChoice(): Int = when (findViewById<MaterialButtonToggleGroup>(R.id.scaleGroup).checkedButtonId) {
        R.id.scale1 -> 1; R.id.scale3 -> 3; else -> 2
    }

    private fun pdfDpi() = when (scaleChoice()) { 1 -> 150; 3 -> 300; else -> 220 }

    private fun load(u: Uri) {
        uri = u
        isPdf = FileUtil.mime(this, u) == "application/pdf"
        findViewById<TextView>(R.id.fileName).text = FileUtil.displayName(this, u)
        findViewById<View>(R.id.pick).visibility = View.GONE
        findViewById<View>(R.id.hint).visibility = View.VISIBLE
        busy.visibility = View.VISIBLE
        lifecycleScope.launch {
            srcPreview = withContext(Dispatchers.IO) {
                try {
                    if (isPdf) {
                        val f = FileUtil.copyToCache(this@EnhanceActivity, u, "enh_prev.pdf")
                        val s = PdfSource(f); val b = s.render(0, 1100); s.close(); b
                    } else FileUtil.decodeImage(this@EnhanceActivity, u, 1100)
                } catch (_: Throwable) { null }
            }
            busy.visibility = View.GONE
            if (srcPreview == null) {
                Dialogs.message(this@EnhanceActivity, R.string.error, getString(R.string.cannot_open)); return@launch
            }
            updatePreview()
        }
    }

    private fun updatePreview() {
        val src = srcPreview ?: return
        val o = options(false).apply { scale = 1 }
        previewJob?.cancel()
        busy.visibility = View.VISIBLE
        previewJob = lifecycleScope.launch {
            val out = withContext(Dispatchers.Default) { Enhance.process(src, o) }
            outPreview = out
            preview.setImageBitmap(out)
            busy.visibility = View.GONE
        }
    }

    private fun process() {
        val u = uri ?: run { pick.launch(arrayOf("application/pdf", "image/*")); return }
        val bar = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setPadding(Dialogs.dp(context, 24f), Dialogs.dp(context, 16f), Dialogs.dp(context, 24f), 0)
        }
        val dlg = MaterialAlertDialogBuilder(this).setTitle(R.string.enhancing).setView(bar).setCancelable(false).show()
        val stamp = FileUtil.stamp()
        val base = FileUtil.displayName(this, u).substringBeforeLast('.')
        val oPdf = options(true)
        val oImg = options(false)
        val dpi = pdfDpi()
        lifecycleScope.launch {
            try {
                val (saved, mime) = withContext(Dispatchers.IO) {
                    if (isPdf) {
                        val src = FileUtil.copyToCache(this@EnhanceActivity, u, "enh_src.pdf")
                        val s = PdfSource(src)
                        val out = File(cacheDir, "enh_$stamp.pdf")
                        val o = oPdf
                        try {
                            PDDocument().use { doc ->
                                for (i in 0 until s.pageCount) {
                                    runOnUiThread { bar.isIndeterminate = false; bar.max = s.pageCount; bar.progress = i }
                                    val (wPt, hPt) = s.size(i)
                                    val bmp = s.renderDpi(i, dpi, 3600)
                                    val res = Enhance.process(bmp, o)
                                    if (res !== bmp) bmp.recycle()
                                    val page = PDPage(PDRectangle(wPt, hPt))
                                    doc.addPage(page)
                                    val img = JPEGFactory.createFromImage(doc, res, Prefs.jpegQuality / 100f)
                                    PDPageContentStream(doc, page).use { it.drawImage(img, 0f, 0f, wPt, hPt) }
                                    res.recycle()
                                }
                                doc.save(out)
                            }
                        } finally { s.close(); src.delete() }
                        Pair(FileUtil.saveToPublic(this@EnhanceActivity, out, "${base}_HD.pdf", "application/pdf").also { out.delete() }, "application/pdf")
                    } else {
                        val bmp = FileUtil.decodeImage(this@EnhanceActivity, u, 4000) ?: throw RuntimeException(getString(R.string.cannot_open))
                        val res = Enhance.process(bmp, oImg)
                        val f = File(cacheDir, "enh_$stamp.jpg")
                        FileUtil.saveBitmap(res, f, quality = 95)
                        Pair(FileUtil.saveToPublic(this@EnhanceActivity, f, "${base}_HD_$stamp.jpg", "image/jpeg").also { f.delete() }, "image/jpeg")
                    }
                }
                dlg.dismiss()
                if (mime == "application/pdf") Prefs.addRecent(saved.toString())
                val b = MaterialAlertDialogBuilder(this@EnhanceActivity).setTitle(R.string.saved)
                    .setMessage(if (mime == "application/pdf") R.string.enhanced_pdf_saved else R.string.enhanced_img_saved)
                    .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(this@EnhanceActivity, saved, mime) }
                    .setNegativeButton(R.string.close, null)
                if (mime == "application/pdf") b.setPositiveButton(R.string.open) { _, _ ->
                    startActivity(Intent(this@EnhanceActivity, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, saved))
                }
                b.show()
            } catch (e: Throwable) {
                dlg.dismiss()
                Dialogs.message(this@EnhanceActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }
}
