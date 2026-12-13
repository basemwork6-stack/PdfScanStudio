package com.bsm.scanner

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Document tools: merge, convert PDF <-> Word / Excel, summary, delete pages. */
class ToolsActivity : BaseActivity() {
    companion object { const val EXTRA_START = "start" }

    private var pending: ((Uri) -> Unit)? = null
    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val p = pending; pending = null
        if (uri != null && p != null) p(uri)
    }

    private fun pickThen(mimes: Array<String>, then: (Uri) -> Unit) {
        pending = then
        pick.launch(mimes)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tb = MaterialToolbar(this)
        root.addView(tb, LinearLayout.LayoutParams(-1, Dialogs.dp(this, 56f)))
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Dialogs.dp(context, 12f), Dialogs.dp(context, 8f), Dialogs.dp(context, 12f), Dialogs.dp(context, 24f))
        }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        setupToolbar(tb, getString(R.string.act_tools))

        fun item(icon: Int, title: Int, sub: Int, run: () -> Unit) {
            val card = MaterialCardView(this).apply {
                radius = Dialogs.dp(context, 16f).toFloat()
                cardElevation = 0f
                strokeWidth = 0
                setCardBackgroundColor(ContextCompat.getColor(context, R.color.card_tint_4))
                isClickable = true; isFocusable = true
                setOnClickListener { run() }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(Dialogs.dp(context, 16f), Dialogs.dp(context, 14f), Dialogs.dp(context, 16f), Dialogs.dp(context, 14f))
            }
            row.addView(ImageView(this).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.brand))
                layoutParams = LinearLayout.LayoutParams(Dialogs.dp(context, 30f), Dialogs.dp(context, 30f))
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Dialogs.dp(context, 14f), 0, 0, 0)
            }
            texts.addView(TextView(this).apply {
                setText(title)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            })
            texts.addView(TextView(this).apply {
                setText(sub)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(row)
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Dialogs.dp(this@ToolsActivity, 8f) })
        }

        item(R.drawable.ic_call_merge, R.string.tool_merge_files, R.string.tool_merge_files_sub) {
            startActivity(Intent(this, MergeActivity::class.java))
        }
        item(R.drawable.ic_description, R.string.tool_pdf_to_word, R.string.tool_pdf_to_word_sub) {
            pickThen(arrayOf("application/pdf")) { u -> withPdf(u) { f, n -> DocTools.convertPdf(this, f, n, "docx") } }
        }
        item(R.drawable.ic_table_view, R.string.tool_pdf_to_excel, R.string.tool_pdf_to_excel_sub) {
            pickThen(arrayOf("application/pdf")) { u -> withPdf(u) { f, n -> DocTools.convertPdf(this, f, n, "xlsx") } }
        }
        item(R.drawable.ic_picture_as_pdf, R.string.tool_office_to_pdf, R.string.tool_office_to_pdf_sub) {
            pickThen(arrayOf(Office.MIME_DOCX, Office.MIME_XLSX, "application/msword", "application/vnd.ms-excel")) { u ->
                startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, u))
            }
        }
        val summary = {
            pickThen(arrayOf("application/pdf")) { u -> withPdf(u) { f, n -> DocTools.summary(this, f, n) } }
        }
        item(R.drawable.ic_summarize, R.string.tool_summary, R.string.tool_summary_sub) { summary() }
        item(R.drawable.ic_delete_sweep, R.string.tool_delete_pages, R.string.tool_delete_pages_sub) {
            pickThen(arrayOf("application/pdf")) { u ->
                startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_URI, u)
                    .putExtra(EditorActivity.EXTRA_ACTION, EditorActivity.ACTION_DELETE_PAGES))
            }
        }
        if (savedInstanceState == null && intent.getStringExtra(EXTRA_START) == "summary") summary()
    }

    /** Copies the picked PDF to the cache, then runs [then] with it and its display name. */
    private fun withPdf(uri: Uri, then: (java.io.File, String) -> Unit) {
        lifecycleScope.launch {
            try {
                val (f, n) = withContext(Dispatchers.IO) {
                    Pair(FileUtil.copyToCache(this@ToolsActivity, uri, "tool_${System.nanoTime()}.pdf"), FileUtil.displayName(this@ToolsActivity, uri))
                }
                then(f, n)
            } catch (e: Throwable) {
                Dialogs.message(this@ToolsActivity, R.string.error, e.message ?: e.toString())
            }
        }
    }
}
