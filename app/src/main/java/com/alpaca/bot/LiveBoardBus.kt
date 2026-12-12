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
    val tileWRow: Int = 16,      // Official c_2.txt BLOCK_INFO.blocWidthPixNum = 16
    val tileHCol: Int = 20,      // Official c_2.txt BLOCK_INFO.blocHeightPixNum = 20
    val covers: Array<IntArray> = emptyArray(),
    val coveredBy: Array<IntArray> = emptyArray(),
    val removed: BooleanArray = BooleanArray(0),
    val remByType: IntArray = IntArray(17),   // Real-time remaining count per type (1..16)
    val openByType: IntArray = IntArray(17),  // Real-time clickable/open count per type (1..16)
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

    /**
     * Exact WePlay HandArea.calculateInsertIndex() from c_2.txt:
     * Inserts adjacent to the last matching tile of the same type, or appends to end.
     */
    private fun calcTrayInsertIndexLocked(t: Int): Int {
        for (i in tray.indices) {
            if (i + 1 == tray.size) return i + 1
            if (tray[i] == t && tray[i + 1] != t) return i + 1
        }
        return tray.size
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
                val insertPos = calcTrayInsertIndexLocked(t)
                if (tray.size < 7) {
                    tray.add(insertPos.coerceIn(0, tray.size), t)
                }
                val targetSlot = insertPos.coerceIn(0, 6)
                pushFxLocked(BoardFxEvent(++fxSeq, 1, idx, t, targetSlot, now))

                // Exact HandArea.findThreeBlock() check
                var matchPos = -1
                for (k in 0 until (tray.size - 2)) {
                    if (tray[k] == tray[k + 1] && tray[k] == tray[k + 2]) {
                        matchPos = k
                        break
                    }
                }
                if (matchPos >= 0) {
                    val mType = tray[matchPos]
                    tray.removeAt(matchPos + 2)
                    tray.removeAt(matchPos + 1)
                    tray.removeAt(matchPos)
                    if (mType == 1) diamondCharge = (diamondCharge + 1).coerceAtMost(5)
                    pushFxLocked(BoardFxEvent(++fxSeq, 2, idx, mType, matchPos.coerceIn(0, 6), now + 110L))
                }
                publishLocked()
            }
        } catch (_: Throwable) {}
    }

    /**
     * Reconciles 3D Map pile + 7-slot Hand Tray directly to WePlay's live CMD_SYNC response!
     */
    fun syncFromServer(livePileIds: Set<String>, liveHandTypes: List<Int>?) {
        try {
            synchronized(lock) {
                if (blocks.isEmpty()) return
                var clr = 0
                for (i in blocks.indices) {
                    val stillOnServer = livePileIds.contains(blocks[i].id)
                    removed[i] = !stillOnServer
                    if (!stillOnServer) clr++
                }
                clearedCount = clr
                if (liveHandTypes != null) {
                    tray.clear()
                    for (t in liveHandTypes.take(7)) tray.add(t)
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
     * row (X, 16u) and col (Y, 20u) coordinates & all 16 verified tile types!
     */
    fun startDemoPreview(onDemoComplete: () -> Unit) {
        stopDemo()
        val coords = ArrayList<Triple<Int, Int, Int>>(63)
        for (c in 0 until 5) for (r in 0 until 5) {
            if ((c == 0 || c == 4) && (r == 0 || r == 4)) continue
            coords.add(Triple(0, r * 16, c * 20))
        }
        for (c in 0 until 4) for (r in 0 until 4) coords.add(Triple(1, r * 16 + 8, c * 20 + 10))
        for (c in 0 until 3) for (r in 0 until 4) coords.add(Triple(2, r * 16 + 8, c * 20 + 20))
        for (c in 0 until 3) for (r in 0 until 3) coords.add(Triple(3, r * 16 + 16, c * 20 + 20))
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
            val t = when (g) {
                0, 16 -> 1
                else -> 1 + (g % 16)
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
            delay(320L)
            for (idx in pickOrder) {
                if (!isActive || !isDemoMode) return@launch
                onTileTouched("demo-$idx")
                delay(135L)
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
        val remCounts = IntArray(17)
        val openCounts = IntArray(17)
        for (i in blocks.indices) {
            if (i in removed.indices && removed[i]) continue
            val t = blocks[i].type
            if (t in 1..16) {
                remCounts[t]++
                var isOpen = true
                if (i in covers.indices) {
                    for (c in covers[i]) {
                        if (c in removed.indices && !removed[c]) {
                            isOpen = false
                            break
                        }
                    }
                }
                if (isOpen) openCounts[t]++
            }
        }
        _snapshot.value = LiveBoardSnapshot(
            version = ++versionSeq,
            isDemo = isDemoMode,
            stageBadge = stageBadge,
            stageTitle = stageTitle,
            blocks = blocks,
            tileWRow = 16,
            tileHCol = 20,
            covers = covers,
            coveredBy = coveredBy,
            removed = removed.clone(),
            remByType = remCounts,
            openByType = openCounts,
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
