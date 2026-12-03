package io.github.sangbinsong.discord_orb

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure geometry helpers for clamping floating orb and panel bounds within the
 * active display area across configuration and orientation changes.
 */
internal object OrbOverlayBounds {
    const val MIN_PANEL_WIDTH_DP = 260.0
    const val MAX_PANEL_WIDTH_DP = 720.0
    const val MIN_PANEL_HEIGHT_DP = 240.0
    const val MAX_PANEL_HEIGHT_DP = 800.0

    const val MIN_ORB_SIZE_DP = 44.0
    const val MAX_ORB_SIZE_DP = 80.0
    const val DEFAULT_ORB_SIZE_DP = 56.0
    const val ORB_WINDOW_HALO_PADDING_DP = 24.0

    const val MIN_TOAST_FONT_SCALE = 0.85
    const val MAX_TOAST_FONT_SCALE = 1.30
    const val DEFAULT_TOAST_FONT_SCALE = 1.0

    fun clampOrbSizeDp(sizeDp: Double): Double {
        if (!sizeDp.isFinite()) return DEFAULT_ORB_SIZE_DP
        return sizeDp.coerceIn(MIN_ORB_SIZE_DP, MAX_ORB_SIZE_DP)
    }

    fun orbWindowSizeDp(orbSizeDp: Double): Double {
        return clampOrbSizeDp(orbSizeDp) + ORB_WINDOW_HALO_PADDING_DP
    }

    fun badgeMarginDp(orbSizeDp: Double): Int {
        val clamped = clampOrbSizeDp(orbSizeDp)
        return (clamped * 0.08).roundToInt().coerceIn(4, 8)
    }

    fun clampToastFontScale(scale: Double): Double {
        if (!scale.isFinite()) return DEFAULT_TOAST_FONT_SCALE
        return scale.coerceIn(MIN_TOAST_FONT_SCALE, MAX_TOAST_FONT_SCALE)
    }

    data class DisplaySize(val widthPx: Int, val heightPx: Int)
    data class OverlayRect(val x: Int, val y: Int, val widthPx: Int, val heightPx: Int)
    data class ToastPlacement(
        val x: Int,
        val y: Int,
        val widthPx: Int,
        val heightPx: Int,
        val direction: String,
    )

    fun clampPanelSizeDp(
        widthDp: Double,
        heightDp: Double,
        maxDisplayWidthDp: Double,
        maxDisplayHeightDp: Double,
    ): Pair<Double, Double> {
        val safeMaxW = maxDisplayWidthDp.coerceAtLeast(1.0).coerceAtMost(MAX_PANEL_WIDTH_DP)
        val safeMaxH = maxDisplayHeightDp.coerceAtLeast(1.0).coerceAtMost(MAX_PANEL_HEIGHT_DP)
        val minW = MIN_PANEL_WIDTH_DP.coerceAtMost(safeMaxW)
        val minH = MIN_PANEL_HEIGHT_DP.coerceAtMost(safeMaxH)
        val w = (if (widthDp.isFinite()) widthDp else MIN_PANEL_WIDTH_DP).coerceIn(minW, safeMaxW)
        val h = (if (heightDp.isFinite()) heightDp else MIN_PANEL_HEIGHT_DP).coerceIn(minH, safeMaxH)
        return w to h
    }

    fun computePanelPlacement(
        orbX: Int,
        orbY: Int,
        orbSizePx: Int,
        panelWidthPx: Int,
        panelHeightPx: Int,
        marginPx: Int,
        gapPx: Int,
        display: DisplaySize,
    ): ToastPlacement {
        val maxWidth = (display.widthPx - marginPx * 2).coerceAtLeast(1)
        val maxHeight = (display.heightPx - marginPx * 2).coerceAtLeast(1)
        val width = panelWidthPx.coerceIn(1, maxWidth)
        val height = panelHeightPx.coerceIn(1, maxHeight)

        val orbCenterX = orbX + orbSizePx / 2
        val rawX = if (orbCenterX >= display.widthPx / 2) {
            orbX + orbSizePx - width
        } else {
            orbX
        }
        val minX = marginPx.coerceAtMost((display.widthPx - width).coerceAtLeast(0))
        val maxX = (display.widthPx - width - marginPx).coerceAtLeast(minX)
        val x = rawX.coerceIn(minX, maxX)

        val topLimit = marginPx.coerceAtMost((display.heightPx - height).coerceAtLeast(0))
        val bottomLimit = (display.heightPx - marginPx).coerceAtLeast(topLimit + height)
        val belowTop = orbY + orbSizePx + gapPx
        val spaceBelow = (bottomLimit - belowTop).coerceAtLeast(0)
        val aboveBottom = orbY - gapPx
        val spaceAbove = (aboveBottom - topLimit).coerceAtLeast(0)

        val placeBelow = spaceBelow >= height || spaceBelow >= spaceAbove
        val direction = if (placeBelow) "below" else "above"
        val rawY = if (placeBelow) belowTop else (aboveBottom - height)
        val maxY = (display.heightPx - height - marginPx).coerceAtLeast(topLimit)
        val y = rawY.coerceIn(topLimit, maxY)
        return ToastPlacement(x, y, width, height, direction)
    }

