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
    private val pidGen = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    val events = Channel<JSONObject>(Channel.UNLIMITED)
    val event4Channel = Channel<JSONObject>(Channel.UNLIMITED)

    @Volatile var ws: WebSocket? = null
    @Volatile var isConnected: Boolean = false
    @Volatile var rid: Long = 0L
    @Volatile var activeStartMs: Long = 0L
    @Volatile var activeGamerCount: Int = 1

    private var openDeferred: CompletableDeferred<Boolean>? = null

    fun nextPid(): Int = pidGen.getAndIncrement()

    suspend fun connect(timeoutMs: Long = 10_000L): Boolean {
        close()
        val opened = CompletableDeferred<Boolean>()
        openDeferred = opened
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
        val hb = sendCmd("CMD_HEART_BEAT", JSONObject().put("secret", cred.secret), 5000L)
        return hb != null && hb.optInt("code", -1) == 200
    }

    private fun handleIncoming(text: String) {
        val msg = try { JSONObject(text) } catch (_: Exception) { return }
        val ev = msg.optInt("event", -1)
        val pid = msg.optInt("packet_id", -1)
        val msgRid = msg.optLong("rid", 0L)
        if (msgRid > 0L && rid == 0L) {
            rid = msgRid
        }
        if (pid > 0) {
            pending.remove(pid)?.complete(msg)
        }
        if (ev > 0) {
            if (ev == 4) {
                event4Channel.trySend(msg)
            }
            events.trySend(msg)
        }
    }

    private fun failAllPending() {
        val keys = pending.keys.toList()
        for (k in keys) {
            pending.remove(k)?.cancel()
        }
    }

    fun buildPacketJson(command: String, extraParams: JSONObject = JSONObject(), overrideRid: Long? = null): Pair<Int, String> {
        val pid = nextPid()
        val p = JSONObject(extraParams.toString())
        p.put("uid", cred.uid)
        p.put("rid", overrideRid ?: rid)
        val root = JSONObject()
        root.put("packet_id", pid)
        root.put("command", command)
        root.put("param", p)
        return pid to root.toString()
    }

    suspend fun sendCmd(
        command: String,
        extraParams: JSONObject = JSONObject(),
        timeoutMs: Long = 3500L,
        overrideRid: Long? = null
    ): JSONObject? {
        val sock = ws ?: return null
        if (!isConnected) return null
        val (pid, json) = buildPacketJson(command, extraParams, overrideRid)
        val def = CompletableDeferred<JSONObject>()
        pending[pid] = def
        val sent = sock.send(json)
        if (!sent) {
            pending.remove(pid)
            return null
        }
        return try {
            withTimeoutOrNull(timeoutMs) { def.await() }
        } finally {
            pending.remove(pid)
        }
    }

    fun sendRawWithTracker(pid: Int, json: String): CompletableDeferred<JSONObject>? {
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
        // Discard 1st wake-up heartbeat, measure 2nd warm RTT
        sendCmd("CMD_HEART_BEAT", JSONObject().put("secret", cred.secret), 1500L)
        val t0 = NtpClock.trueUtcMs()
        val r2 = sendCmd("CMD_HEART_BEAT", JSONObject().put("secret", cred.secret), 1500L)
        val t1 = NtpClock.trueUtcMs()
        if (r2 == null) return fallbackMs
        val rtt = t1 - t0
        return rtt.coerceIn(4.0, 260.0)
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

    // Trio shared Stage-2 coordination per RID
    private class TrioMatchSync {
        val supBoards = ConcurrentHashMap<String, List<BlockInfo>>()
        val supReady = ConcurrentHashMap<String, CompletableDeferred<List<BlockInfo>>>()
        val supTasks = ConcurrentHashMap<String, CompletableDeferred<SupporterTask?>>()
        val whPushedBarrier = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        val diamFarmDoneBarrier = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    }

    private sealed class SupporterTask {
        object Idle : SupporterTask()
        data class PushWarehouse(val plan: SupporterHuntPlan) : SupporterTask()
        data class FarmDiamonds(val path: List<Int>) : SupporterTask()
    }

    private val trioSyncMap = ConcurrentHashMap<Long, TrioMatchSync>()

    fun start(scope: CoroutineScope, onStatusUpdate: (String) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        BotLogBus.setRunning(true)

        rootJob = scope.launch(Dispatchers.IO) {
            try {
                BotLogBus.log("Starting Alpaca Mobile Engine (${if (cfg.isTrioMode) "TRIO 3P" else "SOLO"} | Target=${String.format(Locale.US, "%.2fs", cfg.targetSec)} | Threads=${NativeSolver.recommendedThreads(cfg.maxThreads)})")
                onStatusUpdate("Syncing True-UTC NTP...")
                NtpClock.sync()

                val leaderCred = AccountCred("LEADER", cfg.leaderUid, cfg.leaderSecret)
                if (!cfg.isTrioMode) {
                    onStatusUpdate("Solo Armed | Waiting for WePlay match...")
                    runAccountLoop(leaderCred, isLeader = true, onStatusUpdate = onStatusUpdate)
                } else {
                    val creds = mutableListOf(leaderCred)
                    if (cfg.sup1Uid > 0L && cfg.sup1Secret.isNotBlank()) {
                        creds.add(AccountCred("SUP1", cfg.sup1Uid, cfg.sup1Secret))
                    }
                    if (cfg.sup2Uid > 0L && cfg.sup2Secret.isNotBlank()) {
                        creds.add(AccountCred("SUP2", cfg.sup2Uid, cfg.sup2Secret))
                    }
                    onStatusUpdate("Trio Armed (${creds.size} accts) | Waiting for match...")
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
        for (s in activeSessions) {
            s.close()
        }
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
                BotLogBus.log("[${cred.role}] Connect failed, retrying in 3s...")
                delay(3000L)
                continue
            }
            BotLogBus.log("[${cred.role} | UID ${cred.uid}] Connected (${if (cfg.verifyEvent4FreshWs) "Fresh-WS Verify ON" else "WePlay UI Safe Mode"}). Waiting for match...")

            val hbJob = CoroutineScope(Dispatchers.IO).launch {
                while (running.get() && sess.isConnected) {
                    delay(5000L)
                    if (!sess.isConnected) break
                    sess.sendCmd("CMD_HEART_BEAT", JSONObject().put("secret", cred.secret), 3000L)
                }
            }

            try {
                while (running.get() && sess.isConnected) {
                    val evMsg = withTimeoutOrNull(2000L) { sess.events.receive() } ?: continue
                    val ev = evMsg.optInt("event", -1)
                    val evRid = evMsg.optLong("rid", 0L)
                    if (evRid > 0L) sess.rid = evRid

                    if (ev == 2) {
                        handleEvent2Match(sess, evMsg, isLeader, onStatusUpdate)
                        sess.rid = 0L
                        sess.drainEvents()
                    }
                }
            } finally {
                hbJob.cancel()
                sess.close()
            }
            if (running.get()) {
                BotLogBus.log("[${cred.role}] Disconnected — reconnecting in 2s...")
                delay(2000L)
            }
        }
    }

    private suspend fun handleEvent2Match(
        sess: WsSession,
        ev2: JSONObject,
        isLeader: Boolean,
        onStatusUpdate: (String) -> Unit
    ) {
        val msg = ev2.optJSONObject("message") ?: return
        val rid = ev2.optLong("rid", sess.rid)
        if (rid <= 0L) return
        sess.rid = rid

        var startMs = msg.optLong("start_time", 0L)
        if (startMs in 1L..99_999_999_999L) startMs *= 1000L
        if (startMs <= 0L) startMs = NtpClock.trueUtcMs().toLong()
        sess.activeStartMs = startMs

        val gamers = msg.optJSONArray("gamers")
        val gamerCount = gamers?.length() ?: 1
        sess.activeGamerCount = gamerCount

        val lagMs = (NtpClock.trueUtcMs() - startMs).toLong()
        val targetOffsetMs = NtpClock.computeTargetOffsetMs(startMs, cfg.targetOffsetMs, timingCalibMs)

        if (isLeader) {
            BotLogBus.log("RID Captured: $rid | Gamers=$gamerCount")
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "[%s] start_ms=%d (.%03d) | Lag=%+dms | Target=+%.3fs (Cal: %+.0fms)",
                    sess.cred.role, startMs, startMs % 1000L, lagMs, targetOffsetMs / 1000.0, timingCalibMs
                )
            )
            onStatusUpdate("RID $rid | Stage 1...")
        } else {
            BotLogBus.log("[${sess.cred.role}] Joined RID $rid (Stage 1)")
        }

        // ---- STAGE 1 ----
        val stg1Blocks = BoardGraph.parsePileBlocks(msg.optJSONArray("pile_blocks"))
        if (stg1Blocks.isNotEmpty()) {
            val s1Res = withContext(Dispatchers.Default) {
                NativeSolver.solveMode0(
                    blocks = stg1Blocks,
                    allowHT = false,
                    allowWH = false,
                    timeoutMs = 1500,
                    beamMultPct = 100,
                    waveCount = 1,
                    maxThreads = 1
                )
            }
            if (s1Res != null) {
                if (isLeader) {
                    BotLogBus.log("[STAGE 1] ${s1Res.cleared}/${s1Res.total} in ${s1Res.elapsedMs}ms (${s1Res.hitbox}) -> sending ${s1Res.moves.size} moves")
                }
                executeSimpleMoves(sess, stg1Blocks, s1Res.moves, paceMs = 42L)
            }
        }

        // ---- WAIT FOR EVENT 14 (STAGE 2) ----
        var ev14Msg: JSONObject? = null
        val waitEnd = System.currentTimeMillis() + 12_000L
        while (running.get() && sess.isConnected && System.currentTimeMillis() < waitEnd) {
            val nxt = withTimeoutOrNull(500L) { sess.events.receive() } ?: continue
            val eType = nxt.optInt("event", -1)
            if (eType == 14) {
                ev14Msg = nxt.optJSONObject("message")
                break
            }
            if (eType == 4 || eType == 18) {
                BotLogBus.log("[${sess.cred.role}] Match ended early (Event $eType).")
                return
            }
        }

        val s2Blocks = BoardGraph.parsePileBlocks(ev14Msg?.optJSONArray("pile_blocks"))
        if (s2Blocks.isEmpty()) {
            BotLogBus.log("[${sess.cred.role}] No Stage 2 blocks received.")
            return
        }

        val useTrioCoop = cfg.isTrioMode && gamerCount >= 2

        if (!useTrioCoop) {
            if (!isLeader) return
            runSoloStage2(sess, s2Blocks, startMs, targetOffsetMs, onStatusUpdate)
        } else {
            val sync = trioSyncMap.computeIfAbsent(rid) { TrioMatchSync() }
            if (isLeader) {
                runTrioLeaderStage2(sess, s2Blocks, startMs, targetOffsetMs, sync, onStatusUpdate)
                trioSyncMap.remove(rid)
            } else {
                runTrioSupporterStage2(sess, s2Blocks, sync)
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
                sess.sendCmd("CMD_TOUCH_BLOCK", JSONObject().put("block_id", bid).put("block_state", 0), 2500L)
                nextAt = NtpClock.trueUtcMs() + paceMs
            }
        }
    }

    // ---------------------------------------------------------
    // SOLO STAGE 2 (3-Wave 18-Profile Native C++17 + 45s Dual-Fire)
    // ---------------------------------------------------------
    private suspend fun runSoloStage2(
        sess: WsSession,
        blocks: List<BlockInfo>,
        startMs: Long,
        targetOffsetMs: Double,
        onStatusUpdate: (String) -> Unit
    ) {
        totalMatches.incrementAndGet()
        val elapsedSoFar = NtpClock.trueUtcMs() - startMs
        val availSolveMs = (targetOffsetMs - elapsedSoFar - 15_500.0).toInt().coerceIn(5_000, 17_500)
        BotLogBus.log("[SOLO] Stage 2 (${blocks.size} blocks) -> Native C++17 3-Wave Beam (budget ${availSolveMs / 1000.0}s)...")
        onStatusUpdate("RID ${sess.rid} | Solving ${blocks.size} blocks...")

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
            onStatusUpdate("RID ${sess.rid} | 225/225 Solved! Pacing...")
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

    // ---------------------------------------------------------
    // TRIO LEADER STAGE 2 (Solo-First Own-WH + Co-op Rescue)
    // ---------------------------------------------------------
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
        val pass1Budget = (targetOffsetMs - elapsedSoFar - 18_000.0).toInt().coerceIn(4_500, 11_000)

        BotLogBus.log("[TRIO LEADER] Stage 2 (${blocks.size} blocks) -> Pass 1 Solo-First + Own-WH (${pass1Budget / 1000.0}s)...")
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
            // Leader clears 100% solo — Supporters stay completely IDLE!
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
            onStatusUpdate("RID ${sess.rid} | Trio Solo-First 225/225!")
            executeLeaderMovesAndFire(sess, blocks, res1.moves, true, startMs, targetOffsetMs, onStatusUpdate)
            return
        }

        // ---- CO-OP RESCUE (Wait briefly for Supporters' Stage-2 boards) ----
        val waitSupUntil = System.currentTimeMillis() + 1200L
        while (sync.supBoards.isEmpty() && System.currentTimeMillis() < waitSupUntil && running.get()) {
            delay(80L)
        }

        var chosenMoves = res1?.moves ?: emptyList()
        var chosenFull = false
        var coopBorrowPlan: Triple<String, SupporterHuntPlan, Int>? = null // (supRole, huntPlan, insertAtLeaderIdx)

        if (res1 != null && res1.moves.isNotEmpty() && sync.supBoards.isNotEmpty()) {
            BotLogBus.log("[TRIO CO-OP] Leader Pass 1 got ${res1.cleared}/${res1.total}. Planning Supporter Warehouse Rescue...")
            onStatusUpdate("RID ${sess.rid} | Trio Co-op Rescue...")

            val leaderTopo = withContext(Dispatchers.Default) { BoardGraph.buildTopology(blocks) }
            val supTopos = withContext(Dispatchers.Default) {
                sync.supBoards.mapValues { BoardGraph.buildTopology(it.value) }
            }

            // Build rescue candidates at 3 prefix checkpoints of res1.moves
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
                val huntPlan: SupporterHuntPlan,
                val pullBlockId: String
            )

            val batchInputs = ArrayList<CoopCandidateInput>()
            val candMeta = HashMap<Int, RescueCandidateMeta>()
            var nextCid = 0

            withContext(Dispatchers.Default) {
                for (cp in checkpoints) {
                    val sim = BoardGraph.simulateLeaderPrefix(leaderTopo, res1.moves, cp)
                    if (!sim.valid || sim.whIdx >= 0) continue

                    // Find tray pairs (count == 2) that a single Supporter borrow can instantly match!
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

                            // After pulling Supporter's gift tile of type `pt`, those 2 tray tiles match & vanish!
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
                            candMeta[cid] = RescueCandidateMeta(
                                candId = cid,
                                prefixMoves = res1.moves.subList(0, cp),
                                supRole = supRole,
                                huntPlan = hunt,
                                pullBlockId = hunt.targetBlockId
                            )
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
                    // Sentinel cmd=154 means pull Supporter's warehouse block after barrier!
                    combined.add(SolverMove(154, -1))
                    combined.addAll(winner.moves)
                    chosenMoves = combined
                    coopBorrowPlan = Triple(meta.supRole, meta.huntPlan, meta.prefixMoves.size)

                    if (chosenFull) {
                        val fc = fullClears.incrementAndGet()
                        BotLogBus.log(
                            "[TRIO CO-OP] RESCUE FULL CLEAR ${winner.cleared}/${blocks.size} via ${meta.supRole} borrow (type=${meta.huntPlan.targetType}, cost=${meta.huntPlan.totalCost}) | Session $fc/${totalMatches.get()}"
                        )
                    } else {
                        BotLogBus.log("[TRIO CO-OP] Improved to ${winner.cleared}/${blocks.size} via ${meta.supRole} borrow")
                    }
                }
            }
        }

        // Dispatch tasks to supporters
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
            is SupporterTask.Idle -> {
                BotLogBus.log("[$role] Staying IDLE (Leader solo-clearing).")
            }
            is SupporterTask.PushWarehouse -> {
                val plan = task.plan
                BotLogBus.log("[$role] Running WH hunt (${plan.path.size} moves -> push ${plan.targetBlockId})...")
                var nextAt = NtpClock.trueUtcMs()
                for (bi in plan.path) {
                    if (!running.get() || !sess.isConnected) break
                    val now = NtpClock.trueUtcMs()
                    if (now < nextAt) delay((nextAt - now).toLong().coerceAtLeast(1L))
                    sess.sendCmd("CMD_TOUCH_BLOCK", JSONObject().put("block_id", blocks[bi].id).put("block_state", 0), 2500L)
                    nextAt = NtpClock.trueUtcMs() + 56L
                }
                delay(120L)
                val pushAck = sess.sendCmd(
                    "CMD_CHOOSE_COMMON_BLOCK",
                    JSONObject().put("id", plan.targetBlockId).put("type", plan.targetType),
                    3000L
                )
                val ok = (pushAck?.optInt("code", -1) == 200)
                BotLogBus.log("[$role] WH Push ${plan.targetBlockId} -> ${if (ok) "OK (200)" else "ERR (${pushAck?.optInt("code")})"}")
                sync.whPushedBarrier.computeIfAbsent(role) { CompletableDeferred() }.complete(ok)
            }
            is SupporterTask.FarmDiamonds -> {
                var nextAt = NtpClock.trueUtcMs()
                for (bi in task.path) {
                    if (!running.get() || !sess.isConnected) break
                    val now = NtpClock.trueUtcMs()
                    if (now < nextAt) delay((nextAt - now).toLong().coerceAtLeast(1L))
                    sess.sendCmd("CMD_TOUCH_BLOCK", JSONObject().put("block_id", blocks[bi].id).put("block_state", 0), 2500L)
                    nextAt = NtpClock.trueUtcMs() + 56L
                }
                sync.diamFarmDoneBarrier.computeIfAbsent(role) { CompletableDeferred() }.complete(true)
            }
        }
    }

    // ---------------------------------------------------------
    // LEADER EXECUTION + ZERO-JITTER 45s DUAL-FIRE
    // ---------------------------------------------------------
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

        // Hold the very last pile touch (cmd==150) for exact 45s firing if full clear!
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
                    val ack = sess.sendCmd("CMD_TOUCH_BLOCK", JSONObject().put("block_id", b.id).put("block_state", 0), 2500L)
                    val code = ack?.optInt("code", -1) ?: -1
                    if (code != 200) {
                        rejects++
                        if (rejects <= 8) BotLogBus.log("Move ${i + 1}/${moves.size} rejected (code=$code) -> ${b.id}")
                    }
                    nextAt = NtpClock.trueUtcMs() + paceMs
                }
                16 -> {
                    val b = blocks.getOrNull(m.value) ?: continue
                    delay(90L)
                    val ack = sess.sendCmd("CMD_CHOOSE_COMMON_BLOCK", JSONObject().put("id", b.id).put("type", b.type), 3000L)
                    BotLogBus.log("Own WH Push (16) ${b.id} -> code=${ack?.optInt("code")}")
                    nextAt = NtpClock.trueUtcMs() + 90.0
                }
                153 -> {
                    val b = blocks.getOrNull(m.value) ?: continue
                    delay(90L)
                    val ack = sess.sendCmd("CMD_TOUCH_BLOCK", JSONObject().put("block_id", b.id).put("block_state", 3), 3000L)
                    BotLogBus.log("Own WH Pull (153) ${b.id} -> code=${ack?.optInt("code")}")
                    nextAt = NtpClock.trueUtcMs() + 90.0
                }
                154 -> {
                    // Co-op Supporter Warehouse Pull Barrier
                    if (coopBorrowRole != null && coopBorrowBlockId != null && sync != null) {
                        BotLogBus.log("Waiting for $coopBorrowRole WH push ($coopBorrowBlockId)...")
                        val barrier = sync.whPushedBarrier.computeIfAbsent(coopBorrowRole) { CompletableDeferred() }
                        withTimeoutOrNull(14_000L) { barrier.await() }
                        delay(110L)
                        val ack = sess.sendCmd("CMD_TOUCH_BLOCK", JSONObject().put("block_id", coopBorrowBlockId).put("block_state", 3), 3000L)
                        BotLogBus.log("Co-op WH Pull (153) $coopBorrowBlockId -> code=${ack?.optInt("code")}")
                        nextAt = NtpClock.trueUtcMs() + 90.0
                    }
                }
                21 -> {
                    delay(120L)
                    val tryTypes = listOf(m.value) + m.htFallbacks
                    var accepted = false
                    for (ht in tryTypes) {
                        val ack = sess.sendCmd("CMD_CHOOSE_HOT_TIME_BLOCK", JSONObject().put("block_type", ht), 3000L)
                        val code = ack?.optInt("code", -1) ?: -1
                        if (code == 200) {
                            BotLogBus.log("HOT TIME (21) ACCEPTED -> Type $ht")
                            accepted = true
                            break
                        }
                    }
                    if (!accepted) BotLogBus.log("HOT TIME (21) not accepted for type ${m.value}")
                    delay(250L)
                    nextAt = NtpClock.trueUtcMs() + paceMs
                }
            }
        }

        if (heldBlockId == null) {
            BotLogBus.log("Match moves completed (no held 45s tile).")
            return
        }

        // ---- ZERO-JITTER EXACT-SECOND LAUNCH ----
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
        onStatusUpdate(String.format(Locale.US, "RID %d | Holding for %.2fs...", sess.rid, targetOffsetMs / 1000.0))

        // Phase 1: Coarse sleep until ~2.2s before launch
        val wakeEarlyMs = startMs + targetOffsetMs - 2200.0
        while (running.get() && NtpClock.trueUtcMs() < wakeEarlyMs) {
            val left = (wakeEarlyMs - NtpClock.trueUtcMs()).toLong()
            delay(left.coerceAtMost(250L).coerceAtLeast(5L))
        }

        // Optional Fresh-WS push-slot reclaim ONLY if user explicitly enabled Verify Event 4
        var fireSess = sess
        var freshSess: WsSession? = null
        if (cfg.verifyEvent4FreshWs && running.get()) {
            val fs = WsSession(sess.cred, cfg.wsUrl, httpClient)
            fs.rid = sess.rid
            if (fs.connect(3000L)) {
                val ent = fs.sendCmd("CMD_ENTER_GAME", JSONObject(), 1800L, overrideRid = sess.rid)
                if (ent?.optInt("code", -1) == 200) {
                    freshSess = fs
                    fireSess = fs
                    BotLogBus.log("[FRESH-WS] Connected & reclaimed push slot for Event 4 verification")
                } else {
                    fs.close()
                }
            }
        }

        // Phase 2: Fresh warm RTT right before launch + pre-serialize exact JSON frames
        val finalRtt = fireSess.measureWarmRttMs(warmRtt)
        val sendAtMs = startMs + targetOffsetMs - (finalRtt / 2.0)

        val (heldPid, heldJson) = fireSess.buildPacketJson(
            "CMD_TOUCH_BLOCK",
            JSONObject().put("block_id", heldBlockId).put("block_state", 0),
            overrideRid = sess.rid
        )
        val (propPid, propJson) = fireSess.buildPacketJson(
            "CMD_USE_PROP",
            JSONObject().put("prop_id", "3-${sess.cred.uid}").put("block_id", "p"),
            overrideRid = sess.rid
        )

        // Phase 3: Medium sleep -> Tight spin-wait to sub-millisecond accuracy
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
        val heldAckDef = fireSess.sendRawWithTracker(heldPid, heldJson)
        val propAckDef = fireSess.sendRawWithTracker(propPid, propJson)

        val estHitElapsed = actualSendElapsed + finalRtt / 2.0
        BotLogBus.log(
            String.format(
                Locale.US,
                "DUAL-FIRE [%s] Sent at +%.3fs | RTT=%.0fms | Est hit +%.3fs (Target +%.3fs)",
                if (freshSess != null) "FRESH-WS" else "MAIN-WS",
                actualSendElapsed / 1000.0, finalRtt, estHitElapsed / 1000.0, targetOffsetMs / 1000.0
            )
        )

        val heldAck = withTimeoutOrNull(2500L) { heldAckDef?.await() }
        val propAck = withTimeoutOrNull(2500L) { propAckDef?.await() }
        val hCode = heldAck?.optInt("code", -1) ?: -1
        val pCode = propAck?.optInt("code", -1) ?: -1

        // Check Event 4 if received (either via Fresh-WS or Main-WS)
        val ev4 = withTimeoutOrNull(if (freshSess != null) 2500L else 600L) {
            fireSess.event4Channel.receive()
        }
        if (ev4 != null) {
            val em = ev4.optJSONObject("message")
            val passedSec = em?.optInt("passed_time", -1) ?: -1
            val isWin = em?.optBoolean("is_win", false) ?: false
            val targetSec = cfg.targetDisplaySec
            val verdict = when {
                passedSec == targetSec -> "EXACT ${targetSec}s!"
                passedSec < targetSec -> "EARLY (${passedSec}s < ${targetSec}s)"
                else -> "LATE (${passedSec}s > ${targetSec}s)"
            }
            BotLogBus.log("EVENT 4 | passed_time=${passedSec}s | is_win=$isWin -> $verdict | ACKs: Held=$hCode Prop=$pCode")
            onStatusUpdate("Last Match: ${passedSec}s ($verdict) | Waiting...")

            // Gentle auto-calibration if off target
            if (passedSec in 1 until targetSec) {
                timingCalibMs = (timingCalibMs + 90.0).coerceIn(-600.0, 600.0)
            } else if (passedSec > targetSec) {
                timingCalibMs = (timingCalibMs - 90.0).coerceIn(-600.0, 600.0)
            }
        } else {
            BotLogBus.log("Finish ACKs: Held=$hCode | Prop=$pCode (WePlay UI handles Win screen directly)")
            onStatusUpdate("Finished RID ${sess.rid} (Held=$hCode) | Waiting...")
        }

        freshSess?.close()
    }
}
