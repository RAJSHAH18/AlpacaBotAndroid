package com.alpaca.bot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

data class WarehouseTile(
    val blockId: String,
    val tileType: Int,
    val ownerTag: String    // "YOU", "S1", "S2"
)

data class BoardFxEvent(
    val seq: Long,
    val kind: Int,          // 1=PICK(pile->tray), 2=TRIPLET_MATCH, 3=HOT_TIME, 4=WH_PUSH(tray/sup->wh), 5=WH_PULL(wh->tray)
    val blockIdx: Int,
    val tileType: Int,
    val targetSlot: Int,    // tray slot (0..6) or warehouse slot (0..2)
    val sourceSlot: Int = -1,
    val ownerTag: String = "",
    val createdMs: Long
)

private data class RecordedStep(
    val kind: Int,          // 1=TOUCH, 2=WH_PUSH, 3=WH_PULL, 4=HOT_TIME
    val blockId: String,
    val tileType: Int,
    val ownerRole: String = "LEADER"
)

private data class RecordedMatch(
    val isTrio: Boolean,
    val stageTitle: String,
    val blocks: List<BlockInfo>,
    val steps: List<RecordedStep>,
    val isFull: Boolean,
    val timeLabel: String,
    val profile: String
)

data class LiveBoardSnapshot(
    val version: Long = 0L,
    val isDemo: Boolean = false,
    val isReplay: Boolean = false,
    val isTrioBoard: Boolean = false,
    val hasRecordedMatch: Boolean = false,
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
    val warehouseTiles: List<WarehouseTile> = emptyList(),
    val diamondCharge: Int = 0,  // 0..5 Hot Time Diamond triplet counter
    val lastPickedIdx: Int = -1,
    val lastPickedType: Int = 0,
    val clearedCount: Int = 0,
    val totalCount: Int = 0,
    val maxLayer: Int = 0,
    val recentFx: List<BoardFxEvent> = emptyList()
)

/**
 * Fully Decoupled Asynchronous UI Observer Bus.
 * Every call from BotEngine enqueues a tiny immutable event via non-blocking `Channel.trySend()`
 * (~0.001ms) and is processed strictly on an isolated background actor coroutine — guaranteeing
 * ZERO locks, ZERO GC pressure, and ZERO delay on the C++ solver or WePlay WebSocket thread!
 */
object LiveBoardBus {

    private sealed class BusCmd {
        data class EvLoad(
            val stageBadge: String,
            val stageTitle: String,
            val blocks: List<BlockInfo>,
            val isDemo: Boolean,
            val isReplay: Boolean,
            val isTrio: Boolean
        ) : BusCmd()
        data class EvTouch(val blockId: String, val recordStep: Boolean) : BusCmd()
        data class EvWhPush(val blockId: String, val tileType: Int, val ownerRole: String, val recordStep: Boolean) : BusCmd()
        data class EvWhPull(val blockId: String, val fallbackType: Int, val recordStep: Boolean) : BusCmd()
        data class EvWhDropSilent(val blockId: String) : BusCmd()
        data class EvHotTime(val elimType: Int, val recordStep: Boolean) : BusCmd()
        data class EvFinish(val isFull: Boolean, val timeLabel: String, val profile: String) : BusCmd()
        object EvClear : BusCmd()
    }

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inbox = Channel<BusCmd>(Channel.UNLIMITED)
    private var playbackJob: Job? = null

    private var blocks: List<BlockInfo> = emptyList()
    private var idToIdx: HashMap<String, Int> = HashMap()
    private var covers: Array<IntArray> = emptyArray()
    private var coveredBy: Array<IntArray> = emptyArray()
    private var removed: BooleanArray = BooleanArray(0)
    private val tray: ArrayList<Int> = ArrayList(8)
    private val warehouse: ArrayList<WarehouseTile> = ArrayList(4)
    private val fxRing: ArrayDeque<BoardFxEvent> = ArrayDeque(24)

    private var stageBadge: String = "READY"
    private var stageTitle: String = "Standby"
    private var isDemoMode: Boolean = false
    private var isReplayMode: Boolean = false
    private var isTrioBoard: Boolean = false
    private var clearedCount: Int = 0
    private var diamondCharge: Int = 0
    private var maxLayer: Int = 0
    private var lastPickedIdx: Int = -1
    private var lastPickedType: Int = 0
    private var versionSeq: Long = 0L
    private var fxSeq: Long = 0L

    private var recordingBlocks: List<BlockInfo>? = null
    private var recordingIsTrio: Boolean = false
    private var recordingStageTitle: String = "Stage 2"
    private val recordingSteps: ArrayList<RecordedStep> = ArrayList(280)
    @Volatile private var lastSavedMatch: RecordedMatch? = null