    fun computeQuickMenuPlacement(
        orbX: Int,
        orbY: Int,
        orbSizePx: Int,
        menuWidthPx: Int,
        menuHeightPx: Int,
        marginPx: Int,
        gapPx: Int,
        display: DisplaySize,
    ): Pair<Int, Int> {
        val placement = computePanelPlacement(
            orbX = orbX,
            orbY = orbY,
            orbSizePx = orbSizePx,
            panelWidthPx = menuWidthPx,
            panelHeightPx = menuHeightPx,
            marginPx = marginPx,
            gapPx = gapPx,
            display = display,
        )
        return placement.x to placement.y
    }

    fun dpToPx(dp: Double, density: Float): Int {
        if (!dp.isFinite() || dp <= 0.0) return 1
        return (dp * density).roundToInt().coerceAtLeast(1)
    }

    fun currentDisplaySize(context: Context, windowManager: WindowManager): DisplaySize {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            val width = bounds.width().coerceAtLeast(1)
            val height = bounds.height().coerceAtLeast(1)
            return DisplaySize(width, height)
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay?.getRealMetrics(metrics)
        val width = if (metrics.widthPixels > 0) {
            metrics.widthPixels
        } else {
            context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        }
        val height = if (metrics.heightPixels > 0) {
            metrics.heightPixels
        } else {
            context.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        }
        return DisplaySize(width, height)
    }

    fun clampDimensions(
        requestedWidthPx: Int,
        requestedHeightPx: Int,
        display: DisplaySize,
    ): Pair<Int, Int> {
        val maxWidth = display.widthPx.coerceAtLeast(1)
        val maxHeight = display.heightPx.coerceAtLeast(1)
        val width = requestedWidthPx.coerceIn(1, maxWidth)
        val height = requestedHeightPx.coerceIn(1, maxHeight)
        return width to height
    }

    fun clampCoordinates(
        x: Int,
        y: Int,
        overlayWidthPx: Int,
        overlayHeightPx: Int,
        display: DisplaySize,
    ): Pair<Int, Int> {
        val maxX = (display.widthPx - overlayWidthPx).coerceAtLeast(0)
        val maxY = (display.heightPx - overlayHeightPx).coerceAtLeast(0)
        return x.coerceIn(0, maxX) to y.coerceIn(0, maxY)
    }

    fun clampRect(
        x: Int,
        y: Int,
        requestedWidthPx: Int,
        requestedHeightPx: Int,
        display: DisplaySize,
    ): OverlayRect {
        val (clampedW, clampedH) = clampDimensions(requestedWidthPx, requestedHeightPx, display)
        val (clampedX, clampedY) = clampCoordinates(x, y, clampedW, clampedH, display)
        return OverlayRect(clampedX, clampedY, clampedW, clampedH)
    }

    fun defaultCollapsedPosition(
        orbSizePx: Int,
        marginPx: Int,
        display: DisplaySize,
    ): Pair<Int, Int> {
        val rawX = display.widthPx - orbSizePx - marginPx
        val rawY = (display.heightPx * 0.25).roundToInt()
        return clampCoordinates(rawX, rawY, orbSizePx, orbSizePx, display)
    }

    fun computeToastPlacement(
        orbX: Int,
        orbY: Int,
        orbSizePx: Int,
        toastWidthPx: Int,
        toastHeightPx: Int,
        marginPx: Int,
        gapPx: Int,
        display: DisplaySize,
    ): ToastPlacement {
        val maxWidth = (display.widthPx - marginPx * 2).coerceAtLeast(1)
        val width = toastWidthPx.coerceIn(1, maxWidth)
        val orbCenterX = orbX + orbSizePx / 2
        val rawX = if (orbCenterX >= display.widthPx / 2) {
            orbX + orbSizePx - width
        } else {
            orbX
        }
        val minX = marginPx.coerceAtMost((display.widthPx - width).coerceAtLeast(0))
        val maxX = (display.widthPx - width - marginPx).coerceAtLeast(minX)
        val x = rawX.coerceIn(minX, maxX)

        val topLimit = marginPx
        val bottomLimit = (display.heightPx - marginPx).coerceAtLeast(topLimit + 1)
        val belowTop = orbY + orbSizePx + gapPx
        val spaceBelow = (bottomLimit - belowTop).coerceAtLeast(0)
        val aboveBottom = orbY - gapPx
        val spaceAbove = (aboveBottom - topLimit).coerceAtLeast(0)

        val placeBelow = spaceBelow >= toastHeightPx || spaceBelow >= spaceAbove
        val direction = if (placeBelow) "below" else "above"
        val availableHeight = (if (placeBelow) spaceBelow else spaceAbove).coerceAtLeast(1)
        val height = toastHeightPx.coerceIn(1, availableHeight.coerceAtMost(display.heightPx))
        val rawY = if (placeBelow) belowTop else (aboveBottom - height)
        val y = rawY.coerceIn(topLimit, (bottomLimit - height).coerceAtLeast(topLimit))
        return ToastPlacement(x, y, width, height, direction)
    }

    fun isTap(deltaX: Float, deltaY: Float, touchSlop: Int): Boolean {
        return abs(deltaX) < touchSlop && abs(deltaY) < touchSlop
    }
}
