package com.alpaca.bot

data class SolverMove(
    val cmd: Int,              // 150=touch, 16=own WH push, 153=own WH pull, 21=hot time
    val value: Int,            // block index (150/16/153) or block type (21)
    val htFallbacks: List<Int> = emptyList()
)

data class Mode0Result(
    val cleared: Int,
    val total: Int,
    val effTrayLen: Int,
    val profileName: String,
    val elapsedMs: Long,
    val hitbox: String,
    val avgBeam: Int,
    val moves: List<SolverMove>
) {
    val isFullClear: Boolean get() = cleared == total && effTrayLen <= 5
}

data class CoopCandidateInput(
    val candId: Int,
    val remIndices: List<Int>,
    val trayIndices: List<Int>,
    val diamonds: Int,
    val banked: Int
)

data class CoopCandidateResult(
    val candId: Int,
    val cleared: Int,
    val effTrayLen: Int,
    val moves: List<SolverMove>
)

data class Mode1BatchResult(
    val elapsedMs: Long,
    val hitbox: String,
    val results: Map<Int, CoopCandidateResult>
)

object NativeSolver {
    init {
        System.loadLibrary("alpacasolver")
    }

    private external fun solveNative(inputStr: String): String

    fun recommendedThreads(configured: Int): Int {
        if (configured > 0) return configured.coerceIn(1, 8)
        val cores = Runtime.getRuntime().availableProcessors()
        return (cores - 2).coerceIn(2, 6)
    }

    fun solveMode0(
        blocks: List<BlockInfo>,
        allowHT: Boolean,
        allowWH: Boolean,
        timeoutMs: Int,
        beamMultPct: Int = 100,
        waveCount: Int = 3,
        maxThreads: Int = 0
    ): Mode0Result? {
        if (blocks.isEmpty()) return null
        val threads = recommendedThreads(maxThreads)
        val sb = StringBuilder(blocks.size * 24 + 64)
        sb.append("0 ")
            .append(blocks.size).append(' ')
            .append(if (allowHT) 1 else 0).append(' ')
            .append(if (allowWH) 1 else 0).append(' ')
            .append(timeoutMs).append(' ')
            .append(beamMultPct).append(' ')
            .append(waveCount).append(' ')
            .append(threads).append('\n')
        for (b in blocks) {
            sb.append(b.layer).append(' ')
                .append(b.row).append(' ')
                .append(b.col).append(' ')
                .append(b.type).append('\n')
        }

        val raw = solveNative(sb.toString())
        if (raw.isBlank()) return null
        val lines = raw.trim().split('\n')
        if (lines.isEmpty()) return null
        val hdr = lines[0].trim().split(Regex("\\s+"))
        if (hdr.size < 8 || hdr[0] != "RESULT") return null

        val cleared = hdr[1].toIntOrNull() ?: 0
        val total = hdr[2].toIntOrNull() ?: blocks.size
        val effTray = hdr[3].toIntOrNull() ?: 99
        val profile = hdr[4]
        val elapsed = hdr[5].toLongOrNull() ?: 0L
        val hitbox = hdr[6]
        val avgBeam = hdr[7].toIntOrNull() ?: 0

        val moves = ArrayList<SolverMove>(lines.size)
        for (i in 1 until lines.size) {
            val ln = lines[i].trim()
            if (ln.isEmpty()) continue
            val parts = ln.split(Regex("\\s+"))
            if (parts.size < 2) continue
            val cmd = parts[0].toIntOrNull() ?: continue
            val v = parts[1].toIntOrNull() ?: continue
            val fbs = if (cmd == 21 && parts.size > 2) {
                parts.drop(2).mapNotNull { it.toIntOrNull() }
            } else {
                emptyList()
            }
            moves.add(SolverMove(cmd, v, fbs))
        }
        return Mode0Result(cleared, total, effTray, profile, elapsed, hitbox, avgBeam, moves)
    }

    fun solveMode1Batch(
        blocks: List<BlockInfo>,
        candidates: List<CoopCandidateInput>,
        allowHT: Boolean,
        timeoutMs: Int,
        beamMultPct: Int = 100,
        jitter: Boolean = false,
        maxThreads: Int = 0
    ): Mode1BatchResult? {
        if (blocks.isEmpty() || candidates.isEmpty()) return null
        val threads = recommendedThreads(maxThreads)
        val sb = StringBuilder(blocks.size * 24 + candidates.size * 200)
        sb.append("1 ")
            .append(blocks.size).append(' ')
            .append(if (allowHT) 1 else 0).append(' ')
            .append("1 ")
            .append(timeoutMs).append(' ')
            .append(beamMultPct).append(' ')
            .append(if (jitter) 1 else 0).append(' ')
            .append(threads).append('\n')
        for (b in blocks) {
            sb.append(b.layer).append(' ')
                .append(b.row).append(' ')
                .append(b.col).append(' ')
                .append(b.type).append('\n')
        }
        sb.append(candidates.size).append('\n')
        for (c in candidates) {
            sb.append(c.candId).append(' ')
                .append(c.remIndices.size).append(' ')
                .append(c.trayIndices.size).append(' ')
                .append(c.diamonds).append(' ')
                .append(c.banked)
            for (r in c.remIndices) sb.append(' ').append(r)
            for (t in c.trayIndices) sb.append(' ').append(t)
            sb.append('\n')
        }

        val raw = solveNative(sb.toString())
        if (raw.isBlank()) return null
        val lines = raw.trim().split('\n')
        if (lines.isEmpty()) return null
        val hdr = lines[0].trim().split(Regex("\\s+"))
        if (hdr.size < 4 || hdr[0] != "BATCH") return null

        val elapsed = hdr[2].toLongOrNull() ?: 0L
        val hitbox = hdr[3]
        val results = LinkedHashMap<Int, CoopCandidateResult>()

        var idx = 1
        while (idx < lines.size) {
            val ch = lines[idx].trim().split(Regex("\\s+"))
            idx++
            if (ch.size < 5 || ch[0] != "CAND") continue
            val cid = ch[1].toIntOrNull() ?: continue
            val cleared = ch[2].toIntOrNull() ?: 0
            val effL = ch[3].toIntOrNull() ?: 99
            val pathLen = ch[4].toIntOrNull() ?: 0
            val moves = ArrayList<SolverMove>(pathLen)
            for (m in 0 until pathLen) {
                if (idx >= lines.size) break
                val mp = lines[idx].trim().split(Regex("\\s+"))
                idx++
                if (mp.size >= 2) {
                    val cmd = mp[0].toIntOrNull()
                    val v = mp[1].toIntOrNull()
                    if (cmd != null && v != null) moves.add(SolverMove(cmd, v))
                }
            }
            results[cid] = CoopCandidateResult(cid, cleared, effL, moves)
        }
        return Mode1BatchResult(elapsed, hitbox, results)
    }
}
