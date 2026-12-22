package com.bsm.scanner

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.MenuItem
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.android.material.appbar.MaterialToolbar

/** Applies the user's UI zoom (scales all dp/sp) to every screen. */
open class BaseActivity : AppCompatActivity() {
    private var appliedScale = 100

    override fun attachBaseContext(newBase: Context) {
        Prefs.init(newBase)
        appliedScale = Prefs.uiScale
        if (appliedScale == 100) {
            super.attachBaseContext(newBase)
            return
        }
        val conf = Configuration(newBase.resources.configuration)
        conf.densityDpi = (conf.densityDpi * appliedScale / 100f).toInt()
        super.attachBaseContext(newBase.createConfigurationContext(conf))
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.uiScale != appliedScale || Prefs.uiClaudeFont != appliedFont) recreate()
    }

    protected fun setupToolbar(tb: MaterialToolbar, title: CharSequence? = null, back: Boolean = true) {
        setSupportActionBar(tb)
        if (title != null) supportActionBar?.title = title
        if (back) {
            supportActionBar?.setDisplayHomeAsUpEnabled(true)
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private var appliedFont = false

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedFont = Prefs.uiClaudeFont
        if (appliedFont) setTheme(R.style.Theme_Bsm_Naskh)
        super.onCreate(savedInstanceState)
        if (!askedStorage) storageReady()
    }

    /** True when files can be saved. Android 9 and older need a permission for it, which is asked for here. */
    protected fun storageReady(): Boolean {
        if (FileUtil.canSave(this)) return true
        askedStorage = true
        ActivityCompat.requestPermissions(this, arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 29)
        return false
    }

    private companion object {
        /** Asked once at the start; after that only when something is about to be saved. */
        var askedStorage = false
    }
}
