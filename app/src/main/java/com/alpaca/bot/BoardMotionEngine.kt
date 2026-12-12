package com.alpaca.bot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Dedicated 60fps Physics, Deal Cascade, Unlock Reveal & Particle FX Engine.
 * Zero heap allocations inside draw/step calls; manages flying Bezier tiles with comet trails,
 * Hand Tray & Warehouse spring bounces, newly-unlocked tile pop glows, triplet implosion bursts,
 * and Hot Time shockwave sweeps.
 */
class BoardMotionEngine(private val density: Float) {

    private fun dp(v: Float): Float = v * density

    class FlyingTile {
        var active = false
        var startX = 0f
        var startY = 0f
        var endX = 0f
        var endY = 0f
        var tileType = 1
        var targetSlot = 0
        var startMs = 0L
        var durationMs = 230L
        var isWarehouseArc = false
    }

    class TrayMatchFlash {
        var active = false
        var startSlot = 0
        var tileType = 1
        var startMs = 0L
        var durationMs = 290L
    }

    class Spark {
        var active = false
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 0f
        var radius = 3f
        var color = Color.CYAN
        var alpha = 255f
        var life = 0f
        var maxLife = 400f
    }

    class Shockwave {
        var active = false
        var x = 0f
        var y = 0f
        var color = Color.CYAN
        var startMs = 0L
        var durationMs = 400L
        var maxR = 80f
    }

    class UnlockPulse {
        var active = false
        var blockIdx = -1
        var startMs = 0L
        var durationMs = 300L
    }

    val flyers = Array(12) { FlyingTile() }
    val matchFlashes = Array(3) { TrayMatchFlash() }
    val sparks = Array(72) { Spark() }
    val waves = Array(8) { Shockwave() }
    val unlockPulses = Array(18) { UnlockPulse() }

    val traySlotBounceMs = LongArray(7)
    val whSlotBounceMs = LongArray(3)
    val typeChipPulseMs = LongArray(17)

    var dealStartMs: Long = 0L
    private val dealDurationMs: Long = 340L
    private var lastTickMs: Long = 0L
    private val rng = Random(77)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rectAux = RectF()

    fun resetForNewBoard(triggerDealCascade: Boolean) {
        for (f in flyers) f.active = false
        for (mf in matchFlashes) mf.active = false
        for (s in sparks) s.active = false
        for (w in waves) w.active = false
        for (u in unlockPulses) u.active = false
        traySlotBounceMs.fill(0L)
        whSlotBounceMs.fill(0L)
        typeChipPulseMs.fill(0L)
        dealStartMs = if (triggerDealCascade) System.currentTimeMillis() else 0L
        lastTickMs = System.currentTimeMillis()
    }

    /** Returns smooth 0..1 entrance progress for a tile during board deal cascade. */
    fun dealProgressForLayer(layer: Int, maxLayer: Int, now: Long): Float {
        if (dealStartMs <= 0L) return 1f
        val elapsed = now - dealStartMs
        if (elapsed >= dealDurationMs + 140L) {
            dealStartMs = 0L
            return 1f
        }
        val layerDelay = if (maxLayer > 0) (layer.toFloat() / maxLayer.toFloat()) * 130f else 0f
        val u = ((elapsed - layerDelay) / dealDurationMs.toFloat()).coerceIn(0f, 1f)
        // Smooth cubic ease-out
        val inv = 1f - u
        return 1f - inv * inv * inv
    }

    fun triggerUnlockPulse(blockIdx: Int, cx: Float, cy: Float, tileH: Float) {
        val slot = unlockPulses.firstOrNull { !it.active } ?: unlockPulses[0]
        slot.active = true
        slot.blockIdx = blockIdx
        slot.startMs = System.currentTimeMillis()
        slot.durationMs = 300L
        spawnShockwave(cx, cy, Color.parseColor("#00F5A0"), maxR = tileH * 0.72f)
    }

    fun unlockGlowFraction(blockIdx: Int, now: Long): Float {
        for (u in unlockPulses) {
            if (u.active && u.blockIdx == blockIdx) {
                val p = ((now - u.startMs).toFloat() / u.durationMs.toFloat()).coerceIn(0f, 1f)
                return 1f - p
            }
        }
        return 0f
    }

