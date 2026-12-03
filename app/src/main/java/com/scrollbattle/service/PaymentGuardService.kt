package com.scrollbattle.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Payment guard.
 *
 * UPI apps (GPay, PhonePe, Paytm, ...) refuse to make payments while an accessibility
 * service that was not installed from the Play Store is switched on. ScrollBattle is
 * sideloaded, so its Instagram tracker trips that check.
 *
 * This small foreground service watches which app is in front (Usage Access). While a
 * payment app is open it really switches ScrollBattle's accessibility service OFF, and
 * as soon as the user moves to any other app it switches it back ON. Nothing untrusted
 * runs during a payment, and Instagram tracking is otherwise always on.
 *
 * Two modes:
 *  - Automatic (best): with WRITE_SECURE_SETTINGS, granted once over adb
 *    (`adb shell pm grant com.scrollbattle android.permission.WRITE_SECURE_SETTINGS`),
 *    tracking is switched off and back on with no taps. The grant survives reboots and
 *    in-place updates; only an uninstall removes it, which the fixed signing key avoids.
 *  - Fallback (no adb needed): if that permission is ever missing, the service switches
 *    itself off with disableSelf() so the payment still goes through, and afterwards a
 *    notification takes the user straight to the switch to turn tracking back on.
 * Either way, a payment is never blocked by Scroll Battle.
 */
class PaymentGuardService : Service() {

