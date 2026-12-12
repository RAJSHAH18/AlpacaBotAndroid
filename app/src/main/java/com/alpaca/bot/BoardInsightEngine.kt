package com.alpaca.bot

import kotlin.math.abs
import kotlin.math.hypot

data class BoardLiveInsight(
    val openCount: Int = 0,
    val hiddenCount: Int = 0,
    val activeLayers: Int = 0,
    val readyMatchTypes: List<Int> = emptyList(),
    val traySafetyLevel: Int = 0,     // 0=Safe (Emerald), 1=Tight (Amber), 2=Careful (Crimson)
    val headline: String = "Tap ▶ Demo or start a match — then tap any tile to see behind it"
)

data class StoryTileRef(
    val blockIdx: Int,
    val tileType: Int,
    val layer: Int,
    val relation: String,    // "TOP", "1ST", "2ND", "3RD"
    val unlocksDirectly: Boolean
)

data class NearestMatchRef(
    val blockIdx: Int,
    val tileType: Int,
    val layer: Int,
    val isOpen: Boolean,
    val blockerCount: Int,
    val distUnits: Float
)

data class TileStoryReport(
    val blockIdx: Int,
    val tileType: Int,
    val tileName: String,
    val emojiTitle: String,
    val layer: Int,
    val isOpen: Boolean,
    val statusBadge: String,
    val remainingOfType: Int,
    val openOfType: Int,
    val inTrayOfType: Int,
    val totalLayersBehind: Int,
    val totalTilesHiddenBehind: Int,
    val sentence1: String,
    val sentence2: String,
    val blockingTiles: List<StoryTileRef>,
    val layer1Tiles: List<StoryTileRef>,
    val layer2Tiles: List<StoryTileRef>,
    val layer3Tiles: List<StoryTileRef>,
    val nearestSameType: List<NearestMatchRef>
)

/**
 * Dedicated Layman-Friendly Board Intelligence Engine (v5.8).
 * For any tapped tile, computes:
 *  1) Local X-Ray stack underneath (1st / 2nd / 3rd hidden tiles + blockers on top)
 *  2) Nearest Matching Same-Type tiles on the board (Open first, then closest Locked)
 *  3) Ultra-simple 2-sentence everyday explanation anyone can understand in 2 seconds!
 */
object BoardInsightEngine {

    fun computeLiveInsight(snap: LiveBoardSnapshot): BoardLiveInsight {
        val n = snap.blocks.size
        if (n == 0) return BoardLiveInsight()

        var openCnt = 0
        var hiddenCnt = 0
        var maxActLayer = -1
        for (i in 0 until n) {
            if (i in snap.removed.indices && snap.removed[i]) continue
            val b = snap.blocks[i]
            if (b.layer > maxActLayer) maxActLayer = b.layer
            if (isOpenNow(snap, i)) openCnt++ else hiddenCnt++
        }

        val trayCnt = IntArray(17)
        for (t in snap.trayTypes) {
            val ts = BoardTileRenderer.typeSlot(t)
            if (ts in 1..16) trayCnt[ts]++
        }

        val ready = ArrayList<Int>(4)
        for (t in 1..16) {
            val openT = if (t < snap.openByType.size) snap.openByType[t] else 0
            if (openT > 0 && (openT + trayCnt[t] >= 3)) ready.add(t)
        }

        val traySize = snap.trayTypes.size
        val safetyLvl = when {
            traySize >= 6 -> 2
            traySize >= 4 -> 1
            else -> 0
        }

        val totalRem = openCnt + hiddenCnt
        val headline = when {
            totalRem == 0 -> "🏆 Board Cleared! Tap ▶ Replay to watch again"
            ready.isNotEmpty() -> {
                val names = ready.take(2).joinToString(", ") { BoardTileRenderer.typeName(it) }
                val extra = if (ready.size > 2) " +${ready.size - 2}" else ""
                "✨ ${ready.size} Set${if (ready.size == 1) "" else "s"} Ready ($names$extra) • $openCnt On Top • $hiddenCnt Hidden"
            }
            snap.diamondCharge >= 4 -> "💎 Hot Time Almost Full (${snap.diamondCharge}/5) • $openCnt On Top"
            else -> "$openCnt Ready on Top • $hiddenCnt Hidden Underneath • ${maxActLayer + 1} Layers"
        }

        return BoardLiveInsight(
            openCount = openCnt,
            hiddenCount = hiddenCnt,
            activeLayers = (maxActLayer + 1).coerceAtLeast(0),
            readyMatchTypes = ready,
            traySafetyLevel = safetyLvl,
            headline = headline
        )
    }