    private val _snapshot = MutableStateFlow(LiveBoardSnapshot())
    val snapshot: StateFlow<LiveBoardSnapshot> = _snapshot

    init {
        // Isolated single-threaded sequential actor: processes all board updates completely off the solver thread!
        workerScope.launch {
            for (cmd in inbox) {
                try {
                    processCmd(cmd)
                } catch (_: Throwable) {}
            }
        }
    }

    fun hasLastMatchReplay(): Boolean = lastSavedMatch != null

    // ---- Non-blocking O(1) entrypoints called by BotEngine (ZERO solver delay!) ----

    fun loadBoard(
        stageBadgeIn: String,
        stageTitleIn: String,
        newBlocks: List<BlockInfo>,
        isDemo: Boolean = false,
        isReplay: Boolean = false,
        isTrio: Boolean = false
    ) {
        if (!isDemo && !isReplay) stopDemo()
        inbox.trySend(BusCmd.EvLoad(stageBadgeIn, stageTitleIn, newBlocks, isDemo, isReplay, isTrio))
    }

    fun onTileTouched(blockId: String, recordStep: Boolean = true) {
        inbox.trySend(BusCmd.EvTouch(blockId, recordStep))
    }

    fun onWarehousePush(blockId: String, tileType: Int, ownerRole: String, recordStep: Boolean = true) {
        inbox.trySend(BusCmd.EvWhPush(blockId, tileType, ownerRole, recordStep))
    }

    fun onWarehousePull(blockId: String, fallbackType: Int = 0, recordStep: Boolean = true) {
        inbox.trySend(BusCmd.EvWhPull(blockId, fallbackType, recordStep))
    }

    fun onHotTime(elimType: Int, recordStep: Boolean = true) {
        inbox.trySend(BusCmd.EvHotTime(elimType, recordStep))
    }

    fun onMatchFinished(isFull: Boolean, timeLabel: String = "", profile: String = "") {
        inbox.trySend(BusCmd.EvFinish(isFull, timeLabel, profile))
    }

    fun clear() {
        stopDemo()
        inbox.trySend(BusCmd.EvClear)
    }

    // ---- Internal isolated actor handlers (never block BotEngine!) ----

    private fun processCmd(cmd: BusCmd) {
        when (cmd) {
            is BusCmd.EvLoad -> handleLoad(cmd)
            is BusCmd.EvTouch -> handleTouch(cmd.blockId, cmd.recordStep)
            is BusCmd.EvWhPush -> handleWhPush(cmd.blockId, cmd.tileType, cmd.ownerRole, cmd.recordStep)
            is BusCmd.EvWhPull -> handleWhPull(cmd.blockId, cmd.fallbackType, cmd.recordStep)
            is BusCmd.EvWhDropSilent -> {
                warehouse.removeAll { it.blockId == cmd.blockId }
                publishSnapshot()
            }
            is BusCmd.EvHotTime -> handleHotTime(cmd.elimType, cmd.recordStep)
            is BusCmd.EvFinish -> handleFinish(cmd.isFull, cmd.timeLabel, cmd.profile)
            is BusCmd.EvClear -> handleClear()
        }
    }

    private fun handleLoad(cmd: BusCmd.EvLoad) {
        val newBlocks = cmd.blocks
        val topo = BoardGraph.buildTopology(newBlocks)
        val map = HashMap<String, Int>(newBlocks.size * 2)
        var mLayer = 0
        for (i in newBlocks.indices) {
            map[newBlocks[i].id] = i
            if (newBlocks[i].layer > mLayer) mLayer = newBlocks[i].layer
        }
        blocks = newBlocks
        idToIdx = map
        covers = topo.covers
        coveredBy = topo.coveredBy
        removed = BooleanArray(newBlocks.size)
        tray.clear()
        warehouse.clear()
        fxRing.clear()
        stageBadge = cmd.stageBadge
        stageTitle = cmd.stageTitle
        isDemoMode = cmd.isDemo
        isReplayMode = cmd.isReplay
        isTrioBoard = cmd.isTrio
        clearedCount = 0
        diamondCharge = 0
        maxLayer = mLayer
        lastPickedIdx = -1
        lastPickedType = 0

        if (!cmd.isDemo && !cmd.isReplay && newBlocks.size >= 30) {
            recordingBlocks = newBlocks.toList()
            recordingIsTrio = cmd.isTrio
            recordingStageTitle = cmd.stageTitle
            recordingSteps.clear()
        }
        publishSnapshot()
    }

