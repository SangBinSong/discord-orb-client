package io.github.sangbinsong.discord_orb

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.provider.Settings
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure Aurora Nebula Glass 3D sphere View mirroring Flutter's `AuroraOrbPainter`.
 * Renders no center text/icon, animates smoothly while visible and collapsed,
 * and stops its animator automatically when detached, hidden, expanded, or locked.
 */
internal class AuroraOrbView(
    context: Context,
    private var sphereDiameterPx: Float,
) : View(context) {
    private var phase: Float = 0.15f
    private var hasUnread: Boolean = false
    private var unreadProgress: Float = 0f
    private var animationAllowed: Boolean = true
    private var phaseAnimator: ValueAnimator? = null
    private var unreadAnimator: ValueAnimator? = null

    private val sphereRect = RectF()
    private val spherePath = Path()
    private val ovalRect = RectF()
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val screenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    init {
        contentDescription = "Discord Orb"
        isClickable = false
        isFocusable = false
    }

    fun setSphereDiameterPx(diameterPx: Float) {
        if (!diameterPx.isFinite() || diameterPx <= 0f) return
        if (sphereDiameterPx == diameterPx) return
        sphereDiameterPx = diameterPx
        invalidate()
    }

    fun setUnreadState(unread: Boolean) {
        if (hasUnread == unread) return
        hasUnread = unread
        val target = if (unread) 1f else 0f
        unreadAnimator?.cancel()
        if (!shouldRunAnimator()) {
            unreadProgress = target
            invalidate()
            return
        }
        unreadAnimator = ValueAnimator.ofFloat(unreadProgress, target).apply {
            duration = 220L
            addUpdateListener { anim ->
                unreadProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun setAnimationAllowed(allowed: Boolean) {
        if (animationAllowed == allowed) return
        animationAllowed = allowed
        syncAnimationState()
    }

    fun stopAnimations() {
        phaseAnimator?.cancel()
        phaseAnimator = null
        unreadAnimator?.cancel()
        unreadAnimator = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimationState()
    }

    override fun onDetachedFromWindow() {
        stopAnimations()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimationState()
    }

    private fun shouldRunAnimator(): Boolean {
        if (!animationAllowed || !isAttachedToWindow || visibility != VISIBLE) return false
        val scale = try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        } catch (_: Throwable) {
            1f
        }
        return scale > 0f
    }

    private fun syncAnimationState() {
        if (shouldRunAnimator()) {
            if (phaseAnimator == null) {
                val startPhase = phase
                phaseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = AURORA_CYCLE_MS
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener { anim ->
                        val frac = anim.animatedValue as Float
                        phase = (startPhase + frac) % 1f
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            stopAnimations()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val avail = min(width, height).toFloat()
        if (avail <= 0f) return

        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = min(sphereDiameterPx * 0.5f, avail * 0.5f)
        if (r <= 1f) return

        val tau = phase * (2.0 * PI)
        val breath = (0.5 + 0.5 * sin(tau)).toFloat()
        val unreadPulse = (0.5 + 0.5 * sin(2.0 * tau)).toFloat()
        val unread = unreadProgress.coerceIn(0f, 1f)

        // 1. Soft bottom drop shadow.
        val shadowCy = cy + min(3f * density(), r * 0.11f)
        val shadowRadius = r + min(6.5f * density(), r * 0.23f)
        basePaint.shader = RadialGradient(
            cx,
            shadowCy,
            shadowRadius,
            intArrayOf(
                withAlpha(Color.BLACK, 0.42f),
                withAlpha(Color.BLACK, 0.22f),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0.52f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, shadowCy, shadowRadius, basePaint)

        // 2. Floating outer luminous aura.
        val auraRadius = r + min(9.5f * density(), r * 0.34f)
        val auraPrimary = lerpColor(
            lerpColor(BLURPLE, ORCHID_DEEP, 0.35f + 0.25f * breath),
            ELECTRIC_CYAN,
            unread * 0.85f,
        )
        val auraAlpha = lerpFloat(0.24f + 0.08f * breath, 0.34f + 0.14f * unreadPulse, unread)
        basePaint.shader = RadialGradient(
            cx,
            cy,
            auraRadius,
            intArrayOf(
                withAlpha(auraPrimary, auraAlpha),
                withAlpha(auraPrimary, auraAlpha * 0.42f),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0.62f, 0.82f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, auraRadius, basePaint)

        // 3. Clipped circular 3D glass sphere interior.
        sphereRect.set(cx - r, cy - r, cx + r, cy + r)
        spherePath.reset()
        spherePath.addOval(sphereRect, Path.Direction.CW)

        val clipSave = canvas.save()
        canvas.clipPath(spherePath)

        // Isolate screen-blended nebula clouds in a dedicated layer.
        val layerSave = canvas.saveLayer(sphereRect, null)

        // 3a. Deep indigo 3D core gradient.
        basePaint.shader = RadialGradient(
            cx - r * 0.26f,
            cy - r * 0.28f,
            r * 1.32f,
            intArrayOf(CORE_INNER, CORE_MID, CORE_EDGE),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(sphereRect, basePaint)

        // 3b. Four drifting aurora nebula blobs (BlendMode.SCREEN).
        drawAuroraBlob(
            canvas,
            cx + (cos(tau) * r * 0.34).toFloat(),
            cy + (sin(tau) * r * 0.26).toFloat() - r * 0.08f,
            r * (0.78f + 0.07f * sin(2.0 * tau).toFloat()),
            withAlpha(BLURPLE, 0.84f),
            withAlpha(BLURPLE, 0.36f),
        )
        drawAuroraBlob(
            canvas,
            cx + (cos(-tau + 1.85) * r * 0.38).toFloat(),
            cy + (sin(2.0 * tau + 0.65) * r * 0.28).toFloat(),
            r * (0.72f + 0.07f * cos(tau + 0.5).toFloat()),
            withAlpha(ORCHID_LIGHT, 0.74f),
            withAlpha(ORCHID_DEEP, 0.34f),
        )
        drawAuroraBlob(
            canvas,
            cx + (sin(tau + 0.95) * r * 0.42).toFloat(),
            cy + (cos(-tau + 1.35) * r * 0.34).toFloat(),
            r * (0.64f + 0.08f * sin(2.0 * tau + 1.4).toFloat() + 0.08f * unread),
            withAlpha(ELECTRIC_CYAN, 0.68f + 0.22f * unread),
            withAlpha(ELECTRIC_CYAN, 0.28f + 0.14f * unread),
        )
        drawAuroraBlob(
            canvas,
            cx + (cos(2.0 * tau + 3.6) * r * 0.32).toFloat(),
            cy + (sin(-tau + 2.4) * r * 0.36).toFloat(),
            r * (0.58f + 0.06f * cos(2.0 * tau).toFloat()),
            withAlpha(SOFT_ROSE, 0.58f),
            withAlpha(SOFT_ROSE, 0.22f),
        )

        // 3c. Center dreamy ethereal core glow.
        val dreamyColor = lerpColor(0xFFE0E7FF.toInt(), 0xFFBAE6FD.toInt(), unread * 0.65f)
        drawAuroraBlob(
            canvas,
            cx + (sin(tau + 0.4) * r * 0.09).toFloat(),
            cy + (cos(tau + 0.4) * r * 0.09).toFloat(),
            r * 0.54f,
            withAlpha(dreamyColor, 0.28f),
            withAlpha(ORCHID_LIGHT, 0.10f),
        )

        canvas.restoreToCount(layerSave)

        // 3d. 3D spherical rim darkening vignette.
        basePaint.shader = RadialGradient(
            cx - r * 0.08f,
            cy - r * 0.10f,
            r * 1.06f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                withAlpha(VIGNETTE_DARK, 0.42f),
                withAlpha(VIGNETTE_DARK, 0.80f),
            ),
            floatArrayOf(0f, 0.56f, 0.85f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(sphereRect, basePaint)

        // 3e. Bottom internal caustic bounce.
        val causticColor = lerpColor(CAUSTIC_BLUE, ELECTRIC_CYAN, unread * 0.6f)
        canvas.save()
        canvas.translate(cx + r * 0.08f, cy + r * 0.66f)
        canvas.rotate(-10.3f)
        ovalRect.set(-r * 0.59f, -r * 0.27f, r * 0.59f, r * 0.27f)
        screenPaint.shader = RadialGradient(
            0f,
            0f,
            r * 0.60f,
            intArrayOf(
                withAlpha(causticColor, 0.40f + 0.18f * unread),
                withAlpha(causticColor, 0.14f + 0.08f * unread),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawOval(ovalRect, screenPaint)
        canvas.restore()

        // 3f. Top-left glass specular crescent highlight.
        canvas.save()
        canvas.translate(cx - r * 0.28f, cy - r * 0.34f)
        canvas.rotate(-32.1f)
        ovalRect.set(-r * 0.43f, -r * 0.21f, r * 0.43f, r * 0.21f)
        basePaint.shader = LinearGradient(
            0f,
            -r * 0.22f,
            0f,
            r * 0.22f,
            intArrayOf(
                withAlpha(Color.WHITE, 0.64f),
                withAlpha(Color.WHITE, 0.20f),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawOval(ovalRect, basePaint)
        canvas.restore()

        // 3g. Small crisp secondary glints.
        val g1x = cx - r * 0.46f
        val g1y = cy - r * 0.14f
        basePaint.shader = RadialGradient(
            g1x,
            g1y,
            r * 0.16f,
            intArrayOf(withAlpha(Color.WHITE, 0.52f), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(g1x, g1y, r * 0.16f, basePaint)

        val g2x = cx + r * 0.40f
        val g2y = cy + r * 0.36f
        basePaint.shader = RadialGradient(
            g2x,
            g2y,
            r * 0.13f,
            intArrayOf(withAlpha(0xFFE0F2FE.toInt(), 0.26f), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(g2x, g2y, r * 0.13f, basePaint)

        canvas.restoreToCount(clipSave)

        // 4. Diagonal Fresnel rim stroke.
        val fresnelAccent = lerpColor(FRESNEL_VIOLET, ELECTRIC_CYAN, unread)
        val strokeW = lerpFloat(1.5f, 1.9f, unread) * density()
        strokePaint.strokeWidth = strokeW
        strokePaint.shader = LinearGradient(
            cx - r,
            cy - r,
            cx + r,
            cy + r,
            intArrayOf(
                withAlpha(Color.WHITE, 0.78f),
                withAlpha(FRESNEL_MID, 0.48f),
                withAlpha(fresnelAccent, 0.62f + 0.30f * unread),
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, r - strokeW * 0.5f, strokePaint)

        // 5. Subtle pulsing cyan halo ring when unread messages are pending.
        if (unread > 0.01f) {
            val ringRadius = r + (1.5f + 1.4f * unreadPulse) * density()
            strokePaint.shader = null
            strokePaint.strokeWidth = 1.2f * density()
            strokePaint.color = withAlpha(ELECTRIC_CYAN, unread * (0.28f + 0.26f * unreadPulse))
            canvas.drawCircle(cx, cy, ringRadius, strokePaint)
        }
    }

    private fun drawAuroraBlob(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        innerColor: Int,
        midColor: Int,
    ) {
        if (radius <= 0.5f) return
        screenPaint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(innerColor, midColor, Color.TRANSPARENT),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, radius, screenPaint)
    }

    private fun density(): Float = resources.displayMetrics.density

    companion object {
        private const val AURORA_CYCLE_MS = 9000L

        private const val CORE_INNER = 0xFF312E81.toInt()
        private const val CORE_MID = 0xFF191942.toInt()
        private const val CORE_EDGE = 0xFF090B1D.toInt()

        private const val BLURPLE = 0xFF5865F2.toInt()
        private const val ORCHID_LIGHT = 0xFFC084FC.toInt()
        private const val ORCHID_DEEP = 0xFFA855F7.toInt()
        private const val ELECTRIC_CYAN = 0xFF38BDF8.toInt()
        private const val SOFT_ROSE = 0xFFF472B6.toInt()
        private const val VIGNETTE_DARK = 0xFF070818.toInt()
        private const val CAUSTIC_BLUE = 0xFF93C5FD.toInt()
        private const val FRESNEL_MID = 0xFFC7D2FE.toInt()
        private const val FRESNEL_VIOLET = 0xFFA78BFA.toInt()

        private fun lerpFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

        private fun withAlpha(color: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
            return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
        }

        private fun lerpColor(a: Int, b: Int, t: Float): Int {
            val clamped = t.coerceIn(0f, 1f)
            val r = (Color.red(a) + (Color.red(b) - Color.red(a)) * clamped).roundToInt()
            val g = (Color.green(a) + (Color.green(b) - Color.green(a)) * clamped).roundToInt()
            val bl = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * clamped).roundToInt()
            val al = (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * clamped).roundToInt()
            return Color.argb(al, r, g, bl)
        }
    }
}