    fun buildTileStory(snap: LiveBoardSnapshot, rootIdx: Int): TileStoryReport? {
        val n = snap.blocks.size
        if (rootIdx !in 0 until n) return null
        if (rootIdx in snap.removed.indices && snap.removed[rootIdx]) return null

        val b = snap.blocks[rootIdx]
        val ts = BoardTileRenderer.typeSlot(b.type)
        val nm = BoardTileRenderer.typeName(ts)
        val emojiTitle = BoardTileRenderer.typeEmojiLabel(ts)

        val blockers = ArrayList<StoryTileRef>()
        val rawCov = snap.covers.getOrNull(rootIdx)
        if (rawCov != null) {
            for (up in rawCov) {
                if (up in 0 until n && !(up in snap.removed.indices && snap.removed[up])) {
                    blockers.add(StoryTileRef(up, snap.blocks[up].type, snap.blocks[up].layer, "TOP", false))
                }
            }
        }
        val isOpen = blockers.isEmpty()

        // BFS underneath to build exact Local X-Ray hidden chain
        val visited = BooleanArray(n)
        val qIdx = IntArray(n)
        val qDep = IntArray(n)
        var head = 0
        var tail = 0
        visited[rootIdx] = true
        qIdx[tail] = rootIdx
        qDep[tail] = 0
        tail++

        val l1 = ArrayList<StoryTileRef>()
        val l2 = ArrayList<StoryTileRef>()
        val l3 = ArrayList<StoryTileRef>()
        var maxDep = 0
        var totalHidden = 0

        while (head < tail) {
            val cur = qIdx[head]
            val dep = qDep[head]
            head++
            val children = snap.coveredBy.getOrNull(cur) ?: continue
            for (ch in children) {
                if (ch !in 0 until n || visited[ch]) continue
                if (ch in snap.removed.indices && snap.removed[ch]) continue
                visited[ch] = true
                val nd = dep + 1
                totalHidden++
                if (nd > maxDep) maxDep = nd
                val covCnt = countLiveCovers(snap, ch)
                when (nd) {
                    1 -> l1.add(StoryTileRef(ch, snap.blocks[ch].type, snap.blocks[ch].layer, "1ST", covCnt <= 1))
                    2 -> l2.add(StoryTileRef(ch, snap.blocks[ch].type, snap.blocks[ch].layer, "2ND", false))
                    3 -> l3.add(StoryTileRef(ch, snap.blocks[ch].type, snap.blocks[ch].layer, "3RD", false))
                }
                qIdx[tail] = ch
                qDep[tail] = nd
                tail++
            }
        }

        // Compute Nearest Matching Same-Type Tiles across the live board!
        val sameMatches = ArrayList<NearestMatchRef>()
        val rx = b.row * 5.0f
        val ry = b.col * 4.5f
        for (j in 0 until n) {
            if (j == rootIdx) continue
            if (j in snap.removed.indices && snap.removed[j]) continue
            val bj = snap.blocks[j]
            if (BoardTileRenderer.typeSlot(bj.type) != ts) continue
            val bCov = countLiveCovers(snap, j)
            val dist = hypot((bj.row * 5.0f - rx).toDouble(), (bj.col * 4.5f - ry).toDouble()).toFloat()
            sameMatches.add(
                NearestMatchRef(
                    blockIdx = j,
                    tileType = ts,
                    layer = bj.layer,
                    isOpen = (bCov == 0),
                    blockerCount = bCov,
                    distUnits = dist
                )
            )
        }
        sameMatches.sortWith(
            compareByDescending<NearestMatchRef> { it.isOpen }
                .thenBy { it.blockerCount }
                .thenBy { it.distUnits }
        )

        val remType = if (ts < snap.remByType.size) snap.remByType[ts] else 0
        val openType = if (ts < snap.openByType.size) snap.openByType[ts] else 0
        val inTrayType = snap.trayTypes.count { BoardTileRenderer.typeSlot(it) == ts }
        val statusBadge = if (isOpen) "On Top (Ready ✓)" else "Blocked by ${blockers.size} 🔒"

        val sentence1 = if (isOpen) {
            when {
                inTrayType >= 2 ->
                    "This $nm is on top right now — you already have 2 in your tray, so picking it clears all 3!"
                sameMatches.count { it.isOpen } >= 2 ->
                    "This $nm is on top and ready — blue lines point to the nearest matching ${nm}s you can pick right now."
                sameMatches.isNotEmpty() -> {
                    val firstM = sameMatches[0]
                    val nearDesc = if (firstM.isOpen) "1 more is open nearby" else "the nearest match is under ${firstM.blockerCount} tile${if (firstM.blockerCount == 1) "" else "s"}"
                    "This $nm is on top ($remType left total) — $nearDesc (shown with the blue dashed line)."
                }
                else ->
                    "This $nm is open on top ($remType left on the board)."
            }
        } else {
            val blockerNames = blockers.take(2).joinToString(" & ") { BoardTileRenderer.typeName(it.tileType) }
            "This $nm is hidden under $blockerNames (red border) — clear the top tile${if (blockers.size == 1) "" else "s"} first to reach it."
        }

        val sentence2 = when {
            maxDep == 0 ->
                "Nothing is hiding behind this tile — it sits right on the bottom layer."
            else -> {
                val u1 = l1.take(2).joinToString(" & ") { BoardTileRenderer.typeName(it.tileType) }
                val more = if (l1.size > 2) " +${l1.size - 2}" else ""
                val deepStr = if (maxDep > 1) " ($maxDep layers deep, $totalHidden hidden behind)" else ""
                "X-Ray peek: $u1$more is hiding right behind it$deepStr — tap any chip below to jump straight there!"
            }
        }

        return TileStoryReport(
            blockIdx = rootIdx,
            tileType = ts,
            tileName = nm,
            emojiTitle = emojiTitle,
            layer = b.layer,
            isOpen = isOpen,
            statusBadge = statusBadge,
            remainingOfType = remType,
            openOfType = openType,
            inTrayOfType = inTrayType,
            totalLayersBehind = maxDep,
            totalTilesHiddenBehind = totalHidden,
            sentence1 = sentence1,
            sentence2 = sentence2,
            blockingTiles = blockers,
            layer1Tiles = l1,
            layer2Tiles = l2,
            layer3Tiles = l3,
            nearestSameType = sameMatches.take(4)
        )
    }