    fun spawnTileFlight(
        startX: Float, startY: Float,
        endX: Float, endY: Float,
        tileType: Int, targetSlot: Int,
        isWarehouseArc: Boolean,
        tileH: Float
    ) {
        val f = flyers.firstOrNull { !it.active } ?: flyers[0]
        f.active = true
        f.startX = startX
        f.startY = startY
        f.endX = endX
        f.endY = endY
        f.tileType = tileType
        f.targetSlot = targetSlot
        f.startMs = System.currentTimeMillis()
        f.durationMs = if (isWarehouseArc) 235L else 220L
        f.isWarehouseArc = isWarehouseArc
        val col = if (isWarehouseArc) Color.parseColor("#00F5A0") else BoardTileRenderer.accentRim(tileType)
        spawnBurstAt(startX, startY, col, count = 8, speed = dp(2.5f))
        spawnShockwave(startX, startY, col, maxR = tileH * 0.78f)
    }

    fun spawnTripletBurst(startSlot: Int, midX: Float, midY: Float, tileType: Int) {
        val now = System.currentTimeMillis()
        val mf = matchFlashes.firstOrNull { !it.active } ?: matchFlashes[0]
        mf.active = true
        mf.startSlot = startSlot.coerceIn(0, 4)
        mf.tileType = tileType
        mf.startMs = now
        mf.durationMs = 290L

        val col = if (tileType == 1) Color.parseColor("#00E5FF") else Color.parseColor("#FFD166")
        spawnBurstAt(midX, midY, col, count = 22, speed = dp(4.5f))
        spawnShockwave(midX, midY, col, maxR = dp(66f))
        spawnShockwave(midX, midY, Color.parseColor("#00F5A0"), maxR = dp(42f))
    }

    fun spawnHotTimeSweep(cx: Float, cy: Float, maxR: Float) {
        val col = Color.parseColor("#00F5A0")
        spawnBurstAt(cx, cy, col, count = 34, speed = dp(6.0f))
        spawnShockwave(cx, cy, col, maxR = maxR)
        spawnShockwave(cx, cy, Color.parseColor("#00D4FF"), maxR = maxR * 0.68f)
    }

    fun spawnBurstAt(cx: Float, cy: Float, color: Int, count: Int, speed: Float) {
        var spawned = 0
        for (s in sparks) {
            if (spawned >= count) break
            if (!s.active) {
                val ang = rng.nextDouble() * Math.PI * 2.0
                val spd = speed * (0.45f + rng.nextFloat() * 0.85f)
                s.active = true
                s.x = cx
                s.y = cy
                s.vx = (cos(ang) * spd).toFloat()
                s.vy = (sin(ang) * spd).toFloat()
                s.radius = dp(1.8f + rng.nextFloat() * 2.3f)
                s.color = color
                s.alpha = 255f
                s.life = 0f
                s.maxLife = 290f + rng.nextFloat() * 230f
                spawned++
            }
        }
    }

    fun spawnShockwave(cx: Float, cy: Float, color: Int, maxR: Float) {
        val sw = waves.firstOrNull { !it.active } ?: waves[0]
        sw.active = true
        sw.x = cx
        sw.y = cy
        sw.color = color
        sw.startMs = System.currentTimeMillis()
        sw.durationMs = 380L
        sw.maxR = maxR
    }

    fun hasActiveMotion(now: Long): Boolean {
        if (dealStartMs > 0L && now - dealStartMs < dealDurationMs + 160L) return true
        for (f in flyers) if (f.active) return true
        for (mf in matchFlashes) if (mf.active) return true
        for (s in sparks) if (s.active) return true
        for (w in waves) if (w.active) return true
        for (u in unlockPulses) if (u.active) return true
        for (ms in traySlotBounceMs) if (ms > 0L && now - ms < 220L) return true
        for (ms in whSlotBounceMs) if (ms > 0L && now - ms < 220L) return true
        for (ms in typeChipPulseMs) if (ms > 0L && now - ms < 260L) return true
        return false
    }

    fun step(now: Long) {
        if (lastTickMs == 0L) lastTickMs = now
        val dt = (now - lastTickMs).coerceIn(1L, 40L).toFloat()
        lastTickMs = now
        val scale = dt / 16.6f

        for (f in flyers) if (f.active && now - f.startMs >= f.durationMs) f.active = false
        for (mf in matchFlashes) if (mf.active && now - mf.startMs >= mf.durationMs) mf.active = false
        for (w in waves) if (w.active && now - w.startMs >= w.durationMs) w.active = false
        for (u in unlockPulses) if (u.active && now - u.startMs >= u.durationMs) u.active = false
        for (s in sparks) {
            if (!s.active) continue
            s.life += dt
            if (s.life >= s.maxLife) { s.active = false; continue }
            s.x += s.vx * scale
            s.y += s.vy * scale
            s.vx *= 0.94f
            s.vy = s.vy * 0.94f + dp(0.08f) * scale
            s.alpha = ((1f - s.life / s.maxLife) * 255f).coerceIn(0f, 255f)
        }
    }

