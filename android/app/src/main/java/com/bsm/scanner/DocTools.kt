package com.bsm.scanner

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** PDF -> Word / Excel conversion and the PDF summary screen, shared by the editor and the tools page. */
object DocTools {

    fun progress(act: BaseActivity, msg: Int): AlertDialog {
        val v = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Dialogs.dp(act, 24f), Dialogs.dp(act, 20f), Dialogs.dp(act, 24f), Dialogs.dp(act, 20f))
            addView(CircularProgressIndicator(act).apply { isIndeterminate = true })
            addView(TextView(act).apply { id = android.R.id.message; text = act.getString(msg); setPadding(Dialogs.dp(act, 16f), 0, 0, 0) })
        }
        return MaterialAlertDialogBuilder(act).setView(v).setCancelable(false).show()
    }

    fun baseName(name: String) = name.substringBeforeLast('.').ifBlank { "document" }

    /**
     * Converts [pdf] to Word ("docx"), Excel ("xlsx") or PowerPoint ("pptx") and saves it to the save folder.
     * Word asks whether the result should look exactly like the PDF or be flowing, editable text.
     */
    fun convertPdf(act: BaseActivity, pdf: File, name: String, kind: String, exact: Boolean? = null) {
        if (exact != null) { withOcr(act, pdf) { convertNow(act, pdf, name, kind, exact) }; return }
        if (kind == "docx") {
            val items = arrayOf(act.getString(R.string.conv_exact) + "\n" + act.getString(R.string.conv_exact_hint),
                act.getString(R.string.conv_flow) + "\n" + act.getString(R.string.conv_flow_hint))
            MaterialAlertDialogBuilder(act).setTitle(R.string.conv_mode_title)
                .setItems(items) { _, which -> withOcr(act, pdf) { convertNow(act, pdf, name, kind, which == 0) } }
                .setNegativeButton(R.string.cancel, null).show()
        } else withOcr(act, pdf) { convertNow(act, pdf, name, kind, true) }
    }

    /** For scans: offers the OCR language files first, so the text can be read. */
    private fun withOcr(act: BaseActivity, pdf: File, then: () -> Unit) {
        if (Ocr.ready(act)) { then(); return }
        act.lifecycleScope.launch {
            val scan = withContext(Dispatchers.IO) { PdfConvert.needsOcr(pdf) }
            if (scan) Ocr.ensure(act, then = then) else then()
        }
    }

    private fun convertNow(act: BaseActivity, pdf: File, name: String, kind: String, exact: Boolean) {
        val dlg = progress(act, when (kind) { "docx" -> R.string.converting_word; "xlsx" -> R.string.converting_excel; else -> R.string.converting_ppt })
        val k = when (kind) { "docx" -> PdfConvert.Kind.DOCX; "xlsx" -> PdfConvert.Kind.XLSX; else -> PdfConvert.Kind.PPTX }
        val mime = when (kind) { "docx" -> Office.MIME_DOCX; "xlsx" -> Office.MIME_XLSX; else -> Office.MIME_PPTX }
        val fileName = baseName(name) + "." + kind
        val msg = dlg.findViewById<TextView>(android.R.id.message)
        val base = msg?.text?.toString() ?: ""
        act.lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val out = File(act.cacheDir, "conv_${System.nanoTime()}.$kind")
                    val ok = PdfConvert.run(act, pdf, out, k, exact) { i, n ->
                        if (n > 1) act.runOnUiThread { msg?.text = "$base  ${minOf(i + 1, n)}/$n" }
                    }
                    if (!ok) null else FileUtil.saveToPublic(act, out, fileName, mime).also { out.delete() }
                }
                dlg.dismiss()
                if (uri == null) { Dialogs.message(act, R.string.convert_title, act.getString(R.string.no_text_layer)); return@launch }
                MaterialAlertDialogBuilder(act).setTitle(R.string.saved)
                    .setMessage(act.getString(R.string.converted_saved, fileName, FileUtil.savedWhere(act, false)))
                    .setPositiveButton(R.string.open) { _, _ -> openExternal(act, uri, mime) }
                    .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(act, uri, mime) }
                    .setNegativeButton(R.string.close, null).show()
            } catch (e: Throwable) {
                dlg.dismiss()
                android.util.Log.e("BSM", "convert failed", e)
                Dialogs.message(act, R.string.error, e.message ?: e.toString())
            }
        }
    }

    /** Opens a saved file: Word, Excel and PowerPoint in our own editor, anything else in the phone's app for it. */
    fun openExternal(ctx: Context, uri: Uri, mime: String) {
        if (mime == Office.MIME_DOCX || mime == Office.MIME_XLSX || mime == Office.MIME_PPTX) return OfficeEditActivity.open(ctx, uri)
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, R.string.no_app_to_open, Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- summary
    fun summary(act: BaseActivity, pdf: File, name: String) {
        val dlg = progress(act, R.string.summarizing)
        act.lifecycleScope.launch {
            val res = try {
                withContext(Dispatchers.IO) {
                    val text = Office.pdfText(pdf)
                    Triple(text, Summarizer.summarize(text), Summarizer.keywords(text))
                }
            } catch (e: Throwable) {
                android.util.Log.e("BSM", "summary failed", e); null
            }
            dlg.dismiss()
            if (res == null || res.first.isBlank()) {
                Dialogs.message(act, R.string.summary_title, act.getString(R.string.no_text_layer)); return@launch
            }
            showSummary(act, res.first, res.second, res.third, name)
        }
    }

    private fun showSummary(act: BaseActivity, full: String, sents: List<String>, keys: List<String>, name: String) {
        var long = false
        var points = Summarizer.points(sents)
        fun allText() = act.getString(R.string.summary_of, name) + ":\n\n" + points.joinToString("\n") { "• $it" }
        fun copy(t: String) {
            (act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("summary", t))
            Toast.makeText(act, R.string.copied, Toast.LENGTH_SHORT).show()
        }
        val pad = Dialogs.dp(act, 20f)
        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, Dialogs.dp(act, 8f), pad, 0) }
        val words = full.split(Regex("\\s+")).count { it.isNotBlank() }
        val info = TextView(act).apply { textSize = 12f; alpha = 0.8f }
        fun updInfo() {
            info.text = act.getString(R.string.summary_info, words, points.size) +
                (if (keys.isNotEmpty()) "\n" + act.getString(R.string.summary_keywords, keys.joinToString("، ")) else "")
        }
        root.addView(info)
        val list = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(0, Dialogs.dp(act, 6f), 0, Dialogs.dp(act, 6f)) }
        val brand = androidx.core.content.ContextCompat.getColor(act, R.color.brand)
        fun fill() {
            list.removeAllViews()
            points.forEachIndexed { i, pt ->
                val r = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP
                    isBaselineAligned = false
                    setPadding(0, Dialogs.dp(act, 6f), 0, Dialogs.dp(act, 6f))
                }
                r.addView(TextView(act).apply {
                    text = String.format(java.util.Locale.getDefault(), "%d", i + 1)
                    setTextColor(android.graphics.Color.WHITE); textSize = 12f; gravity = Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(brand) }
                    layoutParams = LinearLayout.LayoutParams(Dialogs.dp(act, 22f), Dialogs.dp(act, 22f)).apply { topMargin = Dialogs.dp(act, 2f) }
                })
                r.addView(TextView(act).apply {
                    text = pt; textSize = 15f; setTextIsSelectable(true); setLineSpacing(0f, 1.15f)
                    setPadding(Dialogs.dp(act, 10f), 0, Dialogs.dp(act, 4f), 0)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                r.addView(MaterialButton(act, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                    setIconResource(R.drawable.ic_content_copy); iconSize = Dialogs.dp(act, 18f)
                    contentDescription = act.getString(R.string.copy_point); Compat.tooltip(this, contentDescription)
                    minimumWidth = 0; minimumHeight = 0; minWidth = Dialogs.dp(act, 36f); minHeight = Dialogs.dp(act, 36f)
                    setOnClickListener { copy("• $pt") }
                })
                list.addView(r)
                if (i < points.size - 1) list.addView(android.view.View(act).apply {
                    setBackgroundColor(0x22888888)
                }, LinearLayout.LayoutParams(-1, 1))
            }
            updInfo()
        }
        fill()
        val scroll = ScrollView(act).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { height = (act.resources.displayMetrics.heightPixels * 0.45f).toInt() })
        root.addView(MaterialButton(act, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = act.getString(R.string.copy_all_points); setIconResource(R.drawable.ic_content_copy)
            setOnClickListener { copy(allText()) }
        }, LinearLayout.LayoutParams(-1, -2))
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        var tts: TextToSpeech? = null
        fun btn(icon: Int, label: Int, click: (MaterialButton) -> Unit) = MaterialButton(act, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
            setIconResource(icon); contentDescription = act.getString(label); Compat.tooltip(this, contentDescription)
            setOnClickListener { click(this) }
        }
        row.addView(btn(R.drawable.ic_volume_up, R.string.listen) { b ->
            val t = tts
            if (t != null && t.isSpeaking) { t.stop(); b.setIconResource(R.drawable.ic_volume_up); return@btn }
            b.setIconResource(R.drawable.ic_stop)
            speak(act, points.joinToString("\n"), { tts = it }) { act.runOnUiThread { b.setIconResource(R.drawable.ic_volume_up) } }
        })
        row.addView(btn(R.drawable.ic_share, R.string.share) {
            act.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, allText())
            }, act.getString(R.string.share)))
        })
        row.addView(btn(R.drawable.ic_description, R.string.save_summary_word) {
            val paras = points.map { "• $it" }
            act.lifecycleScope.launch {
                try {
                    val fileName = baseName(name) + "_" + act.getString(R.string.summary_suffix) + ".docx"
                    val uri = withContext(Dispatchers.IO) {
                        val out = File(act.cacheDir, "summary_${System.nanoTime()}.docx")
                        Office.textToDocx(act.getString(R.string.summary_of, name), paras, out)
                        FileUtil.saveToPublic(act, out, fileName, Office.MIME_DOCX).also { out.delete() }
                    }
                    Toast.makeText(act, act.getString(R.string.converted_saved, fileName, FileUtil.savedWhere(act, false)), Toast.LENGTH_LONG).show()
                    openExternal(act, uri, Office.MIME_DOCX)
                } catch (e: Throwable) { Dialogs.message(act, R.string.error, e.message ?: e.toString()) }
            }
        })
        root.addView(row)
        val d = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.summary_title)
            .setView(root)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.summary_longer, null)
            .setOnDismissListener { tts?.stop(); tts?.shutdown() }
            .show()
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { b ->
            long = !long
            points = Summarizer.points(if (long) Summarizer.summarize(full, 0.4f, 30) else sents)
            fill()
            (b as TextView).setText(if (long) R.string.summary_shorter else R.string.summary_longer)
        }
    }

    /** Reads [text] aloud with the phone's text-to-speech voice. */
    fun speak(act: BaseActivity, text: String, keep: (TextToSpeech) -> Unit, done: () -> Unit) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(act.applicationContext) { status ->
            val t = engine ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                act.runOnUiThread { Toast.makeText(act, R.string.tts_unavailable, Toast.LENGTH_LONG).show(); done() }
                return@TextToSpeech
            }
            val arabic = text.count { it in '؀'..'ۿ' } > text.count { it in 'A'..'z' }
            val r = t.setLanguage(if (arabic) Locale("ar") else Locale.ENGLISH)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                act.runOnUiThread {
                    MaterialAlertDialogBuilder(act).setMessage(R.string.tts_no_voice)
                        .setPositiveButton(R.string.open_settings) { _, _ ->
                            try { act.startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) {}
                        }.setNegativeButton(R.string.close, null).show()
                    done()
                }
                return@TextToSpeech
            }
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (id == "last") done() }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { done() }
            })
            val max = TextToSpeech.getMaxSpeechInputLength() - 10
            val chunks = ArrayList<String>()
            var cur = StringBuilder()
            for (part in text.split(Regex("(?<=[.!?؟\\n])"))) {
                if (cur.length + part.length > max) { if (cur.isNotEmpty()) chunks += cur.toString(); cur = StringBuilder() }
                if (part.length > max) part.chunked(max).forEach { chunks += it } else cur.append(part)
            }
            if (cur.isNotBlank()) chunks += cur.toString()
            chunks.forEachIndexed { i, c ->
                t.speak(c, TextToSpeech.QUEUE_ADD, null, if (i == chunks.size - 1) "last" else "c$i")
            }
        }
        keep(engine)
    }

    // ---------------------------------------------------------------- shared result dialogs
    /** "Saved" dialog with open / share for a file written by [FileUtil.saveToPublic]. */
    fun savedDialog(act: BaseActivity, uri: Uri, fileName: String, mime: String) {
        MaterialAlertDialogBuilder(act).setTitle(R.string.saved)
            .setMessage(act.getString(R.string.converted_saved, fileName, FileUtil.savedWhere(act, mime.startsWith("image/"))))
            .setPositiveButton(R.string.open) { _, _ -> openExternal(act, uri, mime) }
            .setNeutralButton(R.string.share) { _, _ -> FileUtil.shareUri(act, uri, mime) }
            .setNegativeButton(R.string.close, null).show()
    }

    fun copyText(ctx: Context, t: String) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", t))
        Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    fun shareText(ctx: Context, t: String) {
        try {
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), null))
        } catch (_: Exception) {}
    }

    /** Recognised text: editable, with copy, share, translate and save as Word. */
    fun textResult(act: BaseActivity, text: String, translated: Boolean = false) {
        val et = android.widget.EditText(act).apply {
            setText(text)
            setTextIsSelectable(true)
            gravity = Gravity.TOP or Gravity.START
            textSize = 15f
            background = null
        }
        val box = ScrollView(act).apply {
            setPadding(Dialogs.dp(act, 20f), Dialogs.dp(act, 4f), Dialogs.dp(act, 20f), 0)
            addView(et)
        }
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun btn(icon: Int, label: Int, click: () -> Unit) = MaterialButton(act, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setIconResource(icon); setText(label); isAllCaps = false; textSize = 12f
            iconGravity = MaterialButton.ICON_GRAVITY_TOP
            setOnClickListener { click() }
        }
        row.addView(btn(R.drawable.ic_content_copy, R.string.copy) { copyText(act, et.text.toString()) })
        row.addView(btn(R.drawable.ic_share, R.string.share) { shareText(act, et.text.toString()) })
        row.addView(btn(R.drawable.ic_translate, R.string.cam_translate) { Translate.text(act, et.text.toString()) })
        row.addView(btn(R.drawable.ic_description, R.string.save_word) {
            val t = et.text.toString()
            act.lifecycleScope.launch {
                try {
                    val name = "BSM_text_${FileUtil.stamp()}.docx"
                    val uri = withContext(Dispatchers.IO) {
                        val out = File(act.cacheDir, name)
                        Office.textToDocx(act.getString(R.string.extracted_text), t.split(Regex("\n+")).filter { it.isNotBlank() }, out)
                        FileUtil.saveToPublic(act, out, name, Office.MIME_DOCX).also { out.delete() }
                    }
                    savedDialog(act, uri, name, Office.MIME_DOCX)
                } catch (e: Throwable) {
                    Dialogs.message(act, R.string.error, e.message ?: e.toString())
                }
            }
        })
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            addView(box, LinearLayout.LayoutParams(-1, (act.resources.displayMetrics.heightPixels * 0.5f).toInt()))
            addView(row)
            if (translated) addView(TextView(act).apply { setText(R.string.translated_by); textSize = 12f; gravity = Gravity.CENTER })
        }
        val d = MaterialAlertDialogBuilder(act).setTitle(if (translated) R.string.translate_result else R.string.extracted_text).setView(root)
            .setPositiveButton(R.string.close, null).show()
        d.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** Sends [text] to the phone's translator (Google Translate if installed), else to any app that can take text. */
    fun googleTranslate(act: BaseActivity, text: String) {
        val gt = "com.google.android.apps.translate"
        val tries = listOf(
            Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, text).setPackage(gt),
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).setPackage(gt),
        )
        for (i in tries) {
            try { act.startActivity(i); return } catch (_: ActivityNotFoundException) {} catch (_: SecurityException) {}
        }
        MaterialAlertDialogBuilder(act).setTitle(R.string.cam_translate).setMessage(R.string.no_translator)
            .setPositiveButton(R.string.share) { _, _ -> shareText(act, text) }
            .setNeutralButton(R.string.copy) { _, _ -> copyText(act, text) }
            .setNegativeButton(R.string.close, null).show()
    }

    /** A scanned QR / barcode: open a link, copy, share. */
    fun codeResult(act: BaseActivity, text: String, closed: () -> Unit) {
        val isLink = Regex("^(https?://|www\\.)", RegexOption.IGNORE_CASE).containsMatchIn(text.trim())
        val b = MaterialAlertDialogBuilder(act).setTitle(R.string.code_found).setMessage(text)
            .setNeutralButton(R.string.copy) { _, _ -> copyText(act, text) }
            .setNegativeButton(R.string.share) { _, _ -> shareText(act, text) }
            .setOnDismissListener { closed() }
        if (isLink) b.setPositiveButton(R.string.open_link) { _, _ ->
            val u = text.trim().let { if (it.startsWith("www", true)) "https://$it" else it }
            try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Exception) {}
        } else b.setPositiveButton(R.string.ok, null)
        val d = b.show()
        d.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }
}
