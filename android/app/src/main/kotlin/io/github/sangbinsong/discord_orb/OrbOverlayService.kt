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
import android.graphics.Color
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
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Foreground service owning the system-wide Discord Orb `TYPE_APPLICATION_OVERLAY`
 * window, collapsed/expanded hit-area updates, screen-off cleanup, and display
 * rotation/bounds clamping.
 */
class OrbOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var overlayContainer: FrameLayout? = null
    private var collapsedOrbView: View? = null
    private var unreadBadgeView: TextView? = null
    private var expandedPanelView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var toastContainer: LinearLayout? = null
    private var toastLayoutParams: WindowManager.LayoutParams? = null

    private data class ToastMessageItem(
        val id: String,
        val authorName: String,
        val content: String,
    )

    private data class ToastStackPayload(
        val messages: List<ToastMessageItem>,
        val maxVisibleCount: Int,
        val channelName: String?,
        val compact: Boolean,
    )

    private var isExpanded: Boolean = false
    private var isStopping: Boolean = false
    private var stopNotified: Boolean = false
    private var unreadCount: Int = 0
    private var currentToastPayload: ToastStackPayload? = null
    private var currentToastDirection: String = "below"
    private var hasInitializedPosition: Boolean = false
    private var collapsedX: Int = 0
    private var collapsedY: Int = 0
    private var requestedPanelWidthDp: Double = DEFAULT_PANEL_WIDTH_DP
    private var requestedPanelHeightDp: Double = DEFAULT_PANEL_HEIGHT_DP
    private var foregroundStarted: Boolean = false

    private var screenOffReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        isStopping = false
        stopNotified = false
        isRunning = true
        activeInstance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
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
        val orbSizePx = orbSizePx()

        if (hasInitializedPosition) {
            val (clampedOrbX, clampedOrbY) = OrbOverlayBounds.clampCoordinates(
                collapsedX,
                collapsedY,
                orbSizePx,
                orbSizePx,
                display,
            )
            collapsedX = clampedOrbX
            collapsedY = clampedOrbY
        }

        val view = overlayContainer ?: return
        val params = layoutParams ?: return
        if (!view.isAttachedToWindow) return

        if (isExpanded) {
            val density = resources.displayMetrics.density
            val requestedW = OrbOverlayBounds.dpToPx(requestedPanelWidthDp, density)
            val requestedH = OrbOverlayBounds.dpToPx(requestedPanelHeightDp, density)
            val rect = OrbOverlayBounds.clampRect(
                params.x,
                params.y,
                requestedW,
                requestedH,
                display,
            )
            params.width = rect.widthPx
            params.height = rect.heightPx
            params.x = rect.x
            params.y = rect.y
        } else {
            val rect = OrbOverlayBounds.clampRect(
                collapsedX,
                collapsedY,
                orbSizePx,
                orbSizePx,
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
        if (activeInstance === this) {
            activeInstance = null
        }
        isRunning = false
        unregisterScreenOffWatcher()
        currentToastPayload = null
        unreadCount = 0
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

    private fun ensureOverlayCreated() {
        if (overlayContainer != null && layoutParams != null) return
        val wm = windowManager ?: return
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val orbSizePx = orbSizePx()

        if (!hasInitializedPosition) {
            val marginPx = OrbOverlayBounds.dpToPx(DEFAULT_EDGE_MARGIN_DP, resources.displayMetrics.density)
            val (startX, startY) = OrbOverlayBounds.defaultCollapsedPosition(
                orbSizePx,
                marginPx,
                display,
            )
            collapsedX = startX
            collapsedY = startY
            hasInitializedPosition = true
        }

        val container = FrameLayout(this)
        val orbView = buildCollapsedOrbView()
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
        container.addView(
            badge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(20),
                Gravity.TOP or Gravity.END,
            ),
        )

        attachContainerTouchHandlers(container, orbView)

        val params = createBaseLayoutParams(orbSizePx, orbSizePx, collapsedX, collapsedY)
        wm.addView(container, params)

        overlayContainer = container
        collapsedOrbView = orbView
        unreadBadgeView = badge
        expandedPanelView = panelView
        layoutParams = params
    }

    private fun renderUnreadBadge(count: Int) {
        if (isStopping || !isRunning || overlayContainer == null) return
        if (!hasOverlayPermission(this)) {
            notifyLockOrSleepOnce()
            cleanupAndStop()
            return
        }
        unreadCount = count.coerceAtLeast(0)
        val badge = unreadBadgeView ?: return
        val label = if (unreadCount > 99) "99+" else unreadCount.toString()
        badge.text = label
        badge.contentDescription = "Unread messages: $label"
        badge.visibility = if (unreadCount > 0 && !isExpanded && !isScreenLocked()) {
            View.VISIBLE
        } else {
            View.GONE
        }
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
            orbSizePx = orbSizePx(),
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
        if (isExpanded || isScreenLocked() || payload.messages.isEmpty()) {
            currentToastPayload = null
            removeToastWindow()
            return
        }
        val wm = windowManager ?: return
        currentToastPayload = payload

        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val toastWidthPx = minOf(dp(TOAST_MAX_WIDTH_DP), (display.widthPx - dp(TOAST_MARGIN_DP * 2)).coerceAtLeast(1))
        val root = toastContainer ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            toastContainer = this
        }

        populateToastViews(root, payload, currentToastDirection)
        var measuredHeight = measureToastHeight(root, toastWidthPx)
        var placement = OrbOverlayBounds.computeToastPlacement(
            orbX = collapsedX,
            orbY = collapsedY,
            orbSizePx = orbSizePx(),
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
                orbSizePx = orbSizePx(),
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
            wm.addView(root, params)
        } else {
            wm.updateViewLayout(root, params)
        }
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
            root.addView(buildOverflowBadgeRow(overflow, isAbove = true))
        }

        for (i in orderedVisible.indices) {
            val item = orderedVisible[i]
            val cardView: View = buildToastCard(
                item = item,
                channelName = payload.channelName,
                compact = payload.compact,
            )
            val wrapped: View = if (overflow > 0 && i == deckTargetIndex) {
                wrapWithOverflowDeck(
                    frontCard = cardView,
                    overflowCount = overflow,
                    isAbove = isAbove,
                    compact = payload.compact,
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
            root.addView(buildOverflowBadgeRow(overflow, isAbove = false))
        }
    }

    private fun buildToastCard(
        item: ToastMessageItem,
        channelName: String?,
        compact: Boolean,
    ): View {
        val radius = dp(if (compact) 11 else 14).toFloat()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                dp(if (compact) 10 else 12),
                dp(if (compact) 6 else 9),
                dp(if (compact) 6 else 8),
                dp(if (compact) 6 else 9),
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

        val normalizedContent = item.content.replace(Regex("\\s+"), " ").trim()
        if (compact) {
            val lineView = TextView(this).apply {
                text = "${item.authorName}: $normalizedContent"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 12.5f
                setTextColor(Color.parseColor("#F2F3F5"))
            }
            card.addView(
                lineView,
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
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#A5B0FF"))
            }
            val bodyView = TextView(this).apply {
                text = item.content.trim()
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                textSize = 13f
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
            textSize = if (compact) 14f else 15f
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
    ): View {
        val layerCount = minOf(overflowCount, MAX_OVERFLOW_LAYERS)
        val totalPeekPx = dp(layerCount * OVERFLOW_STEP_DP)
        val radius = dp(if (compact) 11 else 14).toFloat()
        val backHeightPx = dp(if (compact) 28 else 42)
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

    private fun buildOverflowBadgeRow(overflowCount: Int, isAbove: Boolean): View {
        val row = FrameLayout(this)
        val pill = TextView(this).apply {
            text = "+$overflowCount more"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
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
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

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

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun createBaseLayoutParams(
        widthPx: Int,
        heightPx: Int,
        x: Int,
        y: Int,
    ): WindowManager.LayoutParams {
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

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

    @SuppressLint("ClickableViewAccessibility")
    private fun attachContainerTouchHandlers(container: FrameLayout, orbView: View) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startWindowX = 0
        var startWindowY = 0

        container.setOnTouchListener { _, event ->
            if (isExpanded && event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                OrbOverlayBridge.notifyPanelDismissRequested()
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
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = (event.rawX - downRawX).toInt()
                    val deltaY = (event.rawY - downRawY).toInt()
                    val display = OrbOverlayBounds.currentDisplaySize(this, wm)
                    val (clampedX, clampedY) = OrbOverlayBounds.clampCoordinates(
                        startWindowX + deltaX,
                        startWindowY + deltaY,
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
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val isClick = OrbOverlayBounds.isTap(
                        event.rawX - downRawX,
                        event.rawY - downRawY,
                        touchSlop,
                    )
                    if (isClick) {
                        expandPanelInternal(requestedPanelWidthDp, requestedPanelHeightDp)
                        OrbOverlayBridge.notifyToastTapped()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun buildCollapsedOrbView(): View {
        val density = resources.displayMetrics.density
        val orbBackground = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#5865F2"))
            setStroke((2f * density).toInt().coerceAtLeast(1), Color.parseColor("#E0E3FF"))
        }

        return TextView(this).apply {
            text = "O"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = orbBackground
            contentDescription = "Discord Orb"
        }
    }

    private fun buildExpandedPanelView(): View {
        val density = resources.displayMetrics.density
        val paddingPx = (12f * density).toInt()
        val panelBackground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f * density
            setColor(Color.parseColor("#1E1F22"))
            setStroke((1f * density).toInt().coerceAtLeast(1), Color.parseColor("#3F4147"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground
            setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "Discord Orb"
            textSize = 14f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        val closeButton = TextView(this).apply {
            text = "Close"
            textSize = 12f
            setTextColor(Color.parseColor("#B5BAC1"))
            setPadding(paddingPx / 2, paddingPx / 4, paddingPx / 2, paddingPx / 4)
            setOnClickListener {
                OrbOverlayBridge.notifyPanelDismissRequested()
            }
        }

        headerRow.addView(titleView)
        headerRow.addView(closeButton)
        root.addView(
            headerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val bodyView = TextView(this).apply {
            text = "Overlay panel active"
            textSize = 12f
            setTextColor(Color.parseColor("#949BA4"))
            setPadding(0, paddingPx, 0, 0)
        }
        root.addView(bodyView)

        return root
    }

    private fun showCollapsedOrbInternal() {
        ensureOverlayCreated()
        collapsePanelInternal()
    }

    private fun expandPanelInternal(widthDp: Double, heightDp: Double) {
        if (widthDp.isFinite() && widthDp > 0.0) {
            requestedPanelWidthDp = widthDp
        }
        if (heightDp.isFinite() && heightDp > 0.0) {
            requestedPanelHeightDp = heightDp
        }

        ensureOverlayCreated()
        val wm = windowManager ?: return
        val container = overlayContainer ?: return
        val params = layoutParams ?: return

        isExpanded = true
        currentToastPayload = null
        removeToastWindow()
        unreadBadgeView?.visibility = View.GONE
        collapsedOrbView?.visibility = View.GONE
        expandedPanelView?.visibility = View.VISIBLE

        val density = resources.displayMetrics.density
        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val requestedW = OrbOverlayBounds.dpToPx(requestedPanelWidthDp, density)
        val requestedH = OrbOverlayBounds.dpToPx(requestedPanelHeightDp, density)
        val rect = OrbOverlayBounds.clampRect(
            collapsedX,
            collapsedY,
            requestedW,
            requestedH,
            display,
        )

        params.width = rect.widthPx
        params.height = rect.heightPx
        params.x = rect.x
        params.y = rect.y

        if (container.isAttachedToWindow) {
            wm.updateViewLayout(container, params)
        }
    }

    private fun collapsePanelInternal() {
        val wm = windowManager ?: return
        val container = overlayContainer ?: return
        val params = layoutParams ?: return

        isExpanded = false
        expandedPanelView?.visibility = View.GONE
        collapsedOrbView?.visibility = View.VISIBLE
        unreadBadgeView?.visibility = if (unreadCount > 0 && !isScreenLocked()) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val display = OrbOverlayBounds.currentDisplaySize(this, wm)
        val orbSizePx = orbSizePx()
        val rect = OrbOverlayBounds.clampRect(
            collapsedX,
            collapsedY,
            orbSizePx,
            orbSizePx,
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

    private fun cleanupAndStop() {
        isStopping = true
        if (activeInstance === this) {
            activeInstance = null
        }
        isRunning = false
        currentToastPayload = null
        unreadCount = 0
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
        removeToastWindow()
        val container = overlayContainer ?: return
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

    private fun orbSizePx(): Int {
        return OrbOverlayBounds.dpToPx(DEFAULT_ORB_SIZE_DP, resources.displayMetrics.density)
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

        private const val CHANNEL_ID = "discord_orb_overlay"
        private const val NOTIFICATION_ID = 4101

        private const val DEFAULT_ORB_SIZE_DP = 56.0
        private const val DEFAULT_EDGE_MARGIN_DP = 16.0
        private const val DEFAULT_PANEL_WIDTH_DP = 320.0
        private const val DEFAULT_PANEL_HEIGHT_DP = 420.0
        private const val TOAST_MAX_WIDTH_DP = 296
        private const val TOAST_MARGIN_DP = 12
        private const val TOAST_GAP_DP = 8
        private const val TOAST_CARD_SPACING_DP = 6
        private const val MAX_OVERFLOW_LAYERS = 3
        private const val OVERFLOW_STEP_DP = 6
        private const val OVERFLOW_INSET_DP = 6

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeInstance: OrbOverlayService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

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

        fun expandPanel(context: Context, widthDp: Double, heightDp: Double) {
            val service = activeInstance
            if (service != null && isRunning && !service.isStopping) {
                runOnMain {
                    if (activeInstance === service && !service.isStopping && isRunning) {
                        service.expandPanelInternal(widthDp, heightDp)
                    }
                }
                return
            }
            val intent = Intent(context, OrbOverlayService::class.java).apply {
                action = ACTION_EXPAND_PANEL
                putExtra(EXTRA_WIDTH_DP, widthDp)
                putExtra(EXTRA_HEIGHT_DP, heightDp)
            }
            startServiceCompat(context, intent)
        }

        fun collapsePanel(context: Context) {
            if (!isRunning) return
            val service = activeInstance ?: return
            runOnMain {
                if (!service.isStopping && isRunning) {
                    service.collapsePanelInternal()
                }
            }
        }

        fun hideOrb(context: Context) {
            val service = activeInstance
            activeInstance = null
            isRunning = false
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

        fun hideToastStack() {
            val service = activeInstance ?: return
            runOnMain {
                service.currentToastPayload = null
                service.removeToastWindow()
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
                    val content = (map["content"] as? String).orEmpty()
                    add(ToastMessageItem(id = id, authorName = author, content = content))
                }
            }
            val maxVisible = (data["maxVisibleCount"] as? Number)?.toInt() ?: 2
            val channelName = data["channelName"] as? String
            val compact = data["compact"] as? Boolean ?: false
            return ToastStackPayload(
                messages = items,
                maxVisibleCount = maxVisible.coerceIn(1, 5),
                channelName = channelName,
                compact = compact,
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
