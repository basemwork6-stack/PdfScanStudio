package com.bsm.scanner

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.TextPaint
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.tasks.Task
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * Translation on the phone itself (ML Kit): plain text, or the text of a photo written back in its place.
 * The files of a language (about 30 MB) are downloaded the first time it is used.
 */
object Translate {
    /** Languages whose writing can be read from a photo, with the OCR files they need. "" = Arabic or English. */
    private val READABLE = linkedMapOf(
        "" to listOf("ara", "eng"), "fr" to listOf("fra"), "de" to listOf("deu"), "es" to listOf("spa"), "it" to listOf("ita"),
        "pt" to listOf("por"), "tr" to listOf("tur"), "ru" to listOf("rus"), "zh" to listOf("chi_sim"), "hi" to listOf("hin"),
        "ur" to listOf("urd"), "fa" to listOf("fas"), "id" to listOf("ind"),
    )
    private val COMMON = listOf("ar", "en", "fr", "de", "es", "it", "pt", "tr", "ru", "zh", "hi", "ur", "fa", "id")
    private val RTL = setOf("ar", "fa", "ur", "he")

    private var from: String
        get() = Prefs.sp.getString("translate_from", "")!!.takeIf { it in READABLE } ?: ""
        set(v) = Prefs.sp.edit().putString("translate_from", v).apply()
    private var to: String
        get() = Prefs.sp.getString("translate_to", "ar")!!
        set(v) = Prefs.sp.edit().putString("translate_to", v).apply()

    private fun name(act: BaseActivity, code: String): String = if (code.isEmpty()) act.getString(R.string.translate_auto)
        else Locale(code).getDisplayLanguage(act.resources.configuration.let {
            if (android.os.Build.VERSION.SDK_INT >= 24) it.locales[0] else @Suppress("DEPRECATION") it.locale
        }).ifBlank { code }

    fun fromLabel(act: BaseActivity) = act.getString(R.string.translate_from, name(act, from))
    fun toLabel(act: BaseActivity) = act.getString(R.string.translate_to, name(act, to))

    fun chooseFrom(act: BaseActivity, then: () -> Unit) =
        choose(act, R.string.translate_from_title, READABLE.keys.toList(), from) { from = it; then() }

    fun chooseTo(act: BaseActivity, then: () -> Unit) {
        val rest = TranslateLanguage.getAllLanguages().filter { it !in COMMON }.sortedBy { name(act, it) }
        choose(act, R.string.translate_to_title, COMMON + rest, to) { to = it; then() }
    }

    private fun choose(act: BaseActivity, title: Int, codes: List<String>, now: String, then: (String) -> Unit) {
        MaterialAlertDialogBuilder(act).setTitle(title)
            .setSingleChoiceItems(codes.map { name(act, it) }.toTypedArray(), codes.indexOf(now)) { d, i -> d.dismiss(); then(codes[i]) }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** The languages for [text]: what was chosen, except that a text is never translated to its own language. */
    private fun pair(text: String): Pair<String, String> {
        val src = from.ifEmpty { if (text.count { it in '؀'..'ۿ' } > text.count { it in 'A'..'z' }) "ar" else "en" }
        val dst = if (to != src) to else if (src == "ar") "en" else "ar"
        return src to dst
    }

    /** The translator is left out for 32-bit phones, to keep the app small. */
    private fun available(act: BaseActivity) = File(act.applicationInfo.nativeLibraryDir, "libtranslate_jni.so").exists()

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
        addOnSuccessListener { if (c.isActive) c.resume(it) }
        addOnFailureListener { if (c.isActive) c.resumeWithException(it) }
        addOnCanceledListener { c.cancel() }
    }

