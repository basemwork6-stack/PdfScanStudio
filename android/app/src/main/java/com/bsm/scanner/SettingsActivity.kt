package com.bsm.scanner

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

class SettingsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tb = MaterialToolbar(this)
        root.addView(tb, LinearLayout.LayoutParams(-1, Dialogs.dp(this, 56f)))
        val container = FrameLayout(this).apply { id = R.id.settings_container }
        root.addView(container, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        setupToolbar(tb, getString(R.string.settings))
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settings_container, SettingsFragment()).commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private val importFont = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                val ctx = requireContext()
                var name = FileUtil.displayName(ctx, uri)
                if (!name.lowercase().endsWith(".ttf") && !name.lowercase().endsWith(".otf")) name += ".ttf"
                val dst = File(FontUtil.userDir(ctx), name)
                ctx.contentResolver.openInputStream(uri)!!.use { inp -> dst.outputStream().use { inp.copyTo(it) } }
                // validate
                android.graphics.Typeface.createFromFile(dst)
                Toast.makeText(ctx, getString(R.string.font_imported, dst.nameWithoutExtension), Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), R.string.font_import_failed, Toast.LENGTH_LONG).show()
            }
        }

        private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext()
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                ctx.contentResolver.takePersistableUriPermission(uri, flags)
                releaseOldFolder(uri)
                Prefs.saveFolder = uri.toString()
                Toast.makeText(ctx, getString(R.string.save_folder_set, FileUtil.saveFolderLabel(ctx)), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(ctx, R.string.save_folder_failed, Toast.LENGTH_LONG).show()
            }
            updateFolderPref()
        }

        private fun releaseOldFolder(keep: Uri?) {
            val old = Prefs.saveFolder?.let { Uri.parse(it) } ?: return
            if (old == keep) return
            try {
                requireContext().contentResolver.releasePersistableUriPermission(
                    old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {}
        }

        private fun updateFolderPref() {
            findPreference<Preference>("save_folder")?.summary = FileUtil.saveFolderLabel(requireContext())
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.settings, rootKey)
            val ctx = requireContext()
            updateFolderPref()
            findPreference<Preference>("save_folder")?.setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.pref_save_folder)
                    .setMessage(getString(R.string.save_folder_current, FileUtil.saveFolderLabel(ctx)))
                    .setPositiveButton(R.string.choose_folder) { _, _ ->
                        try { pickFolder.launch(FileUtil.saveFolderDocUri(ctx)) }
                        catch (_: Exception) { Toast.makeText(ctx, R.string.save_folder_failed, Toast.LENGTH_LONG).show() }
                    }
                    .setNeutralButton(R.string.use_default_folder) { _, _ ->
                        releaseOldFolder(null); Prefs.saveFolder = null; updateFolderPref()
                    }
                    .setNegativeButton(R.string.cancel, null).show()
                true
            }

            findPreference<ListPreference>("language")?.apply {
                val cur = AppCompatDelegate.getApplicationLocales().toLanguageTags()
                value = when {
                    cur.startsWith("ar") -> "ar"
                    cur.startsWith("en") -> "en"
                    else -> "system"
                }
                summary = entry
                setOnPreferenceChangeListener { _, v ->
                    Prefs.languageChosen = true
                    if (v == "system") AppCompatDelegate.setApplicationLocales(androidx.core.os.LocaleListCompat.getEmptyLocaleList())
                    else setLanguage(v as String)
                    true
                }
            }
            findPreference<ListPreference>("theme")?.setOnPreferenceChangeListener { _, v ->
                AppCompatDelegate.setDefaultNightMode(
                    when (v) {
                        "light" -> AppCompatDelegate.MODE_NIGHT_NO
                        "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    }
                )
                true
            }
            findPreference<Preference>("ui_claude_font")?.setOnPreferenceChangeListener { _, _ ->
                view?.post { activity?.recreate() }
                true
            }
            findPreference<ListPreference>("ui_scale")?.setOnPreferenceChangeListener { _, _ ->
                view?.post { activity?.recreate() }
                true
            }
            findPreference<Preference>("default_pdf")?.setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.pref_default_pdf)
                    .setMessage(R.string.default_pdf_help)
                    .setPositiveButton(R.string.open_settings) { _, _ ->
                        try {
                            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)))
                        }
                    }
                    .setNegativeButton(R.string.close, null).show()
                true
            }
            val fontPref = findPreference<Preference>("default_font")
            fontPref?.summary = FontUtil.displayName(ctx, Prefs.defaultFont)
            fontPref?.setOnPreferenceClickListener {
                Dialogs.pickFont(requireActivity()) { f ->
                    Prefs.defaultFont = f
                    fontPref.summary = FontUtil.displayName(ctx, f)
                }
                true
            }
            findPreference<Preference>("import_font")?.setOnPreferenceClickListener {
                importFont.launch(arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/octet-stream", "*/*"))
                true
            }
            updateModelPref()
            findPreference<Preference>("ai_model")?.setOnPreferenceClickListener {
                val act = requireActivity() as BaseActivity
                if (Inpaint.modelReady(act)) {
                    MaterialAlertDialogBuilder(act).setMessage(R.string.delete_model_q)
                        .setPositiveButton(R.string.delete) { _, _ -> Inpaint.deleteModel(act); updateModelPref() }
                        .setNegativeButton(R.string.cancel, null).show()
                } else {
                    MaterialAlertDialogBuilder(act).setTitle(R.string.ai_model_title).setMessage(R.string.ai_model_msg)
                        .setPositiveButton(R.string.download) { _, _ -> downloadModel(act) { updateModelPref() } }
                        .setNegativeButton(R.string.cancel, null).show()
                }
                true
            }
            findPreference<Preference>("about")?.apply {
                title = nameAndVersion(requireContext())
                setOnPreferenceClickListener { showAbout(requireActivity()); true }
            }
        }

        private fun updateModelPref() {
            val ctx = context ?: return
            if (!Inpaint.supported) {
                findPreference<Preference>("ai_model")?.apply { isEnabled = false; summary = getString(R.string.ai_needs_android7) }
                return
            }
            findPreference<Preference>("ai_model")?.summary = if (Inpaint.modelReady(ctx))
                getString(R.string.model_installed, Inpaint.modelFile(ctx).length() / 1048576)
            else getString(R.string.model_not_installed)
        }
    }
}
