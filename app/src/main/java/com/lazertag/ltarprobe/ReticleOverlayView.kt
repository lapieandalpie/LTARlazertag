package com.lazertag.ltarprobe

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Real-data-driven HUD overlay: reticle, health/ammo/shield readouts, team
 * badge, and short-lived fire/hit animations. All state comes from GunState,
 * which MainActivity feeds from the real Smart Device link (see GunState.kt
 * for exactly which TAGGER-STATUS/PRIORITY-UPDATE fields drive what).
 *
 * Animations only run for their ~200-450ms duration each, not continuously -
 * kept intentionally cheap for the Smart Mini 7's weak triple-core hardware
 * (see the "Camera + audio concurrency" test this was built after).
 */
class ReticleOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    // ---- palette (mirrors the web mockup's tokens) ----
    private val cyan = Color.parseColor("#4FE3DB")
    private val amber = Color.parseColor("#FFB74A")
    private val danger = Color.parseColor("#FF4757")
    private val teamColors = intArrayOf(
        Color.parseColor("#FF4757"), // team 1 - red
        Color.parseColor("#3E8DFF"), // team 2 - blue
        Color.parseColor("#38D97C")  // team 3 - green
    )
    private val ink = Color.parseColor("#E9FFFB")
    private val inkFaint = Color.parseColor("#9FC9C6")

    // ---- state (set via update* below, driven by GunState) ----
    private var hp = 10
    private var maxHp = 10
    private var ammo = 10
    private var maxAmmo = 10 // fixed, same as maxHp - TAGGER-STATUS never reports a max
    private var shieldActive = false
    private var shieldPool = 0
    private var team = GunState.TEAM_UNKNOWN

    // ---- paints ----
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4DFFFFFF"); style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = inkFaint; textSize = 22f; isFakeBoldText = true
    }
    private val pipPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Built once (not per-frame - onDraw runs continuously during the fire/hit
    // animations) and reused via canvas.translate/scale per icon in the HEALTH
    // and AMMO rows below.
    private val heartPath = buildHeartPath() // authored in a 24x24 box
    private val bulletPath = buildBulletPath() // authored in a 10x22 box

    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 7f; strokeCap = Paint.Cap.ROUND; color = cyan
    }
    private val burstPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shieldOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // ---- movable crosshair ----
    // Press and hold the crosshair: it comes loose (MOVABLE, drawn amber) and follows the finger. It stays movable after the
    // finger is lifted; a tap on it fixes it where it is (FIXED) and reports the spot so the screen can remember it.
    private var reticleFx = 0.5f
    private var reticleFy = 0.5f
    private var reticleMovable = false
    private var grabbed = false
    private var longPressFired = false
    private var touchOnReticle = false
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPress = Runnable {
        if (touchOnReticle && !moved && !reticleMovable) {
            reticleMovable = true
            grabbed = true
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }
    }

    /** Called when a tap fixes the crosshair: its centre as a fraction of the view (0..1). */
    var onReticleFixed: ((Float, Float) -> Unit)? = null

    fun setReticleFraction(fx: Float, fy: Float) {
        reticleFx = fx.coerceIn(0f, 1f)
        reticleFy = fy.coerceIn(0f, 1f)
        invalidate()
    }

    private val reticleX get() = width * reticleFx
    private val reticleY get() = height * reticleFy
    private val reticleSize get() = minOf(width, height) * 0.32f

    // ---- fire-bolt animation ----
    private var boltProgress = 0f
    private var boltAnimator: ValueAnimator? = null

    // ---- explosion burst (fires after bolt lands) ----
    private data class Particle(val angle: Double, val speed: Float)
    private var burstParticles: List<Particle> = emptyList()
    private var burstProgress = 1f // 1 = finished/hidden
    private var burstAnimator: ValueAnimator? = null

    // ---- hit flash ----
    private var hitFlashAlpha = 0
    private var hitFlashAnimator: ValueAnimator? = null

    fun updateStats(newHp: Int, newAmmo: Int, newShieldActive: Boolean, newShieldPool: Int, hit: Boolean) {
        hp = newHp.coerceIn(0, maxHp)
        ammo = newAmmo
        shieldActive = newShieldActive
        shieldPool = newShieldPool
        if (hit) playHitFlash()
        invalidate()
    }

    fun setTeamSyncing() {
        team = GunState.TEAM_SYNCING
        invalidate()
    }

    fun setTeamNone() {
        team = GunState.TEAM_NONE
        invalidate()
    }

    fun setTeam(value: Int) {
        team = value
        invalidate()
    }

    fun playFire() {
        boltAnimator?.cancel()
        boltAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            addUpdateListener {
                boltProgress = it.animatedValue as Float
                invalidate()
            }
            doOnEndCompat { spawnBurst() }
            start()
        }
    }

    private fun spawnBurst() {
        val n = 16
        burstParticles = (0 until n).map {
            Particle(
                angle = (2 * Math.PI * it / n) + Random.nextDouble(-0.2, 0.2),
                speed = 90f + Random.nextFloat() * 70f
            )
        }
        burstAnimator?.cancel()
        burstAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            addUpdateListener {
                burstProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun playHitFlash() {
        hitFlashAnimator?.cancel()
        hitFlashAnimator = ValueAnimator.ofInt(160, 0).apply {
            duration = 480
            addUpdateListener {
                hitFlashAlpha = it.animatedValue as Int
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // shots and bursts belong to the crosshair, wherever the player has put it
        val cx = reticleX
        val cy = reticleY

        drawReticle(canvas, cx, cy)
        drawBolt(canvas, cx, cy)
        drawBurst(canvas, cx, cy)
        drawHud(canvas)
        drawHitFlash(canvas)
    }

    private fun drawReticle(canvas: Canvas, cx: Float, cy: Float) {
        val size = reticleSize
        val corner = size * 0.18f
        // amber while it is loose and can be dragged
        cornerPaint.color = if (hp <= 0) danger else if (reticleMovable) amber else cyan
        dotPaint.color = cornerPaint.color

        canvas.drawCircle(cx, cy, size * 0.55f, ringPaint)
        canvas.drawCircle(cx, cy, 5f, dotPaint)

        val left = cx - size / 2f; val top = cy - size / 2f
        val right = cx + size / 2f; val bottom = cy + size / 2f
        canvas.drawLine(left, top, left + corner, top, cornerPaint)
        canvas.drawLine(left, top, left, top + corner, cornerPaint)
        canvas.drawLine(right, top, right - corner, top, cornerPaint)
        canvas.drawLine(right, top, right, top + corner, cornerPaint)
        canvas.drawLine(left, bottom, left + corner, bottom, cornerPaint)
        canvas.drawLine(left, bottom, left, bottom - corner, cornerPaint)
        canvas.drawLine(right, bottom, right - corner, bottom, cornerPaint)
        canvas.drawLine(right, bottom, right, bottom - corner, cornerPaint)
    }

    private fun drawBolt(canvas: Canvas, cx: Float, cy: Float) {
        if (boltProgress <= 0f || boltProgress >= 1f) return
        val starts = arrayOf(
            floatArrayOf(-40f, -40f),
            floatArrayOf(width + 40f, -40f),
            floatArrayOf(-40f, height + 40f),
            floatArrayOf(width + 40f, height + 40f)
        )
        val ease = 1f - (1f - boltProgress) * (1f - boltProgress)
        for (s in starts) {
            val x = s[0] + (cx - s[0]) * ease
            val y = s[1] + (cy - s[1]) * ease
            val dx = cx - s[0]; val dy = cy - s[1]
            val dist = kotlin.math.max(1f, kotlin.math.hypot(dx, dy))
            val tailLen = 60f
            val tx = x - dx / dist * tailLen
            val ty = y - dy / dist * tailLen
            boltPaint.alpha = 255
            canvas.drawLine(tx, ty, x, y, boltPaint)
        }
    }

    private fun drawBurst(canvas: Canvas, cx: Float, cy: Float) {
        if (burstProgress >= 1f) return
        val fade = 1f - burstProgress
        burstPaint.color = cyan
        burstPaint.alpha = (fade * 255).toInt()
        for (p in burstParticles) {
            val dist = p.speed * burstProgress
            val x = cx + (cos(p.angle) * dist).toFloat()
            val y = cy + (sin(p.angle) * dist).toFloat()
            canvas.drawCircle(x, y, 3.5f * fade + 1f, burstPaint)
        }
        ringPaint.alpha = (fade * 180).toInt()
        canvas.drawCircle(cx, cy, 10f + burstProgress * 50f, ringPaint)
        ringPaint.alpha = 255
    }

    private fun drawHud(canvas: Canvas) {
        // Layout per user direction 2026-09-04/07: ammo bottom-left, health
        // bottom-right, team bottom-center, Close button top-center (in the
        // XML), shield as a full-screen tint overlay with its countdown in
        // the now-empty top-left corner. HEALTH/AMMO were originally boxed
        // panels near the top of a fixed-height grey rect - per 2026-09-07
        // feedback ("bigger, wider, at the bottom instead of top of a grey
        // box") they're now bare icon rows sitting flush on the bottom edge,
        // same treatment as the team readout below.
        val pad = 24f

        if (shieldActive) drawShieldOverlay(canvas)

        val heartSize = 26f; val heartGap = 6f
        val healthRowW = maxHp * heartSize + (maxHp - 1) * heartGap
        val healthX = width - pad - healthRowW
        val heartsY = height - pad - heartSize
        labelPaint.color = inkFaint
        labelPaint.textSize = 15f
        canvas.drawText("HEALTH", healthX, heartsY - 10f, labelPaint)
        drawHeartRow(canvas, healthX, heartsY, heartSize, heartGap)

        val bulletW = 15f; val bulletH = 30f; val bulletGap = 6f
        val bulletsY = height - pad - bulletH
        labelPaint.color = inkFaint
        labelPaint.textSize = 15f
        canvas.drawText("AMMO", pad, bulletsY - 10f, labelPaint)
        drawBulletRow(canvas, pad, bulletsY, bulletW, bulletH, bulletGap)
        labelPaint.textSize = 22f

        // The team is no longer drawn here: it is the "Choose Team" button at the top right (activity_camera_test.xml).
    }

    private fun drawHeartRow(canvas: Canvas, px: Float, py: Float, size: Float, gap: Float) {
        val scale = size / 24f // heartPath is authored in a 24x24 box
        for (i in 0 until maxHp) {
            pipPaint.color = when {
                i >= hp -> Color.parseColor("#22FFFFFF")
                hp <= 2 -> danger
                hp <= 4 -> amber
                else -> cyan
            }
            canvas.save()
            canvas.translate(px + i * (size + gap), py)
            canvas.scale(scale, scale)
            canvas.drawPath(heartPath, pipPaint)
            canvas.restore()
        }
    }

    private fun drawBulletRow(canvas: Canvas, px: Float, py: Float, w: Float, h: Float, gap: Float) {
        val scaleX = w / 10f; val scaleY = h / 22f // bulletPath authored in a 10x22 box
        val filledColor = if (ammo <= 0) danger else cyan
        for (i in 0 until maxAmmo) {
            pipPaint.color = if (i < ammo) filledColor else Color.parseColor("#22FFFFFF")
            canvas.save()
            canvas.translate(px + i * (w + gap), py)
            canvas.scale(scaleX, scaleY)
            canvas.drawPath(bulletPath, pipPaint)
            canvas.restore()
        }
    }

    // Material Design "favorite" glyph, transcribed to Path commands rather than
    // pulled in as a drawable resource - keeps the whole HUD self-contained in
    // this one view like everything else it draws.
    private fun buildHeartPath(): Path = Path().apply {
        moveTo(12f, 21.35f)
        lineTo(10.55f, 20.03f)
        cubicTo(5.4f, 15.36f, 2f, 12.28f, 2f, 8.5f)
        cubicTo(2f, 5.42f, 4.42f, 3f, 7.5f, 3f)
        cubicTo(9.24f, 3f, 10.91f, 3.81f, 12f, 5.09f)
        cubicTo(13.09f, 3.81f, 14.76f, 3f, 16.5f, 3f)
        cubicTo(19.58f, 3f, 22f, 5.42f, 22f, 8.5f)
        cubicTo(22f, 12.28f, 18.6f, 15.36f, 13.45f, 20.04f)
        lineTo(12f, 21.35f)
        close()
    }

    // Simple cartridge silhouette: pointed tip, rounded-bottom casing.
    private fun buildBulletPath(): Path = Path().apply {
        val w = 10f; val h = 22f; val shoulderY = 8f; val corner = 3f
        moveTo(w / 2f, 0f)
        lineTo(w, shoulderY)
        lineTo(w, h - corner)
        quadTo(w, h, w - corner, h)
        lineTo(corner, h)
        quadTo(0f, h, 0f, h - corner)
        lineTo(0f, shoulderY)
        close()
    }

    private fun drawShieldOverlay(canvas: Canvas) {
        // A structural cage/lattice rather than a soft glow - reads as a
        // physical barrier protecting the view, not just an ambient tint
        // (revised 2026-09-04 per user: "more like a big metal faraday cage").
        val w = width.toFloat(); val h = height.toFloat()
        val diag = kotlin.math.hypot(w, h)
        val cellSize = 56f

        // Structural border frame - thicker bars anchoring the mesh to the edges.
        shieldOverlayPaint.shader = null
        shieldOverlayPaint.style = Paint.Style.STROKE
        shieldOverlayPaint.strokeWidth = 4f
        shieldOverlayPaint.color = Color.argb(150, 79, 227, 219)
        val inset = 6f
        canvas.drawRect(inset, inset, w - inset, h - inset, shieldOverlayPaint)

        // Diagonal crosshatch lattice - the "cage" itself.
        shieldOverlayPaint.strokeWidth = 1.5f
        shieldOverlayPaint.color = Color.argb(55, 79, 227, 219)
        var x = -diag
        while (x < w + diag) {
            canvas.drawLine(x, 0f, x + diag, diag, shieldOverlayPaint)
            canvas.drawLine(x, diag, x + diag, 0f, shieldOverlayPaint)
            x += cellSize
        }

        // Faint fill so it still reads as a barrier, not a bare wireframe.
        shieldOverlayPaint.style = Paint.Style.FILL
        shieldOverlayPaint.shader = RadialGradient(
            w / 2f, h / 2f, diag / 2f,
            intArrayOf(Color.argb(0, 79, 227, 219), Color.argb(22, 79, 227, 219)),
            floatArrayOf(0.4f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, shieldOverlayPaint)
        shieldOverlayPaint.shader = null

        // Countdown, off to one side - top-left, freed up now that health
        // moved to bottom-right.
        labelPaint.color = cyan
        labelPaint.textSize = 30f
        canvas.drawText("$shieldPool", 24f, 24f + 34f, labelPaint)
        labelPaint.textSize = 22f
    }


    private fun drawHitFlash(canvas: Canvas) {
        if (hitFlashAlpha <= 0) return
        val cx = width / 2f; val cy = height / 2f
        val radius = kotlin.math.hypot(width / 2f, height / 2f)
        flashPaint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(Color.argb(0, 255, 71, 87), Color.argb(hitFlashAlpha, 255, 71, 87)),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), flashPaint)
    }

    private var grabOffsetX = 0f
    private var grabOffsetY = 0f

    /**
     * Only touches on the crosshair are taken; everything else falls through to the buttons and the camera. Crosshair: hold -> it comes loose and follows the finger (also after lifting it); tap -> it is fixed again.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchOnReticle = hypot(x - reticleX, y - reticleY) <= reticleSize * 0.6f
                if (!touchOnReticle) return false
                downX = x
                downY = y
                moved = false
                longPressFired = false
                grabbed = false
                // the crosshair keeps its distance to the finger instead of jumping under it
                grabOffsetX = reticleX - x
                grabOffsetY = reticleY - y
                if (touchOnReticle && !reticleMovable) {
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && hypot(x - downX, y - downY) > touchSlop) {
                    moved = true
                    removeCallbacks(longPress)
                }
                if (touchOnReticle && reticleMovable && (grabbed || moved)) {
                    grabbed = true
                    reticleFx = ((x + grabOffsetX) / width).coerceIn(MARGIN, 1f - MARGIN)
                    reticleFy = ((y + grabOffsetY) / height).coerceIn(MARGIN, 1f - MARGIN)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (touchOnReticle && reticleMovable && !moved && !longPressFired) {
                    // a plain tap on a loose crosshair fixes it
                    reticleMovable = false
                    onReticleFixed?.invoke(reticleFx, reticleFy)
                    invalidate()
                }
                touchOnReticle = false
                grabbed = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                touchOnReticle = false
                grabbed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private companion object {
        /** The crosshair's centre stays this far (as a fraction of the screen) from every edge. */
        const val MARGIN = 0.05f
    }
}

/**
 * Runs `action` only on a natural finish, never on cancel() - cancel() also fires
 * onAnimationEnd, and without this guard a rapid-fire burst (confirmed live
 * 2026-09-04: many trigger pulls within ~2s) would cancel the in-flight bolt
 * animator on every new shot, spawning a burst mid-flight and recursively
 * creating another animator from inside that same cancel() call on every single
 * re-fire - real churn on this device's weak hardware, the likely cause of the
 * "lasers stop animating after a bit" report.
 */
private fun ValueAnimator.doOnEndCompat(action: () -> Unit) {
    addListener(object : android.animation.AnimatorListenerAdapter() {
        private var cancelled = false
        override fun onAnimationCancel(animation: android.animation.Animator) {
            cancelled = true
        }
        override fun onAnimationEnd(animation: android.animation.Animator) {
            if (!cancelled) action()
        }
    })
}
