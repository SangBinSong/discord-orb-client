package io.github.sangbinsong.discord_orb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Pure deterministic avatar helpers (initials, palette color, HTTPS validation)
 * shared with Flutter `OrbAvatar` and macOS `_ToastAvatarView`.
 */
internal object OrbAvatarFormat {
    private val PALETTE = intArrayOf(
        0xFF5865F2.toInt(), // Blurple
        0xFF3BA55D.toInt(), // Green
        0xFFED4245.toInt(), // Red
        0xFFFAA61A.toInt(), // Amber
        0xFFEB459E.toInt(), // Fuchsia
        0xFF00A8FC.toInt(), // Cyan
        0xFF9B59B6.toInt(), // Purple
        0xFF1ABC9C.toInt(), // Teal
    )

    fun initialsFor(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "?"
        val words = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size >= 2) {
            val a = firstCodePoint(words[0])
            val b = firstCodePoint(words[1])
            return (a + b).uppercase()
        }
        val sb = StringBuilder()
        var i = 0
        var count = 0
        val single = words.first()
        while (i < single.length && count < 2) {
            val cp = single.codePointAt(i)
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
            count++
        }
        return sb.toString().uppercase()
    }

    fun colorFor(name: String): Int {
        val normalized = name.trim().lowercase()
        if (normalized.isEmpty()) return PALETTE[0]
        var hash = 0
        for (ch in normalized) {
            hash = ((hash * 31) + ch.code) and 0x7fffffff
        }
        return PALETTE[hash % PALETTE.size]
    }

    fun normalizeHttpsUrl(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        return try {
            val uri = URI(trimmed)
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (uri.host.isNullOrBlank()) return null
            uri.toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun firstCodePoint(value: String): String {
        val cp = value.codePointAt(0)
        return String(Character.toChars(cp))
    }
}

/**
 * Circular avatar View showing deterministic color + initials immediately, and
 * upgrading to a circular-clipped RAM bitmap once loaded.
 */
internal class OrbAvatarView(
    context: Context,
    authorName: String,
    private val sizePx: Int,
) : View(context) {
    private val initials: String = OrbAvatarFormat.initialsFor(authorName)
    private val bgColor: Int = OrbAvatarFormat.colorFor(authorName)
    private var bitmap: Bitmap? = null
    private var bitmapPaint: Paint? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = bgColor
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        textSize = (sizePx * 0.44f).coerceIn(sizePx * 0.34f, sizePx * 0.52f)
    }

    init {
        contentDescription = "Avatar $authorName ($initials)"
        isClickable = false
        isFocusable = false
    }

    fun setBitmap(loaded: Bitmap?) {
        bitmap = loaded
        bitmapPaint = if (loaded != null && !loaded.isRecycled) {
            val shader = BitmapShader(loaded, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val scale = max(
                sizePx.toFloat() / loaded.width.coerceAtLeast(1),
                sizePx.toFloat() / loaded.height.coerceAtLeast(1),
            )
            val dx = (sizePx - loaded.width * scale) * 0.5f
            val dy = (sizePx - loaded.height * scale) * 0.5f
            val matrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(dx, dy)
            }
            shader.setLocalMatrix(matrix)
            Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
        } else {
            null
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(sizePx, sizePx)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = min(width, height) * 0.5f
        if (r <= 0f) return

        val imgPaint = bitmapPaint
        val bmp = bitmap
        if (imgPaint != null && bmp != null && !bmp.isRecycled) {
            canvas.drawCircle(cx, cy, r, imgPaint)
            return
        }

        canvas.drawCircle(cx, cy, r, bgPaint)
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(initials, cx, baseline, textPaint)
    }
}

/**
 * RAM-only ephemeral HTTPS avatar loader shared by expanded chat panel and toasts.
 * Zero disk cache, bounded LRU memory cap, and instant fail-closed `clear()`.
 */
internal class OrbAvatarCache {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "discord-orb-avatar").apply { isDaemon = true }
    }
    private val generation = AtomicLong(0L)
    private val cacheLock = Any()

    // Bounded insertion/access-ordered RAM cache (max 32 bitmaps).
    private val memoryCache = object : LinkedHashMap<String, Bitmap>(MAX_CACHED_AVATARS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean {
            return size > MAX_CACHED_AVATARS
        }
    }
    private val inFlight = HashMap<String, Future<*>>()
    private val pendingViews = HashMap<String, MutableList<WeakReference<OrbAvatarView>>>()

    fun bind(rawUrl: String?, view: OrbAvatarView) {
        val url = OrbAvatarFormat.normalizeHttpsUrl(rawUrl) ?: return
        val cached = synchronized(cacheLock) { memoryCache[url] }
        if (cached != null && !cached.isRecycled) {
            view.setBitmap(cached)
            return
        }

        val expectedGen = generation.get()
        var shouldStart = false
        synchronized(cacheLock) {
            pendingViews.getOrPut(url) { ArrayList() }.add(WeakReference(view))
            if (!inFlight.containsKey(url)) {
                shouldStart = true
            }
        }
        if (!shouldStart) return

        val future = executor.submit {
            val decoded = fetchBitmapEphemeral(url)
            mainHandler.post {
                val targets: List<WeakReference<OrbAvatarView>>?
                synchronized(cacheLock) {
                    inFlight.remove(url)
                    if (generation.get() != expectedGen) {
                        decoded?.recycle()
                        pendingViews.remove(url)
                        return@post
                    }
                    targets = pendingViews.remove(url)
                    if (decoded != null) {
                        memoryCache[url] = decoded
                    }
                }
                if (decoded != null && targets != null) {
                    for (ref in targets) {
                        ref.get()?.setBitmap(decoded)
                    }
                }
            }
        }
        synchronized(cacheLock) {
            if (generation.get() != expectedGen) {
                future.cancel(true)
            } else {
                inFlight[url] = future
            }
        }
    }

    /** Immediately cancels all in-flight avatar requests and purges RAM bitmaps. */
    fun clear() {
        generation.incrementAndGet()
        synchronized(cacheLock) {
            for (future in inFlight.values) {
                future.cancel(true)
            }
            inFlight.clear()
            pendingViews.clear()
            memoryCache.clear()
        }
    }

    fun shutdown() {
        clear()
        executor.shutdownNow()
    }

    private fun fetchBitmapEphemeral(urlString: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            conn = (url.openConnection() as? HttpURLConnection) ?: return null
            conn.useCaches = false
            conn.defaultUseCaches = false
            conn.instanceFollowRedirects = false
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Cache-Control", "no-store, no-cache")
            conn.setRequestProperty("Pragma", "no-cache")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null

            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            conn.inputStream.use { input ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) return null
                    val read = input.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_AVATAR_BYTES) return null
                    buffer.write(chunk, 0, read)
                }
            }
            val bytes = buffer.toByteArray()
            decodeScaledBitmap(bytes)
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun decodeScaledBitmap(bytes: ByteArray): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        var sampleSize = 1
        while (boundsOpts.outWidth / sampleSize > MAX_AVATAR_DIM_PX * 2 ||
            boundsOpts.outHeight / sampleSize > MAX_AVATAR_DIM_PX * 2
        ) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    companion object {
        private const val MAX_CACHED_AVATARS = 32
        private const val MAX_AVATAR_BYTES = 512 * 1024
        private const val MAX_AVATAR_DIM_PX = 128
        private const val TIMEOUT_MS = 6000
    }
}