    /** Translates [texts] (all of one language), asking before language files are downloaded. */
    private fun run(act: BaseActivity, texts: List<String>, then: suspend (List<String>, String) -> Unit) {
        if (!available(act)) { DocTools.googleTranslate(act, texts.joinToString("\n")); return }
        val (src, dst) = pair(texts.joinToString(" "))
        act.lifecycleScope.launch {
            val missing = try {
                val m = RemoteModelManager.getInstance()
                listOf(src, dst).filter { it != "en" && !m.isModelDownloaded(TranslateRemoteModel.Builder(it).build()).await() }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { failed(act, texts, e); return@launch }
            if (missing.isEmpty()) work(act, texts, src, dst, false, then)
            else MaterialAlertDialogBuilder(act).setTitle(R.string.cam_translate)
                .setMessage(act.getString(R.string.translate_download, missing.joinToString("، ") { name(act, it) }, missing.size * 30))
                .setPositiveButton(R.string.download) { _, _ -> work(act, texts, src, dst, true, then) }
                .setNeutralButton(R.string.translate_google) { _, _ -> DocTools.googleTranslate(act, texts.joinToString("\n")) }
                .setNegativeButton(R.string.cancel, null).show()
        }
    }

    private fun work(act: BaseActivity, texts: List<String>, src: String, dst: String, download: Boolean, then: suspend (List<String>, String) -> Unit) {
        val tr = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build())
        val dlg = DocTools.progress(act, if (download) R.string.downloading else R.string.translating)
        val job = act.lifecycleScope.launch {
            try {
                tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                dlg.findViewById<TextView>(android.R.id.message)?.setText(R.string.translating)
                val out = texts.map { t -> t.split('\n').map { line -> if (line.isBlank()) line else tr.translate(line).await() }.joinToString("\n") }
                then(out, dst)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failed(act, texts, e)
            } finally { dlg.dismiss(); tr.close() }
        }
        // a download waits for a connection: the back button gives up
        dlg.setCancelable(true)
        dlg.setCanceledOnTouchOutside(false)
        dlg.setOnCancelListener { job.cancel() }
    }

    private fun failed(act: BaseActivity, texts: List<String>, e: Throwable) {
        android.util.Log.e("BSM", "translate", e)
        MaterialAlertDialogBuilder(act).setTitle(R.string.cam_translate).setMessage(R.string.translate_failed)
            .setPositiveButton(R.string.translate_google) { _, _ -> DocTools.googleTranslate(act, texts.joinToString("\n")) }
            .setNegativeButton(R.string.close, null).show()
    }

    // ---------------------------------------------------------------- text
    fun text(act: BaseActivity, text: String) {
        if (!available(act)) { DocTools.googleTranslate(act, text); return }
        val row = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; val p = Dialogs.dp(act, 20f); setPadding(p, p / 2, p, 0) }
        fun button(label: () -> String, click: (() -> Unit) -> Unit) = MaterialButton(act, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = label(); isAllCaps = false
            setOnClickListener { click { this.text = label() } }
            row.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        button({ fromLabel(act) }) { chooseFrom(act, it) }
        button({ toLabel(act) }) { chooseTo(act, it) }
        MaterialAlertDialogBuilder(act).setTitle(R.string.cam_translate).setView(row)
            .setPositiveButton(R.string.translate_now) { _, _ -> run(act, listOf(text)) { out, _ -> DocTools.textResult(act, out[0], translated = true) } }
            .setNeutralButton(R.string.translate_google) { _, _ -> DocTools.googleTranslate(act, text) }
            .setNegativeButton(R.string.cancel, null).show()
    }

    // ---------------------------------------------------------------- picture
    /** Lines that belong together, so a sentence is translated whole. */
    private class Block(first: PageText.Piece) {
        val lines = arrayListOf(first)
        val box = RectF(first.box)
        fun takes(p: PageText.Piece): Boolean {
            val l = lines.last()
            val gap = p.box.top - l.box.bottom
            val shared = min(p.box.right, l.box.right) - max(p.box.left, l.box.left)
            return p.rtl == l.rtl && gap < l.box.height() * 0.8f && gap > -l.box.height() * 0.5f &&
                p.size < l.size * 1.3f && l.size < p.size * 1.3f && shared > 0.5f * min(p.box.width(), l.box.width())
        }
        fun add(p: PageText.Piece) { lines += p; box.union(p.box) }
        fun text(): String {
            val t = lines.joinToString(" ") { it.text }
            return if (from == "zh") t.replace(Regex("(?<=[\\u3000-\\u9fff]) (?=[\\u3000-\\u9fff])"), "") else t
        }
    }

    private fun blocks(pieces: List<PageText.Piece>): List<Block> {
        val out = ArrayList<Block>()
        for (p in pieces.sortedBy { it.box.top }) {
            if (p.text.none { it.isLetterOrDigit() }) continue
            out.lastOrNull { it.takes(p) }?.add(p) ?: out.add(Block(p))
        }
        return out
    }

