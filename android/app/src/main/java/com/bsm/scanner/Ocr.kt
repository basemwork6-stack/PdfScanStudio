package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

/**
 * Offline text recognition (Arabic + English) with Tesseract. The language files (~5 MB)
 * are downloaded once on first use, so the app itself stays small.
 */
object Ocr {
    private val LANGS = listOf("ara", "eng")
    private const val BASE = "https://github.com/tesseract-ocr/tessdata_fast/raw/main/"

    private fun root(ctx: Context) = File(ctx.filesDir, "tesseract")
    private fun data(ctx: Context) = File(root(ctx), "tessdata").apply { mkdirs() }

    fun ready(ctx: Context) = LANGS.all { File(data(ctx), "$it.traineddata").length() > 100_000 }

    private fun download(ctx: Context, progress: (Int) -> Unit) {
        LANGS.forEachIndexed { i, l ->
            val dst = File(data(ctx), "$l.traineddata")
            if (dst.length() > 100_000) return@forEachIndexed
            val tmp = File(dst.path + ".part")
            var url = URL(BASE + "$l.traineddata")
            var conn: HttpURLConnection
            var hops = 0
            while (true) {
                conn = url.openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20000; conn.readTimeout = 30000
                val code = conn.responseCode
                if (code in 300..399 && hops++ < 5) { url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue }
                if (code != 200) throw RuntimeException("HTTP $code")
                break
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) progress(((i + done.toFloat() / total) * 100 / LANGS.size).toInt())
                    }
                }
            }
            if (!tmp.renameTo(dst)) throw RuntimeException("cannot save $l")
        }
    }

    /** Makes sure the language files exist (asking to download them), then calls [then]. */
    fun ensure(act: BaseActivity, then: () -> Unit) {
        if (ready(act)) { then(); return }
        MaterialAlertDialogBuilder(act).setTitle(R.string.ocr_download_title)
            .setMessage(R.string.ocr_download_msg)
            .setPositiveButton(R.string.download) { _, _ ->
                val bar = LinearProgressIndicator(act).apply { max = 100; isIndeterminate = true }
                val box = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(Dialogs.dp(act, 24f), Dialogs.dp(act, 16f), Dialogs.dp(act, 24f), 0)
                    addView(TextView(act).apply { setText(R.string.downloading) }); addView(bar)
                }
                val d = MaterialAlertDialogBuilder(act).setView(box).setCancelable(false).show()
                act.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            download(act) { p -> act.runOnUiThread { bar.isIndeterminate = false; bar.progress = p } }
                        }
                        d.dismiss(); then()
                    } catch (e: Throwable) {
                        d.dismiss()
                        Dialogs.message(act, R.string.error, act.getString(R.string.download_failed) + "\n" + (e.message ?: ""))
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Recognises the text of [src]. Call from a background thread. */
    fun recognize(ctx: Context, src: Bitmap): String {
        // grey, and a size Tesseract likes (text height ~30 px)
        val longSide = max(src.width, src.height)
        val k = when { longSide > 3000 -> 3000f / longSide; longSide < 1200 -> 1600f / longSide; else -> 1f }
        val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val g = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(g).drawBitmap(Bitmap.createScaledBitmap(src, w, h, true), 0f, 0f,
            Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) })
        val tess = TessBaseAPI()
        try {
            if (!tess.init(root(ctx).absolutePath, LANGS.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY))
                throw RuntimeException("OCR init failed")
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(g)
            return (tess.utF8Text ?: "").replace(Regex("\n{3,}"), "\n\n").trim()
        } finally {
            tess.recycle()
            g.recycle()
        }
    }
}
