package io.github.sangbinsong.discord_orb

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Foreground service owning the system-wide Discord Orb `TYPE_APPLICATION_OVERLAY`
 * windows: pure Aurora collapsed orb, live scrollable expanded chat panel with
 * pin/toast/layout/resize controls, RAM-cached avatar toast stack with fade
 * transitions, collapsed orb long-press quick menu, and fail-closed cleanup.
 */
class OrbOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var overlayContainer: FrameLayout? = null
    private var collapsedOrbView: AuroraOrbView? = null
    private var unreadBadgeView: TextView? = null
    private var expandedPanelView: LinearLayout? = null
    private var panelTitleView: TextView? = null
    private var panelSubtitleView: TextView? = null
    private var panelPinButton: TextView? = null
    private var panelToastButton: TextView? = null
    private var panelLayoutButton: TextView? = null
    private var panelBodyContainer: FrameLayout? = null
    private var panelResizeHintView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var toastContainer: LinearLayout? = null
    private var toastLayoutParams: WindowManager.LayoutParams? = null
    private var toastHideGeneration: Long = 0L

    private var quickMenuContainer: LinearLayout? = null
    private var quickMenuLayoutParams: WindowManager.LayoutParams? = null

    private val avatarCache = OrbAvatarCache()

    private data class ToastMessageItem(
        val id: String,
        val authorName: String,
        val authorAvatarUrl: String?,
        val content: String,
    )

    private data class ToastStackPayload(
        val messages: List<ToastMessageItem>,
        val maxVisibleCount: Int,
        val channelName: String?,
        val compact: Boolean,
        val fontScale: Double,
    )

    private data class PanelMessageItem(
        val id: String,
        val authorName: String,
        val authorAvatarUrl: String?,
        val timestampIso: String?,
        val content: String,
    )

    private data class PanelStatePayload(
        val state: String,
        val messages: List<PanelMessageItem>,
        val channelName: String?,
        val guildName: String?,
        val compact: Boolean,
        val isPinned: Boolean,
        val toastNotificationsEnabled: Boolean,
        val errorMessage: String?,
        val retryAfterSeconds: Int?,
    )

    private var isExpanded: Boolean = false
    private var isStopping: Boolean = false
    private var stopNotified: Boolean = false
    private var unreadCount: Int = 0
    private var currentToastPayload: ToastStackPayload? = null
    private var currentToastDirection: String = "below"
    private var currentPanelDirection: String = "below"
    private var currentPanelPayload: PanelStatePayload? = null
    private var hasInitializedPosition: Boolean = false
    private var collapsedX: Int = 0
    private var collapsedY: Int = 0
    private var requestedPanelWidthDp: Double = DEFAULT_PANEL_WIDTH_DP
    private var requestedPanelHeightDp: Double = DEFAULT_PANEL_HEIGHT_DP
    private var persistedPanelWidthDp: Double? = null
    private var persistedPanelHeightDp: Double? = null
    private var foregroundStarted: Boolean = false

    private var screenOffReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        isStopping = false
        stopNotified = false
        isRunning = true
        activeInstance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        loadPersistedPanelSize()
        currentPanelPayload = lastSyncedPanelPayload
        registerScreenOffWatcher()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForegroundStarted()

        if (!hasOverlayPermission(this)) {
            notifyLockOrSleepOnce()
            cleanupAndStop()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_HIDE_ORB) {
            cleanupAndStop()
            return START_NOT_STICKY
        }

        isStopping = false
        stopNotified = false
        isRunning = true
        activeInstance = this

        when (intent?.action) {
            ACTION_SHOW_COLLAPSED_ORB -> showCollapsedOrbInternal()
            ACTION_EXPAND_PANEL -> {
                val widthDp = intent.getDoubleExtra(EXTRA_WIDTH_DP, DEFAULT_PANEL_WIDTH_DP)
                val heightDp = intent.getDoubleExtra(EXTRA_HEIGHT_DP, DEFAULT_PANEL_HEIGHT_DP)
                expandPanelInternal(widthDp, heightDp)
            }
            ACTION_COLLAPSE_PANEL -> collapsePanelInternal()
            else -> showCollapsedOrbInternal()
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        notifyLockOrSleepOnce()
        cleanupAndStop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val wm = windowManager ?: return
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val orbWindowPx = orbWindowSizePx()

        if (hasInitializedPosition) {
            val (clampedOrbX, clampedOrbY) = OrbOverlayBounds.clampCoordinates(
                collapsedX,
                collapsedY,
                orbWindowPx,
                orbWindowPx,
                display,
            )
            collapsedX = clampedOrbX
            collapsedY = clampedOrbY
        }

        removeQuickMenuWindow()

        val view = overlayContainer ?: return
        val params = layoutParams ?: return
        if (!view.isAttachedToWindow) return

        if (isExpanded) {
            val placement = computePanelPlacementForCurrentSize(display)
            currentPanelDirection = placement.direction
            params.width = placement.widthPx
            params.height = placement.heightPx
            params.x = placement.x
            params.y = placement.y
        } else {
            val rect = OrbOverlayBounds.clampRect(
                collapsedX,
                collapsedY,
                orbWindowPx,
                orbWindowPx,
                display,
            )
            params.width = rect.widthPx
            params.height = rect.heightPx
            params.x = rect.x
            params.y = rect.y
        }

        wm.updateViewLayout(view, params)
        if (!isExpanded && currentToastPayload != null) {
            repositionToastWindow()
        }
    }

    override fun onDestroy() {
        isStopping = true
        toastHideGeneration++
        if (activeInstance === this) {
            activeInstance = null
        }
        isRunning = false
        unregisterScreenOffWatcher()
        currentToastPayload = null
        currentPanelPayload = null
        lastSyncedPanelPayload = null
        unreadCount = 0
        avatarCache.shutdown()
        removeQuickMenuWindow()
        removeToastWindow()
        removeOverlayView()
        notifyLockOrSleepOnce()
        foregroundStarted = false
        super.onDestroy()
    }

    private fun notifyLockOrSleepOnce() {
        if (stopNotified) return
        stopNotified = true
        OrbOverlayBridge.notifyLockOrSleep()
    }

    private fun isScreenLocked(): Boolean {
        return getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    }

    private fun ensureForegroundStarted() {
        if (foregroundStarted) return
        createNotificationChannelIfNeeded()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun createNotificationChannelIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Discord Orb Overlay",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the floating Discord Orb active over other apps."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(this, 0, launchIntent, pendingFlags)
        val iconRes = applicationInfo.icon.takeIf { it != 0 }
            ?: android.R.drawable.ic_dialog_info

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setSmallIcon(iconRes)
            .setContentTitle("Discord Orb")
            .setContentText("Floating orb overlay is active")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun loadPersistedPanelSize() {
        val prefs = getSharedPreferences(OVERLAY_PREFS_NAME, Context.MODE_PRIVATE)
        val savedW = prefs.getFloat(PREF_PANEL_WIDTH_DP, -1f).toDouble()
        val savedH = prefs.getFloat(PREF_PANEL_HEIGHT_DP, -1f).toDouble()
        if (savedW >= OrbOverlayBounds.MIN_PANEL_WIDTH_DP &&
            savedH >= OrbOverlayBounds.MIN_PANEL_HEIGHT_DP
        ) {
            persistedPanelWidthDp = savedW
            persistedPanelHeightDp = savedH
        }
    }

    private fun savePersistedPanelSize(widthDp: Double, heightDp: Double) {
        persistedPanelWidthDp = widthDp
        persistedPanelHeightDp = heightDp
        getSharedPreferences(OVERLAY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(PREF_PANEL_WIDTH_DP, widthDp.toFloat())
            .putFloat(PREF_PANEL_HEIGHT_DP, heightDp.toFloat())
            .apply()
    }

    private fun ensureOverlayCreated() {
        if (overlayContainer != null && layoutParams != null) return
        val wm = windowManager ?: return
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val orbWindowPx = orbWindowSizePx()

        if (!hasInitializedPosition) {
            val marginPx = OrbOverlayBounds.dpToPx(DEFAULT_EDGE_MARGIN_DP, resources.displayMetrics.density)
            val (startX, startY) = OrbOverlayBounds.defaultCollapsedPosition(
                orbWindowPx,
                marginPx,
                display,
            )
            collapsedX = startX
            collapsedY = startY
            hasInitializedPosition = true
        }

        val container = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        val orbView = AuroraOrbView(
            context = this,
            sphereDiameterPx = OrbOverlayBounds.dpToPx(
                syncedOrbSizeDp,
                resources.displayMetrics.density,
            ).toFloat(),
        )
        val panelView = buildExpandedPanelView()
        panelView.visibility = View.GONE

        container.addView(
            orbView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        container.addView(
            panelView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val badge = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            isSingleLine = true
            isClickable = false
            isFocusable = false
            minWidth = dp(20)
            minHeight = dp(20)
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#ED4245"))
                setStroke(dp(1), Color.parseColor("#1E1F22"))
            }
            visibility = View.GONE
        }
        val badgeMarginPx = dp(OrbOverlayBounds.badgeMarginDp(syncedOrbSizeDp))
        container.addView(
            badge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(20),
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = badgeMarginPx
                rightMargin = badgeMarginPx
            },
        )

        attachContainerTouchHandlers(container, orbView)

        val params = createBaseLayoutParams(orbWindowPx, orbWindowPx, collapsedX, collapsedY)
        wm.addView(container, params)

        overlayContainer = container
        collapsedOrbView = orbView
        unreadBadgeView = badge
        expandedPanelView = panelView
        layoutParams = params

        renderExpandedPanelContent()
    }

    private fun renderUnreadBadge(count: Int) {
        if (isStopping || !isRunning || overlayContainer == null) return
        if (!hasOverlayPermission(this)) {
            notifyLockOrSleepOnce()
            cleanupAndStop()
            return
        }
        unreadCount = count.coerceAtLeast(0)
        val hasVisibleUnread = unreadCount > 0 && !isExpanded && !isScreenLocked()
        collapsedOrbView?.setUnreadState(hasVisibleUnread)

        val badge = unreadBadgeView ?: return
        val label = if (unreadCount > 99) "99+" else unreadCount.toString()
        badge.text = label
        badge.contentDescription = "Unread messages: $label"
        badge.visibility = if (hasVisibleUnread) View.VISIBLE else View.GONE
    }

    private fun computeToastDirectionInternal(widthDp: Double, heightDp: Double): String {
        val wm = windowManager ?: return "below"
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val density = resources.displayMetrics.density
        val widthPx = OrbOverlayBounds.dpToPx(widthDp, density)
        val heightPx = OrbOverlayBounds.dpToPx(heightDp, density)
        val placement = OrbOverlayBounds.computeToastPlacement(
            orbX = collapsedX,
            orbY = collapsedY,
            orbSizePx = orbWindowSizePx(),
            toastWidthPx = widthPx,
            toastHeightPx = heightPx,
            marginPx = dp(TOAST_MARGIN_DP),
            gapPx = dp(TOAST_GAP_DP),
            display = display,
        )
        return placement.direction
    }

    private fun renderToastStack(payload: ToastStackPayload) {
        if (isStopping || !isRunning || overlayContainer == null) return
        if (!hasOverlayPermission(this)) {
            notifyLockOrSleepOnce()
            cleanupAndStop()
            return
        }
        if (isExpanded || isScreenLocked() || !syncedToastNotificationsEnabled || payload.messages.isEmpty()) {
            hideToastStackInternal(animated = false)
            return
        }
        val wm = windowManager ?: return
        toastHideGeneration++
        currentToastPayload = payload

        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val toastWidthPx = minOf(
            dp(TOAST_MAX_WIDTH_DP),
            (display.widthPx - dp(TOAST_MARGIN_DP * 2)).coerceAtLeast(1),
        )
        val root = toastContainer ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            toastContainer = this
        }
        root.animate().cancel()

        populateToastViews(root, payload, currentToastDirection)
        var measuredHeight = measureToastHeight(root, toastWidthPx)
        var placement = OrbOverlayBounds.computeToastPlacement(
            orbX = collapsedX,
            orbY = collapsedY,
            orbSizePx = orbWindowSizePx(),
            toastWidthPx = toastWidthPx,
            toastHeightPx = measuredHeight,
            marginPx = dp(TOAST_MARGIN_DP),
            gapPx = dp(TOAST_GAP_DP),
            display = display,
        )

        if (placement.direction != currentToastDirection) {
            currentToastDirection = placement.direction
            populateToastViews(root, payload, currentToastDirection)
            measuredHeight = measureToastHeight(root, toastWidthPx)
            placement = OrbOverlayBounds.computeToastPlacement(
                orbX = collapsedX,
                orbY = collapsedY,
                orbSizePx = orbWindowSizePx(),
                toastWidthPx = toastWidthPx,
                toastHeightPx = measuredHeight,
                marginPx = dp(TOAST_MARGIN_DP),
                gapPx = dp(TOAST_GAP_DP),
                display = display,
            )
        }

        val params = toastLayoutParams ?: createToastLayoutParams(
            placement.widthPx,
            placement.heightPx,
            placement.x,
            placement.y,
        ).also { toastLayoutParams = it }

        params.width = placement.widthPx
        params.height = placement.heightPx
        params.x = placement.x
        params.y = placement.y

        if (root.parent == null) {
            root.alpha = 0f
            wm.addView(root, params)
            root.animate()
                .alpha(1f)
                .setDuration(TOAST_FADE_IN_MS)
                .start()
        } else {
            wm.updateViewLayout(root, params)
            if (root.alpha < 1f) {
                root.animate()
                    .alpha(1f)
                    .setDuration(100L)
                    .start()
            }
        }
    }

    private fun hideToastStackInternal(animated: Boolean) {
        toastHideGeneration++
        val expectedGen = toastHideGeneration
        currentToastPayload = null
        val view = toastContainer ?: return
        view.animate().cancel()

        if (!animated || view.parent == null || isStopping || !isRunning || isScreenLocked()) {
            removeToastWindow()
            return
        }

        view.animate()
            .alpha(0f)
            .setDuration(TOAST_FADE_OUT_MS)
            .withEndAction {
                if (toastHideGeneration == expectedGen && currentToastPayload == null) {
                    removeToastWindow()
                }
            }
            .start()
    }

    private fun repositionToastWindow() {
        val payload = currentToastPayload ?: return
        if (toastContainer == null || isExpanded || isStopping || !isRunning) return
        renderToastStack(payload)
    }

    private fun measureToastHeight(root: LinearLayout, widthPx: Int): Int {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return root.measuredHeight.coerceAtLeast(dp(40))
    }

    private fun populateToastViews(
        root: LinearLayout,
        payload: ToastStackPayload,
        direction: String,
    ) {
        root.removeAllViews()
        val clampedMax = payload.maxVisibleCount.coerceIn(1, 5)
        val visible = payload.messages.take(clampedMax)
        val overflow = (payload.messages.size - visible.size).coerceAtLeast(0)
        val isAbove = direction == "above"
        val orderedVisible = if (isAbove) visible.asReversed() else visible
        val deckTargetIndex = if (isAbove) 0 else orderedVisible.lastIndex

        if (isAbove && overflow > 0) {
            root.addView(buildOverflowBadgeRow(overflow, isAbove = true, fontScale = payload.fontScale))
        }

        for (i in orderedVisible.indices) {
            val item = orderedVisible[i]
            val cardView: View = buildToastCard(
                item = item,
                channelName = payload.channelName,
                compact = payload.compact,
                fontScale = payload.fontScale,
            )
            val wrapped: View = if (overflow > 0 && i == deckTargetIndex) {
                wrapWithOverflowDeck(
                    frontCard = cardView,
                    overflowCount = overflow,
                    isAbove = isAbove,
                    compact = payload.compact,
                    fontScale = payload.fontScale,
                )
            } else {
                cardView
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (i > 0) topMargin = dp(TOAST_CARD_SPACING_DP)
            }
            root.addView(wrapped, lp)
        }

        if (!isAbove && overflow > 0) {
            root.addView(buildOverflowBadgeRow(overflow, isAbove = false, fontScale = payload.fontScale))
        }
    }

    private fun buildToastCard(
        item: ToastMessageItem,
        channelName: String?,
        compact: Boolean,
        fontScale: Double,
    ): View {
        val scale = OrbOverlayBounds.clampToastFontScale(fontScale).toFloat()
        val radius = dp(if (compact) 11 else 14).toFloat()
        val verticalPad = dp(((if (compact) 6f else 9f) * scale).roundToInt().coerceAtLeast(4))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                dp(if (compact) 8 else 10),
                verticalPad,
                dp(if (compact) 6 else 8),
                verticalPad,
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setColor(Color.parseColor("#292B31"))
                setStroke(dp(1), Color.parseColor("#5865F2"))
            }
            contentDescription = "Toast ${item.id}: ${item.authorName}"
            setOnClickListener { OrbOverlayBridge.notifyToastTapped() }
        }

        val avatarSizePx = dp(if (compact) 20 else 28)
        val avatarView = OrbAvatarView(this, item.authorName, avatarSizePx)
        avatarCache.bind(item.authorAvatarUrl, avatarView)
        card.addView(
            avatarView,
            LinearLayout.LayoutParams(avatarSizePx, avatarSizePx).apply {
                rightMargin = dp(if (compact) 6 else 8)
            },
        )

        val normalizedContent = item.content.replace(Regex("\\s+"), " ").trim()
        if (compact) {
            val authorView = TextView(this).apply {
                text = item.authorName
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 12f * scale
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#A5B0FF"))
                maxWidth = dp((82f * scale).roundToInt().coerceIn(72, 112))
            }
            val bodyView = TextView(this).apply {
                text = normalizedContent
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 12f * scale
                setTextColor(Color.parseColor("#F2F3F5"))
            }
            card.addView(
                authorView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(6) },
            )
            card.addView(
                bodyView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        } else {
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val headerText = if (!channelName.isNullOrBlank()) {
                "${item.authorName}  #$channelName"
            } else {
                item.authorName
            }
            val authorView = TextView(this).apply {
                text = headerText
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 12f * scale
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#A5B0FF"))
            }
            val bodyView = TextView(this).apply {
                text = item.content.trim()
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                textSize = 13f * scale
                setTextColor(Color.parseColor("#F2F3F5"))
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(authorView)
            textCol.addView(bodyView)
            card.addView(
                textCol,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }

        val dismissBtn = TextView(this).apply {
            text = "×"
            textSize = (if (compact) 14f else 15f) * scale.coerceIn(0.9f, 1.15f)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#B5BAC1"))
            contentDescription = "Dismiss toast ${item.id}"
            setOnClickListener { OrbOverlayBridge.notifyToastDismissed(item.id) }
        }
        val btnSize = dp(if (compact) 24 else 28)
        card.addView(
            dismissBtn,
            LinearLayout.LayoutParams(btnSize, btnSize).apply {
                leftMargin = dp(4)
            },
        )
        return card
    }

    private fun wrapWithOverflowDeck(
        frontCard: View,
        overflowCount: Int,
        isAbove: Boolean,
        compact: Boolean,
        fontScale: Double,
    ): View {
        val scale = OrbOverlayBounds.clampToastFontScale(fontScale).toFloat()
        val layerCount = minOf(overflowCount, MAX_OVERFLOW_LAYERS)
        val totalPeekPx = dp(layerCount * OVERFLOW_STEP_DP)
        val radius = dp(if (compact) 11 else 14).toFloat()
        val backHeightPx = dp(((if (compact) 28f else 42f) * scale).roundToInt().coerceAtLeast(24))
        val layerColors = intArrayOf(
            Color.parseColor("#23252B"),
            Color.parseColor("#1D1F24"),
            Color.parseColor("#17191D"),
        )
        val borderColors = intArrayOf(
            Color.parseColor("#4752C4"),
            Color.parseColor("#3B4299"),
            Color.parseColor("#2F3573"),
        )

        val shell = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }

        for (depth in layerCount downTo 1) {
            val insetPx = dp(depth * OVERFLOW_INSET_DP)
            val edgeOffsetPx = dp((layerCount - depth) * OVERFLOW_STEP_DP)
            val backLayer = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(layerColors[depth - 1])
                    setStroke(dp(1), borderColors[depth - 1])
                }
                contentDescription = "Overflow deck layer $depth"
            }
            val backLp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                backHeightPx,
                if (isAbove) Gravity.TOP else Gravity.BOTTOM,
            ).apply {
                leftMargin = insetPx
                rightMargin = insetPx
                if (isAbove) topMargin = edgeOffsetPx else bottomMargin = edgeOffsetPx
            }
            shell.addView(backLayer, backLp)
        }

        val frontLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (isAbove) topMargin = totalPeekPx else bottomMargin = totalPeekPx
        }
        shell.addView(frontCard, frontLp)
        return shell
    }

    private fun buildOverflowBadgeRow(
        overflowCount: Int,
        isAbove: Boolean,
        fontScale: Double,
    ): View {
        val scale = OrbOverlayBounds.clampToastFontScale(fontScale).toFloat()
        val row = FrameLayout(this)
        val padH = dp((9f * scale).roundToInt().coerceAtLeast(7))
        val padV = dp((3f * scale).roundToInt().coerceAtLeast(2))
        val pill = TextView(this).apply {
            text = "+$overflowCount more"
            textSize = 11f * scale
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp((12f * scale).roundToInt().coerceAtLeast(10)).toFloat()
                setColor(Color.parseColor("#5865F2"))
            }
            contentDescription = "+$overflowCount more"
            setOnClickListener { OrbOverlayBridge.notifyToastTapped() }
        }
        row.addView(
            pill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END,
            ).apply {
                topMargin = if (isAbove) 0 else dp(4)
                bottomMargin = if (isAbove) dp(4) else 0
                rightMargin = dp(4)
            },
        )
        return row
    }

    private fun createToastLayoutParams(
        widthPx: Int,
        heightPx: Int,
        x: Int,
        y: Int,
    ): WindowManager.LayoutParams {
        val windowType = overlayWindowType()
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            x,
            y,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    private fun removeToastWindow() {
        val view = toastContainer ?: return
        view.animate().cancel()
        try {
            if (view.parent != null) {
                windowManager?.removeViewImmediate(view)
            }
        } catch (_: IllegalArgumentException) {
            // Toast window already detached.
        } finally {
            toastContainer = null
            toastLayoutParams = null
        }
    }

    // --- Collapsed Orb Long-Press Quick Menu ---

    @SuppressLint("ClickableViewAccessibility")
    private fun showQuickMenuInternal() {
        if (isStopping || !isRunning || isExpanded || isScreenLocked()) return
        if (!hasOverlayPermission(this)) {
            notifyLockOrSleepOnce()
            cleanupAndStop()
            return
        }
        val wm = windowManager ?: return
        removeQuickMenuWindow()

        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#23252B"))
                setStroke(dp(1), Color.parseColor("#4E5058"))
            }
            contentDescription = "Orb Quick Menu"
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    removeQuickMenuWindow()
                    true
                } else {
                    false
                }
            }
        }

        menu.addView(
            buildQuickMenuRow(
                label = "Toast Popups",
                statusLabel = if (syncedToastNotificationsEnabled) "ON" else "OFF",
                statusActive = syncedToastNotificationsEnabled,
                destructive = false,
                description = "Quick menu: Toggle Toast Popups",
            ) {
                val next = !syncedToastNotificationsEnabled
                syncedToastNotificationsEnabled = next
                if (!next) {
                    hideToastStackInternal(animated = true)
                }
                updatePanelHeaderToggleStyles()
                OrbOverlayBridge.notifyToastEnabledToggled(next)
                removeQuickMenuWindow()
            },
        )

        menu.addView(
            buildQuickMenuRow(
                label = "Compact Toasts",
                statusLabel = if (syncedCompactToastLayout) "ON" else "OFF",
                statusActive = syncedCompactToastLayout,
                destructive = false,
                description = "Quick menu: Toggle Compact Toasts",
            ) {
                val next = !syncedCompactToastLayout
                syncedCompactToastLayout = next
                currentToastPayload?.let { existing ->
                    renderToastStack(existing.copy(compact = next))
                }
                OrbOverlayBridge.notifyToastLayoutToggled(next)
                removeQuickMenuWindow()
            },
        )

        menu.addView(buildDividerView())

        menu.addView(
            buildQuickMenuRow(
                label = "Open Discord Orb",
                statusLabel = null,
                statusActive = false,
                destructive = false,
                description = "Quick menu: Open Discord Orb",
            ) {
                removeQuickMenuWindow()
                bringMainActivityToFront()
            },
        )

        menu.addView(
            buildQuickMenuRow(
                label = "Quit Discord Orb",
                statusLabel = null,
                statusActive = false,
                destructive = true,
                description = "Quick menu: Quit Discord Orb",
            ) {
                removeQuickMenuWindow()
                notifyLockOrSleepOnce()
                cleanupAndStop()
                OrbOverlayBridge.requestQuitApp()
            },
        )

        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val menuWidthPx = minOf(dp(224), (display.widthPx - dp(24)).coerceAtLeast(dp(160)))
        menu.measure(
            View.MeasureSpec.makeMeasureSpec(menuWidthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val menuHeightPx = menu.measuredHeight.coerceAtLeast(dp(120))
        val (menuX, menuY) = OrbOverlayBounds.computeQuickMenuPlacement(
            orbX = collapsedX,
            orbY = collapsedY,
            orbSizePx = orbWindowSizePx(),
            menuWidthPx = menuWidthPx,
            menuHeightPx = menuHeightPx,
            marginPx = dp(12),
            gapPx = dp(8),
            display = display,
        )

        val params = createBaseLayoutParams(menuWidthPx, menuHeightPx, menuX, menuY)
        wm.addView(menu, params)
        quickMenuContainer = menu
        quickMenuLayoutParams = params
    }

    private fun buildQuickMenuRow(
        label: String,
        statusLabel: String?,
        statusActive: Boolean,
        destructive: Boolean,
        description: String,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = description
            setOnClickListener { onClick() }
        }
        val title = TextView(this).apply {
            text = label
            textSize = 13.5f
            setTypeface(null, if (destructive) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(
                if (destructive) Color.parseColor("#ED4245") else Color.parseColor("#F2F3F5"),
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(
            title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (statusLabel != null) {
            val pill = TextView(this).apply {
                text = statusLabel
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (statusActive) Color.WHITE else Color.parseColor("#B5BAC1"))
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(
                        if (statusActive) Color.parseColor("#5865F2") else Color.parseColor("#383A40"),
                    )
                }
            }
            row.addView(
                pill,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = dp(8) },
            )
        }
        return row
    }

    private fun repositionQuickMenuWindow() {
        val wm = windowManager ?: return
        val menu = quickMenuContainer ?: return
        val params = quickMenuLayoutParams ?: return
        if (menu.parent == null || isExpanded || isStopping || !isRunning) return
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val (menuX, menuY) = OrbOverlayBounds.computeQuickMenuPlacement(
            orbX = collapsedX,
            orbY = collapsedY,
            orbSizePx = orbWindowSizePx(),
            menuWidthPx = params.width,
            menuHeightPx = params.height,
            marginPx = dp(12),
            gapPx = dp(8),
            display = display,
        )
        params.x = menuX
        params.y = menuY
        wm.updateViewLayout(menu, params)
    }

    private fun removeQuickMenuWindow() {
        val view = quickMenuContainer ?: return
        try {
            if (view.parent != null) {
                windowManager?.removeViewImmediate(view)
            }
        } catch (_: IllegalArgumentException) {
            // Quick menu already detached.
        } finally {
            quickMenuContainer = null
            quickMenuLayoutParams = null
        }
    }

    // --- Expanded Live Chat Panel ---

    @SuppressLint("ClickableViewAccessibility")
    private fun buildExpandedPanelView(): LinearLayout {
        val panelBackground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(Color.parseColor("#1E1F22"))
            setStroke(dp(1), Color.parseColor("#3F4147"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground
            contentDescription = "Discord Orb Chat Panel"
        }

        // Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = TextView(this).apply {
            text = "Channel Preview"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F2F3F5"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subtitleView = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(Color.parseColor("#949BA4"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        titleCol.addView(titleView)
        titleCol.addView(subtitleView)
        headerRow.addView(
            titleCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        val pinBtn = buildHeaderChipButton(
            label = "Pin",
            description = "Toggle pin panel",
        ) {
            val next = !syncedPanelPinned
            syncedPanelPinned = next
            currentPanelPayload = currentPanelPayload?.copy(isPinned = next)
            updatePanelHeaderToggleStyles()
            OrbOverlayBridge.notifyPanelPinnedToggled(next)
        }

        val toastBtn = buildHeaderChipButton(
            label = "Alert",
            description = "Toggle toast popups",
        ) {
            val next = !syncedToastNotificationsEnabled
            syncedToastNotificationsEnabled = next
            currentPanelPayload = currentPanelPayload?.copy(toastNotificationsEnabled = next)
            if (!next) {
                hideToastStackInternal(animated = false)
            }
            updatePanelHeaderToggleStyles()
            OrbOverlayBridge.notifyToastEnabledToggled(next)
        }

        val layoutBtn = buildHeaderChipButton(
            label = "1L",
            description = "Toggle compact layout",
        ) {
            val currentCompact = currentPanelPayload?.compact ?: false
            val next = !currentCompact
            currentPanelPayload = currentPanelPayload?.copy(compact = next)
            renderExpandedPanelContent()
            OrbOverlayBridge.notifyChatListLayoutToggled(next)
        }

        val appBtn = buildHeaderChipButton(
            label = "App",
            description = "Open Discord Orb app",
        ) {
            bringMainActivityToFront()
        }

        val closeBtn = buildHeaderChipButton(
            label = "×",
            description = "Close panel",
        ) {
            collapsePanelInternal()
            OrbOverlayBridge.notifyPanelDismissRequested()
        }

        val btnMargin = dp(4)
        for (btn in listOf(pinBtn, toastBtn, layoutBtn, appBtn, closeBtn)) {
            headerRow.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(28),
                ).apply { leftMargin = btnMargin },
            )
        }

        root.addView(
            headerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(buildDividerView())

        // Scrollable chat body / status container
        val bodyContainer = FrameLayout(this)
        root.addView(
            bodyContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        root.addView(buildDividerView())

        // Bottom bar with pin/status label and corner resize grip handle
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(4), dp(2))
        }
        val hintView = TextView(this).apply {
            text = "Pinned"
            textSize = 10.5f
            setTextColor(Color.parseColor("#949BA4"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val resizeHandle = ResizeGripView(this).apply {
            contentDescription = "Resize panel"
        }
        attachResizeTouchHandler(resizeHandle)

        footerRow.addView(
            hintView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        footerRow.addView(
            resizeHandle,
            LinearLayout.LayoutParams(dp(32), dp(24)),
        )
        root.addView(
            footerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        panelTitleView = titleView
        panelSubtitleView = subtitleView
        panelPinButton = pinBtn
        panelToastButton = toastBtn
        panelLayoutButton = layoutBtn
        panelBodyContainer = bodyContainer
        panelResizeHintView = hintView

        updatePanelHeaderToggleStyles()
        return root
    }

    private fun buildHeaderChipButton(
        label: String,
        description: String,
        onClick: () -> Unit,
    ): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#DBDEE1"))
            minWidth = dp(28)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            contentDescription = description
            background = buildChipDrawable(active = false)
            setOnClickListener { onClick() }
        }
    }

    private fun buildChipDrawable(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(
                if (active) Color.parseColor("#5865F2") else Color.parseColor("#2B2D31"),
            )
            setStroke(
                dp(1),
                if (active) Color.parseColor("#7983F5") else Color.parseColor("#3F4147"),
            )
        }
    }

    private fun updatePanelHeaderToggleStyles() {
        val compact = currentPanelPayload?.compact ?: false
        panelPinButton?.apply {
            background = buildChipDrawable(syncedPanelPinned)
            setTextColor(if (syncedPanelPinned) Color.WHITE else Color.parseColor("#B5BAC1"))
            contentDescription = if (syncedPanelPinned) "Unpin panel" else "Pin panel"
        }
        panelToastButton?.apply {
            background = buildChipDrawable(syncedToastNotificationsEnabled)
            setTextColor(
                if (syncedToastNotificationsEnabled) Color.WHITE else Color.parseColor("#B5BAC1"),
            )
            contentDescription = if (syncedToastNotificationsEnabled) {
                "Turn off toast popups"
            } else {
                "Turn on toast popups"
            }
        }
        panelLayoutButton?.apply {
            background = buildChipDrawable(compact)
            setTextColor(if (compact) Color.WHITE else Color.parseColor("#B5BAC1"))
            contentDescription = if (compact) {
                "Switch to standard layout"
            } else {
                "Switch to compact layout"
            }
        }
        panelResizeHintView?.text = if (syncedPanelPinned) {
            "Pinned · Drag corner to resize"
        } else {
            "Unpinned · Tap outside to close"
        }
    }

    private fun renderExpandedPanelContent() {
        val body = panelBodyContainer ?: return
        val payload = currentPanelPayload

        val title = payload?.channelName?.takeIf { it.isNotBlank() }?.let { "#$it" }
            ?: "Channel Preview"
        panelTitleView?.text = title

        val guild = payload?.guildName?.takeIf { it.isNotBlank() }
        panelSubtitleView?.apply {
            if (guild != null) {
                text = guild
                visibility = View.VISIBLE
            } else {
                text = ""
                visibility = View.GONE
            }
        }
        updatePanelHeaderToggleStyles()

        body.removeAllViews()

        val state = payload?.state ?: "loading"
        if (state == "loaded" && payload != null && payload.messages.isNotEmpty()) {
            val scrollView = ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                contentDescription = "Chat message list"
            }
            val listLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(8))
            }
            val messages = payload.messages.take(MAX_PANEL_MESSAGES)
            for (i in messages.indices) {
                if (i > 0) {
                    listLayout.addView(buildDividerView(insetHorizontalDp = 12))
                }
                listLayout.addView(buildPanelMessageRow(messages[i], compact = payload.compact))
            }
            scrollView.addView(
                listLayout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            body.addView(
                scrollView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            return
        }

        // Loading / Empty / Error status view
        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }

        if (state == "loading") {
            val spinner = ProgressBar(this)
            statusCol.addView(
                spinner,
                LinearLayout.LayoutParams(dp(28), dp(28)),
            )
            val loadingText = TextView(this).apply {
                text = "Loading messages..."
                textSize = 12.5f
                setTextColor(Color.parseColor("#B5BAC1"))
                setPadding(0, dp(10), 0, 0)
            }
            statusCol.addView(loadingText)
        } else {
            val (statusTitle, statusDesc, showOpenApp) = describePanelStatus(state, payload)
            val titleTv = TextView(this).apply {
                text = statusTitle
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    if (state == "sessionExpired" || state == "accessDenied" || state == "networkError") {
                        Color.parseColor("#F28B82")
                    } else {
                        Color.parseColor("#F2F3F5")
                    },
                )
                gravity = Gravity.CENTER
            }
            val descTv = TextView(this).apply {
                text = statusDesc
                textSize = 12f
                setTextColor(Color.parseColor("#949BA4"))
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            }
            statusCol.addView(titleTv)
            statusCol.addView(descTv)

            if (showOpenApp) {
                val actionBtn = TextView(this).apply {
                    text = "Open Discord Orb"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    background = buildChipDrawable(active = true)
                    setOnClickListener { bringMainActivityToFront() }
                }
                statusCol.addView(
                    actionBtn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(12) },
                )
            }
        }

        body.addView(
            statusCol,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun describePanelStatus(
        state: String,
        payload: PanelStatePayload?,
    ): Triple<String, String, Boolean> {
        return when (state) {
            "emptyChannel" -> Triple(
                "Channel is empty",
                "No text messages are available in this channel yet.",
                false,
            )
            "sessionExpired" -> Triple(
                "Session expired",
                "Your Discord session expired or was revoked. Open the app to sign in again.",
                true,
            )
            "accessDenied" -> Triple(
                "Channel access denied",
                "You or the bot no longer have permission to read this channel.",
                true,
            )
            "botUnavailable" -> Triple(
                "Bot unavailable",
                "The Discord bot is not configured or is currently disabled on the backend.",
                false,
            )
            "rateLimited" -> {
                val secs = payload?.retryAfterSeconds
                val note = if (secs != null && secs > 0) {
                    "Too many preview requests. Try again in ${secs}s."
                } else {
                    "Too many preview requests. Please wait a moment."
                }
                Triple("Rate limited", note, false)
            }
            "networkError" -> Triple(
                "Connection error",
                payload?.errorMessage?.takeIf { it.isNotBlank() }
                    ?: "Could not load messages from the backend.",
                false,
            )
            else -> Triple(
                "Preview ready",
                "Tap the orb to load the latest messages.",
                false,
            )
        }
    }

    private fun buildPanelMessageRow(item: PanelMessageItem, compact: Boolean): View {
        val timeText = formatTimestampIso(item.timestampIso)
        if (compact) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(6), dp(10), dp(6))
                contentDescription = "Message ${item.id} compact"
            }
            val avatarSize = dp(18)
            val avatar = OrbAvatarView(this, item.authorName, avatarSize)
            avatarCache.bind(item.authorAvatarUrl, avatar)
            row.addView(
                avatar,
                LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                    rightMargin = dp(6)
                },
            )
            val authorTv = TextView(this).apply {
                text = item.authorName
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#A5B0FF"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(90)
            }
            val contentTv = TextView(this).apply {
                text = item.content.replace(Regex("[\\r\\n]+"), " ").trim()
                textSize = 12f
                setTextColor(Color.parseColor("#F2F3F5"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val timeTv = TextView(this).apply {
                text = timeText
                textSize = 10.5f
                setTextColor(Color.parseColor("#949BA4"))
                maxLines = 1
            }
            row.addView(
                authorTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(6) },
            )
            row.addView(
                contentTv,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (timeText.isNotEmpty()) {
                row.addView(
                    timeTv,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { leftMargin = dp(6) },
                )
            }
            return row
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(12), dp(8), dp(12), dp(8))
            contentDescription = "Message ${item.id} standard"
        }
        val avatarSize = dp(24)
        val avatar = OrbAvatarView(this, item.authorName, avatarSize)
        avatarCache.bind(item.authorAvatarUrl, avatar)
        row.addView(
            avatar,
            LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                topMargin = dp(2)
                rightMargin = dp(8)
            },
        )

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val topLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val authorTv = TextView(this).apply {
            text = item.authorName
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A5B0FF"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val timeTv = TextView(this).apply {
            text = timeText
            textSize = 10.5f
            setTextColor(Color.parseColor("#949BA4"))
            maxLines = 1
        }
        topLine.addView(
            authorTv,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (timeText.isNotEmpty()) {
            topLine.addView(
                timeTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = dp(6) },
            )
        }
        val bodyTv = TextView(this).apply {
            text = item.content
            textSize = 13f
            setTextColor(Color.parseColor("#F2F3F5"))
            setPadding(0, dp(3), 0, 0)
        }
        col.addView(topLine)
        col.addView(bodyTv)
        row.addView(
            col,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachResizeTouchHandler(handleView: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startWidthPx = 0
        var startHeightPx = 0
        var startX = 0
        var startY = 0

        handleView.setOnTouchListener { v, event ->
            if (!isExpanded) return@setOnTouchListener false
            val wm = windowManager ?: return@setOnTouchListener false
            val container = overlayContainer ?: return@setOnTouchListener false
            val params = layoutParams ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startWidthPx = params.width
                    startHeightPx = params.height
                    startX = params.x
                    startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val density = resources.displayMetrics.density
                    val display = OrbOverlayBounds.currentDisplaySize(this, wm)
                    val marginPx = dp(PANEL_MARGIN_DP)
                    val maxDisplayWdp = ((display.widthPx - marginPx * 2).coerceAtLeast(1)) / density
                    val maxDisplayHdp = ((display.heightPx - marginPx * 2).coerceAtLeast(1)) / density

                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val rawWdp = (startWidthPx + dx) / density
                    val rawHdp = (startHeightPx + dy) / density
                    val (clampedWdp, clampedHdp) = OrbOverlayBounds.clampPanelSizeDp(
                        rawWdp.toDouble(),
                        rawHdp.toDouble(),
                        maxDisplayWdp.toDouble(),
                        maxDisplayHdp.toDouble(),
                    )
                    val nextWpx = OrbOverlayBounds.dpToPx(clampedWdp, density)
                    val nextHpx = OrbOverlayBounds.dpToPx(clampedHdp, density)
                    val rect = OrbOverlayBounds.clampRect(
                        startX,
                        startY,
                        nextWpx,
                        nextHpx,
                        display,
                    )
                    params.width = rect.widthPx
                    params.height = rect.heightPx
                    params.x = rect.x
                    params.y = rect.y
                    requestedPanelWidthDp = rect.widthPx / density.toDouble()
                    requestedPanelHeightDp = rect.heightPx / density.toDouble()
                    if (container.isAttachedToWindow) {
                        wm.updateViewLayout(container, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val density = resources.displayMetrics.density
                    val finalWdp = params.width / density.toDouble()
                    val finalHdp = params.height / density.toDouble()
                    savePersistedPanelSize(finalWdp, finalHdp)
                    true
                }
                else -> false
            }
        }
    }

    private fun buildDividerView(insetHorizontalDp: Int = 0): View {
        return View(this).apply {
            setBackgroundColor(Color.parseColor("#2E3035"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1),
            ).apply {
                if (insetHorizontalDp > 0) {
                    leftMargin = dp(insetHorizontalDp)
                    rightMargin = dp(insetHorizontalDp)
                }
            }
        }
    }

    private fun bringMainActivityToFront() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            // Activity launch failed.
        }
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun createBaseLayoutParams(
        widthPx: Int,
        heightPx: Int,
        x: Int,
        y: Int,
    ): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            x,
            y,
            overlayWindowType(),
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachContainerTouchHandlers(container: FrameLayout, orbView: AuroraOrbView) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()
        var downRawX = 0f
        var downRawY = 0f
        var startWindowX = 0
        var startWindowY = 0
        var isDragging = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            if (!isExpanded && !isDragging && isRunning && !isStopping && !isScreenLocked()) {
                longPressTriggered = true
                orbView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showQuickMenuInternal()
            }
        }

        container.setOnTouchListener { _, event ->
            if (isExpanded && event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (!syncedPanelPinned) {
                    collapsePanelInternal()
                    OrbOverlayBridge.notifyPanelDismissRequested()
                }
                return@setOnTouchListener true
            }
            false
        }

        orbView.setOnTouchListener { _, event ->
            if (isExpanded) return@setOnTouchListener false
            val wm = windowManager ?: return@setOnTouchListener false
            val params = layoutParams ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startWindowX = params.x
                    startWindowY = params.y
                    isDragging = false
                    longPressTriggered = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered) return@setOnTouchListener true
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) >= touchSlop) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        removeQuickMenuWindow()
                    }
                    if (isDragging) {
                        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
                        val (clampedX, clampedY) = OrbOverlayBounds.clampCoordinates(
                            startWindowX + dx.roundToInt(),
                            startWindowY + dy.roundToInt(),
                            params.width,
                            params.height,
                            display,
                        )
                        params.x = clampedX
                        params.y = clampedY
                        collapsedX = clampedX
                        collapsedY = clampedY
                        wm.updateViewLayout(container, params)
                        if (currentToastPayload != null) {
                            repositionToastWindow()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressTriggered && !isDragging) {
                        val isClick = OrbOverlayBounds.isTap(
                            event.rawX - downRawX,
                            event.rawY - downRawY,
                            touchSlop,
                        )
                        if (isClick) {
                            removeQuickMenuWindow()
                            expandPanelInternal(requestedPanelWidthDp, requestedPanelHeightDp)
                            OrbOverlayBridge.notifyToastTapped()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun showCollapsedOrbInternal() {
        ensureOverlayCreated()
        collapsePanelInternal()
    }

    private fun computePanelPlacementForCurrentSize(
        display: OrbOverlayBounds.DisplaySize,
    ): OrbOverlayBounds.ToastPlacement {
        val density = resources.displayMetrics.density
        val marginPx = dp(PANEL_MARGIN_DP)
        val maxDisplayWdp = ((display.widthPx - marginPx * 2).coerceAtLeast(1)) / density.toDouble()
        val maxDisplayHdp = ((display.heightPx - marginPx * 2).coerceAtLeast(1)) / density.toDouble()
        val desiredWdp = persistedPanelWidthDp ?: requestedPanelWidthDp
        val desiredHdp = persistedPanelHeightDp ?: requestedPanelHeightDp
        val (clampedWdp, clampedHdp) = OrbOverlayBounds.clampPanelSizeDp(
            desiredWdp,
            desiredHdp,
            maxDisplayWdp,
            maxDisplayHdp,
        )
        return OrbOverlayBounds.computePanelPlacement(
            orbX = collapsedX,
            orbY = collapsedY,
            orbSizePx = orbWindowSizePx(),
            panelWidthPx = OrbOverlayBounds.dpToPx(clampedWdp, density),
            panelHeightPx = OrbOverlayBounds.dpToPx(clampedHdp, density),
            marginPx = marginPx,
            gapPx = dp(PANEL_GAP_DP),
            display = display,
        )
    }

    private fun expandPanelInternal(widthDp: Double, heightDp: Double): String {
        if (persistedPanelWidthDp == null && widthDp.isFinite() && widthDp > 0.0) {
            requestedPanelWidthDp = widthDp
        }
        if (persistedPanelHeightDp == null && heightDp.isFinite() && heightDp > 0.0) {
            requestedPanelHeightDp = heightDp
        }

        ensureOverlayCreated()
        val wm = windowManager ?: return "below"
        val container = overlayContainer ?: return "below"
        val params = layoutParams ?: return "below"

        isExpanded = true
        removeQuickMenuWindow()
        hideToastStackInternal(animated = false)
        unreadBadgeView?.visibility = View.GONE
        collapsedOrbView?.apply {
            setAnimationAllowed(false)
            visibility = View.GONE
        }
        expandedPanelView?.visibility = View.VISIBLE
        renderExpandedPanelContent()

        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val placement = computePanelPlacementForCurrentSize(display)
        currentPanelDirection = placement.direction

        params.width = placement.widthPx
        params.height = placement.heightPx
        params.x = placement.x
        params.y = placement.y

        if (container.isAttachedToWindow) {
            wm.updateViewLayout(container, params)
        }
        return placement.direction
    }

    private fun collapsePanelInternal() {
        val wm = windowManager ?: return
        val container = overlayContainer ?: return
        val params = layoutParams ?: return

        isExpanded = false
        removeQuickMenuWindow()
        expandedPanelView?.visibility = View.GONE
        collapsedOrbView?.apply {
            visibility = View.VISIBLE
            setAnimationAllowed(!isStopping && isRunning && !isScreenLocked())
            setUnreadState(unreadCount > 0 && !isScreenLocked())
        }
        unreadBadgeView?.visibility = if (unreadCount > 0 && !isScreenLocked()) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val orbWindowPx = orbWindowSizePx()
        val rect = OrbOverlayBounds.clampRect(
            collapsedX,
            collapsedY,
            orbWindowPx,
            orbWindowPx,
            display,
        )

        collapsedX = rect.x
        collapsedY = rect.y
        params.width = rect.widthPx
        params.height = rect.heightPx
        params.x = rect.x
        params.y = rect.y

        if (container.isAttachedToWindow) {
            wm.updateViewLayout(container, params)
        }
    }

    private fun applyPanelStateInternal(payload: PanelStatePayload) {
        if (isStopping || !isRunning) return
        if (!hasOverlayPermission(this)) {
            notifyLockOrSleepOnce()
            cleanupAndStop()
            return
        }
        syncedPanelPinned = payload.isPinned
        syncedToastNotificationsEnabled = payload.toastNotificationsEnabled
        currentPanelPayload = payload

        val isClearedOrTerminal = payload.state == "idle" ||
            payload.state == "sessionExpired" ||
            payload.state == "accessDenied" ||
            payload.state == "botUnavailable"
        if (isClearedOrTerminal && currentToastPayload == null) {
            avatarCache.clear()
        }
        if (overlayContainer != null) {
            renderExpandedPanelContent()
        }
    }

    private fun cleanupAndStop() {
        isStopping = true
        toastHideGeneration++
        if (activeInstance === this) {
            activeInstance = null
        }
        isRunning = false
        currentToastPayload = null
        currentPanelPayload = null
        lastSyncedPanelPayload = null
        unreadCount = 0
        collapsedOrbView?.stopAnimations()
        avatarCache.clear()
        removeQuickMenuWindow()
        removeToastWindow()
        removeOverlayView()
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun removeOverlayView() {
        removeQuickMenuWindow()
        removeToastWindow()
        val container = overlayContainer ?: return
        collapsedOrbView?.stopAnimations()
        try {
            if (container.parent != null) {
                windowManager?.removeViewImmediate(container)
            }
        } catch (_: IllegalArgumentException) {
            // View was already detached from WindowManager.
        } finally {
            overlayContainer = null
            collapsedOrbView = null
            unreadBadgeView = null
            expandedPanelView = null
            panelTitleView = null
            panelSubtitleView = null
            panelPinButton = null
            panelToastButton = null
            panelLayoutButton = null
            panelBodyContainer = null
            panelResizeHintView = null
            layoutParams = null
            isExpanded = false
        }
    }

    private fun registerScreenOffWatcher() {
        if (screenOffReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    notifyLockOrSleepOnce()
                    cleanupAndStop()
                }
            }
        }
        screenOffReceiver = receiver
        OrbOverlayBridge.registerScreenOffReceiver(this, receiver)
    }

    private fun unregisterScreenOffWatcher() {
        val receiver = screenOffReceiver ?: return
        try {
            unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        } finally {
            screenOffReceiver = null
        }
    }

    private fun applyOrbSizeInternal(sizeDp: Double) {
        val clamped = OrbOverlayBounds.clampOrbSizeDp(sizeDp)
        syncedOrbSizeDp = clamped
        val density = resources.displayMetrics.density
        val spherePx = OrbOverlayBounds.dpToPx(clamped, density).toFloat()
        collapsedOrbView?.setSphereDiameterPx(spherePx)

        unreadBadgeView?.let { badge ->
            val lp = badge.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                val marginPx = dp(OrbOverlayBounds.badgeMarginDp(clamped))
                lp.topMargin = marginPx
                lp.rightMargin = marginPx
                badge.layoutParams = lp
            }
        }

        val wm = windowManager ?: return
        val container = overlayContainer ?: return
        val params = layoutParams ?: return
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val newWindowPx = orbWindowSizePx()

        if (!isExpanded) {
            val oldWidth = params.width
            val oldHeight = params.height
            val desiredX = params.x - (newWindowPx - oldWidth) / 2
            val desiredY = params.y - (newWindowPx - oldHeight) / 2
            val rect = OrbOverlayBounds.clampRect(
                desiredX,
                desiredY,
                newWindowPx,
                newWindowPx,
                display,
            )
            collapsedX = rect.x
            collapsedY = rect.y
            params.width = rect.widthPx
            params.height = rect.heightPx
            params.x = rect.x
            params.y = rect.y
            if (container.isAttachedToWindow) {
                wm.updateViewLayout(container, params)
            }
            if (currentToastPayload != null) {
                repositionToastWindow()
            }
            if (quickMenuContainer != null) {
                repositionQuickMenuWindow()
            }
        } else if (hasInitializedPosition) {
            val (clampedX, clampedY) = OrbOverlayBounds.clampCoordinates(
                collapsedX,
                collapsedY,
                newWindowPx,
                newWindowPx,
                display,
            )
            collapsedX = clampedX
            collapsedY = clampedY
        }
    }

    private fun orbWindowSizePx(): Int {
        return OrbOverlayBounds.dpToPx(
            OrbOverlayBounds.orbWindowSizeDp(syncedOrbSizeDp),
            resources.displayMetrics.density,
        )
    }

    private class ResizeGripView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#949BA4")
            strokeWidth = 1.6f * context.resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val right = width - 4f * d
            val bottom = height - 4f * d
            val offsets = floatArrayOf(5f, 9.5f, 14f)
            for (o in offsets) {
                val px = o * d
                canvas.drawLine(right - px, bottom, right, bottom - px, paint)
            }
        }
    }

    companion object {
        private const val ACTION_SHOW_COLLAPSED_ORB =
            "io.github.sangbinsong.discord_orb.action.SHOW_COLLAPSED_ORB"
        private const val ACTION_EXPAND_PANEL =
            "io.github.sangbinsong.discord_orb.action.EXPAND_PANEL"
        private const val ACTION_COLLAPSE_PANEL =
            "io.github.sangbinsong.discord_orb.action.COLLAPSE_PANEL"
        private const val ACTION_HIDE_ORB =
            "io.github.sangbinsong.discord_orb.action.HIDE_ORB"

        private const val EXTRA_WIDTH_DP = "extra_width_dp"
        private const val EXTRA_HEIGHT_DP = "extra_height_dp"

        private const val OVERLAY_PREFS_NAME = "discord_orb_overlay_prefs"
        private const val PREF_PANEL_WIDTH_DP = "expanded_panel_width_dp"
        private const val PREF_PANEL_HEIGHT_DP = "expanded_panel_height_dp"

        private const val CHANNEL_ID = "discord_orb_overlay"
        private const val NOTIFICATION_ID = 4101

        private const val DEFAULT_EDGE_MARGIN_DP = 12.0
        private const val DEFAULT_PANEL_WIDTH_DP = 320.0
        private const val DEFAULT_PANEL_HEIGHT_DP = 420.0
        private const val PANEL_MARGIN_DP = 10
        private const val PANEL_GAP_DP = 8
        private const val MAX_PANEL_MESSAGES = 10

        private const val TOAST_MAX_WIDTH_DP = 296
        private const val TOAST_MARGIN_DP = 12
        private const val TOAST_GAP_DP = 8
        private const val TOAST_CARD_SPACING_DP = 6
        private const val MAX_OVERFLOW_LAYERS = 3
        private const val OVERFLOW_STEP_DP = 6
        private const val OVERFLOW_INSET_DP = 6
        private const val TOAST_FADE_IN_MS = 150L
        private const val TOAST_FADE_OUT_MS = 120L

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeInstance: OrbOverlayService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var syncedPanelPinned: Boolean = true

        @Volatile
        private var syncedToastNotificationsEnabled: Boolean = true

        @Volatile
        private var syncedCompactToastLayout: Boolean = false

        @Volatile
        private var syncedOrbSizeDp: Double = OrbOverlayBounds.DEFAULT_ORB_SIZE_DP

        @Volatile
        private var syncedToastFontScale: Double = OrbOverlayBounds.DEFAULT_TOAST_FONT_SCALE

        @Volatile
        private var lastSyncedPanelPayload: PanelStatePayload? = null

        fun hasOverlayPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
        }

        fun showCollapsedOrb(context: Context) {
            val intent = Intent(context, OrbOverlayService::class.java).apply {
                action = ACTION_SHOW_COLLAPSED_ORB
            }
            startServiceCompat(context, intent)
        }

        fun expandPanel(context: Context, widthDp: Double, heightDp: Double): String {
            val service = activeInstance
            if (service != null && isRunning && !service.isStopping) {
                var direction = service.currentPanelDirection
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    if (activeInstance === service && !service.isStopping && isRunning) {
                        direction = service.expandPanelInternal(widthDp, heightDp)
                    }
                } else {
                    runOnMain {
                        if (activeInstance === service && !service.isStopping && isRunning) {
                            service.expandPanelInternal(widthDp, heightDp)
                        }
                    }
                }
                return direction
            }
            val intent = Intent(context, OrbOverlayService::class.java).apply {
                action = ACTION_EXPAND_PANEL
                putExtra(EXTRA_WIDTH_DP, widthDp)
                putExtra(EXTRA_HEIGHT_DP, heightDp)
            }
            startServiceCompat(context, intent)
            return "below"
        }

        fun collapsePanel(context: Context) {
            if (!isRunning) return
            val service = activeInstance ?: return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.collapsePanelInternal()
                }
            }
        }

        fun hideOrb(context: Context) {
            val service = activeInstance
            activeInstance = null
            isRunning = false
            lastSyncedPanelPayload = null
            if (service != null) {
                runOnMain { service.cleanupAndStop() }
            } else {
                context.stopService(Intent(context, OrbOverlayService::class.java))
            }
        }

        fun showToastOverlay(context: Context, widthDp: Double, heightDp: Double): String {
            val service = activeInstance ?: return "below"
            if (service.isStopping || !isRunning || !hasOverlayPermission(context)) {
                return "below"
            }
            return service.computeToastDirectionInternal(widthDp, heightDp)
        }

        fun updateToastStack(data: Map<*, *>?) {
            if (!isRunning) return
            val payload = parseToastPayload(data) ?: return
            val service = activeInstance ?: return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.renderToastStack(payload)
                }
            }
        }

        fun hideToastStack(animated: Boolean = true) {
            val service = activeInstance ?: return
            runOnMain {
                service.hideToastStackInternal(animated = animated)
            }
        }

        fun updatePanelState(data: Map<*, *>?) {
            val payload = parsePanelPayload(data) ?: return
            lastSyncedPanelPayload = payload
            syncedPanelPinned = payload.isPinned
            syncedToastNotificationsEnabled = payload.toastNotificationsEnabled
            val service = activeInstance ?: return
            if (!isRunning) return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.applyPanelStateInternal(payload)
                }
            }
        }

        fun setUnreadCount(count: Int) {
            if (!isRunning) return
            val service = activeInstance ?: return
            val clamped = count.coerceAtLeast(0)
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.renderUnreadBadge(clamped)
                }
            }
        }

        fun refreshForegroundNotification() {
            if (!isRunning) return
            val service = activeInstance ?: return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning && service.foregroundStarted) {
                    service.createNotificationChannelIfNeeded()
                    val manager = service.getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, service.buildNotification())
                }
            }
        }

        fun setPanelPinned(pinned: Boolean) {
            syncedPanelPinned = pinned
            val service = activeInstance ?: return
            if (!isRunning) return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.currentPanelPayload = service.currentPanelPayload?.copy(isPinned = pinned)
                    service.updatePanelHeaderToggleStyles()
                }
            }
        }

        fun setToastNotificationsEnabled(enabled: Boolean) {
            syncedToastNotificationsEnabled = enabled
            val service = activeInstance ?: return
            if (!isRunning) return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.currentPanelPayload =
                        service.currentPanelPayload?.copy(toastNotificationsEnabled = enabled)
                    if (!enabled) {
                        service.hideToastStackInternal(animated = true)
                    }
                    service.updatePanelHeaderToggleStyles()
                }
            }
        }

        fun setToastLayout(compact: Boolean) {
            syncedCompactToastLayout = compact
            val service = activeInstance ?: return
            if (!isRunning) return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.currentToastPayload?.let { existing ->
                        service.renderToastStack(existing.copy(compact = compact))
                    }
                }
            }
        }

        fun setOrbSize(sizeDp: Double) {
            val clamped = OrbOverlayBounds.clampOrbSizeDp(sizeDp)
            syncedOrbSizeDp = clamped
            val service = activeInstance ?: return
            if (!isRunning) return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.applyOrbSizeInternal(clamped)
                }
            }
        }

        fun setToastFontScale(scale: Double) {
            val clamped = OrbOverlayBounds.clampToastFontScale(scale)
            syncedToastFontScale = clamped
            val service = activeInstance ?: return
            if (!isRunning) return
            runOnMain {
                if (activeInstance === service && !service.isStopping && isRunning) {
                    service.currentToastPayload?.let { existing ->
                        service.renderToastStack(existing.copy(fontScale = clamped))
                    }
                }
            }
        }

        internal fun formatTimestampIso(rawIso: String?): String {
            if (rawIso.isNullOrBlank()) return ""
            val date = parseIsoTimestamp(rawIso) ?: return ""
            val localCal = Calendar.getInstance().apply { time = date }
            val nowCal = Calendar.getInstance()
            val sameDay = localCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
                localCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
            val pattern = if (sameDay) "HH:mm" else "MM/dd HH:mm"
            return SimpleDateFormat(pattern, Locale.US).format(date)
        }

        private fun parseIsoTimestamp(raw: String): Date? {
            val cleaned = raw.trim()
            val formats = arrayOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
            )
            val normalized = Regex("(\\.\\d{3})\\d+").replace(cleaned, "$1")
            for (fmt in formats) {
                try {
                    val sdf = SimpleDateFormat(fmt, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                        isLenient = false
                    }
                    return sdf.parse(normalized)
                } catch (_: Throwable) {
                    // Try next ISO format.
                }
            }
            return null
        }

        private fun parseToastPayload(data: Map<*, *>?): ToastStackPayload? {
            if (data == null) return null
            val rawMessages = data["messages"] as? List<*> ?: return null
            val items = buildList {
                for (entry in rawMessages) {
                    val map = entry as? Map<*, *> ?: continue
                    val id = (map["id"] as? String).orEmpty()
                    val author = ((map["author_name"] ?: map["authorName"]) as? String)
                        ?.takeIf { it.isNotBlank() }
                        ?: "Discord"
                    val avatarUrl = ((map["author_avatar_url"] ?: map["authorAvatarUrl"]) as? String)
                        ?.takeIf { it.isNotBlank() }
                    val content = (map["content"] as? String).orEmpty()
                    add(
                        ToastMessageItem(
                            id = id,
                            authorName = author,
                            authorAvatarUrl = avatarUrl,
                            content = content,
                        ),
                    )
                }
            }
            val maxVisible = (data["maxVisibleCount"] as? Number)?.toInt() ?: 2
            val channelName = data["channelName"] as? String
            val compact = data["compact"] as? Boolean ?: syncedCompactToastLayout
            val rawFontScale = (data["fontScale"] as? Number)?.toDouble()
            val fontScale = if (rawFontScale != null && rawFontScale.isFinite()) {
                OrbOverlayBounds.clampToastFontScale(rawFontScale).also {
                    syncedToastFontScale = it
                }
            } else {
                syncedToastFontScale
            }
            return ToastStackPayload(
                messages = items,
                maxVisibleCount = maxVisible.coerceIn(1, 5),
                channelName = channelName,
                compact = compact,
                fontScale = fontScale,
            )
        }

        private fun parsePanelPayload(data: Map<*, *>?): PanelStatePayload? {
            if (data == null) return null
            val state = (data["state"] as? String)?.takeIf { it.isNotBlank() } ?: "idle"
            val rawMessages = data["messages"] as? List<*> ?: emptyList<Any?>()
            val items = buildList {
                for (entry in rawMessages) {
                    val map = entry as? Map<*, *> ?: continue
                    val id = (map["id"] as? String).orEmpty()
                    val author = ((map["author_name"] ?: map["authorName"]) as? String)
                        ?.takeIf { it.isNotBlank() }
                        ?: "Discord"
                    val avatarUrl = ((map["author_avatar_url"] ?: map["authorAvatarUrl"]) as? String)
                        ?.takeIf { it.isNotBlank() }
                    val timestamp = map["timestamp"] as? String
                    val content = (map["content"] as? String).orEmpty()
                    add(
                        PanelMessageItem(
                            id = id,
                            authorName = author,
                            authorAvatarUrl = avatarUrl,
                            timestampIso = timestamp,
                            content = content,
                        ),
                    )
                }
            }
            return PanelStatePayload(
                state = state,
                messages = items,
                channelName = data["channelName"] as? String,
                guildName = data["guildName"] as? String,
                compact = data["compact"] as? Boolean ?: false,
                isPinned = data["isPinned"] as? Boolean ?: syncedPanelPinned,
                toastNotificationsEnabled =
                    data["toastNotificationsEnabled"] as? Boolean ?: syncedToastNotificationsEnabled,
                errorMessage = data["errorMessage"] as? String,
                retryAfterSeconds = (data["retryAfterSeconds"] as? Number)?.toInt(),
            )
        }

        private fun runOnMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }

        private fun startServiceCompat(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
