package com.bsm.scanner

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

object Dialogs {
    val PALETTE = intArrayOf(
        Color.WHITE, Color.BLACK, 0xFF424242.toInt(), 0xFF9E9E9E.toInt(), 0xFFF5F5F5.toInt(), 0xFFFFF8E1.toInt(),
        0xFFD32F2F.toInt(), 0xFFF57C00.toInt(), 0xFFFBC02D.toInt(), 0xFF388E3C.toInt(), 0xFF1976D2.toInt(), 0xFF0D47A1.toInt(),
        0xFF7B1FA2.toInt(), 0xFFC2185B.toInt(), 0xFF00897B.toInt(), 0xFF5D4037.toInt(), 0xFFFFEB3B.toInt(), 0xFF81D4FA.toInt(),
    )

    fun dp(ctx: Context, v: Float) = (v * ctx.resources.displayMetrics.density).toInt()

    fun swatch(ctx: Context, color: Int, sizeDp: Float = 40f): View = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(ctx, 1.5f), 0x55000000)
        }
        layoutParams = ViewGroup.MarginLayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp)).apply {
            setMargins(dp(ctx, 5f), dp(ctx, 5f), dp(ctx, 5f), dp(ctx, 5f))
        }
    }

    /** Colour picker: palette + hex code + optional "pick from page" action. */
    fun pickColor(act: Activity, current: Int, onPickFromPage: (() -> Unit)?, onColor: (Int) -> Unit) {
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 20f), dp(act, 8f), dp(act, 20f), 0)
        }
        val grid = GridLayout(act).apply { columnCount = 6 }
        root.addView(grid)
        val hexL = TextInputLayout(act).apply { hint = act.getString(R.string.color_hex) }
        val hex = TextInputEditText(hexL.context).apply {
            setText(String.format("#%06X", 0xFFFFFF and current))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        hexL.addView(hex)
        root.addView(hexL)
        val dlg = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.choose_color)
            .setView(root)
            .setPositiveButton(R.string.ok) { _, _ ->
                try { onColor(Color.parseColor(hex.text.toString().trim())) } catch (_: Exception) {}
            }
            .setNegativeButton(R.string.cancel, null)
        if (onPickFromPage != null) dlg.setNeutralButton(R.string.pick_from_page) { _, _ -> onPickFromPage() }
        val d = dlg.create()
        for (c in PALETTE) {
            val v = swatch(act, c)
            v.setOnClickListener { onColor(c); d.dismiss() }
            grid.addView(v)
        }
        d.show()
    }

    /** List of fonts with a preview of each one. */
    fun pickFont(act: Activity, onFont: (String) -> Unit) {
        val fonts = FontUtil.list(act)
        val adapter = object : ArrayAdapter<FontUtil.FontEntry>(act, android.R.layout.simple_list_item_1, fonts) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                val f = fonts[position]
                tv.text = f.name + "  —  أبجد Abc"
                tv.typeface = FontUtil.typeface(f.id)
                return tv
            }
        }
        MaterialAlertDialogBuilder(act)
            .setTitle(R.string.choose_font)
            .setAdapter(adapter) { _, which -> onFont(fonts[which].id) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    class TextResult(val text: String, val sizePt: Float, val color: Int, val font: String, val bold: Boolean) {
        fun withColor(c: Int) = TextResult(text, sizePt, c, font, bold)
    }

    /** Add / edit text dialog. [onDelete] is shown only when editing. */
    fun editText(
        act: Activity, initial: TextResult?, onDelete: (() -> Unit)?,
        onPickFromPage: ((TextResult) -> Unit)? = null, onOk: (TextResult) -> Unit
    ) {
        var dialog: androidx.appcompat.app.AlertDialog? = null
        var pickAction: () -> Unit = {}
        fun pickNow() = pickAction()
        var font = initial?.font ?: Prefs.defaultFont
        var color = initial?.color ?: Prefs.defaultTextColor
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 20f), dp(act, 8f), dp(act, 20f), 0)
        }
        val til = TextInputLayout(act).apply { hint = act.getString(R.string.text_hint) }
        val et = TextInputEditText(til.context).apply {
            setText(initial?.text ?: "")
            minLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
        }
        til.addView(et)
        root.addView(til)

        val sizeLabel = TextView(act).apply { setPadding(0, dp(act, 10f), 0, 0) }
        val slider = Slider(act).apply {
            valueFrom = 6f; valueTo = 96f; stepSize = 1f
            value = (initial?.sizePt ?: Prefs.defaultTextSize.toFloat()).coerceIn(6f, 96f).let { Math.round(it).toFloat() }
        }
        fun updLabel() { sizeLabel.text = act.getString(R.string.font_size_value, slider.value.toInt()) }
        updLabel()
        slider.addOnChangeListener { _, _, _ -> updLabel() }
        root.addView(sizeLabel)
        root.addView(slider)

        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val fontBtn = MaterialButton(act, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = FontUtil.displayName(act, font)
            setIconResource(R.drawable.ic_font_download)
            typeface = FontUtil.typeface(font)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val colorView = swatch(act, color, 36f)
        row.addView(fontBtn)
        row.addView(colorView)
        if (onPickFromPage != null) {
            row.addView(MaterialButton(act, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                setIconResource(R.drawable.ic_colorize)
                contentDescription = act.getString(R.string.pick_text_color_from_page)
                Compat.tooltip(this, act.getString(R.string.pick_text_color_from_page))
                setOnClickListener { pickNow() }
            })
        }
        root.addView(row)
        val bold = MaterialCheckBox(act).apply { text = act.getString(R.string.bold); isChecked = initial?.bold ?: false }
        root.addView(bold)
        pickAction = {
            dialog?.dismiss()
            onPickFromPage?.invoke(TextResult(et.text.toString(), slider.value, color, font, bold.isChecked))
        }

        fontBtn.setOnClickListener {
            pickFont(act) { f ->
                font = f; fontBtn.text = FontUtil.displayName(act, f); fontBtn.typeface = FontUtil.typeface(f)
                et.typeface = FontUtil.typeface(f)
            }
        }
        et.typeface = FontUtil.typeface(font)
        et.setTextColor(if (color == Color.WHITE) Color.DKGRAY else color)
        colorView.setOnClickListener {
            pickColor(act, color, if (onPickFromPage != null) ({ pickNow() }) else null) { c ->
                color = c
                (colorView.background as GradientDrawable).setColor(c)
                et.setTextColor(if (c == Color.WHITE) Color.DKGRAY else c)
            }
        }
        val b = MaterialAlertDialogBuilder(act)
            .setTitle(if (initial == null) R.string.add_text else R.string.edit_text)
            .setView(root)
            .setPositiveButton(R.string.ok) { _, _ ->
                val t = et.text.toString()
                if (t.isNotBlank()) {
                    Prefs.defaultTextColor = color
                    onOk(TextResult(t, slider.value, color, font, bold.isChecked))
                }
            }
            .setNegativeButton(R.string.cancel, null)
        if (onDelete != null) b.setNeutralButton(R.string.delete) { _, _ -> onDelete() }
        dialog = b.show()
        et.requestFocus()
    }

    fun tint(btn: MaterialButton, color: Int) {
        btn.iconTint = ColorStateList.valueOf(color)
    }

    fun message(act: Activity, title: Int, msg: CharSequence) {
        MaterialAlertDialogBuilder(act).setTitle(title).setMessage(msg).setPositiveButton(R.string.ok, null).show()
    }

    @Suppress("unused")
    fun input(act: Activity, title: Int, initial: String, onOk: (String) -> Unit) {
        val et = EditText(act).apply { setText(initial) }
        MaterialAlertDialogBuilder(act).setTitle(title).setView(et)
            .setPositiveButton(R.string.ok) { _, _ -> onOk(et.text.toString()) }
            .setNegativeButton(R.string.cancel, null).show()
    }
}
