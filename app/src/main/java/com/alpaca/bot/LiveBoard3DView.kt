package com.alpaca.bot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

enum class BoardViewMode {
    GAME_1TO1,   // Exact Crazy Alpaca clean layout (ZERO smearing, huge crisp white tiles!)
    DEPTH_3D,    // Clamped subtle 3D perspective
    LAYER_PEEL   // Interactive Layer Slider — slide to peel away top layers!
}

class LiveBoard3DView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dm = resources.displayMetrics
    private fun dp(v: Float): Float = v * dm.density
    private fun sp(v: Float): Float = v * dm.scaledDensity

    private val renderer = BoardTileRenderer(dm.density, dm.scaledDensity)
    private val motion = BoardMotionEngine(dm.density)

    private var snap: LiveBoardSnapshot = LiveBoardSnapshot()
    private var sortedOrder: IntArray = IntArray(0)
    private var stackCountByIdx: IntArray = IntArray(360) { 1 }
    private var exactOccludedByIdx: BooleanArray = BooleanArray(360)
    private var prevUncovered: BooleanArray = BooleanArray(360)
    private var lastProcessedFxSeq: Long = 0L
    private var lastLoadedVersion: Long = -1L
    private var lastShowWarehouseRow: Boolean = false
    private var lastShowPeelBar: Boolean = false

    var isCompactStageMode: Boolean = false
        set(value) {
            field = value
            computeTransform()
            if (isShown && isWindowVis) invalidate()
        }

    var viewMode: BoardViewMode = BoardViewMode.GAME_1TO1
        set(value) {
            field = value
            if (value == BoardViewMode.LAYER_PEEL) {
                peelMaxLayer = snap.maxLayer.coerceAtLeast(0)
            }
            computeTransform()
            if (isShown && isWindowVis) invalidate()
        }

    var isXRayEnabled: Boolean = false
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var isClassicIvoryStyle: Boolean = true
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var showTypeIds: Boolean = false
        set(value) {
            field = value
            if (isShown && isWindowVis) invalidate()
        }

    var onTileInspected: ((String) -> Unit)? = null
    var onInsightUpdated: ((BoardLiveInsight) -> Unit)? = null
    var onTileStoryChanged: ((TileStoryReport?) -> Unit)? = null

    private var peelMaxLayer: Int = 0
    private var isDraggingPeelBar: Boolean = false
    private val rectPeelBar = RectF()
    private val rectPeelTrack = RectF()

    // Pinch-to-Zoom & Smooth Camera Glide Pan State
    private var zoomScale: Float = 1.0f
    private var panX: Float = 0f
    private var panY: Float = 0f
    private var cameraAnim: ValueAnimator? = null
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastPanX: Float = 0f
    private var lastPanY: Float = 0f
    private var isPanning: Boolean = false
    private var didMultiTouch: Boolean = false
    private var lastTapMs: Long = 0L
    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (isCompactStageMode) return false
            cameraAnim?.cancel()
            val next = (zoomScale * detector.scaleFactor).coerceIn(1.0f, 2.6f)
            zoomScale = next
            if (zoomScale <= 1.02f) {
                zoomScale = 1.0f; panX = 0f; panY = 0f
            } else {
                clampPan()
            }
            invalidate()
            return true
        }
    })

    private var highlightType: Int = 0
    private val typeChipRects = Array(17) { RectF() }
    private val typeChipActive = BooleanArray(17)
    private val prevRemByType = IntArray(17)

    // Local X-Ray Spotlight + Nearest Match Radar Graph
    private var inspectedIdx: Int = -1
    private var inspectHasHiddenBehind: Boolean = false
    private var inspectPulseStartMs: Long = 0L
    private val depthTagByIdx = IntArray(360)        // -1=Blocking on top, 1=1st under, 2=2nd under, 3=3rd under
    private val nearestMatchMask = BooleanArray(360) // true for the 2 nearest matching same-type tiles
    private val nearestMatchList = IntArray(4)
    private var nearestMatchCount = 0
    private val blockerList = IntArray(8)
    private var blockerCount = 0

    private var isWindowVis: Boolean = true
    private var frameAnim: ValueAnimator? = null

    private var normMinX = 0f
    private var normMinY = 0f
    private var scaleK = 1f
    private var boardOriginX = 0f
    private var boardOriginY = 0f
    private var tileDrawW = 28f
    private var tileDrawH = 31.5f
    private var effLiftNormX = 0f
    private var effLiftNormY = 0f
    private var depthWallPx = 3f
    private var typeBarTopY = 0f
    private var typeBarBottomY = 0f
    private var peelBarTopY = 0f
    private var peelBarH = 0f
    private var whShelfTopY = 0f
    private var whShelfH = 0f
    private var whSlotW = 30f
    private var whStartX = 0f
    private var trayTopY = 0f
    private var traySlotW = 32f
    private var trayStartX = 0f

    private val rectRim = RectF()
    private val rectTray = RectF()
    private val rectWhShelf = RectF()
    private val rectHtBar = RectF()
    private val rectMiniPill = RectF()
    private val rectBoardClip = RectF()

    private val matPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EEF4F0")
    }
    private val matBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.parseColor("#D5E3DB")
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val linkLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(3.5f)), 0f)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val calloutTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val calloutSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val emptyTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val emptySubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        textAlign = Paint.Align.CENTER
    }

    private fun shouldShowWarehouseRow(): Boolean = !isCompactStageMode && (snap.isTrioBoard || snap.warehouseTiles.isNotEmpty())
    private fun shouldShowPeelBar(): Boolean = !isCompactStageMode && viewMode == BoardViewMode.LAYER_PEEL && snap.blocks.isNotEmpty() && snap.maxLayer > 0

    fun resetZoom() {
        cameraAnim?.cancel()
        zoomScale = 1.0f; panX = 0f; panY = 0f
        invalidate()
    }

    /**
     * Interactive Click-to-Go Camera Glide:
     * Smoothly pans & gently focuses onto ANY tile (a hidden tile behind, a blocker on top,
     * or a nearest matching same-type tile!), activates its Local X-Ray peek, and fires a beacon ring!
     */
    fun inspectBlockByIndex(blockIdx: Int, autoPeelIfHidden: Boolean = false, glideCamera: Boolean = true) {
        val n = snap.blocks.size
        if (blockIdx !in 0 until n) return
        if (blockIdx in snap.removed.indices && snap.removed[blockIdx]) return
        highlightType = 0
        val targetBlock = snap.blocks[blockIdx]
        if (autoPeelIfHidden && !isCompactStageMode && viewMode == BoardViewMode.LAYER_PEEL && targetBlock.layer > peelMaxLayer) {
            peelMaxLayer = targetBlock.layer
        }
        applyInspection(blockIdx)

        if (glideCamera && !isCompactStageMode && rectBoardClip.width() > 0f) {
            val targetZoom = zoomScale.coerceAtLeast(1.38f).coerceAtMost(2.0f)
            val bx = blockCenterX(targetBlock)
            val by = blockCenterY(targetBlock)
            val desiredPanX = (rectBoardClip.centerX() - bx) * targetZoom
            val desiredPanY = (rectBoardClip.centerY() - by) * targetZoom
            val maxPx = rectBoardClip.width() * 0.45f * (targetZoom - 1f)
            val maxPy = rectBoardClip.height() * 0.45f * (targetZoom - 1f)
            val endPanX = desiredPanX.coerceIn(-maxPx, maxPx)
            val endPanY = desiredPanY.coerceIn(-maxPy, maxPy)

            val startZ = zoomScale
            val startPx = panX
            val startPy = panY
            cameraAnim?.cancel()
            cameraAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    zoomScale = startZ + (targetZoom - startZ) * f
                    panX = startPx + (endPanX - startPx) * f
                    panY = startPy + (endPanY - startPy) * f
                    invalidate()
                }
                start()
            }
            motion.spawnShockwave(
                rectBoardClip.centerX() + (bx - rectBoardClip.centerX()) * targetZoom + endPanX,
                rectBoardClip.centerY() + (by - rectBoardClip.centerY()) * targetZoom + endPanY,
                Color.parseColor("#0284C7"),
                maxR = tileDrawH * targetZoom * 1.1f
            )
        } else {
            motion.spawnShockwave(screenX(blockCenterX(targetBlock)), screenY(blockCenterY(targetBlock)), Color.parseColor("#059669"), maxR = tileDrawH * zoomScale * 1.1f)
        }
        syncAnimLoop()
        invalidate()
    }

    fun spotlightType(tileType: Int) {
        clearInspection(notify = true)
        highlightType = if (highlightType == tileType) 0 else BoardTileRenderer.typeSlot(tileType)
        if (highlightType in 1..16) {
            val left = snap.remByType[highlightType]
            val open = snap.openByType[highlightType]
            onTileInspected?.invoke("Showing all ${BoardTileRenderer.typeName(highlightType)}s: $left left ($open ready on top, ${left - open} hidden)")
        } else {
            onTileInspected?.invoke("White = Ready • Grey = Hidden • Tap any tile to X-Ray behind & find nearest match")
        }
        syncAnimLoop()
        invalidate()
    }

    fun peelToLayer(targetLayer: Int) {
        if (isCompactStageMode || snap.blocks.isEmpty()) return
        val clamped = targetLayer.coerceIn(0, snap.maxLayer.coerceAtLeast(0))
        viewMode = BoardViewMode.LAYER_PEEL
        peelMaxLayer = clamped
        computeTransform()
        onTileInspected?.invoke("Showing Layers 0 to $clamped — drag the green slider to peel layers up/down")
        invalidate()
    }

    private fun clampPan() {
        val maxPx = rectBoardClip.width() * 0.45f * (zoomScale - 1f)
        val maxPy = rectBoardClip.height() * 0.45f * (zoomScale - 1f)
        panX = panX.coerceIn(-maxPx, maxPx)
        panY = panY.coerceIn(-maxPy, maxPy)
    }

    fun renderSnapshot(newSnap: LiveBoardSnapshot) {
        val boardChanged = (newSnap.blocks !== snap.blocks) || (newSnap.totalCount != snap.totalCount)
        val now = System.currentTimeMillis()
        snap = newSnap
        val showWh = shouldShowWarehouseRow()
        val showPeel = shouldShowPeelBar()

        if (boardChanged || showWh != lastShowWarehouseRow || showPeel != lastShowPeelBar) {
            lastShowWarehouseRow = showWh
            lastShowPeelBar = showPeel
            if (boardChanged) {
                clearInspection(notify = true)
                highlightType = 0
                cameraAnim?.cancel()
                zoomScale = 1.0f; panX = 0f; panY = 0f
                peelMaxLayer = newSnap.maxLayer.coerceAtLeast(0)
                lastProcessedFxSeq = 0L
                motion.resetForNewBoard(triggerDealCascade = (isShown && isWindowVis && newSnap.blocks.isNotEmpty()))
                for (t in 1..16) prevRemByType[t] = if (t < newSnap.remByType.size) newSnap.remByType[t] else 0
                val n = newSnap.blocks.size
                sortedOrder = IntArray(n) { it }
                val sorted = sortedOrder.sortedWith(
                    compareBy<Int>({ newSnap.blocks[it].layer }, { newSnap.blocks[it].col }, { newSnap.blocks[it].row })
                )
                for (i in sorted.indices) sortedOrder[i] = sorted[i]
                for (i in 0 until minOf(n, prevUncovered.size)) prevUncovered[i] = isUncoveredRaw(i)
            }
            computeTransform()
        } else {
            val n = minOf(newSnap.blocks.size, prevUncovered.size)
            var unlockedNow = 0
            for (i in 0 until n) {
                val live = !(i in newSnap.removed.indices && newSnap.removed[i])
                val unc = live && isUncoveredRaw(i)
                if (unc && !prevUncovered[i] && isShown && isWindowVis && unlockedNow < 4) {
                    val b = newSnap.blocks[i]
                    motion.triggerUnlockPulse(i, blockCenterX(b), blockCenterY(b), tileDrawH)
                    unlockedNow++
                }
                prevUncovered[i] = unc
            }
            for (t in 1..16) {
                val curCnt = if (t < newSnap.remByType.size) newSnap.remByType[t] else 0
                if (curCnt < prevRemByType[t] && isShown && isWindowVis) motion.typeChipPulseMs[t] = now
                prevRemByType[t] = curCnt
            }
            if (highlightType in 1..16 && snap.remByType[highlightType] <= 0) highlightType = 0
            if (inspectedIdx >= 0) {
                if (inspectedIdx in snap.removed.indices && snap.removed[inspectedIdx]) {
                    clearInspection(notify = true)
                } else {
                    applyInspection(inspectedIdx)
                }
            }
        }

        BoardInsightEngine.computeDirectStackInfo(newSnap, stackCountByIdx, exactOccludedByIdx)
        onInsightUpdated?.invoke(BoardInsightEngine.computeLiveInsight(newSnap))

        if (newSnap.version != lastLoadedVersion) {
            lastLoadedVersion = newSnap.version
            if (isShown && isWindowVis) {
                for (ev in newSnap.recentFx) {
                    if (ev.seq <= lastProcessedFxSeq) continue
                    lastProcessedFxSeq = ev.seq
                    when (ev.kind) {
                        1 -> {
                            if (ev.blockIdx in snap.blocks.indices && width > 0) {
                                val b = snap.blocks[ev.blockIdx]
                                motion.spawnTileFlight(
                                    screenX(blockCenterX(b)), screenY(blockCenterY(b)),
                                    traySlotCenterX(ev.targetSlot), traySlotCenterY(),
                                    ev.tileType, ev.targetSlot, false, tileDrawH * zoomScale
                                )
                            }
                            if (ev.targetSlot in motion.traySlotBounceMs.indices) motion.traySlotBounceMs[ev.targetSlot] = now + 175L
                        }
                        2 -> if (width > 0) {
                            val midSlot = (ev.targetSlot + 1).coerceIn(0, 6)
                            motion.spawnTripletBurst(ev.targetSlot, traySlotCenterX(midSlot), traySlotCenterY(), ev.tileType)
                        }
                        3 -> if (width > 0) motion.spawnHotTimeSweep(width * 0.5f, (typeBarBottomY + trayTopY) * 0.48f, width * 0.48f)
                        4 -> {
                            if (width > 0 && shouldShowWarehouseRow()) {
                                val startX = if (ev.sourceSlot in 0..6) traySlotCenterX(ev.sourceSlot) else if (ev.ownerTag == "S1") dp(20f) else width - dp(20f)
                                val startY = if (ev.sourceSlot in 0..6) traySlotCenterY() else whShelfTopY - dp(24f)
                                motion.spawnTileFlight(startX, startY, whSlotCenterX(ev.targetSlot), whSlotCenterY(), ev.tileType, ev.targetSlot, true, tileDrawH)
                            }
                            if (ev.targetSlot in motion.whSlotBounceMs.indices) motion.whSlotBounceMs[ev.targetSlot] = now + 170L
                        }
                        5 -> {
                            if (width > 0 && shouldShowWarehouseRow()) {
                                motion.spawnTileFlight(whSlotCenterX(ev.sourceSlot), whSlotCenterY(), traySlotCenterX(ev.targetSlot), traySlotCenterY(), ev.tileType, ev.targetSlot, true, tileDrawH)
                            }
                            if (ev.targetSlot in motion.traySlotBounceMs.indices) motion.traySlotBounceMs[ev.targetSlot] = now + 175L
                        }
                    }
                }
            } else {
                newSnap.recentFx.lastOrNull()?.let { lastProcessedFxSeq = it.seq }
            }
        }

        syncAnimLoop()
        if (isShown && isWindowVis && visibility == VISIBLE) invalidate()
    }

    fun clearInspection(notify: Boolean = false) {
        val had = (inspectedIdx >= 0)
        inspectedIdx = -1
        inspectHasHiddenBehind = false
        nearestMatchCount = 0
        blockerCount = 0
        depthTagByIdx.fill(0)
        nearestMatchMask.fill(false)
        if (notify && had) onTileStoryChanged?.invoke(null)
    }

    private fun applyInspection(rootIdx: Int) {
        val report = BoardInsightEngine.buildTileStory(snap, rootIdx)
        if (report == null) {
            clearInspection(notify = true)
            return
        }
        inspectedIdx = rootIdx
        inspectHasHiddenBehind = report.layer1Tiles.isNotEmpty()
        inspectPulseStartMs = System.currentTimeMillis()
        depthTagByIdx.fill(0)
        nearestMatchMask.fill(false)
        nearestMatchCount = 0
        blockerCount = 0

        for (r in report.blockingTiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = -1
            if (blockerCount < blockerList.size) blockerList[blockerCount++] = r.blockIdx
        }
        for (r in report.layer1Tiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = 1
        }
        for (r in report.layer2Tiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = 2
        }
        for (r in report.layer3Tiles) {
            if (r.blockIdx < depthTagByIdx.size) depthTagByIdx[r.blockIdx] = 3
        }
        for (m in report.nearestSameType.take(2)) {
            if (m.blockIdx < nearestMatchMask.size) {
                nearestMatchMask[m.blockIdx] = true
                if (nearestMatchCount < nearestMatchList.size) nearestMatchList[nearestMatchCount++] = m.blockIdx
            }
        }

        onTileStoryChanged?.invoke(report)
    }

    private fun isUncoveredRaw(idx: Int): Boolean {
        if (idx !in snap.covers.indices) return true
        for (c in snap.covers[idx]) {
            if (c in snap.removed.indices && !snap.removed[c]) return false
        }
        return true
    }

    private fun isUncoveredInView(idx: Int): Boolean {
        if (viewMode != BoardViewMode.LAYER_PEEL) return isUncoveredRaw(idx)
        if (idx !in snap.covers.indices) return true
        for (c in snap.covers[idx]) {
            if (c in snap.removed.indices && !snap.removed[c] && snap.blocks[c].layer <= peelMaxLayer) return false
        }
        return true
    }

    private fun computeTransform() {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        typeBarTopY = dp(6f)
        typeBarBottomY = if (!isCompactStageMode && snap.blocks.isNotEmpty()) dp(35f) else dp(4f)

        val trayAreaH = if (isCompactStageMode) dp(50f) else dp(76f)
        trayTopY = (h - trayAreaH).coerceAtLeast(typeBarBottomY + dp(66f))

        val showWh = shouldShowWarehouseRow()
        whShelfH = if (showWh) dp(44f) else 0f
        whShelfTopY = (trayTopY - whShelfH - if (showWh) dp(3f) else 0f).coerceAtLeast(typeBarBottomY + dp(54f))

        val showPeel = shouldShowPeelBar()
        peelBarH = if (showPeel) dp(36f) else 0f
        val peelAnchorBot = if (showWh) whShelfTopY - dp(3f) else trayTopY - dp(3f)
        peelBarTopY = (peelAnchorBot - peelBarH).coerceAtLeast(typeBarBottomY + dp(44f))

        val boardBottomLimit = when {
            showPeel -> peelBarTopY - dp(3f)
            showWh -> whShelfTopY - dp(3f)
            else -> trayTopY - dp(3f)
        }

        val slotGap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        val dockInnerPad = dp(14f)
        traySlotW = ((w - dockInnerPad * 2f - slotGap * 6f) / 7f).coerceIn(dp(22f), dp(46f))
        val totalTrayW = traySlotW * 7f + slotGap * 6f
        trayStartX = (w - totalTrayW) * 0.5f

        whSlotW = (traySlotW * 0.90f).coerceIn(dp(28f), dp(40f))
        whStartX = w - dp(16f) - (whSlotW * 3f + dp(6f) * 2f)

        rectBoardClip.set(dp(6f), typeBarBottomY + dp(1f), w - dp(6f), boardBottomLimit)

        val blocks = snap.blocks
        if (blocks.isEmpty()) return

        val maxL = snap.maxLayer.coerceAtLeast(1).toFloat()
        if (viewMode == BoardViewMode.DEPTH_3D) {
            effLiftNormX = (9f / maxL).coerceIn(0.55f, 1.8f)
            effLiftNormY = (24f / maxL).coerceIn(1.3f, 4.0f)
        } else {
            effLiftNormX = 0f
            effLiftNormY = 0f
        }

        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE

        for (b in blocks) {
            val lx = b.row * 5.0f - b.layer * effLiftNormX
            val ty = b.col * 4.5f - b.layer * effLiftNormY
            val rx = lx + 80f + 2f
            val by = ty + 90f + 2f
            if (lx < minX) minX = lx
            if (rx > maxX) maxX = rx
            if (ty < minY) minY = ty
            if (by > maxY) maxY = by
        }

        val spanW = (maxX - minX).coerceAtLeast(80f)
        val spanH = (maxY - minY).coerceAtLeast(90f)

        val padX = if (isCompactStageMode) dp(7f) else dp(10f)
        val padTop = dp(7f); val padBot = dp(7f)
        val availW = (w - padX * 2f).coerceAtLeast(dp(40f))
        val availH = ((boardBottomLimit - typeBarBottomY) - padTop - padBot).coerceAtLeast(dp(40f))

        val maxScale = dp(58f) / 80f
        val k = min(min(availW / spanW, availH / spanH), maxScale).coerceAtLeast(0.08f)

        normMinX = minX; normMinY = minY; scaleK = k
        tileDrawW = 77.5f * k
        tileDrawH = 87.5f * k
        depthWallPx = (10.0f * k).coerceIn(dp(1.8f), dp(5.0f))

        val drawnW = spanW * k; val drawnH = spanH * k
        boardOriginX = (w - drawnW) * 0.5f
        boardOriginY = typeBarBottomY + padTop + (availH - drawnH) * 0.5f
    }

    private fun blockCenterX(b: BlockInfo): Float {
        val lx = b.row * 5.0f - b.layer * effLiftNormX
        return boardOriginX + (lx - normMinX) * scaleK + 40f * scaleK
    }

    private fun blockCenterY(b: BlockInfo): Float {
        val ty = b.col * 4.5f - b.layer * effLiftNormY
        return boardOriginY + (ty - normMinY) * scaleK + 45f * scaleK
    }

    private fun screenX(bx: Float): Float {
        val cx = rectBoardClip.centerX()
        return cx + (bx - cx) * zoomScale + panX
    }

    private fun screenY(by: Float): Float {
        val cy = rectBoardClip.centerY()
        return cy + (by - cy) * zoomScale + panY
    }

    private fun traySlotCenterX(slot: Int): Float {
        val gap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        return trayStartX + slot.coerceIn(0, 6) * (traySlotW + gap) + traySlotW * 0.5f
    }

    private fun traySlotCenterY(): Float = if (isCompactStageMode) trayTopY + dp(25f) else trayTopY + dp(49f)
    private fun whSlotCenterX(slot: Int): Float = whStartX + slot.coerceIn(0, 2) * (whSlotW + dp(6f)) + whSlotW * 0.5f
    private fun whSlotCenterY(): Float = whShelfTopY + whShelfH * 0.5f

    private fun syncAnimLoop() {
        val now = System.currentTimeMillis()
        val shouldRun = isShown && isWindowVis && visibility == VISIBLE &&
            (motion.hasActiveMotion(now) || (inspectedIdx >= 0 && !isCompactStageMode))
        if (shouldRun) {
            if (frameAnim?.isRunning == true) return
            frameAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    if (!isShown || !isWindowVis) { stopAnimLoop(); return@addUpdateListener }
                    val tNow = System.currentTimeMillis()
                    motion.step(tNow)
                    invalidate()
                    if (!motion.hasActiveMotion(tNow) && (inspectedIdx < 0 || isCompactStageMode)) stopAnimLoop()
                }
                start()
            }
        } else {
            stopAnimLoop()
        }
    }

    fun onVisibilityStateChanged() {
        syncAnimLoop()
        if (isShown && isWindowVis && visibility == VISIBLE) {
            computeTransform()
            invalidate()
        }
    }

    private fun stopAnimLoop() { frameAnim?.cancel(); frameAnim = null }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); computeTransform() }
    override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); isWindowVis = (visibility == VISIBLE); syncAnimLoop() }
    override fun onVisibilityChanged(changedView: View, visibility: Int) { super.onVisibilityChanged(changedView, visibility); if (visibility != VISIBLE || !isShown) stopAnimLoop() else syncAnimLoop() }
    override fun onDetachedFromWindow() { isWindowVis = false; cameraAnim?.cancel(); stopAnimLoop(); super.onDetachedFromWindow() }

    private fun updatePeelFromTouchX(tx: Float) {
        if (rectPeelTrack.width() <= 1f || snap.maxLayer <= 0) return
        val frac = ((tx - rectPeelTrack.left) / rectPeelTrack.width()).coerceIn(0f, 1f)
        val nextL = (frac * snap.maxLayer + 0.5f).toInt().coerceIn(0, snap.maxLayer)
        if (nextL != peelMaxLayer) {
            peelMaxLayer = nextL
            val hiddenAbove = snap.maxLayer - peelMaxLayer
            val msg = if (hiddenAbove == 0) "Showing ALL layers (0 to ${snap.maxLayer})"
                      else "Peeled $hiddenAbove top layer${if (hiddenAbove == 1) "" else "s"} — Seeing Layers 0..$peelMaxLayer"
            onTileInspected?.invoke(msg)
            invalidate()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (snap.blocks.isEmpty()) return true
        if (!isCompactStageMode) {
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount > 1) didMultiTouch = true
        }
        val tx = event.x; val ty = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = tx; downY = ty; lastPanX = tx; lastPanY = ty
                isPanning = false; didMultiTouch = false
                if (shouldShowPeelBar() && rectPeelBar.contains(tx, ty)) {
                    isDraggingPeelBar = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    updatePeelFromTouchX(tx)
                    return true
                }
                if (zoomScale > 1.02f) parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDraggingPeelBar) { updatePeelFromTouchX(tx); return true }
                if (!scaleDetector.isInProgress && zoomScale > 1.02f && !didMultiTouch) {
                    val dx = tx - lastPanX; val dy = ty - lastPanY
                    if (!isPanning && (abs(tx - downX) > touchSlop || abs(ty - downY) > touchSlop)) {
                        isPanning = true; cameraAnim?.cancel()
                    }
                    if (isPanning) { panX += dx; panY += dy; clampPan(); invalidate() }
                    lastPanX = tx; lastPanY = ty
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (isDraggingPeelBar) { isDraggingPeelBar = false; parent?.requestDisallowInterceptTouchEvent(false); return true }
                parent?.requestDisallowInterceptTouchEvent(false)
                if (didMultiTouch || isPanning || scaleDetector.isInProgress) { isPanning = false; return true }
                val now = System.currentTimeMillis()
                if (zoomScale > 1.02f && (now - lastTapMs) < 280L) {
                    resetZoom()
                    onTileInspected?.invoke("Zoom reset • Tap any tile to X-Ray behind & find nearest match")
                    lastTapMs = 0L
                    return true
                }
                lastTapMs = now
                handleSingleTap(tx, ty)
            }
            MotionEvent.ACTION_CANCEL -> {
                isDraggingPeelBar = false; isPanning = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun handleSingleTap(tx: Float, ty: Float) {
        if (!isCompactStageMode && ty <= typeBarBottomY + dp(4f)) {
            for (t in 1..16) {
                if (typeChipActive[t] && typeChipRects[t].contains(tx, ty)) {
                    spotlightType(t)
                    return
                }
            }
        }

        val halfW = tileDrawW * 0.5f * zoomScale
        val halfH = tileDrawH * 0.5f * zoomScale
        for (k in sortedOrder.lastIndex downTo 0) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            val b = snap.blocks[idx]
            if (viewMode == BoardViewMode.LAYER_PEEL && b.layer > peelMaxLayer) continue
            val sx = screenX(blockCenterX(b))
            val sy = screenY(blockCenterY(b))
            if (tx >= sx - halfW && tx <= sx + halfW && ty >= sy - halfH && ty <= sy + halfH) {
                highlightType = 0
                if (idx == inspectedIdx) {
                    clearInspection(notify = true)
                    onTileInspected?.invoke("White = Ready • Grey = Hidden • Tap any tile to X-Ray behind & find nearest match")
                } else {
                    applyInspection(idx)
                    motion.spawnShockwave(sx, sy, Color.parseColor("#059669"), maxR = tileDrawH * zoomScale * 1.15f)
                }
                syncAnimLoop()
                invalidate()
                return
            }
        }

        if (inspectedIdx >= 0 || highlightType != 0) {
            clearInspection(notify = true)
            highlightType = 0
            onTileInspected?.invoke("White = Ready • Grey = Hidden • Tap any tile to X-Ray behind & find nearest match")
            syncAnimLoop()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Clean Soft Sage-White Puzzle Mat (Pure bright tiles pop effortlessly!)
        if (rectBoardClip.width() > 0f && rectBoardClip.height() > 0f) {
            canvas.drawRoundRect(rectBoardClip, dp(16f), dp(16f), matPaint)
            canvas.drawRoundRect(rectBoardClip, dp(16f), dp(16f), matBorderPaint)
        }

        val blocks = snap.blocks
        if (blocks.isEmpty()) {
            val cy = trayTopY * 0.45f
            strokePaint.color = Color.parseColor("#CBD5E1"); strokePaint.strokeWidth = dp(1.5f)
            canvas.drawCircle(w * 0.5f, cy, dp(36f), strokePaint)
            strokePaint.color = Color.parseColor("#7DD3FC")
            canvas.drawCircle(w * 0.5f, cy, dp(23f), strokePaint)
            emptyTitlePaint.textSize = if (isCompactStageMode) sp(12.5f) else sp(14.5f)
            canvas.drawText("LIVE PUZZLE BOARD", w * 0.5f, cy + dp(54f), emptyTitlePaint)
            emptySubPaint.textSize = sp(11f)
            val subHint = if (snap.hasRecordedMatch) "Tap '▶ Replay' to watch your last match" else "Start a match or tap '▶ Demo' to explore"
            canvas.drawText(subHint, w * 0.5f, cy + dp(71f), emptySubPaint)
            drawTrayDock(canvas)
            return
        }

        val now = System.currentTimeMillis()
        val pulseFrac = if (inspectedIdx >= 0) {
            (0.5f + 0.5f * sin(((now - inspectPulseStartMs) % 1400L) * (Math.PI * 2.0 / 1400.0)).toFloat())
        } else 0f

        drawLiveTypeHintBar(canvas, now)

        val corner = (tileDrawW * 0.17f).coerceIn(dp(3.5f), dp(7.8f))
        val hasSpot = (highlightType in 1..16)
        val hasInspect = (inspectedIdx >= 0 && !isCompactStageMode)
        val showStackPips = (viewMode == BoardViewMode.GAME_1TO1 && !isCompactStageMode && !hasInspect)
        val cullExactUnder = (viewMode == BoardViewMode.GAME_1TO1 && !isXRayEnabled && !hasInspect && !hasSpot)

        canvas.save()
        canvas.clipRect(rectBoardClip)
        if (zoomScale > 1.001f || panX != 0f || panY != 0f) {
            canvas.translate(panX, panY)
            canvas.scale(zoomScale, zoomScale, rectBoardClip.centerX(), rectBoardClip.centerY())
        }

        // Pass 1: Draw all board tiles EXCEPT the tapped tile if Local X-Ray Glass Peek is active!
        for (k in sortedOrder.indices) {
            val idx = sortedOrder[k]
            if (idx in snap.removed.indices && snap.removed[idx]) continue
            if (hasInspect && idx == inspectedIdx) continue
            val b = blocks[idx]
            if (viewMode == BoardViewMode.LAYER_PEEL && b.layer > peelMaxLayer) continue
            if (cullExactUnder && idx < exactOccludedByIdx.size && exactOccludedByIdx[idx]) continue

            val ts = BoardTileRenderer.typeSlot(b.type)
            val uncovered = isUncoveredInView(idx)
            val sDepth = if (idx < depthTagByIdx.size) depthTagByIdx[idx] else 0
            val isNearM = hasInspect && idx < nearestMatchMask.size && nearestMatchMask[idx]
            val spotMatch = hasSpot && (ts == highlightType)
            val dimThis = (hasSpot && !spotMatch) || (hasInspect && sDepth == 0 && !isNearM)
            val dealP = motion.dealProgressForLayer(b.layer, snap.maxLayer, now)
            val unlockGlow = motion.unlockGlowFraction(idx, now)
            val popScale = if (unlockGlow > 0.05f) 1.0f + sin(unlockGlow * Math.PI).toFloat() * 0.11f else 1.0f
            val dealLiftY = (1f - dealP) * dp(24f)
            val dealScale = 0.88f + 0.12f * dealP
            val pipCnt = if (showStackPips && uncovered && idx < stackCountByIdx.size) stackCountByIdx[idx] else 1

            renderer.drawTileCard(
                canvas = canvas,
                cx = blockCenterX(b),
                cy = blockCenterY(b) - dealLiftY,
                halfW = tileDrawW * 0.5f * dealScale * popScale,
                halfH = tileDrawH * 0.5f * dealScale * popScale,
                tSlot = ts,
                uncovered = uncovered,
                classicIvory = isClassicIvoryStyle,
                xRayOn = isXRayEnabled,
                drawShadow = (uncovered || viewMode == BoardViewMode.DEPTH_3D),
                isInspected = false,
                stackDepth = sDepth,
                isTypeSpotlight = spotMatch,
                dimBySpotlight = dimThis,
                depthWall = depthWallPx,
                corner = corner,
                showIdBadge = (showTypeIds && !isCompactStageMode),
                pulseFrac = pulseFrac,
                unlockGlowFrac = unlockGlow,
                stackCountPip = pipCnt,
                isNearestMatch = isNearM
            )
        }

        // Pass 2: Draw Local X-Ray Lifted Glass Lid + Nearest Match Radar Lines on top!
        if (hasInspect && inspectedIdx in blocks.indices) {
            val root = blocks[inspectedIdx]
            val rx = blockCenterX(root)
            val ry = blockCenterY(root)

            // Draw Ocean-Blue dashed guide lines to the nearest matching same-type tiles!
            linkLinePaint.strokeWidth = dp(2.0f) / zoomScale
            linkLinePaint.color = Color.parseColor("#CC0284C7")
            for (mi in 0 until nearestMatchCount) {
                val tid = nearestMatchList[mi]
                if (tid !in blocks.indices) continue
                val tb = blocks[tid]
                canvas.drawLine(rx, ry, blockCenterX(tb), blockCenterY(tb), linkLinePaint)
            }

            // Draw Coral-Red dashed guide lines to any blocking tile resting on top!
            linkLinePaint.color = Color.parseColor("#CCE11D48")
            for (bi in 0 until blockerCount) {
                val tid = blockerList[bi]
                if (tid !in blocks.indices) continue
                val tb = blocks[tid]
                canvas.drawLine(rx, ry, blockCenterX(tb), blockCenterY(tb), linkLinePaint)
            }

            // If there are tiles hiding behind this tapped tile, lift it slightly aside as
            // Frosted Crystal Glass so the 1st hidden tile shines 100% clear right behind it!
            val liftX = if (inspectHasHiddenBehind) -tileDrawW * 0.28f else 0f
            val liftY = if (inspectHasHiddenBehind) -tileDrawH * 0.28f else 0f
            renderer.drawTileCard(
                canvas = canvas,
                cx = rx + liftX,
                cy = ry + liftY,
                halfW = tileDrawW * 0.5f,
                halfH = tileDrawH * 0.5f,
                tSlot = BoardTileRenderer.typeSlot(root.type),
                uncovered = isUncoveredInView(inspectedIdx),
                classicIvory = isClassicIvoryStyle,
                xRayOn = isXRayEnabled,
                drawShadow = true,
                isInspected = true,
                stackDepth = 0,
                isTypeSpotlight = false,
                dimBySpotlight = false,
                depthWall = depthWallPx,
                corner = corner,
                showIdBadge = false,
                pulseFrac = pulseFrac,
                isXRayGlassLid = inspectHasHiddenBehind
            )
        }
        canvas.restore()

        if (zoomScale > 1.05f && !isCompactStageMode) {
            val zTxt = String.format("%.1fx • 2×Tap Reset", zoomScale)
            rectMiniPill.set(rectBoardClip.right - dp(96f), rectBoardClip.top + dp(5f), rectBoardClip.right - dp(6f), rectBoardClip.top + dp(23f))
            fillPaint.color = Color.parseColor("#F2FFFFFF")
            canvas.drawRoundRect(rectMiniPill, dp(9f), dp(9f), fillPaint)
            strokePaint.color = Color.parseColor("#0284C7"); strokePaint.strokeWidth = dp(1f)
            canvas.drawRoundRect(rectMiniPill, dp(9f), dp(9f), strokePaint)
            badgePaint.textSize = sp(8.2f); badgePaint.color = Color.parseColor("#0284C7")
            canvas.drawText(zTxt, rectMiniPill.centerX(), rectMiniPill.bottom - dp(5f), badgePaint)
        }

        drawPeelScrubberBar(canvas)
        drawWarehouseShelf(canvas, now)
        drawTrayDock(canvas, now)
        motion.drawFlyersAndParticles(canvas, renderer, tileDrawW, tileDrawH, depthWallPx, corner, isClassicIvoryStyle, now)
    }

    private fun drawPeelScrubberBar(canvas: Canvas) {
        if (!shouldShowPeelBar()) return
        val w = width.toFloat(); val pad = dp(6f)
        rectPeelBar.set(pad, peelBarTopY, w - pad, peelBarTopY + peelBarH)

        fillPaint.color = Color.parseColor("#F8FAFC"); fillPaint.alpha = 255
        canvas.drawRoundRect(rectPeelBar, dp(11f), dp(11f), fillPaint)
        strokePaint.color = Color.parseColor("#10B981"); strokePaint.strokeWidth = dp(1.1f)
        canvas.drawRoundRect(rectPeelBar, dp(11f), dp(11f), strokePaint)

        calloutTitlePaint.textSize = sp(9.0f); calloutTitlePaint.color = Color.parseColor("#059669")
        canvas.drawText("LAYERS 0..$peelMaxLayer/${snap.maxLayer}", rectPeelBar.left + dp(11f), rectPeelBar.centerY() + dp(3.2f), calloutTitlePaint)

        val trackLeft = rectPeelBar.left + dp(104f)
        val trackRight = rectPeelBar.right - dp(14f)
        val trackCy = rectPeelBar.centerY()
        rectPeelTrack.set(trackLeft, trackCy - dp(3.5f), trackRight, trackCy + dp(3.5f))

        fillPaint.color = Color.parseColor("#CBD5E1")
        canvas.drawRoundRect(rectPeelTrack, dp(3.5f), dp(3.5f), fillPaint)

        val frac = if (snap.maxLayer > 0) (peelMaxLayer.toFloat() / snap.maxLayer.toFloat()).coerceIn(0f, 1f) else 1f
        val knobX = trackLeft + rectPeelTrack.width() * frac
        rectMiniPill.set(trackLeft, trackCy - dp(3.5f), knobX, trackCy + dp(3.5f))
        fillPaint.color = Color.parseColor("#10B981")
        canvas.drawRoundRect(rectMiniPill, dp(3.5f), dp(3.5f), fillPaint)

        fillPaint.color = Color.parseColor("#3310B981")
        canvas.drawCircle(knobX, trackCy, dp(10.5f), fillPaint)
        fillPaint.color = Color.parseColor("#059669")
        canvas.drawCircle(knobX, trackCy, dp(6.0f), fillPaint)
    }

    private fun drawLiveTypeHintBar(canvas: Canvas, now: Long) {
        for (i in 1..16) typeChipActive[i] = false
        if (isCompactStageMode || snap.blocks.isEmpty()) return

        val w = width.toFloat(); val barL = dp(6f); val barR = w - dp(6f)
        val barH = dp(24f); val barTop = typeBarTopY

        var activeCount = 0
        for (t in 1..16) if (snap.remByType[t] > 0) activeCount++
        if (activeCount == 0) return

        val gap = dp(3f); val maxChipW = dp(44f)
        val chipW = (((barR - barL) - gap * (activeCount - 1)) / activeCount).coerceAtMost(maxChipW)
        val fitCount = (((barR - barL) + gap) / (chipW.coerceAtLeast(dp(26f)) + gap)).toInt().coerceIn(1, activeCount)
        val actualChipW = (((barR - barL) - gap * (fitCount - 1)) / fitCount).coerceAtMost(maxChipW)
        val totalRowW = fitCount * actualChipW + (fitCount - 1) * gap
        var xCur = (w - totalRowW) * 0.5f

        var drawn = 0
        for (t in 1..16) {
            if (drawn >= fitCount) break
            val cnt = snap.remByType[t]
            if (cnt <= 0) continue
            val isSel = (highlightType == t)
            val pulseAge = now - motion.typeChipPulseMs[t]
            val pulsing = motion.typeChipPulseMs[t] > 0L && pulseAge in 0L..250L
            val r = typeChipRects[t]
            r.set(xCur, barTop, xCur + actualChipW, barTop + barH)
            typeChipActive[t] = true

            fillPaint.color = when {
                isSel -> Color.parseColor("#ECFDF5")
                pulsing -> Color.parseColor("#E0F2FE")
                else -> Color.parseColor("#F8FAFC")
            }
            fillPaint.alpha = 255
            canvas.drawRoundRect(r, dp(7f), dp(7f), fillPaint)
            strokePaint.color = when {
                isSel -> Color.parseColor("#059669")
                pulsing -> Color.parseColor("#0284C7")
                else -> Color.parseColor("#CBD5E1")
            }
            strokePaint.strokeWidth = if (isSel || pulsing) dp(1.3f) else dp(0.85f)
            canvas.drawRoundRect(r, dp(7f), dp(7f), strokePaint)

            renderer.drawSymbol(canvas, t, r.left + actualChipW * 0.34f, r.centerY(), dp(14.6f), 255)
            badgePaint.textSize = if (actualChipW < dp(32f)) sp(8.0f) else sp(9.2f)
            badgePaint.color = if (isSel) Color.parseColor("#059669") else Color.parseColor("#0F172A")
            canvas.drawText("$cnt", r.left + actualChipW * 0.75f, r.centerY() + dp(3.1f), badgePaint)

            xCur += actualChipW + gap
            drawn++
        }
    }

    private fun drawWarehouseShelf(canvas: Canvas, now: Long) {
        if (!shouldShowWarehouseRow()) return
        val w = width.toFloat(); val pad = dp(6f)
        rectWhShelf.set(pad, whShelfTopY, w - pad, whShelfTopY + whShelfH)

        fillPaint.color = Color.parseColor("#F8FAFC"); fillPaint.alpha = 255
        canvas.drawRoundRect(rectWhShelf, dp(12f), dp(12f), fillPaint)
        strokePaint.color = if (snap.warehouseTiles.isNotEmpty()) Color.parseColor("#10B981") else Color.parseColor("#CBD5E1")
        strokePaint.strokeWidth = dp(1.05f)
        canvas.drawRoundRect(rectWhShelf, dp(12f), dp(12f), strokePaint)

        calloutTitlePaint.textSize = sp(9.4f); calloutTitlePaint.color = Color.parseColor("#0284C7")
        canvas.drawText("📦 SHARED WAREHOUSE", rectWhShelf.left + dp(12f), whShelfTopY + dp(18.5f), calloutTitlePaint)

        calloutSubPaint.textSize = sp(8.2f)
        calloutSubPaint.color = if (snap.warehouseTiles.isNotEmpty()) Color.parseColor("#059669") else Color.parseColor("#64748B")
        val subStr = if (snap.warehouseTiles.isNotEmpty()) "${snap.warehouseTiles.size}/3 Shared • Live" else "0/3 Empty • YOU / S1 / S2"
        canvas.drawText(subStr, rectWhShelf.left + dp(12f), whShelfTopY + dp(32.5f), calloutSubPaint)

        val slotH = (whShelfH - dp(10f)).coerceIn(dp(29f), dp(35f))
        val slotTop = whShelfTopY + (whShelfH - slotH) * 0.5f - dp(1f)
        val gap = dp(6f); val corner = dp(6.5f)

        for (i in 0 until 3) {
            val sx = whStartX + i * (whSlotW + gap)
            rectRim.set(sx, slotTop, sx + whSlotW, slotTop + slotH)
            if (i < snap.warehouseTiles.size) {
                val wt = snap.warehouseTiles[i]
                val ts = BoardTileRenderer.typeSlot(wt.tileType)
                val bStart = motion.whSlotBounceMs[i]
                val bScale = if (bStart > 0L && now >= bStart && now - bStart < 200L) {
                    1.0f + sin(((now - bStart).toFloat() / 200f) * Math.PI).toFloat() * 0.16f
                } else 1.0f
                renderer.drawTileCard(
                    canvas, sx + whSlotW * 0.5f, slotTop + slotH * 0.5f,
                    whSlotW * 0.5f * bScale, slotH * 0.5f * bScale,
                    ts, true, isClassicIvoryStyle, false, true, false, 0,
                    (highlightType == ts), false, dp(2.0f), corner, false, 0f, ownerPill = wt.ownerTag
                )
            } else {
                fillPaint.color = Color.parseColor("#EEF2F7"); fillPaint.alpha = 255
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)
                strokePaint.color = Color.parseColor("#CBD5E1"); strokePaint.strokeWidth = dp(0.95f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)
                badgePaint.textSize = sp(7.2f); badgePaint.color = Color.parseColor("#94A3B8")
                canvas.drawText("W${i + 1}", sx + whSlotW * 0.5f, slotTop + slotH * 0.5f + dp(2.5f), badgePaint)
            }
        }
    }

    private fun drawTrayDock(canvas: Canvas, now: Long = System.currentTimeMillis()) {
        val w = width.toFloat(); val dockPad = dp(6f)
        rectTray.set(dockPad, trayTopY + dp(2f), w - dockPad, height - dp(4f))
        fillPaint.color = Color.parseColor("#F8FAFC"); fillPaint.alpha = 255
        canvas.drawRoundRect(rectTray, dp(14f), dp(14f), fillPaint)
        val danger = snap.trayTypes.size >= 6
        strokePaint.color = if (danger) Color.parseColor("#E11D48") else Color.parseColor("#CBD5E1")
        strokePaint.strokeWidth = dp(1.15f)
        canvas.drawRoundRect(rectTray, dp(14f), dp(14f), strokePaint)

        val slotTop: Float; val slotH: Float
        if (!isCompactStageMode) {
            val barY = trayTopY + dp(8f); val barH = dp(12f)
            val barW = (w - dp(32f)).coerceAtLeast(dp(90f))
            val barLeft = (w - barW) * 0.5f
            rectHtBar.set(barLeft, barY, barLeft + barW, barY + barH)
            fillPaint.color = Color.parseColor("#E2E8F0")
            canvas.drawRoundRect(rectHtBar, dp(6f), dp(6f), fillPaint)

            val fillFrac = (snap.diamondCharge.coerceIn(0, 5) / 5f)
            if (fillFrac > 0f) {
                rectHtBar.set(barLeft, barY, barLeft + barW * fillFrac, barY + barH)
                fillPaint.color = if (snap.diamondCharge >= 5) Color.parseColor("#10B981") else Color.parseColor("#38BDF8")
                canvas.drawRoundRect(rectHtBar, dp(6f), dp(6f), fillPaint)
            }
            badgePaint.textSize = sp(8.2f)
            badgePaint.color = Color.parseColor("#334155")
            canvas.drawText(
                "💎 HOT TIME ${snap.diamondCharge}/5   •   TRAY ${snap.trayTypes.size}/7",
                w * 0.5f, barY + dp(9.2f), badgePaint
            )
            slotTop = trayTopY + dp(24f)
            slotH = (height - dp(10f) - slotTop).coerceIn(dp(32f), dp(42f))
        } else {
            slotTop = trayTopY + dp(8f)
            slotH = (height - dp(10f) - slotTop).coerceIn(dp(28f), dp(36f))
        }

        val gap = if (isCompactStageMode) dp(3.0f) else dp(4.0f)
        val corner = dp(7.5f)

        for (i in 0 until 7) {
            val sx = trayStartX + i * (traySlotW + gap)
            val isSosSlot = (i == 6)
            rectRim.set(sx, slotTop, sx + traySlotW, slotTop + slotH)
            if (i < snap.trayTypes.size) {
                val ts = BoardTileRenderer.typeSlot(snap.trayTypes[i])
                val bStart = motion.traySlotBounceMs[i]
                val bounceScale = if (bStart > 0L && now >= bStart && now - bStart < 200L) {
                    1.0f + sin(((now - bStart).toFloat() / 200f) * Math.PI).toFloat() * 0.14f
                } else 1.0f
                renderer.drawTileCard(
                    canvas, sx + traySlotW * 0.5f, slotTop + slotH * 0.5f,
                    traySlotW * 0.5f * bounceScale, slotH * 0.5f * bounceScale,
                    ts, true, isClassicIvoryStyle, false, true, isSosSlot, 0,
                    (highlightType == ts), false, dp(2.0f), corner, (showTypeIds && !isCompactStageMode), 0f
                )
            } else {
                fillPaint.color = if (isSosSlot) Color.parseColor("#FFF1F2") else Color.parseColor("#EEF2F7")
                fillPaint.alpha = 255
                canvas.drawRoundRect(rectRim, corner, corner, fillPaint)
                strokePaint.color = if (isSosSlot) Color.parseColor("#FDA4AF") else Color.parseColor("#CBD5E1")
                strokePaint.strokeWidth = dp(1f)
                canvas.drawRoundRect(rectRim, corner, corner, strokePaint)
                if (isSosSlot && !isCompactStageMode) {
                    badgePaint.textSize = sp(7.8f); badgePaint.color = Color.parseColor("#E11D48")
                    canvas.drawText("SOS", sx + traySlotW * 0.5f, slotTop + slotH * 0.5f + dp(3f), badgePaint)
                }
            }
        }

        motion.drawTrayMatchFlashes(canvas, renderer, trayStartX, traySlotW, gap, slotTop, slotH, now)
    }
}
