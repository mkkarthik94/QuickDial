package com.cfx.quickdial

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton

class SetupActivity : Activity() {
    private lateinit var setupContent: View
    private lateinit var buttonStepOne: MaterialButton
    private lateinit var buttonStepTwo: MaterialButton
    private lateinit var buttonStepThree: MaterialButton
    private lateinit var buttonFinishSetup: MaterialButton
    private lateinit var textFinishHint: View
    private lateinit var textPrivacyPolicy: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        bindActions()
        applyTopSafeInset()
    }

    override fun onResume() {
        super.onResume()
        if (::buttonStepOne.isInitialized) {
            updateSetupState()
        }
    }

    private fun bindViews() {
        setupContent = findViewById(R.id.setupContent)
        buttonStepOne = findViewById(R.id.buttonStepOne)
        buttonStepTwo = findViewById(R.id.buttonStepTwo)
        buttonStepThree = findViewById(R.id.buttonStepThree)
        buttonFinishSetup = findViewById(R.id.buttonFinishSetup)
        textFinishHint = findViewById(R.id.textFinishHint)
        textPrivacyPolicy = findViewById(R.id.textPrivacyPolicy)
        updateSetupState()
    }

    private fun bindActions() {
        buttonStepOne.setOnClickListener {
            if (canDrawOverlays()) {
                updateSetupState()
                return@setOnClickListener
            }
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }

        buttonStepTwo.setOnClickListener {
            if (!canDrawOverlays()) {
                return@setOnClickListener
            }
            if (hasUsageStatsPermission()) {
                updateSetupState()
                return@setOnClickListener
            }
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }

        buttonStepThree.setOnClickListener {
            if (hasContactsPermission()) {
                updateSetupState()
                return@setOnClickListener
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

        buttonFinishSetup.setOnClickListener {
            if (!corePermissionsGranted()) {
                updateSetupState()
                return@setOnClickListener
            }
            closeSelf()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CONTACTS) {
            AppSettings.setSearchContactsEnabled(this, hasContactsPermission())
            updateSetupState()
        }
    }

    private fun updateSetupState() {
        val hasOverlayPermission = canDrawOverlays()
        val hasUsagePermission = hasUsageStatsPermission()
        val hasOptionalPermissions = hasContactsPermission()

        updateStepButton(
            button = buttonStepOne,
            completed = hasOverlayPermission,
            activeText = getString(R.string.setup_step_overlay_button)
        )

        buttonStepTwo.isEnabled = hasOverlayPermission && !hasUsagePermission
        buttonStepTwo.alpha = if (hasOverlayPermission) 1f else 0.55f
        updateStepButton(
            button = buttonStepTwo,
            completed = hasUsagePermission,
            activeText = getString(R.string.setup_step_usage_button)
        )
        if (!hasOverlayPermission) {
            buttonStepTwo.backgroundTintList = getColorStateList(R.color.key_primary)
            buttonStepTwo.setTextColor(getColor(android.R.color.white))
        }

        buttonStepThree.isEnabled = !hasOptionalPermissions
        buttonStepThree.alpha = 1f
        updateStepButton(
            button = buttonStepThree,
            completed = hasOptionalPermissions,
            activeText = getString(R.string.setup_step_contact_button)
        )

        val canFinish = hasOverlayPermission && hasUsagePermission
        buttonFinishSetup.isEnabled = canFinish
        buttonFinishSetup.alpha = if (canFinish) 1f else 0.55f
        textFinishHint.visibility = if (canFinish) View.GONE else View.VISIBLE
    }

    private fun updateStepButton(button: MaterialButton, completed: Boolean, activeText: String) {
        if (completed) {
            button.isEnabled = false
            button.alpha = 1f
            button.text = getString(R.string.setup_step_complete)
            button.backgroundTintList = getColorStateList(R.color.setup_success)
            button.setTextColor(getColor(android.R.color.white))
        } else {
            button.text = activeText
            button.backgroundTintList = getColorStateList(R.color.key_primary)
            button.setTextColor(getColor(android.R.color.white))
        }
    }

    private fun applyTopSafeInset() {
        val baseTopPadding = setupContent.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(setupContent) { view, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top
            view.setPadding(
                view.paddingLeft,
                baseTopPadding + topInset,
                view.paddingRight,
                view.paddingBottom
            )
            insets
        }
        setupContent.requestApplyInsets()
    }

    private fun corePermissionsGranted(): Boolean {
        return canDrawOverlays() && hasUsageStatsPermission()
    }

    private fun hasUsageStatsPermission(): Boolean {
        val appOpsManager = getSystemService(APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOpsManager.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOpsManager.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun canDrawOverlays(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun closeSelf() {
        AppSettings.setSearchContactsEnabled(this, hasContactsPermission())
        overridePendingTransition(0, 0)
        finish()
        overridePendingTransition(0, 0)
    }

    private companion object {
        const val REQUEST_CONTACTS = 301
        const val PRIVACY_POLICY_URL = "https://remarkable-tiramisu-8084c9.netlify.app/"
    }
}



