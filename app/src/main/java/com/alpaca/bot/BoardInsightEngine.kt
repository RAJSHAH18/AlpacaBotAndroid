package com.alpaca.bot

import kotlin.math.abs

data class BoardLiveInsight(
    val openCount: Int = 0,
    val hiddenCount: Int = 0,
    val activeLayers: Int = 0,
    val readyMatchTypes: List<Int> = emptyList(),
    val traySafetyLevel: Int = 0,     // 0=Safe (Mint), 1=Tight (Amber), 2=Careful (Crimson)
    val headline: String = "Tap ▶ Demo or start a match to inspect live boards"
)

data class StoryTileRef(
    val blockIdx: Int,
    val tileType: Int,
    val layer: Int,
    val relation: String,    // "TOP", "1ST", "2ND", "3RD"
    val unlocksDirectly: Boolean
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
    val sentence1: String,       // Plain-English Sentence 1: What it is & current status
    val sentence2: String,       // Plain-English Sentence 2: What happens next & why it matters
    val blockingTiles: List<StoryTileRef>,
    val layer1Tiles: List<StoryTileRef>,
    val layer2Tiles: List<StoryTileRef>,
    val layer3Tiles: List<StoryTileRef>
)

/**
 * Dedicated Layman-Friendly Board Intelligence & Interactive Tile Story Engine.
 * Turns raw tile topology into crystal-clear 2-sentence everyday explanations and
 * clickable tile chains anyone can understand instantly.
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
            if (openT > 0 && (openT + trayCnt[t] >= 3)) {
                ready.add(t)
            }
        }

        val traySize = snap.trayTypes.size
        val safetyLvl = when {
            traySize >= 6 -> 2
            traySize >= 4 -> 1
            else -> 0
        }
        val safetyWord = when (safetyLvl) {
            2 -> "Tray Tight ($traySize/7)"
            1 -> "Tray $traySize/7"
            else -> "Tray Safe ($traySize/7)"
        }

        val totalRem = openCnt + hiddenCnt
        val headline = when {
            totalRem == 0 -> "🏆 Board Cleared! Tap ▶ Replay to watch again"
            ready.isNotEmpty() -> {
                val names = ready.take(2).joinToString(", ") { BoardTileRenderer.typeName(it) }
                val extra = if (ready.size > 2) " +${ready.size - 2}" else ""
                "✨ ${ready.size} Match${if (ready.size == 1) "" else "es"} Ready ($names$extra) • $openCnt Open • $safetyWord"
            }
            snap.diamondCharge >= 4 -> "💎 Hot Time Almost Full (${snap.diamondCharge}/5) • $openCnt Open • $safetyWord"
            else -> "Digging Layers • $openCnt Open, $hiddenCnt Hidden • ${maxActLayer + 1} Floors • $safetyWord"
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

    /**
     * Generates a rich, plain-English 2-sentence interactive layman report for any tapped tile!
     */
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

        // Full BFS underneath to build clickable 1st / 2nd / 3rd layer chains + exact hidden count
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

        val remType = if (ts < snap.remByType.size) snap.remByType[ts] else 0
        val openType = if (ts < snap.openByType.size) snap.openByType[ts] else 0
        val inTrayType = snap.trayTypes.count { BoardTileRenderer.typeSlot(it) == ts }
        val statusBadge = if (isOpen) "Ready to Pick ✓" else "Blocked by ${blockers.size} 🔒"

        // Sentence 1: Crystal-clear everyday explanation of what this tile is right now!
        val sentence1 = if (isOpen) {
            when {
                inTrayType >= 2 ->
                    "This $nm is open on top right now — you already have 2 ${nm}s waiting in your Hand Tray, so picking it clears all 3 immediately!"
                inTrayType == 1 && openType >= 2 ->
                    "This $nm is open on top — with 1 $nm already in your tray and ${openType - 1} more open on the board, a match of 3 is ready."
                openType >= 3 ->
                    "This $nm is completely open on top, and $openType ${nm}s are open right now so you can clear a full set of 3."
                ts == 1 ->
                    "This Diamond is open on top ($remType Diamonds left) — matching 3 Diamonds charges your Hot Time bar (${snap.diamondCharge}/5)."
                else ->
                    "This $nm is completely open and ready to pick — there are $remType ${nm}s left on the board ($openType open right now)."
            }
        } else {
            val blockerNames = blockers.take(2).joinToString(" & ") { BoardTileRenderer.typeName(it.tileType) }
            val more = if (blockers.size > 2) " +${blockers.size - 2} more" else ""
            "This $nm is locked underneath $blockerNames$more (glowing red on the board) — clear ${if (blockers.size == 1) "that tile" else "those tiles"} on top first to unlock it."
        }

        // Sentence 2: Crystal-clear everyday explanation of what happens underneath / why it matters!
        val directUnlocks = l1.filter { it.unlocksDirectly }
        val sentence2 = when {
            maxDep == 0 ->
                "It sits on the bottom floor with nothing hiding underneath it, so picking it clears this spot completely."
            directUnlocks.isNotEmpty() -> {
                val uNames = directUnlocks.take(2).joinToString(" & ") { BoardTileRenderer.typeName(it.tileType) }
                val uMore = if (directUnlocks.size > 2) " +${directUnlocks.size - 2} more" else ""
                val stackNote = if (maxDep > 1) " inside a $maxDep-layer stack ($totalHidden tiles hidden below)" else ""
                "Clearing it immediately frees $uNames$uMore right underneath$stackNote — tap any chip below to inspect what's hidden!"
            }
            else -> {
                val cNames = l1.take(2).joinToString(" & ") { BoardTileRenderer.typeName(it.tileType) }
                "It covers $cNames below (part of a $maxDep-layer stack with $totalHidden tiles hidden) — those tiles also have another neighbor resting on them."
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
            layer3Tiles = l3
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

    /**
     * Exact same-spot stack counter + occlusion culling mask for 1:1 Crystal Game View:
     * marks tiles hidden directly behind a higher tile on the exact same (row, col) spot so
     * 1:1 view never piles muddy overlapping shadows under tall stacks!
     */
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
                    if (bj.layer < bi.layer) {
                        beneath++
                    } else if (bj.layer > bi.layer) {
                        outExactOccluded[i] = true
                    }
                }
            }
            outCounts[i] = 1 + beneath
        }
    }
}
