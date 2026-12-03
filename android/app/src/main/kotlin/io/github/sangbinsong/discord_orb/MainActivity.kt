package io.github.sangbinsong.discord_orb

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Main Flutter host activity wiring Android overlay window control
 * (`discord_orb/window`) and Discord OAuth callback deep links
 * (`discord_orb/auth_links`).
 */
class MainActivity : FlutterActivity() {
    private var windowChannel: MethodChannel? = null
    private var authLinksChannel: MethodChannel? = null
    private var pendingInitialAuthLink: String? = null
    private var screenOffReceiver: BroadcastReceiver? = null
    private val pendingNotificationPermissionResults = mutableListOf<MethodChannel.Result>()

    override fun onResume() {
        super.onResume()
        if (OrbOverlayService.isRunning && !OrbOverlayService.hasOverlayPermission(this)) {
            OrbOverlayBridge.notifyLockOrSleep()
            OrbOverlayService.hideOrb(this)
        }
    }

    override fun onDestroy() {
        completePendingNotificationPermissionRequests(hasNotificationPermission())
        OrbOverlayBridge.detachActivity(this)
        if (isFinishing && OrbOverlayService.isRunning) {
            OrbOverlayService.hideOrb(this)
        }
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OrbOverlayBridge.attachActivity(this)
        pendingInitialAuthLink = extractAuthCallbackUri(intent)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        OrbOverlayBridge.attachActivity(this)

        val window = MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            WINDOW_CHANNEL_NAME,
        )
        window.setMethodCallHandler(::handleWindowCall)
        OrbOverlayBridge.attachWindowChannel(window)
        windowChannel = window