    fun drawTrayMatchFlashes(
        canvas: Canvas,
        renderer: BoardTileRenderer,
        trayStartX: Float,
        traySlotW: Float,
        gap: Float,
        slotTop: Float,
        slotH: Float,
        now: Long
    ) {
        for (mf in matchFlashes) {
            if (!mf.active) continue
            val u = ((now - mf.startMs).toFloat() / mf.durationMs.toFloat()).coerceIn(0f, 1f)
            val alpha = ((1f - u) * 235f).toInt().coerceIn(0, 255)
            val s0 = mf.startSlot.coerceIn(0, 4)
            val leftX = trayStartX + s0 * (traySlotW + gap)
            val rightX = trayStartX + (s0 + 2) * (traySlotW + gap) + traySlotW
            val midX = (leftX + rightX) * 0.5f
            val curHalfW = (rightX - leftX) * 0.5f * (1f - u * 0.38f)
            rectAux.set(midX - curHalfW, slotTop - dp(2f), midX + curHalfW, slotTop + slotH + dp(2f))
            val col = if (mf.tileType == 1) Color.parseColor("#00E5FF") else Color.parseColor("#FFD166")
            fillPaint.color = col
            fillPaint.alpha = (alpha * 0.40f).toInt()
            canvas.drawRoundRect(rectAux, dp(10f), dp(10f), fillPaint)
            strokePaint.color = col
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(2.2f)
            canvas.drawRoundRect(rectAux, dp(10f), dp(10f), strokePaint)
            renderer.drawSymbol(canvas, BoardTileRenderer.typeSlot(mf.tileType), midX, slotTop + slotH * 0.5f, slotH * (1.12f - u * 0.28f), alpha)
        }
    }

    fun drawFlyersAndParticles(
        canvas: Canvas,
        renderer: BoardTileRenderer,
        tileW: Float,
        tileH: Float,
        depthWall: Float,
        corner: Float,
        classicIvory: Boolean,
        now: Long
    ) {
        for (f in flyers) {
            if (!f.active) continue
            val u = ((now - f.startMs).toFloat() / f.durationMs.toFloat()).coerceIn(0f, 1f)
            val ease = 1f - (1f - u) * (1f - u)
            val fx = f.startX + (f.endX - f.startX) * ease
            val liftMag = if (f.isWarehouseArc) dp(22f) else dp(32f)
            val fy = f.startY + (f.endY - f.startY) * ease - sin(u * Math.PI).toFloat() * liftMag
            val sc = 1.0f + sin(u * Math.PI).toFloat() * 0.24f

            val trailCol = if (f.isWarehouseArc) Color.parseColor("#00F5A0") else BoardTileRenderer.accentRim(f.tileType)
            for (step in 1..3) {
                val tu = (u - step * 0.075f).coerceAtLeast(0f)
                val te = 1f - (1f - tu) * (1f - tu)
                val txp = f.startX + (f.endX - f.startX) * te
                val typ = f.startY + (f.endY - f.startY) * te - sin(tu * Math.PI).toFloat() * liftMag
                fillPaint.color = trailCol
                fillPaint.alpha = (115 - step * 30).coerceAtLeast(18)
                canvas.drawCircle(txp, typ, dp(5.4f - step * 1.15f), fillPaint)
            }

            renderer.drawTileCard(
                canvas = canvas,
                cx = fx,
                cy = fy,
                halfW = tileW * 0.5f * sc,
                halfH = tileH * 0.5f * sc,
                tSlot = BoardTileRenderer.typeSlot(f.tileType),
                uncovered = true,
                classicIvory = classicIvory,
                xRayOn = false,
                drawShadow = true,
                isInspected = false,
                stackDepth = 0,
                isTypeSpotlight = false,
                dimBySpotlight = false,
                depthWall = depthWall,
                corner = corner,
                showIdBadge = false,
                pulseFrac = 0f
            )
        }

        for (sw in waves) {
            if (!sw.active) continue
            val u = ((now - sw.startMs).toFloat() / sw.durationMs.toFloat()).coerceIn(0f, 1f)
            strokePaint.color = sw.color
            strokePaint.alpha = ((1f - u) * 225f).toInt().coerceIn(0, 255)
            strokePaint.strokeWidth = dp(2.5f) * (1f - u * 0.5f)
            canvas.drawCircle(sw.x, sw.y, sw.maxR * u, strokePaint)
        }
        for (s in sparks) {
            if (!s.active) continue
            fillPaint.color = s.color
            fillPaint.alpha = s.alpha.toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.radius, fillPaint)
        }
    }
}
