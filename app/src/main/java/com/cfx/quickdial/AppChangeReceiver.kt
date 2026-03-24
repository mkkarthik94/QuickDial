package com.cfx.quickdial

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AppChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (
            action != Intent.ACTION_PACKAGE_ADDED &&
            action != Intent.ACTION_PACKAGE_REMOVED &&
            action != Intent.ACTION_PACKAGE_REPLACED
        ) {
            return
        }

        val changedPackage = intent.data?.schemeSpecificPart
        if (changedPackage.isNullOrBlank() || changedPackage == context.packageName) {
            return
        }

        IndexCacheStore.clearAppIndex(context)

        if (FloatingDialerService.isOverlayVisible) {
            context.startService(
                Intent(context, FloatingDialerService::class.java)
                    .setAction(FloatingDialerService.ACTION_FORCE_REFRESH_INDEX)
            )
        }
    }
}



