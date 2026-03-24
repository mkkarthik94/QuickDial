package com.cfx.quickdial

import android.content.Context

object AppSettings {
    const val PREFS_NAME = "app_settings"
    const val KEY_DARK_MODE = "dark_mode"
    const val KEY_SEARCH_APPS = "search_apps"
    const val KEY_SEARCH_CONTACTS = "search_contacts"
    const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"

    fun isDarkMode(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK_MODE, true)
    }

    fun setDarkMode(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DARK_MODE, enabled)
            .apply()
    }

    fun isSearchAppsEnabled(context: Context): Boolean {
        return true
    }

    fun setSearchAppsEnabled(context: Context, enabled: Boolean) {
        // Apps search is always enabled.
    }

    fun isSearchContactsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEARCH_CONTACTS, false)
    }

    fun setSearchContactsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEARCH_CONTACTS, enabled)
            .apply()
    }

    fun isHapticFeedbackEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HAPTIC_FEEDBACK, true)
    }

    fun setHapticFeedbackEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAPTIC_FEEDBACK, enabled)
            .apply()
    }
}

