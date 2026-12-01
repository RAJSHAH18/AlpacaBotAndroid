package com.alpaca.bot

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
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

private sealed class ActionCmd {
    data class Touch(val blockId: String, val uid: Long) : ActionCmd()
    data class WhPush(val blockId: String, val uid: Long) : ActionCmd()
    data class WhPull(val blockId: String, val uid: Long) : ActionCmd()
    data class HotTime(val blockType: Int, val uid: Long, val fallbacks: List<Int> = emptyList()) : ActionCmd()
    data class Prop(val propId: String, val uid: Long) : ActionCmd()
    data class HoldFinal153(val blockId: String, val uid: Long) : ActionCmd()
}

private data class SupParticipantSpec(
    val preSeq: MutableList<ActionCmd.Touch>,
    val barrierCmds: List<ActionCmd>,
    val canPushEarly: Boolean,
    val waitForOwner: String?
)

private data class SupActionSpec(
    val kind: String, // "LEADER_HT", "COOP_HT", "SUP_BORROW"
    val owner: String?,
    val participants: Map<String, SupParticipantSpec>,
    val leaderHtType: Int? = null,
    val sup1HtType: Int? = null,
    val sup2HtType: Int? = null,
    val desc: String = ""
)

private sealed class BurstOutcome {
    object Completed : BurstOutcome()
    data class Dropped(val remaining: List<ActionCmd>) : BurstOutcome()
}

