package com.cfx.quickdial

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.CompoundButton
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class SettingsActivity : AppCompatActivity() {

    private lateinit var switchSearchContacts: Switch
    private var suppressContactToggleListener = false

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(
            if (AppSettings.isDarkMode(this)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        applySafeZoneInsets()

        val switchDarkMode = findViewById<Switch>(R.id.switchDarkMode)
        val switchHapticFeedback = findViewById<Switch>(R.id.switchHapticFeedback)
        switchSearchContacts = findViewById(R.id.switchSearchContacts)
        val forceRefresh = findViewById<View>(R.id.rowForceRefresh)
        val textAppVersion = findViewById<TextView>(R.id.textAppVersion)
        val textPrivacyPolicy = findViewById<TextView>(R.id.textPrivacyPolicy)

        switchDarkMode.isChecked = AppSettings.isDarkMode(this)
        textAppVersion.text = "Version ${packageManager.getPackageInfo(packageName, 0).versionName}"
        switchHapticFeedback.isChecked = AppSettings.isHapticFeedbackEnabled(this)
        syncContactsToggleState()

        switchDarkMode.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setDarkMode(this, isChecked)
            AppCompatDelegate.setDefaultNightMode(
                if (isChecked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
            startService(
                Intent(this, FloatingDialerService::class.java)
                    .setAction(FloatingDialerService.ACTION_APPLY_THEME)
            )
        }

        switchHapticFeedback.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setHapticFeedbackEnabled(this, isChecked)
        }

        switchSearchContacts.setOnCheckedChangeListener { _: CompoundButton, isChecked: Boolean ->
            if (suppressContactToggleListener) return@setOnCheckedChangeListener

            if (!isChecked) {
                AppSettings.setSearchContactsEnabled(this, false)
                syncContactsToggleState()
                return@setOnCheckedChangeListener
            }

            if (hasContactsPermission()) {
                AppSettings.setSearchContactsEnabled(this, true)
                syncContactsToggleState()
                return@setOnCheckedChangeListener
            }

            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_CONTACTS),
                REQUEST_CONTACTS
            )
        }

        textPrivacyPolicy.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)))
        }

        forceRefresh.setOnClickListener {
            startService(
                Intent(this, FloatingDialerService::class.java)
                    .setAction(FloatingDialerService.ACTION_FORCE_REFRESH_INDEX)
            )
        }
    }

    override fun onResume() {
        super.onResume()
        syncContactsToggleState()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CONTACTS) {
            val granted = hasContactsPermission()
            AppSettings.setSearchContactsEnabled(this, granted)
            syncContactsToggleState()
        }
    }

    private fun syncContactsToggleState() {
        val enabled = AppSettings.isSearchContactsEnabled(this) && hasContactsPermission()
        if (!enabled && AppSettings.isSearchContactsEnabled(this)) {
            AppSettings.setSearchContactsEnabled(this, false)
        }
        suppressContactToggleListener = true
        switchSearchContacts.isChecked = enabled
        suppressContactToggleListener = false
    }

    private fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun applySafeZoneInsets() {
        val root = findViewById<View>(R.id.settingsRoot)
        val header = findViewById<View>(R.id.settingsHeader)
        val scroll = findViewById<View>(R.id.settingsScroll)

        val headerTop = header.paddingTop
        val scrollBottom = scroll.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            header.setPadding(
                header.paddingLeft,
                headerTop + bars.top,
                header.paddingRight,
                header.paddingBottom
            )
            scroll.setPadding(
                scroll.paddingLeft,
                scroll.paddingTop,
                scroll.paddingRight,
                scrollBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private companion object {
        const val REQUEST_CONTACTS = 401
        const val PRIVACY_POLICY_URL = "https://remarkable-tiramisu-8084c9.netlify.app/"
    }
}

