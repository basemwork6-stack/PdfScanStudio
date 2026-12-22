package com.bsm.scanner

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Reads and edits Word, Excel and PowerPoint files.
 *
 * The editor is the page in assets/office, shared with the Windows program. It is shown in a WebView that can reach nothing
 * but this file: every request is answered here. The page reads the parts of the document (a docx/xlsx/pptx is a zip) and
 * sends back the parts it changed, always counted from the file as it was opened, which is kept in [base].
 */
class OfficeEditActivity : BaseActivity() {

    companion object {
        private const val EXTRA_NEW = "new_kind"
        private const val HOST = "https://bsm.local/office/"

        fun canEdit(kind: Office.Kind) = kind == Office.Kind.DOCX || kind == Office.Kind.XLSX || kind == Office.Kind.PPTX

        fun open(ctx: Context, uri: Uri) = ctx.startActivity(Intent(ctx, OfficeEditActivity::class.java).setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))

        /** [kind]: docx, xlsx or pptx. */
        fun create(ctx: Context, kind: String) = ctx.startActivity(Intent(ctx, OfficeEditActivity::class.java).putExtra(EXTRA_NEW, kind))

        fun mimeOf(kind: String) = when (kind) {
            "docx" -> Office.MIME_DOCX
            "xlsx" -> Office.MIME_XLSX
            else -> Office.MIME_PPTX
        }
    }

    private lateinit var web: WebView
    private lateinit var base: File
    private var zip: ZipFile? = null
    private var kind = "docx"
    private var docName = ""
    /** Where "save" writes; null for a new document and for files this app may only read. */
    private var target: Uri? = null
    private var dirty = false
    private var closeAfterSave = false

    private var onFile: ValueCallback<Array<Uri>>? = null
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        onFile?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        onFile = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        val root = FrameLayout(this).apply { setBackgroundColor(getColorCompat(R.color.brand)) }
        try {
            web = WebView(this)
        } catch (e: Throwable) {   // no WebView on this phone (or it is being updated)
            setContentView(root)
            return failed(e)
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.bsmBack ? window.bsmBack() : false") { if (it != "true") close() }
            }
        })
        setupWeb()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { load() }
                web.loadUrl(HOST + "index.html")
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failed(e)
            }
        }
    }

    private fun getColorCompat(id: Int) = androidx.core.content.ContextCompat.getColor(this, id)

    private fun load() {
        base = File(cacheDir, "office_${System.nanoTime()}.zip")
        val new = intent.getStringExtra(EXTRA_NEW)
        if (new != null) {
            kind = new
            docName = getString(when (new) { "docx" -> R.string.new_word_name; "xlsx" -> R.string.new_excel_name; else -> R.string.new_ppt_name }) + "." + new
            val names = assets.list("office") ?: emptyArray()
            val blank = if (isArabic() && "blank-ar.$new" in names) "blank-ar.$new" else "blank.$new"
            assets.open("office/$blank").use { i -> base.outputStream().use { i.copyTo(it) } }
        } else {
            val uri = intent.data ?: throw IllegalArgumentException(getString(R.string.cannot_open))
            kind = when (Office.kindOf(this, uri)) {
                Office.Kind.DOCX -> "docx"
                Office.Kind.XLSX -> "xlsx"
                Office.Kind.PPTX -> "pptx"
                else -> throw IllegalArgumentException(getString(R.string.unsupported_file))
            }
            docName = FileUtil.displayName(this, uri)
            contentResolver.openInputStream(uri)!!.use { i -> base.outputStream().use { i.copyTo(it) } }
            target = uri
            if (uri.scheme == "content") {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: Exception) {
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                }
                Prefs.addRecent(uri.toString())
            }
        }
        zip = ZipFile(base)   // fails for a password-protected document, which is not a zip
    }

    private fun isArabic() = resources.configuration.locales.get(0).language == "ar"

    /** The document can't be edited here: say so and offer to read it as pages. */
    private fun failed(e: Throwable) {
        android.util.Log.e("BSM", "office editor", e)
        if (isFinishing || isDestroyed) return
        val uri = intent.data
        MaterialAlertDialogBuilder(this).setTitle(R.string.error).setCancelable(false)
            .setMessage(getString(R.string.office_cannot_edit) + "\n" + (e.message ?: "").take(200))
            .apply {
                if (uri != null) setPositiveButton(R.string.office_read_only) { _, _ ->
                    startActivity(Intent(this@OfficeEditActivity, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    finish()
                }
            }
            .setNegativeButton(R.string.close) { _, _ -> finish() }.show()
    }

    // ---------------------------------------------------------------- the page
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb() {
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = true   // pictures picked for the document
            setSupportZoom(false)
            textZoom = 100
        }
        web.setBackgroundColor(Color.WHITE)
        web.overScrollMode = WebView.OVER_SCROLL_NEVER
        web.addJavascriptInterface(Bridge(), "BsmHost")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.scheme == "content" || url.scheme == "data" || url.scheme == "blob") return null
                val s = url.toString()
                return if (s.startsWith(HOST)) answer(Uri.decode(s.substring(HOST.length).substringBefore('?'))) else response(null, "text/plain")
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.toString().startsWith(HOST)) return false
                if (request.url.scheme == "https" || request.url.scheme == "http" || request.url.scheme == "mailto")
                    try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (_: Exception) {}
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                (view.parent as? ViewGroup)?.removeView(view)
                failed(RuntimeException(getString(R.string.office_too_big)))
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                onFile?.onReceiveValue(null)
                onFile = cb
                try { pickImage.launch("image/*") } catch (_: Exception) { cb.onReceiveValue(null); onFile = null }
                return true
            }

            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR)
                    android.util.Log.e("BSM", "office page: ${m.message()} ${m.sourceId()}:${m.lineNumber()}")
                return true
            }
        }
    }

    private fun response(body: InputStream?, mime: String): WebResourceResponse =
        WebResourceResponse(mime, if (mime.startsWith("text/") || mime.endsWith("json")) "utf-8" else null,
            if (body != null) 200 else 404, if (body != null) "OK" else "Not Found",
            mapOf("Cache-Control" to "no-store"), body ?: ByteArrayInputStream(ByteArray(0)))

    private fun answer(path: String): WebResourceResponse {
        try {
            if (path == "info.json") {
                val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                val names = JSONArray()
                for (e in zip!!.entries()) if (!e.isDirectory) names.put(e.name)
                val info = JSONObject().put("name", docName).put("kind", kind).put("lang", if (isArabic()) "ar" else "en")
                    .put("dark", night).put("desktop", false).put("parts", names)
                return response(ByteArrayInputStream(info.toString().toByteArray()), "application/json")
            }
            if (path.startsWith("part/")) {
                val z = zip!!
                val e = z.getEntry(path.substring(5)) ?: return response(null, "application/octet-stream")
                val bytes = synchronized(z) { z.getInputStream(e).use { it.readBytes() } }
                return response(ByteArrayInputStream(bytes), "application/octet-stream")
            }
            if (path == "font.ttf") return response(resources.openRawResource(R.font.bsm_naskh_regular), "font/ttf")
            if (path == "font-bold.ttf") return response(resources.openRawResource(R.font.bsm_naskh_bold), "font/ttf")
            if ('/' in path) return response(null, "text/plain")
            val mime = when (path.substringAfterLast('.')) {
                "html" -> "text/html"
                "css" -> "text/css"
                "js" -> "text/javascript"
                else -> "application/octet-stream"
            }
            return response(assets.open("office/$path"), mime)
        } catch (e: Exception) {
            android.util.Log.e("BSM", "office part $path", e)
            return response(null, "text/plain")
        }
    }

    private inner class Bridge {
        /** Runs on a thread of the WebView; the page gets its answer through bsmReply. */
        @JavascriptInterface
        fun call(id: String, what: String, body: String) {
            runOnUiThread { if (!isDestroyed) handle(id, what, body) }
        }
    }

    private fun reply(id: String, vararg answer: Pair<String, Any>) {
        val o = JSONObject()
        for ((k, v) in answer) o.put(k, v)
        web.evaluateJavascript("window.bsmReply(${JSONObject.quote(id)}, ${o.toString().replace("\u2028", " ").replace("\u2029", " ")})", null)
    }

    private fun handle(id: String, what: String, body: String) {
        when (what) {
            "ready" -> { android.util.Log.i("BSMTEST", "office ready $body"); reply(id, "ok" to true) }
            "failed" -> { reply(id, "ok" to true); failed(RuntimeException(body)) }
            "dirty" -> { dirty = body == "1"; reply(id, "ok" to true) }
            "close" -> { reply(id, "ok" to true); close() }
            "getclip" -> {
                val c = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                reply(id, "ok" to true, "text" to (if (c != null && c.itemCount > 0) c.getItemAt(0).coerceToText(this)?.toString() ?: "" else ""))
            }
            "save" -> if (target == null) askName(id, body) else save(id, body, target, docName)
            "saveas" -> askName(id, body)
            "pdf" -> withPdf(id, body) { f ->
                val name = DocTools.baseName(docName) + ".pdf"
                val uri = withContext(Dispatchers.IO) { FileUtil.saveToPublic(this@OfficeEditActivity, f, name, "application/pdf") }
                DocTools.savedDialog(this, uri, name, "application/pdf")
            }
            "print" -> withPdf(id, body) { f -> PdfOps.print(this, f, docName) }
            "share" -> background(id) {
                val f = File(File(cacheDir, "share").apply { mkdirs() }, docName.replace('/', '_'))
                withContext(Dispatchers.IO) { pack(body, f) }
                reply(id, "ok" to true, "saved" to false)
                FileUtil.shareFile(this, f, mimeOf(kind))
            }
            else -> reply(id, "ok" to false, "msg" to what)
        }
    }

    // ---------------------------------------------------------------- saving
    /** The file as it was opened plus the changes of the page. */
    private fun pack(changes: String, out: File) {
        val o = JSONObject(changes)
        val new = HashMap<String, ByteArray>()
        o.optJSONObject("files")?.let { m -> for (k in m.keys()) new[k] = m.getString(k).toByteArray() }
        o.optJSONObject("bin")?.let { m -> for (k in m.keys()) new[k] = Base64.decode(m.getString(k), Base64.DEFAULT) }
        val gone = HashSet<String>()
        o.optJSONArray("del")?.let { a -> for (i in 0 until a.length()) gone += a.getString(i) }
        val z = zip!!
        ZipOutputStream(out.outputStream().buffered()).use { dst ->
            for (e in z.entries()) {
                if (e.isDirectory || e.name in gone) continue
                dst.putNextEntry(ZipEntry(e.name))
                val b = new.remove(e.name)
                if (b != null) dst.write(b) else synchronized(z) { z.getInputStream(e).use { it.copyTo(dst) } }
                dst.closeEntry()
            }
            for ((k, b) in new) { dst.putNextEntry(ZipEntry(k)); dst.write(b); dst.closeEntry() }
        }
    }

    private fun background(id: String, work: suspend () -> Unit) {
        lifecycleScope.launch {
            try { work() } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.e("BSM", "office", e)
                closeAfterSave = false
                reply(id, "ok" to false, "saved" to false, "msg" to getString(R.string.error) + ": " + (e.message ?: e.toString()))
            }
        }
    }

    private fun askName(id: String, body: String) {
        val et = android.widget.EditText(this).apply { setText(DocTools.baseName(docName)); setSingleLine(); setSelectAllOnFocus(true) }
        val pad = Dialogs.dp(this, 22f)
        MaterialAlertDialogBuilder(this).setTitle(R.string.save_as_name)
            .setMessage(getString(R.string.office_save_where, FileUtil.savedWhere(this, false)))
            .setView(FrameLayout(this).apply { setPadding(pad, 0, pad, 0); addView(et) })
            .setPositiveButton(R.string.save) { _, _ ->
                val n = et.text.toString().trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { DocTools.baseName(docName) }
                save(id, body, null, if (n.endsWith(".$kind", true)) n else "$n.$kind")
            }
            .setNegativeButton(R.string.cancel) { d, _ -> d.cancel() }
            .setOnCancelListener { closeAfterSave = false; reply(id, "ok" to false, "saved" to false) }
            .show()
    }

    /** Writes the document over [to], or as a new file called [name] in the save folder. */
    private fun save(id: String, body: String, to: Uri?, name: String) = background(id) {
        var copy = false
        val uri = withContext(Dispatchers.IO) {
            val f = FileUtil.tempFile(this@OfficeEditActivity, "office_save", kind)
            try {
                pack(body, f)
                if (to != null) try {
                    contentResolver.openOutputStream(to, "wt")!!.use { o -> f.inputStream().use { it.copyTo(o) } }
                    return@withContext to
                } catch (e: SecurityException) { copy = true }          // opened from another app for reading only
                catch (e: java.io.FileNotFoundException) { copy = true }
                catch (e: UnsupportedOperationException) { copy = true }
                FileUtil.saveToPublic(this@OfficeEditActivity, f, name, mimeOf(kind))
            } finally { f.delete() }
        }
        target = uri
        docName = FileUtil.displayName(this, uri).ifBlank { name }
        Prefs.addRecent(uri.toString())
        dirty = false
        val msg = when {
            copy -> getString(R.string.office_saved_copy, docName, FileUtil.savedWhere(this, false))
            to == null -> getString(R.string.converted_saved, docName, FileUtil.savedWhere(this, false))
            else -> getString(R.string.saved)
        }
        reply(id, "ok" to true, "saved" to true, "name" to docName, "msg" to msg)
        if (closeAfterSave) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); finish() }
    }

    private fun withPdf(id: String, body: String, then: suspend (File) -> Unit) = background(id) {
        val dlg = DocTools.progress(this, R.string.working)
        try {
            val pdf = withContext(Dispatchers.IO) {
                val f = FileUtil.tempFile(this@OfficeEditActivity, "office_pdf", kind)
                try { pack(body, f); Office.toPdf(this@OfficeEditActivity, Uri.fromFile(f)) } finally { f.delete() }
            }
            dlg.dismiss()
            reply(id, "ok" to true, "saved" to false)
            then(pdf)
        } finally { dlg.dismiss() }
    }

    // ---------------------------------------------------------------- leaving
    private fun close() {
        if (!dirty) return finish()
        MaterialAlertDialogBuilder(this).setTitle(R.string.unsaved_title).setMessage(docName)
            .setPositiveButton(R.string.save) { _, _ -> closeAfterSave = true; web.evaluateJavascript("window.bsmSave('save')", null) }
            .setNegativeButton(R.string.discard) { _, _ -> finish() }
            .setNeutralButton(R.string.cancel, null).show()
    }

    override fun onDestroy() {
        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
        if (isFinishing) {
            try { zip?.close() } catch (_: Exception) {}
            if (::base.isInitialized) base.delete()
        }
    }
}
