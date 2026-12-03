package com.scrollbattle.util

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.text.TextUtils
import com.scrollbattle.domain.model.TrackingStatus
import com.scrollbattle.service.PaymentGuardService
import com.scrollbattle.service.ScrollBattleAccessibilityService

object PermissionUtils {

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        if (ScrollBattleAccessibilityService.isServiceRunning) {
            return true
        }
        // Switched off on purpose only while a payment app is open; it comes back on by itself.
        if (PaymentGuardService.isPausedForPayment(context)) {
            return true
        }
        val expectedServiceName = "${context.packageName}/${ScrollBattleAccessibilityService::class.java.name}"
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServices)
        while (colonSplitter.hasNext()) {
            val componentName = colonSplitter.next()
            if (componentName.equals(expectedServiceName, ignoreCase = true) ||
                componentName.contains("ScrollBattleAccessibilityService", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    fun isUsageAccessGranted(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun canDrawOverlays(context: Context): Boolean {
        return Settings.canDrawOverlays(context)
    }

    fun computeTrackingStatus(context: Context): TrackingStatus {
        val accessibility = isAccessibilityServiceEnabled(context)
        val overlay = canDrawOverlays(context)

        return when {
            accessibility && overlay -> TrackingStatus.READY
            accessibility -> TrackingStatus.PARTIAL_TRACKING
            else -> TrackingStatus.PERMISSION_MISSING
        }
    }
}
