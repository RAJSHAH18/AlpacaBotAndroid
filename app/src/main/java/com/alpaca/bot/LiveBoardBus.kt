package com.alpaca.bot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

data class BoardFxEvent(
    val seq: Long,
    val kind: Int,          // 1=PICK, 2=TRIPLET_MATCH, 3=HOT_TIME
    val blockIdx: Int,
    val tileType: Int,
    val targetSlot: Int,
    val createdMs: Long
)

data class LiveBoardSnapshot(
    val version: Long = 0L,
    val isDemo: Boolean = false,
    val stageBadge: String = "READY",
    val stageTitle: String = "Standby",
    val blocks: List<BlockInfo> = emptyList(),
    val tileH: Int = 16,
    val tileW: Int = 20,
    val covers: Array<IntArray> = emptyArray(),
    val coveredBy: Array<IntArray> = emptyArray(),
    val removed: BooleanArray = BooleanArray(0),
    val trayTypes: List<Int> = emptyList(),
    val lastPickedIdx: Int = -1,
    val lastPickedType: Int = 0,
    val clearedCount: Int = 0,
    val totalCount: Int = 0,
    val maxLayer: Int = 0,
    val recentFx: List<BoardFxEvent> = emptyList()
)

object LiveBoardBus {
    private val lock = Any()
    private val demoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var demoJob: Job? = null

    private var blocks: List<BlockInfo> = emptyList()
    private var idToIdx: HashMap<String, Int> = HashMap()
    private var covers: Array<IntArray> = emptyArray()
    private var coveredBy: Array<IntArray> = emptyArray()
    private var tileH: Int = 16
    private var tileW: Int = 20
    private var removed: BooleanArray = BooleanArray(0)
    private val tray: ArrayList<Int> = ArrayList(8)
    private val fxRing: ArrayDeque<BoardFxEvent> = ArrayDeque(24)

    private var stageBadge: String = "READY"
    private var stageTitle: String = "Standby"
    private var isDemoMode: Boolean = false
    private var clearedCount: Int = 0
    private var maxLayer: Int = 0
    private var lastPickedIdx: Int = -1
    private var lastPickedType: Int = 0
    private var versionSeq: Long = 0L
    private var fxSeq: Long = 0L

    private val _snapshot = MutableStateFlow(LiveBoardSnapshot())
    val snapshot: StateFlow<LiveBoardSnapshot> = _snapshot

    fun loadBoard(stageBadgeIn: String, stageTitleIn: String, newBlocks: List<BlockInfo>, isDemo: Boolean = false) {
        try {
            if (!isDemo) stopDemo()
            val topo = BoardGraph.buildTopology(newBlocks)
            val map = HashMap<String, Int>(newBlocks.size * 2)
            var mLayer = 0
            for (i in newBlocks.indices) {
                map[newBlocks[i].id] = i
                if (newBlocks[i].layer > mLayer) mLayer = newBlocks[i].layer
            }
            synchronized(lock) {
                blocks = newBlocks
                idToIdx = map
                covers = topo.covers
                coveredBy = topo.coveredBy
                tileH = topo.tileH
                tileW = topo.tileW
                removed = BooleanArray(newBlocks.size)
                tray.clear()
                fxRing.clear()
                stageBadge = stageBadgeIn
                stageTitle = stageTitleIn
                isDemoMode = isDemo
                clearedCount = 0
                maxLayer = mLayer
                lastPickedIdx = -1
                lastPickedType = 0
                publishLocked()
            }
        } catch (_: Throwable) {}
    }

    fun onTileTouched(blockId: String) {
        try {
            synchronized(lock) {
                val idx = idToIdx[blockId] ?: return
                if (idx !in removed.indices || removed[idx]) return
                removed[idx] = true
                clearedCount++
                val t = blocks[idx].type
                lastPickedIdx = idx
                lastPickedType = t

                val now = System.currentTimeMillis()
                val sameCount = tray.count { it == t }
                val targetSlot: Int
                if (sameCount >= 2) {
                    val firstPos = tray.indexOfFirst { it == t }.coerceAtLeast(0)
                    targetSlot = firstPos
                    pushFxLocked(BoardFxEvent(++fxSeq, 1, idx, t, targetSlot, now))
                    tray.removeAll { it == t }
                    pushFxLocked(BoardFxEvent(++fxSeq, 2, idx, t, targetSlot, now + 110L))
                } else {
                    targetSlot = tray.size.coerceAtMost(5)
                    if (tray.size < 6) tray.add(t)
                    pushFxLocked(BoardFxEvent(++fxSeq, 1, idx, t, targetSlot, now))
                }
                publishLocked()
            }
        } catch (_: Throwable) {}
    }

    fun onHotTime(elimType: Int) {
        try {
            synchronized(lock) {
                if (blocks.isEmpty()) return
                val now = System.currentTimeMillis()
                var hitAny = false
                for (i in blocks.indices) {
                    if (!removed[i] && blocks[i].type == elimType) {
                        removed[i] = true
                        clearedCount++
                        hitAny = true
                    }
                }
                tray.clear()
                if (hitAny) {
                    pushFxLocked(BoardFxEvent(++fxSeq, 3, -1, elimType, 2, now))
                }
                publishLocked()
            }
        } catch (_: Throwable) {}
    }

