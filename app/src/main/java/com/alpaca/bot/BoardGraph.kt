package com.alpaca.bot

import org.json.JSONArray
import kotlin.math.abs

data class BlockInfo(
    val idx: Int,
    val id: String,
    val layer: Int,
    val row: Int,
    val col: Int,
    val type: Int,
    val state: Int
)

data class BoardTopology(
    val blocks: List<BlockInfo>,
    val tileH: Int,
    val tileW: Int,
    val covers: Array<IntArray>,
    val coveredBy: Array<IntArray>,
    val depthW: IntArray
)

data class LeaderSimState(
    val cleared: Int,
    val remIndices: Set<Int>,
    val trayIndices: List<Int>,
    val diamonds: Int,
    val banked: Int,
    val whIdx: Int,
    val valid: Boolean
)

data class SupporterHuntPlan(
    val totalCost: Int,
    val path: List<Int>,
    val targetIdx: Int,
    val targetType: Int,
    val targetBlockId: String,
    val needMatches: Int
)

object BoardGraph {

    private fun findBlocksArrayRecursive(node: Any?): JSONArray? {
        when (node) {
            is JSONArray -> {
                if (node.length() > 0) {
                    val first = node.optJSONObject(0)
                    if (first != null && first.has("id") && first.has("layer")) return node
                }
                for (i in 0 until node.length()) {
                    val res = findBlocksArrayRecursive(node.opt(i))
                    if (res != null) return res
                }
            }
            is org.json.JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val res = findBlocksArrayRecursive(node.opt(k))
                    if (res != null) return res
                }
            }
        }
        return null
    }

    fun extractBlocks(msg: org.json.JSONObject?, targetUid: Long): List<BlockInfo> {
        if (msg == null) return emptyList()
        val rawArr = msg.optJSONArray("pile_blocks") ?: findBlocksArrayRecursive(msg) ?: return emptyList()
        if (rawArr.length() == 0) return emptyList()

        val allParsed = ArrayList<BlockInfo>(rawArr.length())
        for (i in 0 until rawArr.length()) {
            val o = rawArr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            val t = o.optInt("type", -1)
            val st = o.optInt("state", 0)
            if (id.isEmpty() || t <= 0) continue
            if (!o.has("layer") || !o.has("row") || !o.has("col")) continue
            val layer = o.optInt("layer", 0)
            val row = o.optInt("row", 0)
            val col = o.optInt("col", 0)
            allParsed.add(BlockInfo(allParsed.size, id, layer, row, col, t, st))
        }
        if (allParsed.isEmpty()) return emptyList()

        val uidSuffix = "-$targetUid"
        val hasUidFormat = allParsed.take(5).any { it.id.contains('-') }
        val own = allParsed.filter { it.id.endsWith(uidSuffix) }
        val chosen = if (hasUidFormat) own else if (own.isNotEmpty()) own else allParsed
        return chosen.mapIndexed { idx, b -> b.copy(idx = idx) }
    }

    fun detectHitbox(blocks: List<BlockInfo>): Pair<Int, Int> {
        val n = blocks.size
        var tileH = 999999
        var tileW = 999999
        for (i in 0 until n) {
            val a = blocks[i]
            for (j in i + 1 until n) {
                val b = blocks[j]
                if (a.layer == b.layer) {
                    val dr = abs(a.row - b.row)
                    val dc = abs(a.col - b.col)
                    if (dc == 0 && dr in 1 until tileH) tileH = dr
                    if (dr == 0 && dc in 1 until tileW) tileW = dc
                }
            }
        }
        if (tileH > 22 && tileW <= 28) {
            for (i in 0 until n) {
                val a = blocks[i]
                for (j in i + 1 until n) {
                    val b = blocks[j]
                    if (a.layer == b.layer) {
                        val dr = abs(a.row - b.row)
                        val dc = abs(a.col - b.col)
                        if (dc < tileW && dr in 1 until tileH) tileH = dr
                    }
                }
            }
        }
        if (tileW > 24 && tileH <= 24) {
            for (i in 0 until n) {
                val a = blocks[i]
                for (j in i + 1 until n) {
                    val b = blocks[j]
                    if (a.layer == b.layer) {
                        val dr = abs(a.row - b.row)
                        val dc = abs(a.col - b.col)
                        if (dr < tileH && dc in 1 until tileW) tileW = dc
                    }
                }
            }
        }
        if (tileH > 22) {
            tileH = if (tileH < 100 && tileH % 2 == 0 && (tileH / 2) in 10..20) tileH / 2 else 16
        }
        if (tileH < 6) tileH = 16
        if (tileW > 24) {
            tileW = if (tileW < 100 && tileW % 2 == 0 && (tileW / 2) in 10..24) tileW / 2 else 20
        }
        if (tileW < 6) tileW = 20
        return tileH to tileW
    }

    fun buildTopology(blocks: List<BlockInfo>): BoardTopology {
        val (th, tw) = detectHitbox(blocks)
        val n = blocks.size
        val covLists = Array(n) { ArrayList<Int>(4) }
        val covByLists = Array(n) { ArrayList<Int>(4) }
        for (i in 0 until n) {
            val a = blocks[i]
            for (j in 0 until n) {
                if (i != j && a.layer > blocks[j].layer) {
                    val b = blocks[j]
                    if (abs(a.row - b.row) < th && abs(a.col - b.col) < tw) {
                        covLists[j].add(i)
                        covByLists[i].add(j)
                    }
                }
            }
        }
        val covers = Array(n) { covLists[it].toIntArray() }
        val coveredBy = Array(n) { covByLists[it].toIntArray() }
        val depthW = IntArray(n)
        for (i in 0 until n) {
            val seen = BooleanArray(n)
            val stack = ArrayDeque<Int>()
            for (c in coveredBy[i]) {
                if (!seen[c]) {
                    seen[c] = true
                    stack.addLast(c)
                }
            }
            var cnt = 0
            while (stack.isNotEmpty()) {
                val u = stack.removeLast()
                cnt++
                for (nxt in coveredBy[u]) {
                    if (!seen[nxt]) {
                        seen[nxt] = true
                        stack.addLast(nxt)
                    }
                }
            }
            depthW[i] = cnt
        }
        return BoardTopology(blocks, th, tw, covers, coveredBy, depthW)
    }

    fun simulateLeaderPrefix(
        topo: BoardTopology,
        moves: List<SolverMove>,
        limitSteps: Int = moves.size
    ): LeaderSimState {
        val n = topo.blocks.size
        val rem = BooleanArray(n)
        val tray = ArrayList<Int>(8)
        var whIdx = -1
        var diam = 0
        var banked = 0
        var valid = true
        val steps = limitSteps.coerceAtMost(moves.size)

        for (i in 0 until steps) {
            val m = moves[i]
            when (m.cmd) {
                150 -> {
                    val bi = m.value
                    if (bi !in 0 until n || rem[bi]) { valid = false; break }
                    for (c in topo.covers[bi]) {
                        if (!rem[c]) { valid = false; break }
                    }
                    if (!valid) break
                    rem[bi] = true
                    val mt = topo.blocks[bi].type
                    val same = tray.count { topo.blocks[it].type == mt }
                    if (same == 2) {
                        tray.removeAll { topo.blocks[it].type == mt }
                        if (mt == 1) diam++
                        if (whIdx < 0 && banked < 3) banked++
                    } else {
                        if (tray.size >= 6) { valid = false; break }
                        tray.add(bi)
                    }
                }
                16 -> {
                    val bi = m.value
                    if (whIdx >= 0 || banked < 3 || !tray.contains(bi)) { valid = false; break }
                    tray.remove(bi)
                    whIdx = bi
                    banked = 0
                }
                153 -> {
                    val bi = m.value
                    if (whIdx != bi || bi !in 0 until n) { valid = false; break }
                    val mt = topo.blocks[bi].type
                    val same = tray.count { topo.blocks[it].type == mt }
                    if (same == 2) {
                        tray.removeAll { topo.blocks[it].type == mt }
                        if (mt == 1) diam++
                    } else {
                        if (tray.size >= 6) { valid = false; break }
                        tray.add(bi)
                    }
                    whIdx = -1
                    banked = 0
                }
                21 -> {
                    val ht = m.value
                    for (j in 0 until n) {
                        if (!rem[j] && topo.blocks[j].type == ht) rem[j] = true
                    }
                    tray.clear()
                    diam = 0
                }
            }
        }

        val remSet = HashSet<Int>(n)
        for (j in 0 until n) if (rem[j]) remSet.add(j)
        return LeaderSimState(remSet.size, remSet, tray, diam, banked, whIdx, valid)
    }

    /**
     * Finds the shortest safe Supporter path to farm `needMatches` (3 for WH push unlock)
     * and uncover + pick up a block of `targetType` to push into the shared warehouse.
     */
    fun solveSupporterHunt(
        topo: BoardTopology,
        targetType: Int,
        alreadyRemoved: Set<Int>,
        startTray: List<Int>,
        needMatches: Int,
        maxSteps: Int = 45
    ): SupporterHuntPlan? {
        val n = topo.blocks.size
        val targetCandidates = ArrayList<Int>()
        for (i in 0 until n) {
            if (topo.blocks[i].type == targetType && !alreadyRemoved.contains(i)) {
                targetCandidates.add(i)
            }
        }
        if (targetCandidates.isEmpty()) return null

        // Beam search over supporter board to achieve needMatches AND pick up a targetType tile
        data class SupState(
            val score: Int,
            val rem: BooleanArray,
            val tray: List<Int>,
            val matches: Int,
            val path: List<Int>,
            val pickedTarget: Int
        )

        val initRem = BooleanArray(n) { alreadyRemoved.contains(it) }
        var beam = listOf(SupState(0, initRem, startTray.toList(), 0, emptyList(), -1))

        fun isVis(i: Int, rem: BooleanArray): Boolean {
            if (rem[i]) return false
            for (c in topo.covers[i]) if (!rem[c]) return false
            return true
        }

        // Precompute ancestors covering target candidates so supporter digs toward them
        val ancOfTarget = BooleanArray(n)
        val q = ArrayDeque<Int>()
        for (ti in targetCandidates) {
            for (c in topo.covers[ti]) {
                if (!ancOfTarget[c]) { ancOfTarget[c] = true; q.addLast(c) }
            }
        }
        while (q.isNotEmpty()) {
            val u = q.removeFirst()
            for (c in topo.covers[u]) {
                if (!ancOfTarget[c]) { ancOfTarget[c] = true; q.addLast(c) }
            }
        }

        var bestPlan: SupporterHuntPlan? = null
        val beamW = 48

        for (step in 0 until maxSteps) {
            val nxt = ArrayList<SupState>(beamW * 10)
            val seen = HashSet<Long>(beamW * 12)

            for (st in beam) {
                if (st.matches >= needMatches && st.pickedTarget >= 0) {
                    val b = topo.blocks[st.pickedTarget]
                    val plan = SupporterHuntPlan(st.path.size, st.path, st.pickedTarget, targetType, b.id, needMatches)
                    if (bestPlan == null || plan.totalCost < bestPlan.totalCost) bestPlan = plan
                    continue
                }
                if (bestPlan != null && st.path.size >= bestPlan.totalCost - 1) continue

                for (i in 0 until n) {
                    if (!isVis(i, st.rem)) continue
                    val bt = topo.blocks[i].type
                    val same = st.tray.count { topo.blocks[it].type == bt }

                    // If we haven't picked our warehouse gift yet and this tile is targetType
                    val isGiftPick = (st.pickedTarget < 0 && bt == targetType && same < 2 && st.tray.size < 6)
                    if (st.tray.size >= 6 && same < 2) continue

                    val nr = st.rem.clone()
                    nr[i] = true
                    val nTray = ArrayList<Int>(st.tray)
                    var nMatches = st.matches
                    var nPicked = st.pickedTarget

                    if (same == 2) {
                        // Don't accidentally match away our picked gift tile!
                        if (nPicked >= 0 && topo.blocks[nPicked].type == bt) continue
                        nTray.removeAll { topo.blocks[it].type == bt }
                        nMatches++
                    } else {
                        nTray.add(i)
                        if (isGiftPick) nPicked = i
                    }

                    val nPath = ArrayList<Int>(st.path.size + 1)
                    nPath.addAll(st.path)
                    nPath.add(i)

                    if (nMatches >= needMatches && nPicked >= 0) {
                        val b = topo.blocks[nPicked]
                        val plan = SupporterHuntPlan(nPath.size, nPath, nPicked, targetType, b.id, needMatches)
                        if (bestPlan == null || plan.totalCost < bestPlan.totalCost) bestPlan = plan
                        continue
                    }

                    // Hash state for dedup
                    var h = nMatches.toLong() * 31L + (nPicked + 2).toLong() * 131L
                    for (j in 0 until n) if (nr[j]) h = h * 1315423911L + j.toLong()
                    if (!seen.add(h)) continue

                    var sc = nMatches * 8000 - nTray.size * 1500
                    if (nPicked >= 0) sc += 12000
                    if (ancOfTarget[i]) sc += 2500
                    sc += topo.depthW[i] * 40
                    if (same == 1) sc += 2200
                    if (bt == 1) sc += 600 // diamond bonus

                    nxt.add(SupState(sc, nr, nTray, nMatches, nPath, nPicked))
                }
            }

            if (bestPlan != null) break
            if (nxt.isEmpty()) break
            nxt.sortByDescending { it.score }
            beam = if (nxt.size > beamW) nxt.subList(0, beamW) else nxt
        }
        return bestPlan
    }

    /**
     * Farms `targetDiamonds` diamond triplets (type==1) on a Supporter board for Co-op Hot Time.
     */
    fun solveSupporterDiamondFarm(
        topo: BoardTopology,
        alreadyRemoved: Set<Int>,
        startTray: List<Int>,
        targetDiamonds: Int,
        maxSteps: Int = 55
    ): List<Int>? {
        val n = topo.blocks.size
        data class DState(
            val score: Int,
            val rem: BooleanArray,
            val tray: List<Int>,
            val diam: Int,
            val path: List<Int>
        )
        val initRem = BooleanArray(n) { alreadyRemoved.contains(it) }
        var beam = listOf(DState(0, initRem, startTray.toList(), 0, emptyList()))

        fun isVis(i: Int, rem: BooleanArray): Boolean {
            if (rem[i]) return false
            for (c in topo.covers[i]) if (!rem[c]) return false
            return true
        }

        val ancDiam = BooleanArray(n)
        val q = ArrayDeque<Int>()
        for (i in 0 until n) {
            if (topo.blocks[i].type == 1 && !alreadyRemoved.contains(i)) {
                for (c in topo.covers[i]) if (!ancDiam[c]) { ancDiam[c] = true; q.addLast(c) }
            }
        }
        while (q.isNotEmpty()) {
            val u = q.removeFirst()
            for (c in topo.covers[u]) if (!ancDiam[c]) { ancDiam[c] = true; q.addLast(c) }
        }

        val beamW = 44
        for (step in 0 until maxSteps) {
            val nxt = ArrayList<DState>(beamW * 10)
            val seen = HashSet<Long>(beamW * 12)
            for (st in beam) {
                for (i in 0 until n) {
                    if (!isVis(i, st.rem)) continue
                    val bt = topo.blocks[i].type
                    val same = st.tray.count { topo.blocks[it].type == bt }
                    if (st.tray.size >= 6 && same < 2) continue

                    val nr = st.rem.clone()
                    nr[i] = true
                    val nTray = ArrayList<Int>(st.tray)
                    var nDiam = st.diam
                    if (same == 2) {
                        nTray.removeAll { topo.blocks[it].type == bt }
                        if (bt == 1) nDiam++
                    } else {
                        nTray.add(i)
                    }
                    val nPath = ArrayList<Int>(st.path.size + 1)
                    nPath.addAll(st.path)
                    nPath.add(i)

                    if (nDiam >= targetDiamonds) return nPath

                    var h = nDiam.toLong() * 97L
                    for (j in 0 until n) if (nr[j]) h = h * 1315423911L + j.toLong()
                    if (!seen.add(h)) continue

                    var sc = nDiam * 15000 - nTray.size * 1800
                    if (bt == 1) sc += 5000
                    if (ancDiam[i]) sc += 2800
                    if (same == 1) sc += 2400
                    sc += topo.depthW[i] * 35
                    nxt.add(DState(sc, nr, nTray, nDiam, nPath))
                }
            }
            if (nxt.isEmpty()) break
            nxt.sortByDescending { it.score }
            beam = if (nxt.size > beamW) nxt.subList(0, beamW) else nxt
        }
        return null
    }
}