class WsSession(
    val cred: AccountCred,
    private val wsUrl: String,
    private val client: OkHttpClient
) {
    private val pidGen = AtomicInteger((System.currentTimeMillis() % 8_000_000L).toInt().coerceAtLeast(1))
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    val lateAckPids = ConcurrentHashMap.newKeySet<Int>()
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
            if (msg.optInt("code", -1) == 200) {
                lateAckPids.add(pid)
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

    suspend fun measureWarmRttMs(fallbackMs: Double = 28.0): Double {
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

    @Volatile private var soloCalMs: Double = 0.0
    @Volatile private var trioCalMs: Double = 0.0
    private val fullClears = AtomicInteger(0)
    private val totalMatches = AtomicInteger(0)

    private class MatchContext(
        val rid: Long,
        val leaderUid: Long,
        val leaderSecret: String
    ) {
        @Volatile var startMs: Long = 0L
        @Volatile var serverAheadMs: Double = 0.0
        @Volatile var gamerCount: Int = 1
        @Volatile var roomMode: String = "SOLO"
        @Volatile var rttSec: Double = 0.04
        @Volatile var propFired: Boolean = false
        @Volatile var heldSeq: List<ActionCmd>? = null
        @Volatile var heldFired: Boolean = false
        @Volatile var event4Logged: Boolean = false
        @Volatile var lastTargetOffMs: Double = 45220.0
        @Volatile var postHammerEv12Cnt: Int = 0
        @Volatile var postHammerOtherCnt: Int = 0
        @Volatile var pauseOldHb: Boolean = false
        @Volatile var planReady: Boolean = false
        @Volatile var leaderDone: Boolean = false
        @Volatile var prefixDone: Boolean = false
        @Volatile var supWaitForPrefix: Boolean = false

        val event4Ready = CompletableDeferred<Boolean>()
        val planReadyEvent = CompletableDeferred<Boolean>()
        val prefixDoneEvent = CompletableDeferred<Boolean>()
        val leaderDoneEvent = CompletableDeferred<Boolean>()

        // Solo cached move queues across reconnects
        @Volatile var soloS1Rem: List<ActionCmd> = emptyList()
        @Volatile var soloS2Rem: List<ActionCmd> = emptyList()
        @Volatile var soloS2Started: Boolean = false

        // Trio Stage 2 shared boards & coordinated segments
        @Volatile var sup1Blocks: List<BlockInfo>? = null
        @Volatile var sup2Blocks: List<BlockInfo>? = null
        @Volatile var leaderBlocks: List<BlockInfo>? = null
        val sup1Ready = CompletableDeferred<Boolean>()
        val sup2Ready = CompletableDeferred<Boolean>()

        @Volatile var leaderPrefixRem: List<ActionCmd> = emptyList()
        @Volatile var leaderPrefixDone: Boolean = false
        @Volatile var leaderSegments: List<List<ActionCmd>> = emptyList()
        @Volatile var leaderSegIdx: Int = 0
        @Volatile var leaderSegRem: List<ActionCmd> = emptyList()
        @Volatile var leaderBarrierDone: Boolean = false

        @Volatile var supActions: List<SupActionSpec> = emptyList()
        var leaderReadyEvents: List<CompletableDeferred<Boolean>> = emptyList()
        var supDoneEvents: List<Map<String, CompletableDeferred<Boolean>>> = emptyList()
        var leaderAckEvents: List<CompletableDeferred<Boolean>> = emptyList()

        // Per-supporter progress for lockstep + reconnect resume
        val supActIdx = ConcurrentHashMap<String, Int>()
        val supPreDone = ConcurrentHashMap<String, Boolean>()
        val supBarrierDone = ConcurrentHashMap<String, Boolean>()
        val supPreRem = ConcurrentHashMap<String, List<ActionCmd>>()
        val supBarrierRem = ConcurrentHashMap<String, List<ActionCmd>>()
        val supPrefetched = ConcurrentHashMap<String, MutableSet<Int>>()
    }

    private val matchMap = ConcurrentHashMap<Long, MatchContext>()

    private fun getMatch(rid: Long): MatchContext {
        return matchMap.computeIfAbsent(rid) {
            MatchContext(rid, cfg.leaderUid, cfg.leaderSecret)
        }
    }

    private fun getCalMs(m: MatchContext): Double {
        return if (m.roomMode == "SOLO") soloCalMs else trioCalMs
    }

    private fun computeHammerSendMs(m: MatchContext, rttSec: Double): Double? {
        if (m.startMs <= 0L) return null
        val oneWayMs = (rttSec * 500.0).coerceIn(5.0, 250.0)
        val tgtOff = NtpClock.computeTargetOffsetMs(m.startMs, cfg.targetOffsetMs, getCalMs(m))
        m.lastTargetOffMs = tgtOff
        return m.startMs.toDouble() + tgtOff - oneWayMs - m.serverAheadMs
    }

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
                BotLogBus.log(
                    "Starting Alpaca Engine v1.2 (${if (cfg.isTrioMode) "TRIO 3P" else "SOLO"} | Target=${String.format(Locale.US, "%.2fs", cfg.targetSec)} | Threads=${NativeSolver.recommendedThreads(cfg.maxThreads)})"
                )
                onStatusUpdate("Syncing True-UTC NTP...")
                NtpClock.sync()

                val leaderCred = AccountCred("LEADER", cfg.leaderUid, cfg.leaderSecret)
                if (!cfg.isTrioMode) {
                    onStatusUpdate("Solo Armed | Waiting for match...")
                    runAccountLoop(leaderCred, isLeader = true, onStatusUpdate = onStatusUpdate)
                } else {
                    val creds = mutableListOf(leaderCred)
                    if (cfg.sup1Uid > 0L && cfg.sup1Secret.isNotBlank()) {
                        creds.add(AccountCred("SUPPORTER1", cfg.sup1Uid, cfg.sup1Secret))
                    }
                    if (cfg.sup2Uid > 0L && cfg.sup2Secret.isNotBlank()) {
                        creds.add(AccountCred("SUPPORTER2", cfg.sup2Uid, cfg.sup2Secret))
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
        matchMap.clear()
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
                BotLogBus.log("[${cred.role}] Connect failed, retrying in 0.5s...")
                delay(500L)
                continue
            }
            BotLogBus.log(
                "[${cred.role} | UID ${cred.uid}] Connected (${if (cfg.verifyEvent4FreshWs) "Fresh-WS ON" else "WePlay UI Safe Mode"}). Waiting..."
            )

            val hbJob = CoroutineScope(Dispatchers.IO).launch {
                while (running.get() && sess.isConnected) {
                    delay(5000L)
                    if (!sess.isConnected) break
                    val mCtx = if (sess.rid > 0L) matchMap[sess.rid] else null
                    if (mCtx != null && mCtx.pauseOldHb) continue
                    sess.sendHeartbeat(3000L)
                }
            }

            try {
                // Reconnect mid-match resume if a match was already active for this RID
                val activeRid = sess.rid
                if (activeRid > 0L) {
                    val mCtx = matchMap[activeRid]
                    if (mCtx != null) {
                        sess.sendEnterGame(activeRid, 1500L)
                        delay(200L)
                        if (isLeader) {
                            if (mCtx.soloS1Rem.isNotEmpty()) {
                                val out = fireBurstAndTrack(sess, mCtx.soloS1Rem, mCtx, isPreset = true)
                                if (out is BurstOutcome.Dropped) {
                                    mCtx.soloS1Rem = out.remaining
                                    throw IOException("Drop resuming S1")
                                }
                                mCtx.soloS1Rem = emptyList()
                            }
                            if (mCtx.soloS2Started) {
                                if (mCtx.soloS2Rem.isNotEmpty()) {
                                    val out = fireBurstAndTrack(sess, mCtx.soloS2Rem, mCtx, isPreset = false)
                                    if (out is BurstOutcome.Dropped) {
                                        mCtx.soloS2Rem = out.remaining
                                        throw IOException("Drop resuming S2")
                                    }
                                    mCtx.soloS2Rem = emptyList()
                                    handlePostStage2Hammer(sess, mCtx, onStatusUpdate)
                                } else if (!mCtx.propFired || (mCtx.heldSeq != null && !mCtx.heldFired)) {
                                    handlePostStage2Hammer(sess, mCtx, onStatusUpdate)
                                }
                            } else if (mCtx.leaderBlocks != null && (!mCtx.leaderDone || (mCtx.heldSeq != null && !mCtx.heldFired))) {
                                executeLeaderStage2Coordinated(sess, mCtx, onStatusUpdate)
                            }
                        } else if (mCtx.planReady && mCtx.sup2Blocks != null || mCtx.sup1Blocks != null) {
                            executeSupporterActions(sess, cred.role, mCtx)
                        }
                    }
                }

                var stage1Fired = false
                var stage2Fired = false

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
                        val mCtx = getMatch(ridVal)
                        if (mCtx.startMs == 0L) {
                            if (isLeader) BotLogBus.log("RID Captured: $ridVal -> CMD_ENTER_GAME")
                            sess.sendEnterGame(ridVal, 1500L)
                            justEntered = true
                        }
                    }

                    // STAGE 1 (Event 2)
                    if (ev == 2 && !stage1Fired) {
                        val blocksS1 = BoardGraph.extractBlocks(msg, cred.uid)
                        if (blocksS1.isEmpty()) continue
                        stage1Fired = true

                        val mCtx = getMatch(sess.rid)
                        if (mCtx.startMs == 0L) {
                            var rawSt = msg.optLong("start_time", 0L)
                            if (rawSt <= 0L) rawSt = data.optLong("start_time", 0L)
                            mCtx.startMs = when {
                                rawSt in 1L..99_999_999_999L -> rawSt * 1000L
                                rawSt > 0L -> rawSt
                                else -> NtpClock.trueUtcMs().toLong()
                            }
                            val g2 = msg.optJSONArray("gamers")
                            mCtx.gamerCount = if (g2 != null && g2.length() > 0) g2.length() else 1
                            mCtx.roomMode = if (mCtx.gamerCount <= 1) "SOLO" else "TRIO(${mCtx.gamerCount}P)"
                            val lagMs = (NtpClock.trueUtcMs() - mCtx.startMs).toLong()
                            mCtx.serverAheadMs = if (lagMs < -5.0) {
                                minOf(650.0, (-lagMs).toDouble() + minOf(100.0, mCtx.rttSec * 500.0))
                            } else 0.0
                            val tgt = NtpClock.computeTargetOffsetMs(mCtx.startMs, cfg.targetOffsetMs, getCalMs(mCtx))
                            if (isLeader) {
                                BotLogBus.log(
                                    String.format(
                                        Locale.US,
                                        "[%s | %s] start_ms=%d (.%03d) | Lag=%+dms | Target=+%.3fs",
                                        cred.role, mCtx.roomMode, mCtx.startMs, mCtx.startMs % 1000L, lagMs, tgt / 1000.0
                                    )
                                )
                                onStatusUpdate("RID ${sess.rid} | Stage 1...")
                            }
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
                            val seq1 = s1Res.moves.mapNotNull { mv ->
                                if (mv.cmd == 150 && mv.value in blocksS1.indices) {
                                    ActionCmd.Touch(blocksS1[mv.value].id, cred.uid)
                                } else null
                            }
                            if (isLeader) {
                                BotLogBus.log("[STAGE 1] ${s1Res.cleared}/${s1Res.total} in ${s1Res.elapsedMs}ms (${s1Res.hitbox}) -> ${seq1.size} moves")
                                mCtx.soloS1Rem = seq1
                            }
                            val out1 = fireBurstAndTrack(sess, seq1, mCtx, isPreset = true)
                            if (out1 is BurstOutcome.Dropped) {
                                if (isLeader) mCtx.soloS1Rem = out1.remaining
                                throw IOException("Socket drop in Stage 1")
                            }
                            if (isLeader) {
                                mCtx.soloS1Rem = emptyList()
                                BotLogBus.log("Stage 1 Cleared! Waiting for Stage 2...")
                            }
                        }
                    }

                    // STAGE 2 (Event 14 or 15)
                    if ((ev == 14 || ev == 15) && !stage2Fired) {
                        val s2Blocks = BoardGraph.extractBlocks(msg, cred.uid)
                        if (s2Blocks.size < 30) continue
                        stage2Fired = true

                        val mCtx = getMatch(sess.rid)
                        if (mCtx.startMs == 0L) {
                            mCtx.startMs = NtpClock.trueUtcMs().toLong() - 2500L
                        }

                        val useTrioCoop = cfg.isTrioMode && mCtx.gamerCount >= 2
                        if (!useTrioCoop) {
                            if (isLeader) {
                                runSoloStage2Exact(sess, s2Blocks, mCtx, onStatusUpdate)
                            }
                        } else {
                            when (cred.role) {
                                "SUPPORTER1" -> {
                                    mCtx.sup1Blocks = s2Blocks
                                    mCtx.sup1Ready.complete(true)
                                    BotLogBus.log("[SUPPORTER1] Stage 2 collected (${s2Blocks.size} blocks). Standing by...")
                                    mCtx.planReadyEvent.await()
                                    if (mCtx.supActions.isNotEmpty()) {
                                        executeSupporterActions(sess, "SUPPORTER1", mCtx)
                                    } else {
                                        BotLogBus.log("[SUPPORTER1] Leader solved FULL BOARD solo — IDLE.")
                                    }
                                }
                                "SUPPORTER2" -> {
                                    mCtx.sup2Blocks = s2Blocks
                                    mCtx.sup2Ready.complete(true)
                                    BotLogBus.log("[SUPPORTER2] Stage 2 collected (${s2Blocks.size} blocks). Standing by...")
                                    mCtx.planReadyEvent.await()
                                    if (mCtx.supActions.isNotEmpty()) {
                                        executeSupporterActions(sess, "SUPPORTER2", mCtx)
                                    } else {
                                        BotLogBus.log("[SUPPORTER2] Leader solved FULL BOARD solo — IDLE.")
                                    }
                                }
                                else -> {
                                    mCtx.leaderBlocks = s2Blocks
                                    runTrioLeaderStage2Exact(sess, s2Blocks, mCtx, onStatusUpdate)
                                }
                            }
                        }
                    }
                }
            } finally {
                hbJob.cancel()
                sess.close()
            }
            if (running.get()) {
                BotLogBus.log("[${cred.role}] Reconnecting in 0.3s...")
                delay(300L)
            }
        }
    }

    // ==========================================================================
    // 1. EXACT new.py SOLO STAGE 2 (3-Wave 18-Profile + 45.22s Hold/Dual-Fire)
    // ==========================================================================
    private suspend fun runSoloStage2Exact(
        sess: WsSession,
        blocks: List<BlockInfo>,
        mCtx: MatchContext,
        onStatusUpdate: (String) -> Unit
    ) {
        totalMatches.incrementAndGet()
        mCtx.soloS2Started = true
        val elapsedMs = maxOf(0.0, NtpClock.trueUtcMs() - mCtx.startMs.toDouble())
        val wireEstMs = blocks.size * 66.0 + 4200.0
        val targetOff = NtpClock.computeTargetOffsetMs(mCtx.startMs, cfg.targetOffsetMs, getCalMs(mCtx))
        val availMs = (targetOff - elapsedMs - wireEstMs).toInt().coerceIn(6_500, 16_500)

        BotLogBus.log("[SOLO] Stage 2 (${blocks.size} blocks) -> 3-Wave 18-Profile C++17 (budget ${String.format(Locale.US, "%.1fs", availMs / 1000.0)})...")
        onStatusUpdate("RID ${sess.rid} | Solving ${blocks.size}...")

        val res = withContext(Dispatchers.Default) {
            NativeSolver.solveMode0(
                blocks = blocks,
                allowHT = true,
                allowWH = false,
                timeoutMs = availMs,
                beamMultPct = 100,
                waveCount = 3,
                maxThreads = cfg.maxThreads
            )
        }
        if (res == null || res.moves.isEmpty()) {
            BotLogBus.log("[SOLO] Empty solver result.")
            return
        }

        val isFull = res.cleared >= blocks.size && res.effTrayLen <= 6
        val allCmds = ArrayList<ActionCmd>(res.moves.size)
        for (mv in res.moves) {
            when (mv.cmd) {
                150 -> if (mv.value in blocks.indices) allCmds.add(ActionCmd.Touch(blocks[mv.value].id, sess.cred.uid))
                21 -> allCmds.add(ActionCmd.HotTime(mv.value, sess.cred.uid, mv.htFallbacks))
            }
        }

        // Exact new.py hold logic: final [150] or final [150, 21] held for 45.22s dual-fire!
        if (isFull && allCmds.size > 1 && allCmds.last() is ActionCmd.Touch) {
            mCtx.heldSeq = listOf(allCmds.removeAt(allCmds.lastIndex))
            val fc = fullClears.incrementAndGet()
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "FULL CLEAR %d/%d (L=%d) in %.2fs | %s | %s | Session %d/%d",
                    res.cleared, blocks.size, res.effTrayLen, res.elapsedMs / 1000.0,
                    res.profileName, res.hitbox, fc, totalMatches.get()
                )
            )
        } else if (isFull && allCmds.size > 2 && allCmds.last() is ActionCmd.HotTime && allCmds[allCmds.size - 2] is ActionCmd.Touch) {
            val htLast = allCmds.removeAt(allCmds.lastIndex)
            val tLast = allCmds.removeAt(allCmds.lastIndex)
            mCtx.heldSeq = listOf(tLast, htLast)
            val fc = fullClears.incrementAndGet()
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "FULL CLEAR via HT %d/%d in %.2fs | %s | Session %d/%d",
                    res.cleared, blocks.size, res.elapsedMs / 1000.0, res.profileName, fc, totalMatches.get()
                )
            )
        } else {
            mCtx.heldSeq = null
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "PARTIAL %d/%d (L=%d) in %.2fs | %s",
                    res.cleared, blocks.size, res.effTrayLen, res.elapsedMs / 1000.0, res.profileName
                )
            )
        }

        mCtx.soloS2Rem = allCmds
        val out = fireBurstAndTrack(sess, allCmds, mCtx, isPreset = false)
        if (out is BurstOutcome.Dropped) {
            mCtx.soloS2Rem = out.remaining
            throw IOException("Socket drop during Solo Stage 2")
        }
        mCtx.soloS2Rem = emptyList()
        handlePostStage2Hammer(sess, mCtx, onStatusUpdate)
    }

    // ==========================================================================
    // 2. EXACT three2.py TRIO STAGE 2 (Solo-First + Multi-Round Co-op + Sup1/Sup2)
    // ==========================================================================
    private suspend fun runTrioLeaderStage2Exact(
        sess: WsSession,
        leaderBlocks: List<BlockInfo>,
        mCtx: MatchContext,
        onStatusUpdate: (String) -> Unit
    ) {
        totalMatches.incrementAndGet()
        val leaderTopo = withContext(Dispatchers.Default) { BoardGraph.buildTopology(leaderBlocks) }
        val n = leaderBlocks.size

        val elapsedMs = maxOf(0.0, NtpClock.trueUtcMs() - mCtx.startMs.toDouble())
        val targetOff = NtpClock.computeTargetOffsetMs(mCtx.startMs, cfg.targetOffsetMs, getCalMs(mCtx))
        val pass1Ms = (targetOff - elapsedMs - 18_000.0).toInt().coerceIn(5_000, 8_500)

        BotLogBus.log("[TRIO LEADER] Pass 1 Solo-First + Own-WH ($n blocks, ${String.format(Locale.US, "%.1fs", pass1Ms / 1000.0)})...")
        onStatusUpdate("RID ${sess.rid} | Trio Pass 1...")

        val res1 = withContext(Dispatchers.Default) {
            NativeSolver.solveMode0(
                blocks = leaderBlocks,
                allowHT = true,
                allowWH = true,
                timeoutMs = pass1Ms,
                beamMultPct = 100,
                waveCount = 2,
                maxThreads = cfg.maxThreads
            )
        }

        val p1Moves = res1?.moves ?: emptyList()
        val p1Cleared = res1?.cleared ?: 0
        val p1Tray = res1?.effTrayLen ?: 6
        val isSoloFull = (p1Cleared >= n && p1Tray <= 6)

        if (isSoloFull) {
            // Leader solved 100% solo -> Supporters stay IDLE (0 borrows)!
            val fc = fullClears.incrementAndGet()
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "[TRIO] SOLO FULL CLEAR %d/%d in %.2fs | Supporters IDLE | Session %d/%d",
                    p1Cleared, n, (res1?.elapsedMs ?: 0L) / 1000.0, fc, totalMatches.get()
                )
            )
            val built = buildSegmentsFromMoves(
                rawMoves = p1Moves,
                leaderTopo = leaderTopo,
                sup1Topo = null,
                sup2Topo = null,
                supActions = emptyList(),
                prefixLen = 0,
                safePrefix = emptyList(),
                n = n
            )
            mCtx.leaderPrefixRem = emptyList()
            mCtx.leaderPrefixDone = true
            mCtx.prefixDone = true
            mCtx.prefixDoneEvent.complete(true)
            mCtx.leaderSegments = built.segments
            mCtx.heldSeq = built.heldSeq
            mCtx.supActions = emptyList()
            mCtx.planReady = true
            mCtx.planReadyEvent.complete(true)
            executeLeaderStage2Coordinated(sess, mCtx, onStatusUpdate)
            return
        }

        // Wait up to 1.0s for Supporters' Stage 2 boards
        val waitUntil = System.currentTimeMillis() + 1000L
        while (mCtx.sup1Blocks == null && mCtx.sup2Blocks == null && System.currentTimeMillis() < waitUntil && running.get()) {
            delay(60L)
        }

        val sup1Blocks = mCtx.sup1Blocks
        val sup2Blocks = mCtx.sup2Blocks
        val sup1Topo = if (sup1Blocks != null) withContext(Dispatchers.Default) { BoardGraph.buildTopology(sup1Blocks) } else null
        val sup2Topo = if (sup2Blocks != null) withContext(Dispatchers.Default) { BoardGraph.buildTopology(sup2Blocks) } else null

        BotLogBus.log("[TRIO CO-OP] Pass 1 got $p1Cleared/$n (SUP1=${sup1Blocks?.size ?: 0}, SUP2=${sup2Blocks?.size ?: 0}). Planning multi-round rescue...")
        onStatusUpdate("RID ${sess.rid} | Trio Co-op...")

        // Stream safe clean prefix ending with empty warehouse if possible
        val safePrefix = ArrayList<ActionCmd>()
        var prefixLen = 0
        if (sup1Topo != null || sup2Topo != null) {
            val simCheck = BoardGraph.simulateLeaderPrefix(leaderTopo, p1Moves, minOf(p1Moves.size, (p1Moves.size * 0.45).toInt()))
            if (simCheck.valid && simCheck.whIdx < 0 && simCheck.cleared >= 25 && simCheck.cleared <= minOf(110, p1Cleared - 35)) {
                prefixLen = (p1Moves.size * 0.45).toInt()
                for (k in 0 until prefixLen) {
                    val mv = p1Moves[k]
                    if (mv.cmd == 150 && mv.value in leaderBlocks.indices) {
                        safePrefix.add(ActionCmd.Touch(leaderBlocks[mv.value].id, sess.cred.uid))
                    } else if (mv.cmd == 16 && mv.value in leaderBlocks.indices) {
                        safePrefix.add(ActionCmd.WhPush(leaderBlocks[mv.value].id, sess.cred.uid))
                    } else if (mv.cmd == 153 && mv.value in leaderBlocks.indices) {
                        safePrefix.add(ActionCmd.WhPull(leaderBlocks[mv.value].id, sess.cred.uid))
                    }
                }
            }
        }

        mCtx.leaderPrefixRem = safePrefix
        mCtx.leaderPrefixDone = safePrefix.isEmpty()
        if (safePrefix.isEmpty()) {
            mCtx.prefixDone = true
            mCtx.prefixDoneEvent.complete(true)
        }

        val planJob = CoroutineScope(Dispatchers.Default).async {
            planMultiRoundCoop(
                leaderBlocks = leaderBlocks,
                leaderTopo = leaderTopo,
                sup1Blocks = sup1Blocks,
                sup1Topo = sup1Topo,
                sup2Blocks = sup2Blocks,
                sup2Topo = sup2Topo,
                p1Moves = p1Moves,
                p1Cleared = p1Cleared,
                p1Tray = p1Tray,
                prefixLen = prefixLen,
                safePrefix = safePrefix,
                mCtx = mCtx
            )
        }

        if (safePrefix.isNotEmpty()) {
            val pOut = fireBurstAndTrack(sess, safePrefix, mCtx, isPreset = false)
            if (pOut is BurstOutcome.Dropped) {
                mCtx.leaderPrefixRem = pOut.remaining
                planJob.cancel()
                throw IOException("Drop streaming prefix")
            }
            mCtx.leaderPrefixRem = emptyList()
            mCtx.leaderPrefixDone = true
            mCtx.prefixDone = true
            mCtx.prefixDoneEvent.complete(true)
        }

        val planResult: CoopPlanOutput = planJob.await()
        mCtx.supActions = planResult.supActions
        val kActs = planResult.supActions.size
        mCtx.leaderReadyEvents = List(kActs) { CompletableDeferred() }
        mCtx.supDoneEvents = planResult.supActions.map { act ->
            act.participants.keys.associateWith { CompletableDeferred<Boolean>() }
        }
        mCtx.leaderAckEvents = List(kActs) { CompletableDeferred() }

        mCtx.leaderSegments = planResult.segments
        mCtx.leaderSegIdx = 0
        mCtx.leaderSegRem = emptyList()
        mCtx.leaderBarrierDone = false
        mCtx.heldSeq = planResult.heldSeq
        mCtx.planReady = true
        mCtx.planReadyEvent.complete(true)

        if (planResult.cleared >= n) {
            val fc = fullClears.incrementAndGet()
            BotLogBus.log("[TRIO CO-OP] Plan solved ${planResult.cleared}/$n (${kActs} co-op actions) | Session $fc/${totalMatches.get()}")
        } else {
            BotLogBus.log("[TRIO CO-OP] Plan reached ${planResult.cleared}/$n (${kActs} co-op actions)")
        }

        executeLeaderStage2Coordinated(sess, mCtx, onStatusUpdate)
    }

    private data class CoopPlanOutput(
        val cleared: Int,
        val segments: List<List<ActionCmd>>,
        val supActions: List<SupActionSpec>,
        val heldSeq: List<ActionCmd>?
    )

    private data class TaggedMove(
        val kind: String, // "150", "16", "153", "21", "SUP_PULL", "COOP_HT", "LEADER_HT"
        val val1: Int,
        val bidStr: String = ""
    )

    private fun planMultiRoundCoop(
        leaderBlocks: List<BlockInfo>,
        leaderTopo: BoardTopology,
        sup1Blocks: List<BlockInfo>?,
        sup1Topo: BoardTopology?,
        sup2Blocks: List<BlockInfo>?,
        sup2Topo: BoardTopology?,
        p1Moves: List<SolverMove>,
        p1Cleared: Int,
        p1Tray: Int,
        prefixLen: Int,
        safePrefix: List<ActionCmd>,
        mCtx: MatchContext
    ): CoopPlanOutput {
        val n = leaderBlocks.size
        var working = p1Moves.map { TaggedMove(it.cmd.toString(), it.value) }.toMutableList()
        var bestCleanCleared = p1Cleared
        var bestCleanTray = p1Tray
        var bestWorking = working.toMutableList()
        var lastLockedLen = prefixLen

        var s1Rem = 0L
        var s1Vis = sup1Topo?.let { buildInitVisMask(it) } ?: 0L
        var s1Tray = emptyList<Int>()
        var s1Banked = 0

        var s2Rem = 0L
        var s2Vis = sup2Topo?.let { buildInitVisMask(it) } ?: 0L
        var s2Tray = emptyList<Int>()
        var s2Banked = 0

        val supActions = ArrayList<SupActionSpec>()
        val planDeadlineMs = System.currentTimeMillis() + 14_500L
        var lastBorrowOwner: String? = null
        var bridgesUsed = 0
        var deepStallsUsed = 0

        val totalDiamAvail = (leaderBlocks.count { it.type == 1 }) +
            (sup1Blocks?.count { it.type == 1 } ?: 0) +
            (sup2Blocks?.count { it.type == 1 } ?: 0)
        val coopHtPossible = totalDiamAvail >= 15

        // Helper to simulate tagged moves to checkpoints
        fun replayCheckpoints(): List<Triple<Int, LeaderSimState, List<TaggedMove>>> {
            val out = ArrayList<Triple<Int, LeaderSimState, List<TaggedMove>>>()
            var rem = 0L
            var vis = buildInitVisMask(leaderTopo)
            val tray = ArrayList<Int>()
            var wh = -1
            var banked = 0
            var diam = 0
            val acc = ArrayList<TaggedMove>()

            for ((idxM, tm) in working.withIndex()) {
                when (tm.kind) {
                    "150" -> {
                        val bi = tm.val1
                        if (bi !in 0 until n || (rem and (1L shl bi)) != 0L) break
                        var covOk = true
                        for (c in leaderTopo.covers[bi]) if ((rem and (1L shl c)) == 0L) { covOk = false; break }
                        if (!covOk) break
                        rem = rem or (1L shl bi)
                        vis = vis and (1L shl bi).inv()
                        val pt = leaderBlocks[bi].type
                        val same = tray.count { leaderBlocks[it].type == pt }
                        if (same == 2) {
                            tray.removeAll { leaderBlocks[it].type == pt }
                            if (pt == 1) diam++
                            if (wh < 0 && banked < 3) banked++
                        } else {
                            if (tray.size >= 6) break
                            tray.add(bi)
                        }
                        for (ch in leaderTopo.coveredBy[bi]) {
                            if ((rem and (1L shl ch)) == 0L) {
                                var unc = true
                                for (cv in leaderTopo.covers[ch]) if ((rem and (1L shl cv)) == 0L) { unc = false; break }
                                if (unc) vis = vis or (1L shl ch)
                            }
                        }
                        acc.add(tm)
                    }
                    "16" -> {
                        val bi = tm.val1
                        if (wh >= 0 || banked < 3 || !tray.contains(bi)) break
                        tray.remove(bi)
                        wh = bi
                        banked = 0
                        acc.add(tm)
                    }
                    "153" -> {
                        val bi = tm.val1
                        if (wh != bi || bi !in 0 until n) break
                        val wt = leaderBlocks[bi].type
                        val same = tray.count { leaderBlocks[it].type == wt }
                        if (same >= 2) {
                            tray.removeAll { leaderBlocks[it].type == wt }
                            if (wt == 1) diam++
                        } else {
                            if (tray.size >= 6) break
                            tray.add(bi)
                        }
                        wh = -1
                        banked = 0
                        acc.add(tm)
                    }
                    "SUP_PULL" -> {
                        val bt = tm.val1
                        if (wh >= 0) break
                        val same = tray.count { leaderBlocks[it].type == bt }
                        if (same >= 2) {
                            tray.removeAll { leaderBlocks[it].type == bt }
                            if (bt == 1) diam++
                        } else {
                            if (tray.size >= 6) break
                            tray.add(-100 - bt) // virtual borrowed tile
                        }
                        banked = 0
                        acc.add(tm)
                    }
                    "21", "COOP_HT", "LEADER_HT" -> {
                        val ht = tm.val1
                        for (j in 0 until n) {
                            if ((rem and (1L shl j)) == 0L && leaderBlocks[j].type == ht) {
                                rem = rem or (1L shl j)
                                vis = vis and (1L shl j).inv()
                            }
                        }
                        for (j in 0 until n) {
                            if ((rem and (1L shl j)) == 0L && (vis and (1L shl j)) == 0L) {
                                var unc = true
                                for (cv in leaderTopo.covers[j]) if ((rem and (1L shl cv)) == 0L) { unc = false; break }
                                if (unc) vis = vis or (1L shl j)
                            }
                        }
                        tray.clear()
                        diam = 0
                        if (tm.kind == "COOP_HT") banked = 0
                        acc.add(tm)
                    }
                }
                val remSet = HashSet<Int>()
                for (j in 0 until n) if ((rem and (1L shl j)) != 0L) remSet.add(j)
                val sim = LeaderSimState(remSet.size, remSet, tray.filter { it >= 0 }, diam, banked, wh, true)
                out.add(Triple(acc.size, sim, acc.toList()))
                if (idxM + 1 < working.size && working[idxM + 1].kind in listOf("SUP_PULL", "COOP_HT", "LEADER_HT")) {
                    // boundary
                }
            }
            return out
        }

        for (roundIdx in 1..24) {
            if (bestCleanCleared >= n || System.currentTimeMillis() >= planDeadlineMs) break
            val allCks = replayCheckpoints()
            val elig = allCks.filter { it.first >= lastLockedLen && it.second.whIdx < 0 && it.second.trayIndices.size <= 5 }
            if (elig.isEmpty()) break

            val maxCkClr = elig.last().second.cleared
            val offsets = listOf(0, 6, 16, 30, 48)
            val picked = ArrayList<Triple<Int, LeaderSimState, List<TaggedMove>>>()
            val seenStep = HashSet<Int>()
            for (off in offsets) {
                val tgt = maxOf(0, maxCkClr - off)
                val bestCk = elig.minByOrNull { kotlin.math.abs(it.second.cleared - tgt) } ?: continue
                if (seenStep.add(bestCk.first)) picked.add(bestCk)
            }

            var lockedThisRound = false

            // PHASE A: Co-op Supporter Diamond Farm + Synchronized Hot Time when leader has 1..4 diamonds
            val bestDCk = picked.maxByOrNull { it.second.diamonds * 1000 + it.second.cleared }
            if (coopHtPossible && bestDCk != null && (planDeadlineMs - System.currentTimeMillis()) > 1000L) {
                val lDiam = bestDCk.second.diamonds
                val needD = 5 - lDiam
                if (needD in 1..4) {
                    val d1Avail = if (sup1Blocks != null && sup1Topo != null) countDiamondTriplets(sup1Blocks, s1Rem, s1Tray) else 0
                    val d2Avail = if (sup2Blocks != null && sup2Topo != null) countDiamondTriplets(sup2Blocks, s2Rem, s2Tray) else 0

                    var farmerRole: String? = null
                    var farmerUid = 0L
                    var farmerBlocks: List<BlockInfo>? = null
                    var farmerTopo: BoardTopology? = null
                    var farmPath: List<Int>? = null

                    if (d1Avail >= needD && needD <= 3 && sup1Blocks != null && sup1Topo != null) {
                        farmPath = BoardGraph.solveSupporterDiamondFarm(sup1Topo, remLongToSet(s1Rem), s1Tray, needD, 50)
                        if (farmPath != null) {
                            farmerRole = "SUPPORTER1"; farmerUid = cfg.sup1Uid; farmerBlocks = sup1Blocks; farmerTopo = sup1Topo
                        }
                    }
                    if (farmPath == null && d2Avail >= needD && needD <= 3 && sup2Blocks != null && sup2Topo != null) {
                        farmPath = BoardGraph.solveSupporterDiamondFarm(sup2Topo, remLongToSet(s2Rem), s2Tray, needD, 50)
                        if (farmPath != null) {
                            farmerRole = "SUPPORTER2"; farmerUid = cfg.sup2Uid; farmerBlocks = sup2Blocks; farmerTopo = sup2Topo
                        }
                    }

                    if (farmPath != null && farmerRole != null && farmerBlocks != null && farmerTopo != null) {
                        val sim = bestDCk.second
                        val htTypes = leaderBlocks
                            .filterIndexed { idx, _ -> !sim.remIndices.contains(idx) && isUncoveredSet(idx, sim.remIndices, leaderTopo) }
                            .map { it.type }
                            .distinct()
                            .filter { it != 1 }
                            .take(6)

                        if (htTypes.isNotEmpty()) {
                            val batchCands = ArrayList<CoopCandidateInput>()
                            val candTypes = HashMap<Int, Int>()
                            for ((cid, htT) in htTypes.withIndex()) {
                                val nextRem = sim.remIndices.toMutableSet()
                                for (bi in leaderBlocks.indices) {
                                    if (!nextRem.contains(bi) && leaderBlocks[bi].type == htT) nextRem.add(bi)
                                }
                                batchCands.add(CoopCandidateInput(cid, nextRem.toList(), emptyList(), 0, 0))
                                candTypes[cid] = htT
                            }
                            val bRes = NativeSolver.solveMode1Batch(leaderBlocks, batchCands, true, 900, 100, false, cfg.maxThreads)
                            val winEntry = bRes?.results?.values?.maxByOrNull {
                                (if (it.cleared >= n && it.effTrayLen <= 6) 1_000_000 else 0) + it.cleared * 100 - it.effTrayLen
                            }
                            if (winEntry != null && (winEntry.cleared > bestCleanCleared || (winEntry.cleared == bestCleanCleared && winEntry.effTrayLen < bestCleanTray))) {
                                val winHtT = candTypes[winEntry.candId] ?: htTypes.first()
                                val preCmds = ArrayList<ActionCmd.Touch>()
                                var curFRem = s1Rem
                                var curFVis = s1Vis
                                for (bi in farmPath) {
                                    preCmds.add(ActionCmd.Touch(farmerBlocks[bi].id, farmerUid))
                                    curFRem = curFRem or (1L shl bi)
                                    curFVis = curFVis and (1L shl bi).inv()
                                }
                                val supHtT = pickSupporterHtType(farmerBlocks, curFRem, curFVis, winHtT)
                                val parts = LinkedHashMap<String, SupParticipantSpec>()
                                parts[farmerRole] = SupParticipantSpec(
                                    preSeq = preCmds,
                                    barrierCmds = listOf(ActionCmd.HotTime(supHtT, farmerUid)),
                                    canPushEarly = false,
                                    waitForOwner = null
                                )
                                val otherRole = if (farmerRole == "SUPPORTER1") "SUPPORTER2" else "SUPPORTER1"
                                val otherUid = if (farmerRole == "SUPPORTER1") cfg.sup2Uid else cfg.sup1Uid
                                val otherBlocks = if (farmerRole == "SUPPORTER1") sup2Blocks else sup1Blocks
                                if (otherBlocks != null && otherUid > 0L) {
                                    val oHtT = pickSupporterHtType(otherBlocks, 0L, 0L, winHtT)
                                    parts[otherRole] = SupParticipantSpec(
                                        preSeq = ArrayList(),
                                        barrierCmds = listOf(ActionCmd.HotTime(oHtT, otherUid)),
                                        canPushEarly = false,
                                        waitForOwner = farmerRole
                                    )
                                }
                                supActions.add(
                                    SupActionSpec(
                                        kind = "COOP_HT",
                                        owner = farmerRole,
                                        participants = parts,
                                        leaderHtType = winHtT,
                                        sup1HtType = if (farmerRole == "SUPPORTER1") supHtT else null,
                                        sup2HtType = if (farmerRole == "SUPPORTER2") supHtT else null,
                                        desc = "Co-op HT ($farmerRole farmed ${needD}d -> Leader T$winHtT)"
                                    )
                                )
                                val newList = ArrayList<TaggedMove>()
                                newList.addAll(bestDCk.third)
                                newList.add(TaggedMove("COOP_HT", winHtT))
                                for (sm in winEntry.moves) {
                                    if (sm.cmd == 150 && sm.value in leaderBlocks.indices) {
                                        newList.add(TaggedMove("150", sm.value, leaderBlocks[sm.value].id))
                                    } else if (sm.cmd == 16 && sm.value in leaderBlocks.indices) {
                                        newList.add(TaggedMove("16", sm.value, leaderBlocks[sm.value].id))
                                    } else if (sm.cmd == 153 && sm.value in leaderBlocks.indices) {
                                        newList.add(TaggedMove("153", sm.value, leaderBlocks[sm.value].id))
                                    } else if (sm.cmd == 21) {
                                        newList.add(TaggedMove("21", sm.value))
                                    }
                                }
                                working = newList
                                lastLockedLen = bestDCk.first + 1
                                bestCleanCleared = winEntry.cleared
                                bestCleanTray = winEntry.effTrayLen
                                bestWorking = working.toMutableList()
                                lockedThisRound = true
                            }
                        }
                    }
                }
            }

            if (lockedThisRound) continue

            // PHASE B: 1x + 2x Supporter Borrow Candidates via C# Mode 1 Batch
            val singleCands = ArrayList<Triple<Int, Int, CoopCandidateInput>>() // (prio, type, input)
            val doubleCands = ArrayList<Triple<Int, Int, CoopCandidateInput>>()
            val candMeta = HashMap<Int, Triple<Int, Int, List<TaggedMove>>>() // cid -> (borrowCnt, type, prefixTagged)
            var nextCid = 0

            for ((stepLen, sim, accMoves) in picked) {
                if (nextCid >= 12) break
                val tCounts = HashMap<Int, Int>()
                for (ti in sim.trayIndices) {
                    val t = leaderBlocks[ti].type
                    tCounts[t] = (tCounts[t] ?: 0) + 1
                }
                for ((tVal, cnt) in tCounts) {
                    if (nextCid >= 12) break
                    val supAvail = countTypeAvailable(sup1Blocks, s1Rem, s1Tray, tVal) + countTypeAvailable(sup2Blocks, s2Rem, s2Tray, tVal)
                    if (supAvail < 1) continue

                    if (cnt >= 2) {
                        val remTray = sim.trayIndices.filter { leaderBlocks[it].type != tVal }
                        val nd = sim.diamonds + if (tVal == 1) 1 else 0
                        val cid = nextCid++
                        val inp = CoopCandidateInput(cid, sim.remIndices.toList(), remTray, nd, sim.banked)
                        val pref = accMoves.toMutableList().apply { add(TaggedMove("SUP_PULL", tVal)) }
                        singleCands.add(Triple(100 + sim.cleared + (if (tVal == 1) 25 else 0), tVal, inp))
                        candMeta[cid] = Triple(1, tVal, pref)
                    }
                    if (cnt == 1 && sim.trayIndices.size <= 5 && supAvail >= 2) {
                        val remTray = sim.trayIndices.filter { leaderBlocks[it].type != tVal }
                        val nd = sim.diamonds + if (tVal == 1) 1 else 0
                        val cid = nextCid++
                        val inp = CoopCandidateInput(cid, sim.remIndices.toList(), remTray, nd, sim.banked)
                        val pref = accMoves.toMutableList().apply {
                            add(TaggedMove("SUP_PULL", tVal))
                            add(TaggedMove("SUP_PULL", tVal))
                        }
                        doubleCands.add(Triple(80 + sim.cleared + (if (tVal == 1) 25 else 0), tVal, inp))
                        candMeta[cid] = Triple(2, tVal, pref)
                    }
                }
            }

            val chosenBatch = (singleCands.sortedByDescending { it.first }.take(6) + doubleCands.sortedByDescending { it.first }.take(4))
            if (chosenBatch.isEmpty()) break

            val batchInputs = chosenBatch.map { it.third }
            val batchMs = ((planDeadlineMs - System.currentTimeMillis()) / 3).toInt().coerceIn(400, 1050)
            val jitter = deepStallsUsed > 0
            val beamPct = if (deepStallsUsed > 0) 140 else 100
            val bRes = NativeSolver.solveMode1Batch(leaderBlocks, batchInputs, true, batchMs, beamPct, jitter, cfg.maxThreads)
            if (bRes == null || bRes.results.isEmpty()) {
                if (deepStallsUsed < 2 && (planDeadlineMs - System.currentTimeMillis()) > 1200L) {
                    deepStallsUsed++
                    continue
                }
                break
            }

            val ranked = bRes.results.values.sortedWith(
                compareByDescending<CoopCandidateResult> { if (it.cleared >= n && it.effTrayLen <= 6) 1 else 0 }
                    .thenByDescending { it.cleared }
                    .thenBy { it.effTrayLen }
            )

            for (r in ranked) {
                val meta = candMeta[r.candId] ?: continue
                val (bCnt, bType, prefTagged) = meta
                val isProgress = r.cleared > bestCleanCleared ||
                    (r.cleared == bestCleanCleared && r.effTrayLen < bestCleanTray) ||
                    (bridgesUsed < 10 && r.cleared >= maxOf(0, bestCleanCleared - 25))
                if (!isProgress) continue

                if (bCnt == 1) {
                    val hunt = hunt1x(bType, sup1Blocks, sup1Topo, s1Rem, s1Vis, s1Tray, s1Banked, sup2Blocks, sup2Topo, s2Rem, s2Vis, s2Tray, s2Banked, lastBorrowOwner)
                    if (hunt != null) {
                        val (ownerRole, ownerUid, bidStr, prepCmds, updS1, updS2) = hunt
                        if (updS1 != null) { s1Rem = updS1.first; s1Vis = updS1.second; s1Tray = updS1.third; s1Banked = updS1.fourth }
                        if (updS2 != null) { s2Rem = updS2.first; s2Vis = updS2.second; s2Tray = updS2.third; s2Banked = updS2.fourth }
                        lastBorrowOwner = ownerRole

                        val patchedPref = prefTagged.map { tm ->
                            if (tm.kind == "SUP_PULL" && tm.val1 == bType && tm.bidStr.isEmpty()) {
                                tm.copy(bidStr = bidStr)
                            } else tm
                        }
                        val nextWork = ArrayList<TaggedMove>(patchedPref.size + r.moves.size)
                        nextWork.addAll(patchedPref)
                        for (sm in r.moves) {
                            when (sm.cmd) {
                                150 -> if (sm.value in leaderBlocks.indices) nextWork.add(TaggedMove("150", sm.value, leaderBlocks[sm.value].id))
                                16 -> if (sm.value in leaderBlocks.indices) nextWork.add(TaggedMove("16", sm.value, leaderBlocks[sm.value].id))
                                153 -> if (sm.value in leaderBlocks.indices) nextWork.add(TaggedMove("153", sm.value, leaderBlocks[sm.value].id))
                                21 -> nextWork.add(TaggedMove("21", sm.value))
                            }
                        }
                        val parts = mapOf(
                            ownerRole to SupParticipantSpec(
                                preSeq = prepCmds.toMutableList(),
                                barrierCmds = listOf(ActionCmd.WhPush(bidStr, ownerUid)),
                                canPushEarly = false,
                                waitForOwner = null
                            )
                        )
                        supActions.add(SupActionSpec("SUP_BORROW", ownerRole, parts, desc = "$ownerRole 1x Type $bType ($bidStr)"))
                        val strictProg = r.cleared > bestCleanCleared || (r.cleared == bestCleanCleared && r.effTrayLen < bestCleanTray)
                        if (!strictProg) bridgesUsed++
                        working = nextWork
                        lastLockedLen = patchedPref.size
                        bestCleanCleared = r.cleared
                        bestCleanTray = r.effTrayLen
                        bestWorking = working.toMutableList()
                        lockedThisRound = true
                        break
                    }
                } else {
                    val hunt2 = hunt2x(bType, sup1Blocks, sup1Topo, s1Rem, s1Vis, s1Tray, s1Banked, sup2Blocks, sup2Topo, s2Rem, s2Vis, s2Tray, s2Banked, lastBorrowOwner)
                    if (hunt2 != null) {
                        val (aRole, aUid, aBid, aPrep, bRole, bUid, bBid, bPrep, updS1, updS2) = hunt2
                        if (updS1 != null) { s1Rem = updS1.first; s1Vis = updS1.second; s1Tray = updS1.third; s1Banked = updS1.fourth }
                        if (updS2 != null) { s2Rem = updS2.first; s2Vis = updS2.second; s2Tray = updS2.third; s2Banked = updS2.fourth }
                        lastBorrowOwner = bRole

                        var pullIdx = 0
                        val pulls = listOf(aBid, bBid)
                        val patchedPref = prefTagged.map { tm ->
                            if (tm.kind == "SUP_PULL" && tm.bidStr.isEmpty() && pullIdx < pulls.size) {
                                tm.copy(bidStr = pulls[pullIdx++])
                            } else tm
                        }
                        val nextWork = ArrayList<TaggedMove>(patchedPref.size + r.moves.size)
                        nextWork.addAll(patchedPref)
                        for (sm in r.moves) {
                            when (sm.cmd) {
                                150 -> if (sm.value in leaderBlocks.indices) nextWork.add(TaggedMove("150", sm.value, leaderBlocks[sm.value].id))
                                16 -> if (sm.value in leaderBlocks.indices) nextWork.add(TaggedMove("16", sm.value, leaderBlocks[sm.value].id))
                                153 -> if (sm.value in leaderBlocks.indices) nextWork.add(TaggedMove("153", sm.value, leaderBlocks[sm.value].id))
                                21 -> nextWork.add(TaggedMove("21", sm.value))
                            }
                        }
                        supActions.add(
                            SupActionSpec(
                                "SUP_BORROW", aRole,
                                mapOf(aRole to SupParticipantSpec(aPrep.toMutableList(), listOf(ActionCmd.WhPush(aBid, aUid)), false, null)),
                                desc = "$aRole 2x(A) Type $bType ($aBid)"
                            )
                        )
                        supActions.add(
                            SupActionSpec(
                                "SUP_BORROW", bRole,
                                mapOf(bRole to SupParticipantSpec(bPrep.toMutableList(), listOf(ActionCmd.WhPush(bBid, bUid)), false, null)),
                                desc = "$bRole 2x(B) Type $bType ($bBid)"
                            )
                        )
                        val strictProg = r.cleared > bestCleanCleared || (r.cleared == bestCleanCleared && r.effTrayLen < bestCleanTray)
                        if (!strictProg) bridgesUsed++
                        working = nextWork
                        lastLockedLen = patchedPref.size
                        bestCleanCleared = r.cleared
                        bestCleanTray = r.effTrayLen
                        bestWorking = working.toMutableList()
                        lockedThisRound = true
                        break
                    }
                }
            }

            if (!lockedThisRound) {
                if (deepStallsUsed < 2 && (planDeadlineMs - System.currentTimeMillis()) > 1200L) {
                    deepStallsUsed++
                    continue
                }
                break
            }
        }

        val finalTagged = bestWorking.map { tm ->
            when (tm.kind) {
                "150" -> SolverMove(150, tm.val1)
                "16" -> SolverMove(16, tm.val1)
                "153" -> SolverMove(153, tm.val1)
                "21", "COOP_HT", "LEADER_HT" -> SolverMove(21, tm.val1)
                "SUP_PULL" -> SolverMove(991, tm.val1)
                else -> SolverMove(150, tm.val1)
            }
        }
        val built = buildSegmentsFromMoves(
            rawMoves = finalTagged,
            leaderTopo = leaderTopo,
            sup1Topo = sup1Topo,
            sup2Topo = sup2Topo,
            supActions = supActions,
            prefixLen = prefixLen,
            safePrefix = safePrefix,
            n = n,
            taggedLookup = bestWorking
        )
        return CoopPlanOutput(bestCleanCleared, built.segments, built.finalSupActions, built.heldSeq)
    }

    private data class BuiltSegments(
        val segments: List<List<ActionCmd>>,
        val finalSupActions: List<SupActionSpec>,
        val heldSeq: List<ActionCmd>?
    )

    private fun buildSegmentsFromMoves(
        rawMoves: List<SolverMove>,
        leaderTopo: BoardTopology,
        sup1Topo: BoardTopology?,
        sup2Topo: BoardTopology?,
        supActions: List<SupActionSpec>,
        prefixLen: Int,
        safePrefix: List<ActionCmd>,
        n: Int,
        taggedLookup: List<TaggedMove>? = null
    ): BuiltSegments {
        val blocks = leaderTopo.blocks
        val flat = ArrayList<ActionCmd>(rawMoves.size + 8)
        val syncMarkers = HashSet<Int>()

        for ((idx, mv) in rawMoves.withIndex()) {
            val tm = taggedLookup?.getOrNull(idx)
            when {
                mv.cmd == 991 || tm?.kind == "SUP_PULL" -> {
                    val bid = tm?.bidStr ?: ""
                    if (bid.isNotEmpty()) {
                        syncMarkers.add(flat.size)
                        flat.add(ActionCmd.WhPull(bid, cfg.leaderUid))
                    }
                }
                tm?.kind == "COOP_HT" || tm?.kind == "LEADER_HT" -> {
                    syncMarkers.add(flat.size)
                    flat.add(ActionCmd.HotTime(mv.value, cfg.leaderUid))
                }
                mv.cmd == 150 && mv.value in blocks.indices -> {
                    flat.add(ActionCmd.Touch(blocks[mv.value].id, cfg.leaderUid))
                }
                mv.cmd == 16 && mv.value in blocks.indices -> {
                    flat.add(ActionCmd.WhPush(blocks[mv.value].id, cfg.leaderUid))
                }
                mv.cmd == 153 && mv.value in blocks.indices -> {
                    flat.add(ActionCmd.WhPull(blocks[mv.value].id, cfg.leaderUid))
                }
                mv.cmd == 21 -> {
                    flat.add(ActionCmd.HotTime(mv.value, cfg.leaderUid, mv.htFallbacks))
                }
            }
        }

        val isFull = rawMoves.size >= n && flat.size >= n
        var heldSeq: List<ActionCmd>? = null
        var holdFinal153 = false

        if (isFull && flat.size > 1 && flat.last() is ActionCmd.Touch) {
            heldSeq = listOf(flat.removeAt(flat.lastIndex))
        } else if (isFull && flat.size > 2 && flat.last() is ActionCmd.HotTime && flat[flat.size - 2] is ActionCmd.Touch) {
            val htLast = flat.removeAt(flat.lastIndex)
            val tLast = flat.removeAt(flat.lastIndex)
            heldSeq = listOf(tLast, htLast)
        } else if (isFull && flat.size > 1 && flat.last() is ActionCmd.WhPull) {
            val lastPull = flat.last() as ActionCmd.WhPull
            heldSeq = listOf(lastPull)
            holdFinal153 = true
        }

        val actualPref = minOf(prefixLen, flat.size)
        val segs = ArrayList<ArrayList<ActionCmd>>()
        segs.add(ArrayList())
        var syncUsed = 0

        for (i in actualPref until flat.size) {
            if (syncMarkers.contains(i)) {
                syncUsed++
                segs.add(ArrayList())
            }
            segs.last().add(flat[i])
        }

        if (holdFinal153 && segs.size > 1 && segs.last().size == 1 && segs.last()[0] is ActionCmd.WhPull) {
            val hp = segs.last()[0] as ActionCmd.WhPull
            segs.last()[0] = ActionCmd.HoldFinal153(hp.blockId, hp.uid)
        }

        val finalActs = supActions.take(syncUsed)
        return BuiltSegments(segs, finalActs, heldSeq)
    }

    private fun buildInitVisMask(topo: BoardTopology): Long {
        var m = 0L
        for (i in topo.blocks.indices) {
            if (topo.covers[i].isEmpty()) m = m or (1L shl i)
        }
        return m
    }

    private fun remLongToSet(rem: Long): Set<Int> {
        val s = HashSet<Int>()
        var tmp = rem
        while (tmp != 0L) {
            val lsb = tmp and -tmp
            s.add(java.lang.Long.numberOfTrailingZeros(lsb))
            tmp = tmp xor lsb
        }
        return s
    }

    private fun isUncoveredSet(idx: Int, remSet: Set<Int>, topo: BoardTopology): Boolean {
        for (c in topo.covers[idx]) if (!remSet.contains(c)) return false
        return true
    }

    private fun countDiamondTriplets(blocks: List<BlockInfo>, rem: Long, tray: List<Int>): Int {
        var remD = 0
        for ((i, b) in blocks.withIndex()) {
            if (b.type == 1 && (rem and (1L shl i)) == 0L) remD++
        }
        val trayD = tray.count { idx -> idx >= 0 && idx in blocks.indices && blocks[idx].type == 1 }
        return (remD + trayD) / 3
    }

    private fun countTypeAvailable(blocks: List<BlockInfo>?, rem: Long, tray: List<Int>, tVal: Int): Int {
        if (blocks == null) return 0
        var c = tray.count { idx -> idx >= 0 && idx in blocks.indices && blocks[idx].type == tVal }
        for ((i, b) in blocks.withIndex()) {
            if (b.type == tVal && (rem and (1L shl i)) == 0L) c++
        }
        return c
    }

    private fun pickSupporterHtType(blocks: List<BlockInfo>, rem: Long, vis: Long, preferred: Int): Int {
        var tmp = vis
        val visNon1 = HashSet<Int>()
        val visAll = HashSet<Int>()
        while (tmp != 0L) {
            val lsb = tmp and -tmp
            val bi = java.lang.Long.numberOfTrailingZeros(lsb)
            if (bi in blocks.indices) {
                val bt = blocks[bi].type
                visAll.add(bt)
                if (bt != 1) visNon1.add(bt)
            }
            tmp = tmp xor lsb
        }
        if (preferred in visAll) return preferred
        if (visNon1.isNotEmpty()) return visNon1.first()
        if (visAll.isNotEmpty()) return visAll.first()
        return blocks.firstOrNull { (rem and (1L shl it.idx)) == 0L && it.type != 1 }?.type ?: preferred
    }

    private data class Hunt1Result(
        val role: String,
        val uid: Long,
        val bid: String,
        val prep: List<ActionCmd.Touch>,
        val updS1: QuadState?,
        val updS2: QuadState?
    )

    private data class QuadState(val first: Long, val second: Long, val third: List<Int>, val fourth: Int)

    private fun hunt1x(
        targetType: Int,
        sup1Blocks: List<BlockInfo>?, sup1Topo: BoardTopology?, s1Rem: Long, s1Vis: Long, s1Tray: List<Int>, s1Banked: Int,
        sup2Blocks: List<BlockInfo>?, sup2Topo: BoardTopology?, s2Rem: Long, s2Vis: Long, s2Tray: List<Int>, s2Banked: Int,
        lastOwner: String?
    ): Hunt1Result? {
        val prefer2 = lastOwner == "SUPPORTER1" && sup2Blocks != null && sup2Topo != null
        val order = if (prefer2) {
            listOf(
                Triple("SUPPORTER2", cfg.sup2Uid, Pair(sup2Blocks!!, sup2Topo!!)),
                Triple("SUPPORTER1", cfg.sup1Uid, if (sup1Blocks != null && sup1Topo != null) Pair(sup1Blocks, sup1Topo) else null)
            )
        } else {
            listOf(
                Triple("SUPPORTER1", cfg.sup1Uid, if (sup1Blocks != null && sup1Topo != null) Pair(sup1Blocks, sup1Topo) else null),
                Triple("SUPPORTER2", cfg.sup2Uid, if (sup2Blocks != null && sup2Topo != null) Pair(sup2Blocks, sup2Topo) else null)
            )
        }
        for ((role, uid, pair) in order) {
            if (pair == null || uid <= 0L) continue
            val (bList, bTopo) = pair
            val isS1 = role == "SUPPORTER1"
            val stRem = if (isS1) s1Rem else s2Rem
            val stTray = if (isS1) s1Tray else s2Tray
            val stBank = if (isS1) s1Banked else s2Banked
            val plan = BoardGraph.solveSupporterHunt(bTopo, targetType, remLongToSet(stRem), stTray, 3, 42) ?: continue
            val prep = plan.path.map { ActionCmd.Touch(bList[it].id, uid) }
            val newRem = plan.path.fold(stRem) { acc, bi -> acc or (1L shl bi) }
            val upd = QuadState(newRem, 0L, emptyList(), maxOf(0, stBank + 3 - 3))
            return if (isS1) Hunt1Result(role, uid, plan.targetBlockId, prep, upd, null)
            else Hunt1Result(role, uid, plan.targetBlockId, prep, null, upd)
        }
        return null
    }

    private data class Hunt2Result(
        val roleA: String, val uidA: Long, val bidA: String, val prepA: List<ActionCmd.Touch>,
        val roleB: String, val uidB: Long, val bidB: String, val prepB: List<ActionCmd.Touch>,
        val updS1: QuadState?, val updS2: QuadState?
    )

    private fun hunt2x(
        targetType: Int,
        sup1Blocks: List<BlockInfo>?, sup1Topo: BoardTopology?, s1Rem: Long, s1Vis: Long, s1Tray: List<Int>, s1Banked: Int,
        sup2Blocks: List<BlockInfo>?, sup2Topo: BoardTopology?, s2Rem: Long, s2Vis: Long, s2Tray: List<Int>, s2Banked: Int,
        lastOwner: String?
    ): Hunt2Result? {
        val hA = hunt1x(targetType, sup1Blocks, sup1Topo, s1Rem, s1Vis, s1Tray, s1Banked, sup2Blocks, sup2Topo, s2Rem, s2Vis, s2Tray, s2Banked, lastOwner) ?: return null
        val nS1Rem = hA.updS1?.first ?: s1Rem
        val nS2Rem = hA.updS2?.first ?: s2Rem
        val hB = hunt1x(targetType, sup1Blocks, sup1Topo, nS1Rem, s1Vis, s1Tray, s1Banked, sup2Blocks, sup2Topo, nS2Rem, s2Vis, s2Tray, s2Banked, hA.role) ?: return null
        val finalS1 = hB.updS1 ?: hA.updS1
        val finalS2 = hB.updS2 ?: hA.updS2
        return Hunt2Result(hA.role, hA.uid, hA.bid, hA.prep, hB.role, hB.uid, hB.bid, hB.prep, finalS1, finalS2)
    }

    // ==========================================================================
    // 3. COORDINATED LOCKSTEP STAGE 2 EXECUTION + RETRY + MID-BURST 45s GUARD
    // ==========================================================================
    private suspend fun executeLeaderStage2Coordinated(
        ws: WsSession,
        mCtx: MatchContext,
        onStatusUpdate: (String) -> Unit
    ) {
        if (!mCtx.leaderPrefixDone) {
            if (mCtx.leaderPrefixRem.isNotEmpty()) {
                val out = fireBurstAndTrack(ws, mCtx.leaderPrefixRem, mCtx, isPreset = false)
                if (out is BurstOutcome.Dropped) {
                    mCtx.leaderPrefixRem = out.remaining
                    throw IOException("Drop in leader prefix")
                }
                mCtx.leaderPrefixRem = emptyList()
            }
            mCtx.leaderPrefixDone = true
            mCtx.prefixDone = true
            mCtx.prefixDoneEvent.complete(true)
        }

        if (!mCtx.planReady) {
            awaitEventWithPropGuard(mCtx.planReadyEvent, ws, mCtx)
        }

        val segs = mCtx.leaderSegments
        while (mCtx.leaderSegIdx < segs.size) {
            val j = mCtx.leaderSegIdx
            val seg = segs[j]

            if (j > 0 && !mCtx.leaderBarrierDone) {
                val act = mCtx.supActions.getOrNull(j - 1)
                val barrierCmd = seg.firstOrNull()
                val doneMap = mCtx.supDoneEvents.getOrNull(j - 1) ?: emptyMap()

                if (act?.kind == "LEADER_HT" && barrierCmd != null) {
                    val outB = fireBurstAndTrack(ws, listOf(barrierCmd), mCtx, isPreset = false)
                    if (outB is BurstOutcome.Dropped) throw IOException("Drop on Leader HT barrier")
                    mCtx.leaderReadyEvents.getOrNull(j - 1)?.complete(true)
                    for (ev in doneMap.values) awaitEventWithPropGuard(ev, ws, mCtx)
                    mCtx.leaderBarrierDone = true
                    mCtx.leaderAckEvents.getOrNull(j - 1)?.complete(true)
                    mCtx.leaderSegRem = seg.drop(1)
                } else {
                    mCtx.leaderReadyEvents.getOrNull(j - 1)?.complete(true)
                    for (ev in doneMap.values) awaitEventWithPropGuard(ev, ws, mCtx)
                    if (barrierCmd is ActionCmd.HoldFinal153) {
                        mCtx.leaderBarrierDone = true
                        mCtx.leaderAckEvents.getOrNull(j - 1)?.complete(true)
                        mCtx.leaderSegRem = seg.drop(1)
                    } else if (barrierCmd != null) {
                        val outB = fireBurstAndTrack(ws, listOf(barrierCmd), mCtx, isPreset = false)
                        if (outB is BurstOutcome.Dropped) throw IOException("Drop on Leader barrier")
                        mCtx.leaderBarrierDone = true
                        mCtx.leaderAckEvents.getOrNull(j - 1)?.complete(true)
                        mCtx.leaderSegRem = seg.drop(1)
                    }
                }
            } else if (mCtx.leaderSegRem.isEmpty() && j == 0) {
                mCtx.leaderSegRem = seg
            }

            if (mCtx.leaderSegRem.isNotEmpty()) {
                val out = fireBurstAndTrack(ws, mCtx.leaderSegRem, mCtx, isPreset = false)
                if (out is BurstOutcome.Dropped) {
                    mCtx.leaderSegRem = out.remaining
                    throw IOException("Drop in Leader segment $j")
                }
                mCtx.leaderSegRem = emptyList()
            }

            mCtx.leaderSegIdx++
            mCtx.leaderBarrierDone = false
        }

        mCtx.leaderDone = true
        mCtx.leaderDoneEvent.complete(true)
        handlePostStage2Hammer(ws, mCtx, onStatusUpdate)
    }

    private suspend fun executeSupporterActions(
        ws: WsSession,
        role: String,
        mCtx: MatchContext
    ) {
        if (mCtx.supWaitForPrefix && !mCtx.prefixDone) {
            mCtx.prefixDoneEvent.await()
        }
        val acts = mCtx.supActions
        var idx = mCtx.supActIdx[role] ?: 0
        val prefSet = mCtx.supPrefetched.computeIfAbsent(role) { HashSet() }

        while (idx < acts.size) {
            mCtx.supActIdx[role] = idx
            val act = acts[idx]
            val pSpec = act.participants[role]

            if (pSpec != null) {
                if (!(mCtx.supPreDone[role] ?: false)) {
                    if (!prefSet.contains(idx)) {
                        val remList = mCtx.supPreRem[role] ?: pSpec.preSeq
                        if (remList.isNotEmpty()) {
                            val out = fireBurstAndTrack(ws, remList, mCtx, isPreset = false)
                            if (out is BurstOutcome.Dropped) {
                                mCtx.supPreRem[role] = out.remaining
                                throw IOException("Drop in $role pre-run")
                            }
                            mCtx.supPreRem.remove(role)
                        }
                    }
                    mCtx.supPreDone[role] = true
                }

                if (!(mCtx.supBarrierDone[role] ?: false)) {
                    if (!pSpec.canPushEarly) {
                        mCtx.leaderReadyEvents.getOrNull(idx)?.await()
                    }
                    val waitOwn = pSpec.waitForOwner
                    if (waitOwn != null) {
                        mCtx.supDoneEvents.getOrNull(idx)?.get(waitOwn)?.await()
                    }
                    val bRem = mCtx.supBarrierRem[role] ?: pSpec.barrierCmds
                    val outB = fireBurstAndTrack(ws, bRem, mCtx, isPreset = false)
                    if (outB is BurstOutcome.Dropped) {
                        mCtx.supBarrierRem[role] = outB.remaining
                        throw IOException("Drop in $role barrier")
                    }
                    mCtx.supBarrierRem.remove(role)
                    mCtx.supBarrierDone[role] = true
                    mCtx.supDoneEvents.getOrNull(idx)?.get(role)?.complete(true)
                }
            } else if (act.kind == "SUP_BORROW") {
                // Lookahead pre-run for next borrow action belonging to this supporter
                for (k in (idx + 1) until acts.size) {
                    val ak = acts[k]
                    if (ak.kind == "COOP_HT" || ak.kind == "LEADER_HT") break
                    val pk = ak.participants[role] ?: continue
                    if (!prefSet.contains(k) && pk.preSeq.isNotEmpty()) {
                        val outLa = fireBurstAndTrack(ws, pk.preSeq.toList(), mCtx, isPreset = false)
                        if (outLa is BurstOutcome.Dropped) {
                            pk.preSeq.clear()
                            pk.preSeq.addAll(outLa.remaining.filterIsInstance<ActionCmd.Touch>())
                            throw IOException("Drop in $role lookahead")
                        }
                        prefSet.add(k)
                    }
                    break
                }
            }

            mCtx.leaderAckEvents.getOrNull(idx)?.await()
            idx++
            mCtx.supActIdx[role] = idx
            mCtx.supPreDone[role] = false
            mCtx.supBarrierDone[role] = false
        }
    }

    private suspend fun awaitEventWithPropGuard(
        ev: CompletableDeferred<Boolean>,
        ws: WsSession,
        mCtx: MatchContext
    ) {
        while (!ev.isCompleted && running.get()) {
            val sendMs = computeHammerSendMs(mCtx, mCtx.rttSec)
            if (sendMs != null && !mCtx.propFired && NtpClock.trueUtcMs() >= sendMs) {
                fire45sDualTrigger(ws, mCtx, includeHeld = false)
            }
            val done = withTimeoutOrNull(150L) { ev.await() }
            if (done != null) return
        }
    }

    private suspend fun fireBurstAndTrack(
        ws: WsSession,
        sequence: List<ActionCmd>,
        mCtx: MatchContext,
        isPreset: Boolean
    ): BurstOutcome {
        val paceMs = 58.0
        var nextAt = NtpClock.trueUtcMs()
        var consecDead = 0

        for ((i, cmdItem) in sequence.withIndex()) {
            if (!running.get() || !ws.isConnected) {
                return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
            }

            // Mid-burst 45s guard: fire 'p' mid-burst if clock reaches target
            if (!isPreset && mCtx.startMs > 0L && !mCtx.propFired && cmdItem !is ActionCmd.Prop) {
                val sendMs = computeHammerSendMs(mCtx, mCtx.rttSec)
                if (sendMs != null && NtpClock.trueUtcMs() >= sendMs) {
                    fire45sDualTrigger(ws, mCtx, includeHeld = false)
                }
            }

            when (cmdItem) {
                is ActionCmd.HoldFinal153 -> continue
                is ActionCmd.Touch -> {
                    val now = NtpClock.trueUtcMs()
                    if (now < nextAt) delay((nextAt - now).toLong().coerceAtLeast(1L))
                    val p = JSONObject()
                        .put("block_id", cmdItem.blockId)
                        .put("block_state", 0)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    val ok = sendWithExactRetry(ws, "CMD_TOUCH_BLOCK", p, maxAttempts = 18, retryDelayMs = 75L)
                    nextAt = NtpClock.trueUtcMs() + paceMs
                    if (!ok) {
                        if (!ws.isConnected) return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                        consecDead++
                        if (consecDead >= 3) break
                    } else {
                        consecDead = 0
                    }
                }
                is ActionCmd.WhPush -> {
                    delay(60L)
                    val p = JSONObject()
                        .put("id", cmdItem.blockId)
                        .put("type", 0)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    val ok = sendWithExactRetry(ws, "CMD_CHOOSE_COMMON_BLOCK", p, maxAttempts = 12, retryDelayMs = 80L)
                    nextAt = NtpClock.trueUtcMs() + 80.0
                    if (!ok && !ws.isConnected) return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                }
                is ActionCmd.WhPull -> {
                    delay(60L)
                    val p = JSONObject()
                        .put("id", cmdItem.blockId)
                        .put("type", 0)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    val ok = sendWithExactRetry(ws, "CMD_USE_COMMON_BLOCK", p, maxAttempts = 12, retryDelayMs = 80L)
                    nextAt = NtpClock.trueUtcMs() + 80.0
                    if (!ok && !ws.isConnected) return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                }
                is ActionCmd.HotTime -> {
                    delay(60L)
                    val tryTypes = (listOf(cmdItem.blockType) + cmdItem.fallbacks).distinct()
                    var accepted = false
                    for ((tIdx, htType) in tryTypes.withIndex()) {
                        val triesPerType = if (tIdx == 0) 3 else 2
                        for (rep in 0 until triesPerType) {
                            val p = JSONObject()
                                .put("block_type", htType)
                                .put("rid", ws.rid)
                                .put("uid", cmdItem.uid)
                            val resp = ws.sendRawCmd("CMD_CHOOSE_HOT_TIME_BLOCK", p, 1600L)
                            if (resp?.optInt("code", -1) == 200) {
                                accepted = true
                                BotLogBus.log("HOT TIME (21) ACCEPTED -> Type $htType")
                                break
                            }
                            delay(100L)
                        }
                        if (accepted) break
                    }
                    if (!accepted && !ws.isConnected) return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                    nextAt = NtpClock.trueUtcMs() + paceMs
                }
                is ActionCmd.Prop -> {
                    val p = JSONObject()
                        .put("prop_id", cmdItem.propId)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    ws.sendRawCmd("CMD_USE_PROP", p, 1200L)
                }
            }
        }
        return BurstOutcome.Completed
    }

    private suspend fun sendWithExactRetry(
        ws: WsSession,
        cmdName: String,
        param: JSONObject,
        maxAttempts: Int,
        retryDelayMs: Long
    ): Boolean {
        var attempt = 0
        var hadTimeout = false
        while (attempt < maxAttempts) {
            if (!ws.isConnected) return false
            attempt++
            val t0 = NtpClock.trueUtcMs()
            val resp = ws.sendRawCmd(cmdName, param, 1600L)
            if (resp != null) {
                val sc = resp.optInt("code", -1)
                if (sc == 200) {
                    if (attempt == 1) {
                        val rttS = (NtpClock.trueUtcMs() - t0) / 1000.0
                        if (rttS in 0.005..1.0) {
                            val mCtx = matchMap[ws.rid]
                            if (mCtx != null) mCtx.rttSec = mCtx.rttSec * 0.7 + rttS * 0.3
                        }
                    }
                    return true
                }
                if (hadTimeout && sc == 500) return true
            } else {
                hadTimeout = true
                if (!ws.isConnected) return false
            }
            delay(retryDelayMs)
        }
        return false
    }

    private suspend fun fire45sDualTrigger(
        ws: WsSession,
        mCtx: MatchContext,
        includeHeld: Boolean
    ) {
        mCtx.propFired = true
        val propCmd = listOf(ActionCmd.Prop("4-${mCtx.leaderUid}", mCtx.leaderUid))
        val hSeq = mCtx.heldSeq
        if (includeHeld && hSeq != null && hSeq.isNotEmpty() && !mCtx.heldFired) {
            mCtx.heldFired = true
            val d1 = CoroutineScope(Dispatchers.IO).async { fireBurstAndTrack(ws, hSeq, mCtx, isPreset = false) }
            val d2 = CoroutineScope(Dispatchers.IO).async { fireBurstAndTrack(ws, propCmd, mCtx, isPreset = false) }
            val r1 = d1.await()
            d2.await()
            if (r1 is BurstOutcome.Dropped) {
                mCtx.heldSeq = r1.remaining
                mCtx.heldFired = false
                throw IOException("Drop on held tile at 45s")
            }
        } else {
            fireBurstAndTrack(ws, propCmd, mCtx, isPreset = false)
        }
    }

    private suspend fun handlePostStage2Hammer(
        ws: WsSession,
        mCtx: MatchContext,
        onStatusUpdate: (String) -> Unit
    ) {
        if (mCtx.startMs <= 0L) return
        val sendMs = computeHammerSendMs(mCtx, mCtx.rttSec) ?: return
        val nowMs = NtpClock.trueUtcMs()
        val elapsedS = (nowMs - mCtx.startMs) / 1000.0
        val waitS = maxOf(0.0, (sendMs - nowMs) / 1000.0)
        val hSeq = mCtx.heldSeq

        BotLogBus.log(
            String.format(
                Locale.US,
                "Elapsed=%.3fs | RTT=%.0fms | Target=+%.3fs (wait %.3fs)%s",
                elapsedS, mCtx.rttSec * 1000.0, mCtx.lastTargetOffMs / 1000.0, waitS,
                if (hSeq != null && !mCtx.heldFired) " + Held" else ""
            )
        )
        onStatusUpdate("RID ${mCtx.rid} | Holding 45s...")

        if (!mCtx.propFired) {
            var wsFresh: WsSession? = null
            var freshHb: Job? = null
            var activeWs = ws
            try {
                val preWakeMs = (computeHammerSendMs(mCtx, mCtx.rttSec) ?: sendMs) - 2100.0
                while (running.get() && NtpClock.trueUtcMs() < preWakeMs) {
                    val left = (preWakeMs - NtpClock.trueUtcMs()).toLong()
                    delay(left.coerceAtMost(250L).coerceAtLeast(5L))
                }

                if (((computeHammerSendMs(mCtx, mCtx.rttSec) ?: sendMs) - NtpClock.trueUtcMs()) > 900.0) {
                    mCtx.pauseOldHb = true
                    val fs = WsSession(AccountCred("FRESH", mCtx.leaderUid, mCtx.leaderSecret), cfg.wsUrl, httpClient)
                    fs.rid = mCtx.rid
                    if (fs.connect(1200L)) {
                        fs.sendEnterGame(mCtx.rid, 800L)
                        wsFresh = fs
                        activeWs = fs
                        freshHb = CoroutineScope(Dispatchers.IO).launch {
                            while (running.get() && fs.isConnected) {
                                delay(5000L)
                                fs.sendHeartbeat(2500L)
                            }
                        }
                    } else {
                        fs.close()
                        mCtx.pauseOldHb = false
                    }
                }

                val warmRtt = activeWs.measureWarmRttMs(mCtx.rttSec * 1000.0) / 1000.0
                val finalSendMs = computeHammerSendMs(mCtx, warmRtt) ?: sendMs
                val preSerMs = finalSendMs - 400.0
                while (running.get() && NtpClock.trueUtcMs() < preSerMs) {
                    val left = (preSerMs - NtpClock.trueUtcMs()).toLong()
                    delay(left.coerceAtMost(100L).coerceAtLeast(5L))
                }
                activeWs.drainEvents()

                val usePreHeld = hSeq != null && hSeq.isNotEmpty() && !mCtx.heldFired &&
                    (hSeq[0] is ActionCmd.Touch || hSeq[0] is ActionCmd.WhPull)

                val (propPid, propJson) = activeWs.buildRawPacket(
                    "CMD_USE_PROP",
                    JSONObject().put("prop_id", "4-${mCtx.leaderUid}").put("rid", mCtx.rid).put("uid", mCtx.leaderUid)
                )
                val propDef = activeWs.sendPrebuiltWithTracker(propPid, propJson)

                var heldPid: Int? = null
                var heldDef: CompletableDeferred<JSONObject>? = null
                if (usePreHeld) {
                    val firstH = hSeq!![0]
                    val pairH = if (firstH is ActionCmd.Touch) {
                        activeWs.buildRawPacket(
                            "CMD_TOUCH_BLOCK",
                            JSONObject().put("block_id", firstH.blockId).put("block_state", 0).put("rid", mCtx.rid).put("uid", firstH.uid)
                        )
                    } else {
                        val hp = firstH as ActionCmd.WhPull
                        activeWs.buildRawPacket(
                            "CMD_USE_COMMON_BLOCK",
                            JSONObject().put("id", hp.blockId).put("type", 0).put("rid", mCtx.rid).put("uid", hp.uid)
                        )
                    }
                    heldPid = pairH.first
                    heldDef = activeWs.sendPrebuiltWithTracker(pairH.first, pairH.second)
                }

                // Exact coarse -> fine -> tight spin-wait down to sub-ms
                while (running.get()) {
                    val rem = finalSendMs - NtpClock.trueUtcMs()
                    if (rem <= 0.0) break
                    when {
                        rem > 30.0 -> delay((rem - 20.0).toLong().coerceAtLeast(1L))
                        rem > 12.0 -> delay(2L)
                        else -> { /* tight spin */ }
                    }
                }

                mCtx.propFired = true
                if (usePreHeld) mCtx.heldFired = true
                val fireMs = NtpClock.trueUtcMs()

                // Fire both packets back-to-back with zero extra delay
                val sock = activeWs.ws
                if (sock != null && activeWs.isConnected) {
                    if (usePreHeld) {
                        val firstH = hSeq!![0]
                        val pairH = if (firstH is ActionCmd.Touch) {
                            activeWs.buildRawPacket(
                                "CMD_TOUCH_BLOCK",
                                JSONObject().put("block_id", firstH.blockId).put("block_state", 0).put("rid", mCtx.rid).put("uid", firstH.uid)
                            )
                        } else {
                            val hp = firstH as ActionCmd.WhPull
                            activeWs.buildRawPacket(
                                "CMD_USE_COMMON_BLOCK",
                                JSONObject().put("id", hp.blockId).put("type", 0).put("rid", mCtx.rid).put("uid", hp.uid)
                            )
                        }
                        sock.send(pairH.second)
                    }
                    sock.send(propJson)
                }

                val estHitS = (fireMs + warmRtt * 500.0 + mCtx.serverAheadMs - mCtx.startMs) / 1000.0
                BotLogBus.log(
                    String.format(
                        Locale.US,
                        "DUAL-FIRE [%s] Sent +%.3fs | RTT=%.0fms | Est hit +%.3fs (Tgt +%.3fs)",
                        if (wsFresh != null) "FRESH-WS" else "MAIN-WS",
                        (fireMs - mCtx.startMs) / 1000.0, warmRtt * 1000.0, estHitS, mCtx.lastTargetOffMs / 1000.0
                    )
                )

                val hResp = if (heldDef != null) withTimeoutOrNull(1600L) { heldDef.await() } else null
                val pResp = withTimeoutOrNull(1200L) { propDef?.await() }
                val hCode = hResp?.optInt("code", -1) ?: if (heldPid in activeWs.lateAckPids) 200 else -1
                val pCode = pResp?.optInt("code", -1) ?: -1

                if (usePreHeld && hCode != 200 && hSeq != null) {
                    fireBurstAndTrack(activeWs, hSeq, mCtx, isPreset = false)
                } else if (usePreHeld && hSeq != null && hSeq.size > 1) {
                    fireBurstAndTrack(activeWs, hSeq.drop(1), mCtx, isPreset = false)
                }

                val ev4 = withTimeoutOrNull(if (wsFresh != null) 8000L else 800L) {
                    activeWs.event4Channel.receive()
                }
                if (ev4 != null) {
                    val em = extractMsgDict(ev4)
                    val pt = em.optInt("passed_time", -1)
                    val isWin = em.optBoolean("is_win", false)
                    val tgtSec = cfg.targetDisplaySec
                    BotLogBus.log("EVENT 4 | passed_time=${pt}s | is_win=$isWin | Held=$hCode Prop=$pCode")
                    onStatusUpdate("Last: ${pt}s | Waiting...")
                    if (pt == tgtSec + 1) {
                        if (mCtx.roomMode == "SOLO") soloCalMs = (soloCalMs - 140.0).coerceIn(-380.0, 380.0)
                        else trioCalMs = (trioCalMs - 120.0).coerceIn(-380.0, 380.0)
                    } else if (pt == tgtSec - 1) {
                        if (mCtx.roomMode == "SOLO") soloCalMs = (soloCalMs + 140.0).coerceIn(-380.0, 380.0)
                        else trioCalMs = (trioCalMs + 120.0).coerceIn(-380.0, 380.0)
                    }
                } else {
                    BotLogBus.log("Finish ACKs: Held=$hCode | Prop=$pCode")
                    onStatusUpdate("Finished RID ${mCtx.rid} | Waiting...")
                }
            } finally {
                freshHb?.cancel()
                wsFresh?.close()
                mCtx.pauseOldHb = false
            }
        } else if (hSeq != null && !mCtx.heldFired) {
            mCtx.heldFired = true
            val out = fireBurstAndTrack(ws, hSeq, mCtx, isPreset = false)
            if (out is BurstOutcome.Dropped) {
                mCtx.heldSeq = out.remaining
                mCtx.heldFired = false
                throw IOException("Drop on trailing held tile")
            }
        }
    }
}
}