    /** Reads the photo, translates it and shows the page with the translation in place of the text. */
    fun picture(act: BaseActivity, photo: Bitmap) {
        val langs = READABLE.getValue(from)
        Ocr.ensure(act, langs) {
            val dlg = DocTools.progress(act, R.string.reading_text)
            act.lifecycleScope.launch {
                val list = try {
                    withContext(Dispatchers.Default) { blocks(PageText.ofPicture(act, photo, langs)) }
                } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                    Dialogs.message(act, R.string.error, e.message ?: e.toString()); return@launch
                } finally { dlg.dismiss() }
                if (list.isEmpty()) { Toast.makeText(act, R.string.no_text_found, Toast.LENGTH_LONG).show(); return@launch }
                run(act, list.map { it.text() }) { out, dst ->
                    val made = withContext(Dispatchers.Default) { draw(photo, list, out, dst in RTL) }
                    show(act, photo, made, list.joinToString("\n") { it.text() }, out.joinToString("\n"))
                }
            }
        }
    }

    private fun draw(photo: Bitmap, list: List<Block>, texts: List<String>, rtl: Boolean): Bitmap {
        val page = photo.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(page)
        val fill = Paint()
        val papers = list.map { b -> b.lines.map { PageText.paper(photo, it.box) } }
        for ((i, b) in list.withIndex()) for ((j, l) in b.lines.withIndex()) {
            val pad = l.box.height() * 0.08f
            fill.color = papers[i][j]
            c.drawRect(l.box.left - pad, l.box.top - pad, l.box.right + pad, l.box.bottom + pad, fill)
        }
        for ((i, b) in list.withIndex()) {
            val paper = papers[i][0]
            var ink = b.lines[0].color
            if (ColorUtils.calculateContrast(ink, paper) < 3) ink = if (ColorUtils.calculateLuminance(paper) > 0.4) Color.BLACK else Color.WHITE
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; isFakeBoldText = b.lines[0].bold }
            var size = b.lines.map { it.size }.average().toFloat()
            val least = size * 0.45f
            fun layout() = Compat.staticLayout(texts[i], p.apply { textSize = size }, b.box.width().toInt(), Layout.Alignment.ALIGN_NORMAL, rtl, includePad = false)
            var l = layout()
            while (l.height > b.box.height() * 1.08f && size > least) { size *= 0.94f; l = layout() }
            c.save()
            c.translate(b.box.left, b.box.top + max(0f, (b.box.height() - l.height) / 2))
            l.draw(c)
            c.restore()
        }
        return page
    }

    private fun show(act: BaseActivity, photo: Bitmap, made: Bitmap, original: String, translated: String) {
        val d = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val pv = PageView(act)
        fun put(b: Bitmap) = pv.setPage(b, null, ArrayList(), 0, null)
        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); fitsSystemWindows = true }
        root.addView(FrameLayout(act).apply { addView(pv, FrameLayout.LayoutParams(-1, -1)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(TextView(act).apply {
            setText(R.string.translated_by); setTextColor(0xCCFFFFFF.toInt()); textSize = 12f; gravity = Gravity.CENTER
        })
        val bar = LinearLayout(act).apply { gravity = Gravity.CENTER }
        fun btn(icon: Int, label: Int, click: (MaterialButton) -> Unit) {
            val b = MaterialButton(act, null, com.google.android.material.R.attr.borderlessButtonStyle)
            b.setIconResource(icon); b.setText(label); b.isAllCaps = false; b.textSize = 12f; b.maxLines = 1
            b.setTextColor(Color.WHITE); b.iconTint = android.content.res.ColorStateList.valueOf(Color.WHITE)
            b.iconGravity = MaterialButton.ICON_GRAVITY_TOP
            b.setPadding(0, b.paddingTop, 0, b.paddingBottom)
            b.setOnClickListener { click(b) }
            bar.addView(b, LinearLayout.LayoutParams(0, -2, 1f))
        }
        fun file() = File(act.cacheDir, "translated_${FileUtil.stamp()}.jpg").also { FileUtil.saveBitmap(made, it, quality = 92) }
        var shownOriginal = false
        btn(R.drawable.ic_swap_vert, R.string.translate_original) { b ->
            shownOriginal = !shownOriginal
            b.setText(if (shownOriginal) R.string.translate_result else R.string.translate_original)
            put(if (shownOriginal) photo else made)
        }
        btn(R.drawable.ic_text_snippet, R.string.translate_text) { DocTools.textResult(act, "$translated\n\n———\n\n$original", translated = true) }
        btn(R.drawable.ic_share, R.string.share) {
            act.lifecycleScope.launch { FileUtil.shareFile(act, withContext(Dispatchers.IO) { file() }, "image/jpeg") }
        }
        btn(R.drawable.ic_save, R.string.save) {
            act.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { val f = file(); FileUtil.saveToPublic(act, f, f.name, "image/jpeg"); f.delete() }
                    Toast.makeText(act, act.getString(R.string.saved) + " · " + FileUtil.savedWhere(act, true), Toast.LENGTH_LONG).show()
                } catch (e: Throwable) { Dialogs.message(act, R.string.error, e.message ?: e.toString()) }
            }
        }
        btn(R.drawable.ic_close, R.string.close) { d.dismiss() }
        root.addView(bar)
        d.setContentView(root, android.view.ViewGroup.LayoutParams(-1, -1))
        d.show()
        put(made)
    }
}