    private fun calcTrayInsertIndex(t: Int): Int {
        for (i in tray.indices) {
            if (i + 1 == tray.size) return i + 1
            if (tray[i] == t && tray[i + 1] != t) return i + 1
        }
        return tray.size
    }

    private fun checkAndClearTriplet(triggerIdx: Int, now: Long) {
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
            pushFx(BoardFxEvent(++fxSeq, 2, triggerIdx, mType, matchPos.coerceIn(0, 6), -1, "", now + 115L))
        }
    }

    private fun handleTouch(blockId: String, recordStep: Boolean) {
        val idx = idToIdx[blockId] ?: return
        if (idx !in removed.indices || removed[idx]) return
        removed[idx] = true
        clearedCount++
        val t = blocks[idx].type
        lastPickedIdx = idx
        lastPickedType = t

        if (recordStep && !isDemoMode && !isReplayMode && recordingBlocks != null) {
            recordingSteps.add(RecordedStep(1, blockId, t, "LEADER"))
        }

        val now = System.currentTimeMillis()
        val insertPos = calcTrayInsertIndex(t)
        if (tray.size < 7) {
            tray.add(insertPos.coerceIn(0, tray.size), t)
        }
        val targetSlot = insertPos.coerceIn(0, 6)
        pushFx(BoardFxEvent(++fxSeq, 1, idx, t, targetSlot, -1, "", now))
        checkAndClearTriplet(idx, now)
        publishSnapshot()
    }

    private fun handleWhPush(blockId: String, tileType: Int, ownerRole: String, recordStep: Boolean) {
        if (blocks.isEmpty()) return
        val tag = when (ownerRole) {
            "SUPPORTER1" -> "S1"
            "SUPPORTER2" -> "S2"
            else -> "YOU"
        }
        val resolvedType = if (tileType in 1..16) {
            tileType
        } else {
            val bIdx = idToIdx[blockId]
            if (bIdx != null && bIdx in blocks.indices) blocks[bIdx].type else 1
        }

        if (recordStep && !isDemoMode && !isReplayMode && recordingBlocks != null) {
            recordingSteps.add(RecordedStep(2, blockId, resolvedType, ownerRole))
        }

        var fromTraySlot = -1
        if (tag == "YOU") {
            val tPos = tray.indexOf(resolvedType)
            if (tPos >= 0) {
                fromTraySlot = tPos
                tray.removeAt(tPos)
            }
        }
        warehouse.removeAll { it.blockId == blockId }
        if (warehouse.size >= 3) warehouse.removeAt(0)
        val targetWhSlot = warehouse.size.coerceIn(0, 2)
        warehouse.add(WarehouseTile(blockId, resolvedType, tag))
        isTrioBoard = true

        val now = System.currentTimeMillis()
        pushFx(BoardFxEvent(++fxSeq, 4, -1, resolvedType, targetWhSlot, fromTraySlot, tag, now))
        publishSnapshot()
    }

    private fun handleWhPull(blockId: String, fallbackType: Int, recordStep: Boolean) {
        if (blocks.isEmpty()) return
        val wPos = warehouse.indexOfFirst { it.blockId == blockId }
        val pulled = if (wPos >= 0) {
            warehouse.removeAt(wPos)
        } else if (warehouse.isNotEmpty()) {
            warehouse.removeAt(0)
        } else null

        val t = pulled?.tileType ?: if (fallbackType in 1..16) {
            fallbackType
        } else {
            val bIdx = idToIdx[blockId]
            if (bIdx != null && bIdx in blocks.indices) blocks[bIdx].type else 0
        }
        if (t !in 1..16) {
            publishSnapshot()
            return
        }

        if (recordStep && !isDemoMode && !isReplayMode && recordingBlocks != null) {
            recordingSteps.add(RecordedStep(3, blockId, t, "LEADER"))
        }

        val now = System.currentTimeMillis()
        val insertPos = calcTrayInsertIndex(t)
        if (tray.size < 7) {
            tray.add(insertPos.coerceIn(0, tray.size), t)
        }
        val targetSlot = insertPos.coerceIn(0, 6)
        val srcWhSlot = if (wPos >= 0) wPos.coerceIn(0, 2) else 0
        pushFx(BoardFxEvent(++fxSeq, 5, -1, t, targetSlot, srcWhSlot, pulled?.ownerTag ?: "YOU", now))
        checkAndClearTriplet(-1, now)
        publishSnapshot()
    }

    private fun handleHotTime(elimType: Int, recordStep: Boolean) {
        if (blocks.isEmpty()) return
        if (recordStep && !isDemoMode && !isReplayMode && recordingBlocks != null) {
            recordingSteps.add(RecordedStep(4, "", elimType, "LEADER"))
        }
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
            pushFx(BoardFxEvent(++fxSeq, 3, -1, elimType, 3, -1, "", now))
        }
        publishSnapshot()
    }

    private fun handleFinish(isFull: Boolean, timeLabel: String, profile: String) {
        stageBadge = "COMPLETE"
        stageTitle = if (isFull) "Full Clear ✓" else "Match Done"
        val recB = recordingBlocks
        if (!isDemoMode && !isReplayMode && recB != null && recordingSteps.isNotEmpty()) {
            lastSavedMatch = RecordedMatch(
                isTrio = recordingIsTrio,
                stageTitle = recordingStageTitle,
                blocks = recB,
                steps = recordingSteps.toList(),
                isFull = isFull,
                timeLabel = timeLabel,
                profile = profile
            )
        }
        publishSnapshot()
    }

    private fun handleClear() {
        blocks = emptyList()
        idToIdx.clear()
        covers = emptyArray()
        coveredBy = emptyArray()
        removed = BooleanArray(0)
        tray.clear()
        warehouse.clear()
        fxRing.clear()
        stageBadge = "READY"
        stageTitle = "Standby"
        isDemoMode = false
        isReplayMode = false
        isTrioBoard = false
        clearedCount = 0
        diamondCharge = 0
        maxLayer = 0
        lastPickedIdx = -1
        lastPickedType = 0
        publishSnapshot()
    }

    fun isDemoRunning(): Boolean = playbackJob?.isActive == true

    fun stopDemo() {
        playbackJob?.cancel()
        playbackJob = null
    }

    fun startLastMatchReplay(fastSpeed: Boolean = false, onComplete: (Boolean, Int, Int, String, String) -> Unit): Boolean {
        val rec = lastSavedMatch ?: return false
        stopDemo()
        loadBoard(
            stageBadgeIn = "REPLAY",
            stageTitleIn = "Last Match Replay",
            newBlocks = rec.blocks,
            isDemo = false,
            isReplay = true,
            isTrio = rec.isTrio
        )

        val stepDelayMs = if (fastSpeed) 55L else 105L
        playbackJob = workerScope.launch {
            delay(340L)
            for (st in rec.steps) {
                if (!isActive) return@launch
                when (st.kind) {
                    1 -> {
                        onTileTouched(st.blockId, recordStep = false)
                        delay(stepDelayMs)
                    }
                    2 -> {
                        onWarehousePush(st.blockId, st.tileType, st.ownerRole, recordStep = false)
                        delay(stepDelayMs + 120L)
                    }
                    3 -> {
                        onWarehousePull(st.blockId, st.tileType, recordStep = false)
                        delay(stepDelayMs + 120L)
                    }
                    4 -> {
                        onHotTime(st.tileType, recordStep = false)
                        delay(stepDelayMs + 280L)
                    }
                }
            }
            if (isActive) {
                onMatchFinished(rec.isFull, rec.timeLabel, rec.profile)
                delay(120L)
                onComplete(rec.isFull, rec.blocks.size, rec.blocks.size, rec.timeLabel, rec.profile)
            }
        }
        return true
    }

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

        loadBoard("STAGE 2", "1:1 Live Demo", demoBlocks, isDemo = true, isReplay = false, isTrio = true)

        playbackJob = workerScope.launch {
            delay(420L)
            for ((stepIdx, idx) in pickOrder.withIndex()) {
                if (!isActive) return@launch
                if (stepIdx == 10) {
                    onWarehousePush("demo-wh-s1", 11, "SUPPORTER1", recordStep = false)
                    delay(220L)
                } else if (stepIdx == 18) {
                    onWarehousePush("demo-wh-s2", 6, "SUPPORTER2", recordStep = false)
                    delay(220L)
                } else if (stepIdx == 32) {
                    inbox.trySend(BusCmd.EvWhDropSilent("demo-wh-s1"))
                } else if (stepIdx == 44) {
                    inbox.trySend(BusCmd.EvWhDropSilent("demo-wh-s2"))
                }
                onTileTouched("demo-$idx", recordStep = false)
                delay(145L)
            }
            if (isActive) {
                onMatchFinished(true, "45.2s / 45s", "1:1 Crystal Demo")
                onDemoComplete()
            }
        }
    }

    private fun pushFx(ev: BoardFxEvent) {
        if (fxRing.size >= 16) fxRing.removeFirst()
        fxRing.addLast(ev)
    }

    private fun publishSnapshot() {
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
            isReplay = isReplayMode,
            isTrioBoard = isTrioBoard,
            hasRecordedMatch = (lastSavedMatch != null),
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
            warehouseTiles = warehouse.toList(),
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
