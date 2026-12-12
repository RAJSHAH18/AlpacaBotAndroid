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
    val tileWRow: Int = 16,      // c.txt BLOCK_INFO.blocWidthPixNum (horizontal row units)
    val tileHCol: Int = 20,      // c.txt BLOCK_INFO.blocHeightPixNum (vertical col units)
    val covers: Array<IntArray> = emptyArray(),
    val coveredBy: Array<IntArray> = emptyArray(),
    val removed: BooleanArray = BooleanArray(0),
    val trayTypes: List<Int> = emptyList(),
    val diamondCharge: Int = 0,  // 0..5 Hot Time Diamond triplet counter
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
    private var tileWRow: Int = 16
    private var tileHCol: Int = 20
    private var removed: BooleanArray = BooleanArray(0)
    private val tray: ArrayList<Int> = ArrayList(8)
    private val fxRing: ArrayDeque<BoardFxEvent> = ArrayDeque(24)

    private var stageBadge: String = "READY"
    private var stageTitle: String = "Standby"
    private var isDemoMode: Boolean = false
    private var clearedCount: Int = 0
    private var diamondCharge: Int = 0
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
                // BoardGraph.detectHitbox returns tileH (row delta, ~16) and tileW (col delta, ~20)
                tileWRow = topo.tileH
                tileHCol = topo.tileW
                removed = BooleanArray(newBlocks.size)
                tray.clear()
                fxRing.clear()
                stageBadge = stageBadgeIn
                stageTitle = stageTitleIn
                isDemoMode = isDemo
                clearedCount = 0
                diamondCharge = 0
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
                    if (t == 1) diamondCharge = (diamondCharge + 1).coerceAtMost(5)
                    pushFxLocked(BoardFxEvent(++fxSeq, 2, idx, t, targetSlot, now + 110L))
                } else {
                    targetSlot = tray.size.coerceAtMost(6)
                    if (tray.size < 7) tray.add(t)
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
                diamondCharge = 0
                if (hitAny) {
                    pushFxLocked(BoardFxEvent(++fxSeq, 3, -1, elimType, 3, now))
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
                diamondCharge = 0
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
     * Authentic Crazy Alpaca 5-Layer Diamond-Crown Preview Pattern using exact WePlay
     * row (X, width=16) and col (Y, height=20) orientation! Cancels automatically on live match.
     */
    fun startDemoPreview(onDemoComplete: () -> Unit) {
        stopDemo()
        val coords = ArrayList<Triple<Int, Int, Int>>(63)
        // Layer 0: Wide 5x5 base (row = X step 16, col = Y step 20)
        for (c in 0 until 5) for (r in 0 until 5) {
            if ((c == 0 || c == 4) && (r == 0 || r == 4)) continue // sculpted octagonal base (21 tiles)
            coords.add(Triple(0, r * 16, c * 20))
        }
        // Layer 1: 4x4 mid-stack offset by half-tile (8, 10) -> 16 tiles
        for (c in 0 until 4) for (r in 0 until 4) coords.add(Triple(1, r * 16 + 8, c * 20 + 10))
        // Layer 2: 4x3 inner crown -> 12 tiles
        for (c in 0 until 3) for (r in 0 until 4) coords.add(Triple(2, r * 16 + 8, c * 20 + 20))
        // Layer 3: 3x3 upper deck -> 9 tiles
        for (c in 0 until 3) for (r in 0 until 3) coords.add(Triple(3, r * 16 + 16, c * 20 + 20))
        // Layer 4: 5-tile Crown Apex (cross shape -> total 21+16+12+9+5 = 63 = 21 triplets!)
        coords.add(Triple(4, 32, 20))
        coords.add(Triple(4, 16, 40))
        coords.add(Triple(4, 32, 40))
        coords.add(Triple(4, 48, 40))
        coords.add(Triple(4, 32, 60))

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
        val rng = Random(System.currentTimeMillis())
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
            // Put 2 Diamond triplets early so the 5-Diamond Hot Time bar lights up visibly!
            val t = when (g) {
                0, 4 -> 1
                else -> 2 + ((g - 1) % 15)
            }
            types[pickOrder[g * 3]] = t
            types[pickOrder[g * 3 + 1]] = t
            types[pickOrder[g * 3 + 2]] = t
        }
        val demoBlocks = ArrayList<BlockInfo>(n)
        for (i in 0 until n) {
            val (ly, rw, cl) = coords[i]
            demoBlocks.add(BlockInfo(i, "demo-$i", ly, rw, cl, types[i], 0))
        }

        loadBoard("STAGE 2", "3D Live Preview", demoBlocks, isDemo = true)

        demoJob = demoScope.launch {
            delay(260L)
            for (idx in pickOrder) {
                if (!isActive || !isDemoMode) return@launch
                onTileTouched("demo-$idx")
                delay(105L)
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
            tileWRow = tileWRow,
            tileHCol = tileHCol,
            covers = covers,
            coveredBy = coveredBy,
            removed = removed.clone(),
            trayTypes = tray.toList(),
            diamondCharge = diamondCharge,
            lastPickedIdx = lastPickedIdx,
            lastPickedType = lastPickedType,
            clearedCount = clearedCount,
            totalCount = blocks.size,
            maxLayer = maxLayer,
            recentFx = fxRing.toList()
        )
    }
}