    fun onMatchFinished(isFull: Boolean) {
        try {
            synchronized(lock) {
                stageBadge = "COMPLETE"
                stageTitle = if (isFull) "Full Clear ✓" else "Match Done"
                publishLocked()
            }
        } catch (_: Throwable) {}
    }

    fun clear() {
        try {
            stopDemo()
            synchronized(lock) {
                blocks = emptyList()
                idToIdx.clear()
                covers = emptyArray()
                coveredBy = emptyArray()
                removed = BooleanArray(0)
                tray.clear()
                fxRing.clear()
                stageBadge = "READY"
                stageTitle = "Standby"
                isDemoMode = false
                clearedCount = 0
                maxLayer = 0
                lastPickedIdx = -1
                lastPickedType = 0
                publishLocked()
            }
        } catch (_: Throwable) {}
    }

    fun isDemoRunning(): Boolean = demoJob?.isActive == true

    fun stopDemo() {
        demoJob?.cancel()
        demoJob = null
    }

    /**
     * Interactive 3D Map Live Preview (only runs when user taps "Preview 3D" while idle).
     * Automatically cancels the instant a real match arrives.
     */
    fun startDemoPreview(onDemoComplete: () -> Unit) {
        stopDemo()
        val demoBlocks = ArrayList<BlockInfo>(54)
        val rng = Random(System.currentTimeMillis())
        val coords = ArrayList<Triple<Int, Int, Int>>(54)
        // 4-layer 3D pyramid pattern (54 tiles = 18 guaranteed triplets)
        for (r in 0 until 4) for (c in 0 until 5) coords.add(Triple(0, r * 16, c * 20))
        for (r in 0 until 4) for (c in 0 until 4) coords.add(Triple(1, r * 16 + 8, c * 20 + 10))
        for (r in 0 until 3) for (c in 0 until 4) coords.add(Triple(2, r * 16 + 16, c * 20 + 10))
        for (r in 0 until 2) for (c in 0 until 3) coords.add(Triple(3, r * 16 + 24, c * 20 + 20))

        // Build solvable reverse order so demo plays a smooth full clear!
        val n = coords.size
        val cov = Array(n) { ArrayList<Int>() }
        for (i in 0 until n) {
            val (li, ri, ci) = coords[i]
            for (j in 0 until n) {
                if (i != j && li > coords[j].first &&
                    kotlin.math.abs(ri - coords[j].second) < 16 &&
                    kotlin.math.abs(ci - coords[j].third) < 20
                ) {
                    cov[j].add(i)
                }
            }
        }
        val simRem = BooleanArray(n)
        val pickOrder = ArrayList<Int>(n)
        repeat(n) {
            val vis = (0 until n).filter { idx -> !simRem[idx] && cov[idx].all { simRem[it] } }
            val chosen = vis[rng.nextInt(vis.size)]
            simRem[chosen] = true
            pickOrder.add(chosen)
        }
        val types = IntArray(n)
        for (g in 0 until n / 3) {
            val t = if (g == 0) 1 else (2 + (g % 14))
            types[pickOrder[g * 3]] = t
            types[pickOrder[g * 3 + 1]] = t
            types[pickOrder[g * 3 + 2]] = t
        }
        for (i in 0 until n) {
            val (ly, rw, cl) = coords[i]
            demoBlocks.add(BlockInfo(i, "demo-$i", ly, rw, cl, types[i], 0))
        }

        loadBoard("STAGE 2", "3D Live Preview", demoBlocks, isDemo = true)

        demoJob = demoScope.launch {
            delay(300L)
            for (idx in pickOrder) {
                if (!isActive || !isDemoMode) return@launch
                onTileTouched("demo-$idx")
                delay(115L)
            }
            if (isActive && isDemoMode) {
                onMatchFinished(true)
                onDemoComplete()
            }
        }
    }

    private fun pushFxLocked(ev: BoardFxEvent) {
        if (fxRing.size >= 16) fxRing.removeFirst()
        fxRing.addLast(ev)
    }

    private fun publishLocked() {
        val now = System.currentTimeMillis()
        while (fxRing.isNotEmpty() && now - fxRing.first().createdMs > 1200L) {
            fxRing.removeFirst()
        }
        _snapshot.value = LiveBoardSnapshot(
            version = ++versionSeq,
            isDemo = isDemoMode,
            stageBadge = stageBadge,
            stageTitle = stageTitle,
            blocks = blocks,
            tileH = tileH,
            tileW = tileW,
            covers = covers,
            coveredBy = coveredBy,
            removed = removed.clone(),
            trayTypes = tray.toList(),
            lastPickedIdx = lastPickedIdx,
            lastPickedType = lastPickedType,
            clearedCount = clearedCount,
            totalCount = blocks.size,
            maxLayer = maxLayer,
            recentFx = fxRing.toList()
        )
    }
}
