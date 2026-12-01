package com.alpaca.bot

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

private class TcpNoDelaySocketFactory : SocketFactory() {
    private val delegate = getDefault()

    private fun tune(s: Socket): Socket {
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
        } catch (_: Exception) {}
        return s
    }

    override fun createSocket(): Socket = tune(delegate.createSocket())
    override fun createSocket(host: String?, port: Int): Socket = tune(delegate.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        tune(delegate.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int): Socket = tune(delegate.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        tune(delegate.createSocket(address, port, localAddress, localPort))
}

class WsSession(
    val cred: AccountCred,
    private val wsUrl: String,
    private val client: OkHttpClient
) {
    private val pidGen = AtomicInteger((System.currentTimeMillis() % 8_000_000L).toInt().coerceAtLeast(1))
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    val events = Channel<JSONObject>(Channel.UNLIMITED)
    val event4Channel = Channel<JSONObject>(Channel.UNLIMITED)

    @Volatile var ws: WebSocket? = null
    @Volatile var isConnected: Boolean = false
    @Volatile var rid: Long = 0L
    @Volatile var activeStartMs: Long = 0L
    @Volatile var activeGamerCount: Int = 1

    fun nextPid(): Int {
        val v = pidGen.incrementAndGet()
        return if (v > 9_999_990) { pidGen.set(1); 1 } else v
    }

    suspend fun connect(timeoutMs: Long = 10_000L): Boolean {
        close()
        val opened = CompletableDeferred<Boolean>()
        val req = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                opened.complete(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncoming(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                failAllPending()
                if (!opened.isCompleted) opened.complete(false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                failAllPending()
                if (!opened.isCompleted) opened.complete(false)
            }
        })

        val ok = withTimeoutOrNull(timeoutMs) { opened.await() } ?: false
        if (!ok) return false
        // Exact heartbeat format from new.py / three2.py: {"secret": secret, "accept_encoding": 0, "uid": uid}
        val hb = sendHeartbeat(5000L)
        return hb != null && hb.optInt("code", -1) == 200
    }

    private fun handleIncoming(text: String) {
        val msg = try { JSONObject(text) } catch (_: Exception) { return }
        val ev = msg.optInt("event", -1)
        val pid = msg.optInt("packet_id", -1)
        if (pid > 0) {
            val def = pending.remove(pid)
            if (def != null) {
                def.complete(msg)
                return
            }
        }
        if (ev == 4) {
            event4Channel.trySend(msg)
        }
        events.trySend(msg)
    }

    private fun failAllPending() {
        val keys = pending.keys.toList()
        for (k in keys) pending.remove(k)?.cancel()
    }

    fun buildRawPacket(command: String, param: JSONObject): Pair<Int, String> {
        val pid = nextPid()
        val root = JSONObject()
        root.put("packet_id", pid)
        root.put("command", command)
        root.put("param", param)
        return pid to root.toString()
    }

    suspend fun sendHeartbeat(timeoutMs: Long = 3500L): JSONObject? {
        val p = JSONObject()
            .put("secret", cred.secret)
            .put("accept_encoding", 0)
            .put("uid", cred.uid)
        return sendRawCmd("CMD_HEART_BEAT", p, timeoutMs)
    }

    suspend fun sendEnterGame(targetRid: Long, timeoutMs: Long = 2500L): JSONObject? {
        val p = JSONObject()
            .put("secret", cred.secret)
            .put("rid", targetRid)
            .put("uid", cred.uid)
        return sendRawCmd("CMD_ENTER_GAME", p, timeoutMs)
    }

    suspend fun sendRawCmd(command: String, param: JSONObject, timeoutMs: Long = 3000L): JSONObject? {
        val sock = ws ?: return null
        if (!isConnected) return null
        val (pid, json) = buildRawPacket(command, param)
        val def = CompletableDeferred<JSONObject>()
        pending[pid] = def
        if (!sock.send(json)) {
            pending.remove(pid)
            return null
        }
        return try {
            withTimeoutOrNull(timeoutMs) { def.await() }
        } finally {
            pending.remove(pid)
        }
    }

    fun sendPrebuiltWithTracker(pid: Int, json: String): CompletableDeferred<JSONObject>? {
        val sock = ws ?: return null
        if (!isConnected) return null
        val def = CompletableDeferred<JSONObject>()
        pending[pid] = def
        if (!sock.send(json)) {
            pending.remove(pid)
            return null
        }
        return def
    }

    suspend fun measureWarmRttMs(fallbackMs: Double = 24.0): Double {
        sendHeartbeat(1200L)
        val t0 = NtpClock.trueUtcMs()
        val r2 = sendHeartbeat(1200L)
        val t1 = NtpClock.trueUtcMs()
        if (r2 == null) return fallbackMs
        return (t1 - t0).coerceIn(4.0, 260.0)
    }

    fun drainEvents() {
        while (events.tryReceive().isSuccess) { /* discard */ }
        while (event4Channel.tryReceive().isSuccess) { /* discard */ }
    }

    fun close() {
        isConnected = false
        try { ws?.close(1000, "stop") } catch (_: Exception) {}
        ws = null
        failAllPending()
    }
}

class BotEngine(private val cfg: BotConfig) {
    private val httpClient = OkHttpClient.Builder()
        .socketFactory(TcpNoDelaySocketFactory())
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    private val running = AtomicBoolean(false)
    private var rootJob: Job? = null
    private val activeSessions = CopyOnWriteArrayList<WsSession>()

    @Volatile private var timingCalibMs: Double = 0.0
    private val fullClears = AtomicInteger(0)
    private val totalMatches = AtomicInteger(0)

    private class TrioMatchSync {
        val supBoards = ConcurrentHashMap<String, List<BlockInfo>>()
        val supReady = ConcurrentHashMap<String, CompletableDeferred<List<BlockInfo>>>()
        val supTasks = ConcurrentHashMap<String, CompletableDeferred<SupporterTask?>>()
        val whPushedBarrier = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    }

    private sealed class SupporterTask {
        object Idle : SupporterTask()
        data class PushWarehouse(val plan: SupporterHuntPlan) : SupporterTask()
    }

    private val trioSyncMap = ConcurrentHashMap<Long, TrioMatchSync>()

    private fun extractMsgDict(data: JSONObject): JSONObject {
        val raw = data.opt("message")
        if (raw is JSONObject) return raw
        if (raw is String && raw.trim().startsWith("{")) {
            return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        }
        return JSONObject()
    }

    private fun extractRid(data: JSONObject, msg: JSONObject): Long {
        val r1 = data.optLong("rid", 0L)
        if (r1 > 0L) return r1
        return msg.optLong("rid", 0L)
    }

    fun start(scope: CoroutineScope, onStatusUpdate: (String) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        BotLogBus.setRunning(true)

        rootJob = scope.launch(Dispatchers.IO) {
            try {
                BotLogBus.log("Starting Alpaca Engine v1.1 (${if (cfg.isTrioMode) "TRIO 3P" else "SOLO"} | Target=${String.format(Locale.US, "%.2fs", cfg.targetSec)} | Threads=${NativeSolver.recommendedThreads(cfg.maxThreads)})")
                onStatusUpdate("Syncing True-UTC NTP...")
                NtpClock.sync()

                val leaderCred = AccountCred("LEADER", cfg.leaderUid, cfg.leaderSecret)
                if (!cfg.isTrioMode) {
                    onStatusUpdate("Solo Armed | Waiting for match...")
                    runAccountLoop(leaderCred, isLeader = true, onStatusUpdate = onStatusUpdate)
                } else {
                    val creds = mutableListOf(leaderCred)
                    if (cfg.sup1Uid > 0L && cfg.sup1Secret.isNotBlank()) {
                        creds.add(AccountCred("SUP1", cfg.sup1Uid, cfg.sup1Secret))
                    }
                    if (cfg.sup2Uid > 0L && cfg.sup2Secret.isNotBlank()) {
                        creds.add(AccountCred("SUP2", cfg.sup2Uid, cfg.sup2Secret))
                    }
                    onStatusUpdate("Trio Armed (${creds.size} accts) | Waiting...")
                    coroutineScope {
                        creds.forEach { acc ->
                            launch {
                                runAccountLoop(acc, isLeader = (acc.role == "LEADER"), onStatusUpdate = onStatusUpdate)
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                BotLogBus.log("Engine stopped by user.")
            } catch (e: Exception) {
                BotLogBus.log("Engine error: ${e.message}")
            } finally {
                stopAllSessions()
                running.set(false)
                BotLogBus.setRunning(false)
                BotLogBus.setStatus("IDLE")
                onStatusUpdate("Stopped")
            }
        }
    }

    fun stop() {
        running.set(false)
        rootJob?.cancel()
        stopAllSessions()
        BotLogBus.setRunning(false)
        BotLogBus.setStatus("IDLE")
    }

    private fun stopAllSessions() {
        for (s in activeSessions) s.close()
        activeSessions.clear()
        trioSyncMap.clear()
    }

    private suspend fun runAccountLoop(
        cred: AccountCred,
        isLeader: Boolean,
        onStatusUpdate: (String) -> Unit
    ) {
        val sess = WsSession(cred, cfg.wsUrl, httpClient)
        activeSessions.add(sess)

        while (running.get()) {
            val ok = sess.connect()
            if (!ok) {
                BotLogBus.log("[${cred.role}] Connect failed, retrying in 2s...")
                delay(2000L)
                continue
            }
            BotLogBus.log("[${cred.role} | UID ${cred.uid}] Connected (${if (cfg.verifyEvent4FreshWs) "Fresh-WS Verify ON" else "WePlay UI Safe Mode"}). Waiting for match...")

            val hbJob = CoroutineScope(Dispatchers.IO).launch {
                while (running.get() && sess.isConnected) {
                    delay(5000L)
                    if (!sess.isConnected) break
                    sess.sendHeartbeat(3000L)
                }
            }

            try {
                var stage1Fired = false
                var stage2Fired = false
                var matchStartMs = 0L
                var targetOffsetMs = cfg.targetOffsetMs
                var gamerCount = 1

                while (running.get() && sess.isConnected) {
                    val data = withTimeoutOrNull(2000L) { sess.events.receive() } ?: continue
                    val msg = extractMsgDict(data)
                    val ev = data.optInt("event", -1)
                    val ridVal = extractRid(data, msg)

                    var justEntered = false
                    if (ridVal > 0L && sess.rid != ridVal) {
                        sess.rid = ridVal
                        stage1Fired = false
                        stage2Fired = false
                        matchStartMs = 0L
                        gamerCount = 1
                        if (isLeader) {
                            BotLogBus.log("RID Captured: $ridVal -> sending CMD_ENTER_GAME")
                        } else {
                            BotLogBus.log("[${cred.role}] RID Captured: $ridVal -> CMD_ENTER_GAME")
                        }
                        sess.sendEnterGame(ridVal, 1500L)
                        justEntered = true
                    }

                    // STAGE 1 (Event 2) — exact match to new.py & three2.py
                    if (ev == 2 && !stage1Fired) {
                        val blocksS1 = BoardGraph.extractBlocks(msg, cred.uid)
                        if (blocksS1.isEmpty()) continue
                        stage1Fired = true

                        var rawSt = msg.optLong("start_time", 0L)
                        if (rawSt <= 0L) rawSt = data.optLong("start_time", 0L)
                        matchStartMs = when {
                            rawSt in 1L..99_999_999_999L -> rawSt * 1000L
                            rawSt > 0L -> rawSt
                            else -> NtpClock.trueUtcMs().toLong()
                        }
                        sess.activeStartMs = matchStartMs

                        val g2 = msg.optJSONArray("gamers")
                        gamerCount = if (g2 != null && g2.length() > 0) g2.length() else 1
                        sess.activeGamerCount = gamerCount

                        val lagMs = (NtpClock.trueUtcMs() - matchStartMs).toLong()
                        targetOffsetMs = NtpClock.computeTargetOffsetMs(matchStartMs, cfg.targetOffsetMs, timingCalibMs)

                        if (isLeader) {
                            BotLogBus.log(
                                String.format(
                                    Locale.US,
                                    "[%s | %s] Event 2 start_ms=%d (.%03d) | Lag=%+dms | Target=+%.3fs",
                                    cred.role, if (gamerCount <= 1) "SOLO" else "TRIO(${gamerCount}P)",
                                    matchStartMs, matchStartMs % 1000L, lagMs, targetOffsetMs / 1000.0
                                )
                            )
                            onStatusUpdate("RID ${sess.rid} | Stage 1...")
                        }

                        if (justEntered) delay(120L)

                        val s1Res = withContext(Dispatchers.Default) {
                            NativeSolver.solveMode0(
                                blocks = blocksS1,
                                allowHT = false,
                                allowWH = false,
                                timeoutMs = 1500,
                                beamMultPct = 100,
                                waveCount = 1,
                                maxThreads = 1
                            )
                        }
                        if (s1Res != null && s1Res.moves.isNotEmpty()) {
                            if (isLeader) {
                                BotLogBus.log("[STAGE 1] ${s1Res.cleared}/${s1Res.total} in ${s1Res.elapsedMs}ms (${s1Res.hitbox}) -> ${s1Res.moves.size} moves")
                            }
                            executeSimpleMoves(sess, blocksS1, s1Res.moves, paceMs = 58L)
                            if (isLeader) {
                                BotLogBus.log("Stage 1 Cleared! Waiting for Stage 2 (Event 14/15)...")
                            }
                        }
                    }

                    // STAGE 2 (Event 14 or 15) — exact match to new.py & three2.py
                    if ((ev == 14 || ev == 15) && !stage2Fired) {
                        val s2Blocks = BoardGraph.extractBlocks(msg, cred.uid)
                        if (s2Blocks.size < 30) continue
                        stage2Fired = true

                        if (matchStartMs <= 0L) {
                            matchStartMs = NtpClock.trueUtcMs().toLong() - 2500L
                            targetOffsetMs = NtpClock.computeTargetOffsetMs(matchStartMs, cfg.targetOffsetMs, timingCalibMs)
                        }

                        val useTrioCoop = cfg.isTrioMode && gamerCount >= 2
                        if (!useTrioCoop) {
                            if (isLeader) {
                                runSoloStage2(sess, s2Blocks, matchStartMs, targetOffsetMs, onStatusUpdate)
                            }
                        } else {
                            val sync = trioSyncMap.computeIfAbsent(sess.rid) { TrioMatchSync() }
                            if (isLeader) {
                                runTrioLeaderStage2(sess, s2Blocks, matchStartMs, targetOffsetMs, sync, onStatusUpdate)
                                trioSyncMap.remove(sess.rid)
                            } else {
                                runTrioSupporterStage2(sess, s2Blocks, sync)
                            }
                        }
                    }
                }
            } finally {
                hbJob.cancel()
                sess.close()
            }
            if (running.get()) {
                BotLogBus.log("[${cred.role}] Disconnected — reconnecting in 1s...")
                delay(1000L)
            }
        }
    }

    private suspend fun executeSimpleMoves(
        sess: WsSession,
        blocks: List<BlockInfo>,
        moves: List<SolverMove>,
        paceMs: Long
    ) {
        var nextAt = NtpClock.trueUtcMs()
        for (m in moves) {
            if (!running.get() || !sess.isConnected) return
            if (m.cmd == 150 && m.value in blocks.indices) {
                val now = NtpClock.trueUtcMs()
                if (now < nextAt) delay((nextAt - now).toLong().coerceAtLeast(1L))
                val bid = blocks[m.value].id
                val p = JSONObject()
                    .put("block_id", bid)
                    .put("block_state", 0)
                    .put("rid", sess.rid)
                    .put("uid", sess.cred.uid)
                sess.sendRawCmd("CMD_TOUCH_BLOCK", p, 2000L)
                nextAt = NtpClock.trueUtcMs() + paceMs
            }
        }
    }

    private suspend fun runSoloStage2(
        sess: WsSession,
        blocks: List<BlockInfo>,
        startMs: Long,
        targetOffsetMs: Double,
        onStatusUpdate: (String) -> Unit
    ) {
        totalMatches.incrementAndGet()
        val elapsedSoFar = NtpClock.trueUtcMs() - startMs
        val wireEstMs = blocks.size * 66.0 + 4200.0
        val availSolveMs = (targetOffsetMs - elapsedSoFar - wireEstMs).toInt().coerceIn(6_500, 16_500)
        BotLogBus.log("[SOLO] Stage 2 (${blocks.size} blocks) -> Native C++17 3-Wave Beam (budget ${String.format(Locale.US, "%.1fs", availSolveMs / 1000.0)})...")
        onStatusUpdate("RID ${sess.rid} | Solving ${blocks.size}...")

        val res = withContext(Dispatchers.Default) {
            NativeSolver.solveMode0(
                blocks = blocks,
                allowHT = true,
                allowWH = false,
                timeoutMs = availSolveMs,
                beamMultPct = 100,
                waveCount = 3,
                maxThreads = cfg.maxThreads
            )
        }

        if (res == null || res.moves.isEmpty()) {
            BotLogBus.log("[SOLO] Solver returned empty result.")
            return
        }

        if (res.isFullClear) {
            val fc = fullClears.incrementAndGet()
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "FULL CLEAR %d/%d (L=%d) in %.2fs | %s | avgW=%d | %s | Session %d/%d",
                    res.cleared, res.total, res.effTrayLen, res.elapsedMs / 1000.0,
                    res.profileName, res.avgBeam, res.hitbox, fc, totalMatches.get()
                )
            )
            onStatusUpdate("RID ${sess.rid} | 225/225 Solved!")
        } else {
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "PARTIAL %d/%d (L=%d) in %.2fs | %s | %s",
                    res.cleared, res.total, res.effTrayLen, res.elapsedMs / 1000.0, res.profileName, res.hitbox
                )
            )
            onStatusUpdate("RID ${sess.rid} | Partial ${res.cleared}/${res.total}")
        }

        executeLeaderMovesAndFire(sess, blocks, res.moves, res.isFullClear, startMs, targetOffsetMs, onStatusUpdate)
    }

    private suspend fun runTrioLeaderStage2(
        sess: WsSession,
        blocks: List<BlockInfo>,
        startMs: Long,
        targetOffsetMs: Double,
        sync: TrioMatchSync,
        onStatusUpdate: (String) -> Unit
    ) {
        totalMatches.incrementAndGet()
        val elapsedSoFar = NtpClock.trueUtcMs() - startMs
        val pass1Budget = (targetOffsetMs - elapsedSoFar - 18_000.0).toInt().coerceIn(5_000, 9_000)

        BotLogBus.log("[TRIO LEADER] Stage 2 (${blocks.size} blocks) -> Pass 1 Solo-First + Own-WH (${String.format(Locale.US, "%.1fs", pass1Budget / 1000.0)})...")
        onStatusUpdate("RID ${sess.rid} | Trio Pass 1...")

        val res1 = withContext(Dispatchers.Default) {
            NativeSolver.solveMode0(
                blocks = blocks,
                allowHT = true,
                allowWH = true,
                timeoutMs = pass1Budget,
                beamMultPct = 100,
                waveCount = 2,
                maxThreads = cfg.maxThreads
            )
        }

        if (res1 != null && res1.isFullClear) {
            notifySupportersIdle(sync)
            val fc = fullClears.incrementAndGet()
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "[TRIO] SOLO-FIRST FULL CLEAR %d/%d (L=%d) in %.2fs | %s | Supporters IDLE | Session %d/%d",
                    res1.cleared, res1.total, res1.effTrayLen, res1.elapsedMs / 1000.0,
                    res1.profileName, fc, totalMatches.get()
                )
            )
            onStatusUpdate("RID ${sess.rid} | Trio 225/225!")
            executeLeaderMovesAndFire(sess, blocks, res1.moves, true, startMs, targetOffsetMs, onStatusUpdate)
            return
        }

        val waitSupUntil = System.currentTimeMillis() + 1200L
        while (sync.supBoards.isEmpty() && System.currentTimeMillis() < waitSupUntil && running.get()) {
            delay(80L)
        }

        var chosenMoves = res1?.moves ?: emptyList()
        var chosenFull = false
        var coopBorrowPlan: Triple<String, SupporterHuntPlan, Int>? = null

        if (res1 != null && res1.moves.isNotEmpty() && sync.supBoards.isNotEmpty()) {
            BotLogBus.log("[TRIO CO-OP] Leader Pass 1 got ${res1.cleared}/${res1.total}. Planning Supporter WH Rescue...")
            onStatusUpdate("RID ${sess.rid} | Trio Co-op Rescue...")

            val leaderTopo = withContext(Dispatchers.Default) { BoardGraph.buildTopology(blocks) }
            val supTopos = withContext(Dispatchers.Default) {
                sync.supBoards.mapValues { BoardGraph.buildTopology(it.value) }
            }

            val totalM = res1.moves.size
            val checkpoints = listOf(
                (totalM * 0.65).toInt(),
                (totalM * 0.80).toInt(),
                (totalM * 0.92).toInt()
            ).distinct().filter { it in 10..totalM }

            data class RescueCandidateMeta(
                val candId: Int,
                val prefixMoves: List<SolverMove>,
                val supRole: String,
                val huntPlan: SupporterHuntPlan
            )

            val batchInputs = ArrayList<CoopCandidateInput>()
            val candMeta = HashMap<Int, RescueCandidateMeta>()
            var nextCid = 0

            withContext(Dispatchers.Default) {
                for (cp in checkpoints) {
                    val sim = BoardGraph.simulateLeaderPrefix(leaderTopo, res1.moves, cp)
                    if (!sim.valid || sim.whIdx >= 0) continue

                    val typeCounts = HashMap<Int, MutableList<Int>>()
                    for (ti in sim.trayIndices) {
                        val t = blocks[ti].type
                        typeCounts.computeIfAbsent(t) { ArrayList() }.add(ti)
                    }
                    val pairTypes = typeCounts.filter { it.value.size == 2 }.keys.toList()
                    for (pt in pairTypes) {
                        for ((supRole, supTopo) in supTopos) {
                            val hunt = BoardGraph.solveSupporterHunt(
                                topo = supTopo,
                                targetType = pt,
                                alreadyRemoved = emptySet(),
                                startTray = emptyList(),
                                needMatches = 3,
                                maxSteps = 42
                            ) ?: continue

                            val newTray = sim.trayIndices.filter { blocks[it].type != pt }
                            val newDiam = sim.diamonds + if (pt == 1) 1 else 0
                            val cid = nextCid++
                            batchInputs.add(
                                CoopCandidateInput(
                                    candId = cid,
                                    remIndices = sim.remIndices.toList(),
                                    trayIndices = newTray,
                                    diamonds = newDiam,
                                    banked = sim.banked
                                )
                            )
                            candMeta[cid] = RescueCandidateMeta(cid, res1.moves.subList(0, cp), supRole, hunt)
                            if (batchInputs.size >= 12) break
                        }
                        if (batchInputs.size >= 12) break
                    }
                    if (batchInputs.size >= 12) break
                }
            }

            if (batchInputs.isNotEmpty()) {
                val batchRes = withContext(Dispatchers.Default) {
                    NativeSolver.solveMode1Batch(
                        blocks = blocks,
                        candidates = batchInputs,
                        allowHT = true,
                        timeoutMs = 3500,
                        beamMultPct = 100,
                        jitter = false,
                        maxThreads = cfg.maxThreads
                    )
                }
                val winner = batchRes?.results?.values
                    ?.filter { it.cleared == blocks.size && it.effTrayLen <= 5 }
                    ?.minByOrNull { candMeta[it.candId]?.huntPlan?.totalCost ?: 999 }
                    ?: batchRes?.results?.values?.maxByOrNull { it.cleared }

                if (winner != null && winner.cleared > res1.cleared) {
                    val meta = candMeta[winner.candId]!!
                    chosenFull = (winner.cleared == blocks.size && winner.effTrayLen <= 5)
                    val combined = ArrayList<SolverMove>(meta.prefixMoves.size + 1 + winner.moves.size)
                    combined.addAll(meta.prefixMoves)
                    combined.add(SolverMove(154, -1))
                    combined.addAll(winner.moves)
                    chosenMoves = combined
                    coopBorrowPlan = Triple(meta.supRole, meta.huntPlan, meta.prefixMoves.size)

                    if (chosenFull) {
                        val fc = fullClears.incrementAndGet()
                        BotLogBus.log("[TRIO CO-OP] RESCUE FULL CLEAR ${winner.cleared}/${blocks.size} via ${meta.supRole} | Session $fc/${totalMatches.get()}")
                    }
                }
            }
        }

        if (coopBorrowPlan != null) {
            val (activeSup, huntPlan, _) = coopBorrowPlan
            sync.whPushedBarrier[activeSup] = CompletableDeferred()
            for (role in listOf("SUP1", "SUP2")) {
                val def = sync.supTasks.computeIfAbsent(role) { CompletableDeferred() }
                if (role == activeSup) def.complete(SupporterTask.PushWarehouse(huntPlan))
                else def.complete(SupporterTask.Idle)
            }
            executeLeaderMovesAndFire(
                sess = sess,
                blocks = blocks,
                moves = chosenMoves,
                isFullClear = chosenFull,
                startMs = startMs,
                targetOffsetMs = targetOffsetMs,
                onStatusUpdate = onStatusUpdate,
                coopBorrowRole = activeSup,
                coopBorrowBlockId = huntPlan.targetBlockId,
                sync = sync
            )
        } else {
            notifySupportersIdle(sync)
            executeLeaderMovesAndFire(sess, blocks, chosenMoves, chosenFull, startMs, targetOffsetMs, onStatusUpdate)
        }
    }

    private fun notifySupportersIdle(sync: TrioMatchSync) {
        for (role in listOf("SUP1", "SUP2")) {
            val def = sync.supTasks.computeIfAbsent(role) { CompletableDeferred() }
            if (!def.isCompleted) def.complete(SupporterTask.Idle)
        }
    }

    private suspend fun runTrioSupporterStage2(
        sess: WsSession,
        blocks: List<BlockInfo>,
        sync: TrioMatchSync
    ) {
        val role = sess.cred.role
        sync.supBoards[role] = blocks
        sync.supReady.computeIfAbsent(role) { CompletableDeferred() }.complete(blocks)

        val taskDef = sync.supTasks.computeIfAbsent(role) { CompletableDeferred() }
        val task = withTimeoutOrNull(18_000L) { taskDef.await() } ?: SupporterTask.Idle

        when (task) {
            is SupporterTask.Idle -> BotLogBus.log("[$role] Staying IDLE (Leader solo-clearing).")
            is SupporterTask.PushWarehouse -> {
                val plan = task.plan
                BotLogBus.log("[$role] Running WH hunt (${plan.path.size} moves -> push ${plan.targetBlockId})...")
                var nextAt = NtpClock.trueUtcMs()
                for (bi in plan.path) {
                    if (!running.get() || !sess.isConnected) break
                    val now = NtpClock.trueUtcMs()
                    if (now < nextAt) delay((nextAt - now).toLong().coerceAtLeast(1L))
                    val p = JSONObject()
                        .put("block_id", blocks[bi].id)
                        .put("block_state", 0)
                        .put("rid", sess.rid)
                        .put("uid", sess.cred.uid)
                    sess.sendRawCmd("CMD_TOUCH_BLOCK", p, 2000L)
                    nextAt = NtpClock.trueUtcMs() + 58L
                }
                delay(90L)
                // Exact three2.py WH Push (16): CMD_CHOOSE_COMMON_BLOCK with {"id": val, "type": 0, "rid": rid, "uid": uid}
                val pushP = JSONObject()
                    .put("id", plan.targetBlockId)
                    .put("type", 0)
                    .put("rid", sess.rid)
                    .put("uid", sess.cred.uid)
                val pushAck = sess.sendRawCmd("CMD_CHOOSE_COMMON_BLOCK", pushP, 2500L)
                val ok = (pushAck?.optInt("code", -1) == 200)
                BotLogBus.log("[$role] WH Push (16) ${plan.targetBlockId} -> ${if (ok) "OK (200)" else "ERR (${pushAck?.optInt("code")})"}")
                sync.whPushedBarrier.computeIfAbsent(role) { CompletableDeferred() }.complete(ok)
            }
        }
    }

    private suspend fun executeLeaderMovesAndFire(
        sess: WsSession,
        blocks: List<BlockInfo>,
        moves: List<SolverMove>,
        isFullClear: Boolean,
        startMs: Long,
        targetOffsetMs: Double,
        onStatusUpdate: (String) -> Unit,
        coopBorrowRole: String? = null,
        coopBorrowBlockId: String? = null,
        sync: TrioMatchSync? = null
    ) {
        if (moves.isEmpty()) return

        var heldMoveIdx = -1
        var heldBlockId: String? = null
        if (isFullClear) {
            for (i in moves.indices.reversed()) {
                if (moves[i].cmd == 150 && moves[i].value in blocks.indices) {
                    heldMoveIdx = i
                    heldBlockId = blocks[moves[i].value].id
                    break
                }
            }
        }

        val paceMs = 58.0
        var nextAt = NtpClock.trueUtcMs()
        var rejects = 0

        for (i in moves.indices) {
            if (!running.get() || !sess.isConnected) return
            if (i == heldMoveIdx) continue
            val m = moves[i]

            when (m.cmd) {
                150 -> {
                    val b = blocks.getOrNull(m.value) ?: continue
                    val now = NtpClock.trueUtcMs()
                    if (now < nextAt) delay((nextAt - now).toLong().coerceAtLeast(1L))
                    val p = JSONObject()
                        .put("block_id", b.id)
                        .put("block_state", 0)
                        .put("rid", sess.rid)
                        .put("uid", sess.cred.uid)
                    val ack = sess.sendRawCmd("CMD_TOUCH_BLOCK", p, 2000L)
                    val code = ack?.optInt("code", -1) ?: -1
                    if (code != 200) {
                        rejects++
                        if (rejects <= 8) BotLogBus.log("Move ${i + 1}/${moves.size} rejected (code=$code) -> ${b.id}")
                    }
                    nextAt = NtpClock.trueUtcMs() + paceMs
                }
                16 -> {
                    val b = blocks.getOrNull(m.value) ?: continue
                    delay(80L)
                    val p = JSONObject()
                        .put("id", b.id)
                        .put("type", 0)
                        .put("rid", sess.rid)
                        .put("uid", sess.cred.uid)
                    val ack = sess.sendRawCmd("CMD_CHOOSE_COMMON_BLOCK", p, 2500L)
                    BotLogBus.log("Own WH Push (16) ${b.id} -> code=${ack?.optInt("code")}")
                    nextAt = NtpClock.trueUtcMs() + 80.0
                }
                153 -> {
                    val b = blocks.getOrNull(m.value) ?: continue
                    delay(80L)
                    val p = JSONObject()
                        .put("id", b.id)
                        .put("type", 0)
                        .put("rid", sess.rid)
                        .put("uid", sess.cred.uid)
                    val ack = sess.sendRawCmd("CMD_USE_COMMON_BLOCK", p, 2500L)
                    BotLogBus.log("Own WH Pull (153) ${b.id} -> code=${ack?.optInt("code")}")
                    nextAt = NtpClock.trueUtcMs() + 80.0
                }
                154 -> {
                    if (coopBorrowRole != null && coopBorrowBlockId != null && sync != null) {
                        BotLogBus.log("Waiting for $coopBorrowRole WH push ($coopBorrowBlockId)...")
                        val barrier = sync.whPushedBarrier.computeIfAbsent(coopBorrowRole) { CompletableDeferred() }
                        withTimeoutOrNull(14_000L) { barrier.await() }
                        delay(90L)
                        val p = JSONObject()
                            .put("id", coopBorrowBlockId)
                            .put("type", 0)
                            .put("rid", sess.rid)
                            .put("uid", sess.cred.uid)
                        val ack = sess.sendRawCmd("CMD_USE_COMMON_BLOCK", p, 2500L)
                        BotLogBus.log("Co-op WH Pull (153) $coopBorrowBlockId -> code=${ack?.optInt("code")}")
                        nextAt = NtpClock.trueUtcMs() + 80.0
                    }
                }
                21 -> {
                    delay(80L)
                    val tryTypes = listOf(m.value) + m.htFallbacks
                    var accepted = false
                    for (ht in tryTypes) {
                        val p = JSONObject()
                            .put("block_type", ht)
                            .put("rid", sess.rid)
                            .put("uid", sess.cred.uid)
                        val ack = sess.sendRawCmd("CMD_CHOOSE_HOT_TIME_BLOCK", p, 2500L)
                        if (ack?.optInt("code", -1) == 200) {
                            BotLogBus.log("HOT TIME (21) ACCEPTED -> Type $ht")
                            accepted = true
                            break
                        }
                    }
                    if (!accepted) BotLogBus.log("HOT TIME (21) not accepted for type ${m.value}")
                    delay(180L)
                    nextAt = NtpClock.trueUtcMs() + paceMs
                }
            }
        }

        if (heldBlockId == null) {
            BotLogBus.log("Match moves completed.")
            return
        }

        // ---- ZERO-JITTER 45s DUAL-FIRE (EXACT new.py / three2.py PROTOCOL) ----
        val warmRtt = sess.measureWarmRttMs(24.0)
        val nowElapsed = NtpClock.trueUtcMs() - startMs
        val remWaitMs = targetOffsetMs - nowElapsed - (warmRtt / 2.0)

        BotLogBus.log(
            String.format(
                Locale.US,
                "Elapsed=%.3fs | RTT=%.0fms | Holding %s -> waiting %.3fs for +%.3fs launch...",
                nowElapsed / 1000.0, warmRtt, heldBlockId, (remWaitMs / 1000.0).coerceAtLeast(0.0), targetOffsetMs / 1000.0
            )
        )
        onStatusUpdate(String.format(Locale.US, "RID %d | Holding 45s...", sess.rid))

        val wakeEarlyMs = startMs + targetOffsetMs - 2100.0
        while (running.get() && NtpClock.trueUtcMs() < wakeEarlyMs) {
            val left = (wakeEarlyMs - NtpClock.trueUtcMs()).toLong()
            delay(left.coerceAtMost(250L).coerceAtLeast(5L))
        }

        var fireSess = sess
        var freshSess: WsSession? = null
        if (cfg.verifyEvent4FreshWs && running.get()) {
            val fs = WsSession(sess.cred, cfg.wsUrl, httpClient)
            fs.rid = sess.rid
            if (fs.connect(2500L)) {
                val ent = fs.sendEnterGame(sess.rid, 1500L)
                if (ent?.optInt("code", -1) == 200) {
                    freshSess = fs
                    fireSess = fs
                    BotLogBus.log("[FRESH-WS] Reclaimed push slot for Event 4 verification")
                } else {
                    fs.close()
                }
            }
        }

        val finalRtt = fireSess.measureWarmRttMs(warmRtt)
        val sendAtMs = startMs + targetOffsetMs - (finalRtt / 2.0)

        val (heldPid, heldJson) = fireSess.buildRawPacket(
            "CMD_TOUCH_BLOCK",
            JSONObject()
                .put("block_id", heldBlockId)
                .put("block_state", 0)
                .put("rid", sess.rid)
                .put("uid", sess.cred.uid)
        )
        // Exact new.py / three2.py Hammer Prop: prop_id = "4-$uid" (NO block_id field!)
        val (propPid, propJson) = fireSess.buildRawPacket(
            "CMD_USE_PROP",
            JSONObject()
                .put("prop_id", "4-${sess.cred.uid}")
                .put("rid", sess.rid)
                .put("uid", sess.cred.uid)
        )

        while (running.get()) {
            val rem = sendAtMs - NtpClock.trueUtcMs()
            if (rem <= 0.0) break
            when {
                rem > 30.0 -> delay((rem - 20.0).toLong().coerceAtLeast(1L))
                rem > 8.0 -> delay(2L)
                else -> { /* tight spin */ }
            }
        }

        if (!running.get()) {
            freshSess?.close()
            return
        }

        val actualSendElapsed = NtpClock.trueUtcMs() - startMs
        val heldAckDef = fireSess.sendPrebuiltWithTracker(heldPid, heldJson)
        val propAckDef = fireSess.sendPrebuiltWithTracker(propPid, propJson)

        val estHitElapsed = actualSendElapsed + finalRtt / 2.0
        BotLogBus.log(
            String.format(
                Locale.US,
                "DUAL-FIRE [%s] Sent at +%.3fs | RTT=%.0fms | Est hit +%.3fs (Target +%.3fs)",
                if (freshSess != null) "FRESH-WS" else "MAIN-WS",
                actualSendElapsed / 1000.0, finalRtt, estHitElapsed / 1000.0, targetOffsetMs / 1000.0
            )
        )

        val heldAck = withTimeoutOrNull(2000L) { heldAckDef?.await() }
        val propAck = withTimeoutOrNull(2000L) { propAckDef?.await() }
        val hCode = heldAck?.optInt("code", -1) ?: -1
        val pCode = propAck?.optInt("code", -1) ?: -1

        val ev4 = withTimeoutOrNull(if (freshSess != null) 2500L else 600L) {
            fireSess.event4Channel.receive()
        }
        if (ev4 != null) {
            val em = extractMsgDict(ev4)
            val passedSec = em.optInt("passed_time", -1)
            val isWin = em.optBoolean("is_win", false)
            val targetSec = cfg.targetDisplaySec
            val verdict = when {
                passedSec == targetSec -> "EXACT ${targetSec}s!"
                passedSec < targetSec -> "EARLY (${passedSec}s)"
                else -> "LATE (${passedSec}s)"
            }
            BotLogBus.log("EVENT 4 | passed_time=${passedSec}s | is_win=$isWin -> $verdict | ACKs: Held=$hCode Prop=$pCode")
            onStatusUpdate("Last: ${passedSec}s | Waiting...")

            if (passedSec in 1 until targetSec) {
                timingCalibMs = (timingCalibMs + 120.0).coerceIn(-380.0, 380.0)
            } else if (passedSec > targetSec) {
                timingCalibMs = (timingCalibMs - 120.0).coerceIn(-380.0, 380.0)
            }
        } else {
            BotLogBus.log("Finish ACKs: Held=$hCode | Prop=$pCode")
            onStatusUpdate("Finished RID ${sess.rid} | Waiting...")
        }

        freshSess?.close()
    }
}