    private fun isOpenNow(snap: LiveBoardSnapshot, idx: Int): Boolean {
        val cov = snap.covers.getOrNull(idx) ?: return true
        for (c in cov) {
            if (c in snap.removed.indices && !snap.removed[c]) return false
        }
        return true
    }

    private fun countLiveCovers(snap: LiveBoardSnapshot, idx: Int): Int {
        val cov = snap.covers.getOrNull(idx) ?: return 0
        var cnt = 0
        for (c in cov) {
            if (c in snap.removed.indices && !snap.removed[c]) cnt++
        }
        return cnt
    }

    fun computeDirectStackInfo(snap: LiveBoardSnapshot, outCounts: IntArray, outExactOccluded: BooleanArray) {
        val n = snap.blocks.size
        val lim = minOf(n, minOf(outCounts.size, outExactOccluded.size))
        for (i in 0 until lim) {
            outCounts[i] = 1
            outExactOccluded[i] = false
        }
        for (i in 0 until lim) {
            if (i in snap.removed.indices && snap.removed[i]) continue
            val bi = snap.blocks[i]
            var beneath = 0
            for (j in 0 until lim) {
                if (i == j) continue
                if (j in snap.removed.indices && snap.removed[j]) continue
                val bj = snap.blocks[j]
                if (abs(bj.row - bi.row) <= 2 && abs(bj.col - bi.col) <= 2) {
                    if (bj.layer < bi.layer) beneath++
                    else if (bj.layer > bi.layer) outExactOccluded[i] = true
                }
            }
            outCounts[i] = 1 + beneath
        }
    }
}
