package com.cfx.quickdial

import android.content.Context

object IndexCacheStore {
    private const val CACHE_PREF = "app_index_cache"
    private const val CACHE_KEY = "launchable_apps"
    private const val CACHE_KEY_TOP_USED_PACKAGES = "top_used_packages"

    fun clearAppIndex(context: Context) {
        context.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE)
            .edit()
            .remove(CACHE_KEY)
            .remove(CACHE_KEY_TOP_USED_PACKAGES)
            .apply()
    }
}