    companion object {
        private const val TAG = "PaymentGuard"
        private const val CHANNEL_ID = "payment_guard"
        private const val NOTIFICATION_ID = 4201
        private const val PREFS = "payment_guard"
        private const val KEY_PAUSED = "paused_for_payment"
        private const val KEY_NEEDS_MANUAL_RESUME = "needs_manual_resume"
        private const val RESUME_CHANNEL_ID = "payment_guard_resume"
        private const val RESUME_NOTIFICATION_ID = 4202

        private const val POLL_SCREEN_ON_MS = 400L
        private const val POLL_SCREEN_OFF_MS = 3_000L
        private const val EVENT_WINDOW_MS = 60_000L

        /** UPI / payment apps that block payments while an untrusted accessibility service is on. */
        val PAYMENT_APPS = setOf(
            "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
            "com.phonepe.app",                         // PhonePe
            "net.one97.paytm",                         // Paytm
            "in.org.npci.upiapp",                      // BHIM
            "com.dreamplug.androidapp",                // CRED
            "com.mobikwik_new",                        // MobiKwik
            "in.amazon.mShop.android.shopping",        // Amazon Pay lives inside Amazon
            "com.sbi.lotusintouch",                    // SBI YONO
            "com.sbi.upi",                             // BHIM SBI Pay
            "com.csam.icici.bank.imobile",             // ICICI iMobile
            "com.snapwork.hdfc",                       // HDFC Bank
            "com.axis.mobile",                         // Axis Mobile
            "com.msf.kbank.mobile",                    // Kotak
        )

        /**
         * Packages that can briefly appear in front during a payment (system UI, Play
         * services sheets, biometric prompts, keyboards). They must not switch tracking
         * back on in the middle of a payment, so they leave the current state unchanged.
         */
        private val NEUTRAL_APPS = setOf(
            "android",
            "com.android.systemui",
            "com.google.android.gms",
            "com.google.android.permissioncontroller",
            "com.samsung.android.biometrics.app.setting",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
        )

        fun start(context: Context) {
            if (!canWriteSecureSettings(context) && !hasUsageAccess(context)) return
            val intent = Intent(context, PaymentGuardService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start payment guard", e)
            }
        }

        fun canWriteSecureSettings(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED

        /** Usage Access is all the fallback mode needs (the user grants it in Settings, no adb). */
        fun hasUsageAccess(context: Context): Boolean =
            com.scrollbattle.util.PermissionUtils.isUsageAccessGranted(context)

        /** Called when the accessibility service comes back on: clear the fallback reminder. */
        fun onTrackingReconnected(context: Context) {
            prefs(context).edit()
                .putBoolean(KEY_NEEDS_MANUAL_RESUME, false)
                .putBoolean(KEY_PAUSED, false)
                .apply()
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(RESUME_NOTIFICATION_ID)
        }

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /** True while tracking is deliberately switched off because a payment app is open. */
        fun isPausedForPayment(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAUSED, false)

        private fun serviceComponent(context: Context): String =
            "${context.packageName}/${ScrollBattleAccessibilityService::class.java.name}"

        private fun enabledServices(context: Context): MutableList<String> {
            val raw = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return raw.split(':').filter { it.isNotBlank() }.toMutableList()
        }

        private fun isTrackingEnabled(context: Context): Boolean {
            val ours = serviceComponent(context)
            return enabledServices(context).any { it.equals(ours, ignoreCase = true) }
        }

        /** Switches only ScrollBattle's entry on or off; other services (e.g. Wispr Flow) are left untouched. */
        private fun setTrackingEnabled(context: Context, enabled: Boolean) {
            val ours = serviceComponent(context)
            val services = enabledServices(context)
            services.removeAll { it.equals(ours, ignoreCase = true) }
            if (enabled) services.add(ours)
            val resolver = context.contentResolver
            Settings.Secure.putString(
                resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services.joinToString(":")
            )
            if (services.isNotEmpty()) {
                Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PAUSED, !enabled)
                .apply()
            Log.i(TAG, if (enabled) "Tracking resumed" else "Tracking paused for payment app")
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastForegroundPackage: String? = null

    private val poll = object : Runnable {
        override fun run() {
            val delay = try {
                checkForegroundApp()
            } catch (e: Exception) {
                // Never let a bad read stop the guard; try again on the next tick.
                Log.w(TAG, "Foreground check failed", e)
                POLL_SCREEN_ON_MS
            }
            handler.postDelayed(this, delay)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canWriteSecureSettings(this) && !hasUsageAccess(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(poll)
        handler.post(poll)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        // If we are torn down while a payment app is open, do not leave tracking off forever.
        if (isPausedForPayment(this) && canWriteSecureSettings(this)) {
            setTrackingEnabled(this, true)
        }
        super.onDestroy()
    }

    /** Returns the delay before the next check. */
    private fun checkForegroundApp(): Long {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!power.isInteractive) return POLL_SCREEN_OFF_MS

        val foreground = latestForegroundPackage() ?: lastForegroundPackage
        lastForegroundPackage = foreground
        if (foreground == null || foreground in NEUTRAL_APPS) return POLL_SCREEN_ON_MS

        val inPaymentApp = foreground in PAYMENT_APPS
        val trackingOn = isTrackingEnabled(this)
        val automatic = canWriteSecureSettings(this)
        if (inPaymentApp && trackingOn) {
            if (automatic) setTrackingEnabled(this, false) else pauseWithoutPermission()
        } else if (!inPaymentApp && !trackingOn && isPausedForPayment(this)) {
            // Only turn back on what we turned off; respect a user who disabled it by hand.
            if (automatic) {
                setTrackingEnabled(this, true)
            } else {
                prefs(this).edit().putBoolean(KEY_PAUSED, false).apply()
                showResumeReminder()
            }
        }
        return POLL_SCREEN_ON_MS
    }

    /** Fallback: no WRITE_SECURE_SETTINGS, so the accessibility service turns itself off. */
    private fun pauseWithoutPermission() {
        val service = ScrollBattleAccessibilityService.instance ?: return
        prefs(this).edit()
            .putBoolean(KEY_PAUSED, true)
            .putBoolean(KEY_NEEDS_MANUAL_RESUME, true)
            .apply()
        service.disableSelf()
        Log.i(TAG, "Tracking paused for payment app (fallback, no adb permission)")
    }

    /** Fallback: Android does not let an app re-enable accessibility itself, so ask with one tap. */
    private fun showResumeReminder() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(RESUME_CHANNEL_ID, "Turn tracking back on", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = android.app.PendingIntent.getActivity(
            this, 0,
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, RESUME_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Payment done? Turn Scroll Battle back on")
            .setContentText("Tracking was paused so your UPI payment could go through. Tap to switch it on.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(RESUME_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Notifications not allowed; resume reminder not shown", e)
        }
        Log.i(TAG, "Asked user to turn tracking back on (fallback)")
    }

    private fun latestForegroundPackage(): String? {
        val usage = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val events = usage.queryEvents(now - EVENT_WINDOW_MS, now)
        val event = UsageEvents.Event()
        var latest: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            @Suppress("DEPRECATION")
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                latest = event.packageName
            }
        }
        return latest
    }

    private fun startInForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Payment guard", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Pauses Reel tracking while a payment app is open"
                    setShowBadge(false)
                }
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("Scroll Battle payment guard")
            .setContentText("Tracking pauses automatically while GPay or other UPI apps are open")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }
}