        val authLinks = MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            AUTH_LINKS_CHANNEL_NAME,
        )
        authLinks.setMethodCallHandler(::handleAuthLinkCall)
        authLinksChannel = authLinks

        registerActivityScreenOffWatcher()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val uriString = extractAuthCallbackUri(intent) ?: return
        val channel = authLinksChannel
        if (channel != null) {
            channel.invokeMethod("onLink", uriString)
        } else {
            pendingInitialAuthLink = uriString
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        completePendingNotificationPermissionRequests(hasNotificationPermission())
        unregisterActivityScreenOffWatcher()

        windowChannel?.let { channel ->
            channel.setMethodCallHandler(null)
            OrbOverlayBridge.detachWindowChannel(channel)
        }
        windowChannel = null

        authLinksChannel?.setMethodCallHandler(null)
        authLinksChannel = null

        super.cleanUpFlutterEngine(flutterEngine)
    }

    private fun handleWindowCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "hasOverlayPermission" -> {
                result.success(OrbOverlayService.hasOverlayPermission(this))
            }
            "openOverlayPermissionSettings" -> {
                openOverlayPermissionSettings(result)
            }
            "hasNotificationPermission" -> {
                result.success(hasNotificationPermission())
            }
            "requestNotificationPermission" -> {
                requestNotificationPermission(result)
            }
            "isIgnoringBatteryOptimizations" -> {
                result.success(isIgnoringBatteryOptimizations())
            }
            "openBatteryOptimizationSettings" -> {
                openBatteryOptimizationSettings(result)
            }
            "openAppDetailsSettings" -> {
                openAppDetailsSettings(result)
            }
            "showCollapsedOrb" -> {
                if (!OrbOverlayService.hasOverlayPermission(this)) {
                    result.error(
                        "OVERLAY_PERMISSION_DENIED",
                        "SYSTEM_ALERT_WINDOW permission is required to show the overlay.",
                        null,
                    )
                    return
                }
                try {
                    OrbOverlayService.showCollapsedOrb(this)
                    result.success(null)
                } catch (err: IllegalStateException) {
                    result.error(
                        "OVERLAY_UNAVAILABLE",
                        "Unable to start overlay foreground service from background.",
                        err.message,
                    )
                }
            }
            "expandPanel" -> {
                if (!OrbOverlayService.hasOverlayPermission(this)) {
                    if (OrbOverlayService.isRunning) {
                        OrbOverlayBridge.notifyLockOrSleep()
                        OrbOverlayService.hideOrb(this)
                    }
                    result.error(
                        "OVERLAY_PERMISSION_DENIED",
                        "SYSTEM_ALERT_WINDOW permission is required to expand the overlay.",
                        null,
                    )
                    return
                }
                val widthDp = call.argument<Number>("width")?.toDouble()
                val heightDp = call.argument<Number>("height")?.toDouble()
                if (widthDp == null ||
                    heightDp == null ||
                    !widthDp.isFinite() ||
                    !heightDp.isFinite() ||
                    widthDp <= 0.0 ||
                    heightDp <= 0.0
                ) {
                    result.error(
                        "INVALID_ARGUMENTS",
                        "expandPanel requires positive finite width and height.",
                        null,
                    )
                    return
                }
                try {
                    val direction = OrbOverlayService.expandPanel(this, widthDp, heightDp)
                    result.success(direction)
                } catch (err: IllegalStateException) {
                    result.error(
                        "OVERLAY_UNAVAILABLE",
                        "Unable to expand overlay foreground service from background.",
                        err.message,
                    )
                }
            }
            "updatePanelState" -> {
                if (!OrbOverlayService.hasOverlayPermission(this)) {
                    if (OrbOverlayService.isRunning) {
                        OrbOverlayBridge.notifyLockOrSleep()
                        OrbOverlayService.hideOrb(this)
                    }
                } else {
                    OrbOverlayService.updatePanelState(call.arguments as? Map<*, *>)
                }
                result.success(null)
            }
            "showToastOverlay" -> {
                if (!OrbOverlayService.hasOverlayPermission(this)) {
                    if (OrbOverlayService.isRunning) {
                        OrbOverlayBridge.notifyLockOrSleep()
                        OrbOverlayService.hideOrb(this)
                    }
                    result.error("OVERLAY_UNAVAILABLE", "Overlay permission revoked.", null)
                    return
                }
                if (!OrbOverlayService.isRunning) {
                    result.error("OVERLAY_UNAVAILABLE", "Overlay service is not active.", null)
                    return
                }
                val width = call.argument<Number>("width")?.toDouble() ?: 288.0
                val height = call.argument<Number>("height")?.toDouble() ?: 120.0
                result.success(OrbOverlayService.showToastOverlay(this, width, height))
            }
            "updateToastStack" -> {
                if (!OrbOverlayService.hasOverlayPermission(this)) {
                    if (OrbOverlayService.isRunning) {
                        OrbOverlayBridge.notifyLockOrSleep()
                        OrbOverlayService.hideOrb(this)
                    }
                } else if (OrbOverlayService.isRunning) {
                    OrbOverlayService.updateToastStack(call.arguments as? Map<*, *>)
                }
                result.success(null)
            }
            "hideToastStack" -> {
                OrbOverlayService.hideToastStack(animated = true)
                result.success(null)
            }
            "setUnreadCount" -> {
                if (!OrbOverlayService.hasOverlayPermission(this)) {
                    if (OrbOverlayService.isRunning) {
                        OrbOverlayBridge.notifyLockOrSleep()
                        OrbOverlayService.hideOrb(this)
                    }
                } else if (OrbOverlayService.isRunning) {
                    val count = (call.arguments as? Number)?.toInt() ?: 0
                    OrbOverlayService.setUnreadCount(count)
                }
                result.success(null)
            }
            "setPanelPinned" -> {
                val pinned = extractBoolArg(call.arguments, "pinned")
                if (pinned != null) {
                    OrbOverlayService.setPanelPinned(pinned)
                }
                result.success(null)
            }
            "setToastNotificationsEnabled" -> {
                val enabled = extractBoolArg(call.arguments, "enabled")
                if (enabled != null) {
                    OrbOverlayService.setToastNotificationsEnabled(enabled)
                }
                result.success(null)
            }
            "setToastLayout" -> {
                val compact = extractBoolArg(call.arguments, "compact")
                if (compact != null) {
                    OrbOverlayService.setToastLayout(compact)
                }
                result.success(null)
            }
            "setOrbSize" -> {
                val size = extractDoubleArg(call.arguments, "size")
                if (size != null && size.isFinite()) {
                    OrbOverlayService.setOrbSize(size)
                }
                result.success(null)
            }
            "setToastFontScale" -> {
                val scale = extractDoubleArg(call.arguments, "scale")
                if (scale != null && scale.isFinite()) {
                    OrbOverlayService.setToastFontScale(scale)
                }
                result.success(null)
            }
            "showMainWindow" -> {
                bringToForeground()
                result.success(null)
            }
            "collapsePanel" -> {
                OrbOverlayService.collapsePanel(this)
                result.success(null)
            }
            "hideOrb" -> {
                OrbOverlayService.hideOrb(this)
                result.success(null)
            }
            "quitApp" -> {
                OrbOverlayService.hideOrb(this)
                result.success(null)
                finishAndRemoveTask()
            }
            else -> result.notImplemented()
        }
    }

    private fun extractBoolArg(raw: Any?, key: String): Boolean? {
        return when (raw) {
            is Boolean -> raw
            is Map<*, *> -> raw[key] as? Boolean
            else -> null
        }
    }

    private fun extractDoubleArg(raw: Any?, key: String): Double? {
        return when (raw) {
            is Number -> raw.toDouble()
            is Map<*, *> -> (raw[key] as? Number)?.toDouble()
            else -> null
        }
    }

    private fun bringToForeground() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            // Activity already foregrounded or unable to relaunch.
        }
    }

    private fun handleAuthLinkCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getInitialLink" -> {
                val initialLink = pendingInitialAuthLink
                pendingInitialAuthLink = null
                result.success(initialLink)
            }
            else -> result.notImplemented()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_POST_NOTIFICATIONS_CODE) {
            val granted = (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED) ||
                hasNotificationPermission()
            if (granted) {
                OrbOverlayService.refreshForegroundNotification()
            }
            completePendingNotificationPermissionRequests(granted)
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true
        }
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestNotificationPermission(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasNotificationPermission()) {
            result.success(true)
            return
        }
        if (isFinishing || isDestroyed) {
            result.success(false)
            return
        }
        val alreadyInFlight = pendingNotificationPermissionResults.isNotEmpty()
        pendingNotificationPermissionResults.add(result)
        if (alreadyInFlight) {
            return
        }
        try {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_POST_NOTIFICATIONS_CODE,
            )
        } catch (_: Throwable) {
            completePendingNotificationPermissionRequests(false)
        }
    }

    private fun completePendingNotificationPermissionRequests(granted: Boolean) {
        if (pendingNotificationPermissionResults.isEmpty()) return
        val pending = pendingNotificationPermissionResults.toList()
        pendingNotificationPermissionResults.clear()
        for (result in pending) {
            try {
                result.success(granted)
            } catch (_: Throwable) {
                // Ignore replies after the Flutter engine has detached.
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true
        }
        val powerManager = getSystemService(PowerManager::class.java) ?: return false
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun openBatteryOptimizationSettings(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            result.success(null)
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            result.success(null)
        } catch (_: ActivityNotFoundException) {
            openAppDetailsSettings(result)
        }
    }

    private fun openAppDetailsSettings(result: MethodChannel.Result) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        )
        try {
            startActivity(intent)
            result.success(null)
        } catch (err: ActivityNotFoundException) {
            result.error(
                "SETTINGS_UNAVAILABLE",
                "Application details settings screen is unavailable on this device.",
                err.message,
            )
        }
    }

    private fun openOverlayPermissionSettings(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            result.success(null)
            return
        }

        val packageSpecificIntent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        try {
            startActivity(packageSpecificIntent)
            result.success(null)
            return
        } catch (_: ActivityNotFoundException) {
            // Fall back to the generic overlay settings screen when OEMs reject package URIs.
        }

        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            result.success(null)
        } catch (err: ActivityNotFoundException) {
            result.error(
                "SETTINGS_UNAVAILABLE",
                "Overlay permission settings screen is unavailable on this device.",
                err.message,
            )
        }
    }

    private fun registerActivityScreenOffWatcher() {
        if (screenOffReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF && !OrbOverlayService.isRunning) {
                    OrbOverlayBridge.notifyLockOrSleep()
                }
            }
        }
        screenOffReceiver = receiver
        OrbOverlayBridge.registerScreenOffReceiver(this, receiver)
    }

    private fun unregisterActivityScreenOffWatcher() {
        val receiver = screenOffReceiver ?: return
        try {
            unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        } finally {
            screenOffReceiver = null
        }
    }

    private fun extractAuthCallbackUri(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        if (uri.scheme != AUTH_SCHEME) return null
        if (uri.host != AUTH_HOST) return null
        val path = uri.path ?: return null
        if (!path.startsWith(AUTH_CALLBACK_PATH_PREFIX)) return null
        return uri.toString()
    }

    companion object {
        private const val WINDOW_CHANNEL_NAME = "discord_orb/window"
        private const val AUTH_LINKS_CHANNEL_NAME = "discord_orb/auth_links"
        private const val AUTH_SCHEME = "discordorb"
        private const val AUTH_HOST = "auth"
        private const val AUTH_CALLBACK_PATH_PREFIX = "/callback"
        private const val REQUEST_POST_NOTIFICATIONS_CODE = 1001
    }
}
