package com.alpaca.bot

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.BitSet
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
    var canPushEarly: Boolean,
    val waitForOwner: String?
)

private data class SupActionSpec(
    val kind: String,
    val owner: String?,
    val participants: Map<String, SupParticipantSpec>,
    val desc: String = ""
)

private sealed class BurstOutcome {
    object Completed : BurstOutcome()
    data class Dropped(val remaining: List<ActionCmd>) : BurstOutcome()
}

private data class TaggedMove(
    val kind: String, // "150", "16", "153", "21", "SUP_PULL", "COOP_HT", "LEADER_HT"
    val val1: Int,
    val bidStr: String = ""
)

private data class VerifiedPlan(
    val cleared: Int,
    val moves: List<TaggedMove>,
    val htFbMap: Map<Int, List<Int>>
)

private data class CoopPlanOutput(
    val cleared: Int,
    val segments: List<List<ActionCmd>>,
    val supActions: List<SupActionSpec>,
    val heldSeq: List<ActionCmd>?
)

private data class BuiltSegments(
    val segments: List<List<ActionCmd>>,
    val finalSupActions: List<SupActionSpec>,
    val heldSeq: List<ActionCmd>?
)

private data class SupBitState(
    val rem: BitSet,
    val vis: BitSet,
    val tray: List<Int>,
    val banked: Int
)

private data class Hunt1Result(
    val role: String,
    val uid: Long,
    val bid: String,
    val prep: List<ActionCmd.Touch>,
    val updS1: SupBitState?,
    val updS2: SupBitState?
)

private data class Hunt2Result(
    val roleA: String,
    val uidA: Long,
    val bidA: String,
    val prepA: List<ActionCmd.Touch>,
    val roleB: String,
    val uidB: Long,
    val bidB: String,
    val prepB: List<ActionCmd.Touch>,
    val updS1: SupBitState?,
    val updS2: SupBitState?
)

private data class LeaderHtConvertResult(
    val moves: MutableList<TaggedMove>,
    val sup1: SupBitState?,
    val sup2: SupBitState?,
    val lastHtLockLen: Int
)

class WsSession(
    val cred: AccountCred,
    private val wsUrl: String,
    private val client: OkHttpClient
) {
    private val pidGen = AtomicInteger((System.currentTimeMillis() % 8_000_000L).toInt().coerceAtLeast(1))
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    val lateAckPids: MutableSet<Int> = ConcurrentHashMap.newKeySet<Int>()
    val events = Channel<JSONObject>(Channel.UNLIMITED)
    val event4Channel = Channel<JSONObject>(Channel.UNLIMITED)

    @Volatile var ws: WebSocket? = null
    @Volatile var isConnected: Boolean = false
    @Volatile var rid: Long = 0L

    fun nextPid(): Int {
        val v = pidGen.incrementAndGet()
        return if (v > 9_999_990) { pidGen.set(1); 1 } else v
    }

    suspend fun connect(timeoutMs: Long = 10_000L, hbTimeoutMs: Long = 5_000L): Boolean {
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
        val hb = sendHeartbeat(hbTimeoutMs)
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
        if (ev == 4 || text.contains("\"passed_time\"")) {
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

    fun registerPendingOnly(pid: Int): CompletableDeferred<JSONObject> {
        val def = CompletableDeferred<JSONObject>()
        pending[pid] = def
        return def
    }

    fun cancelPending(pid: Int) {
        pending.remove(pid)
    }

    fun sendRawJsonNow(json: String): Boolean {
        val sock = ws ?: return false
        if (!isConnected) return false
        return sock.send(json)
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

    suspend fun sendSync(targetRid: Long, timeoutMs: Long = 1800L): JSONObject? {
        val p = JSONObject()
            .put("current_gamer", cred.uid)
            .put("rid", targetRid)
            .put("uid", cred.uid)
        return sendRawCmd("CMD_SYNC", p, timeoutMs)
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

    suspend fun measureWarmRttMs(prevRttMs: Double = 28.0): Double {
        // Discard cold 1st wake-up spike and clamp outliers just like new.py / three2.py
        sendHeartbeat(800L)
        val t0 = NtpClock.trueUtcMs()
        val r2 = sendHeartbeat(500L)
        val t1 = NtpClock.trueUtcMs()
        if (r2 == null) return prevRttMs
        val rtt2 = t1 - t0
        val maxSane = maxOf(80.0, minOf(150.0, prevRttMs * 2.0))
        return if (rtt2 in 4.0..maxSane) {
            prevRttMs * 0.5 + rtt2 * 0.5
        } else {
            prevRttMs
        }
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
        drainEvents()
        lateAckPids.clear()
    }
}

class BotEngine(private val cfg: BotConfig, private val appCtx: Context? = null) {

    companion object {
        @Volatile var sessionSoloCalMs: Double = 0.0
        @Volatile var sessionTrioCalMs: Double = 0.0

        // Single shared OkHttpClient across ALL matches -> ZERO thread-pool / ConnectionPool leaks!
        private val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .socketFactory(TcpNoDelaySocketFactory())
                .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(0, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    private val httpClient: OkHttpClient get() = sharedHttpClient

    private val running = AtomicBoolean(false)
    private val autoStopTriggered = AtomicBoolean(false)
    private val engineSupervisor = SupervisorJob()
    private val engineScope = CoroutineScope(engineSupervisor + Dispatchers.IO)
    private var rootJob: Job? = null
    private var timerJob: Job? = null
    private val activeSessions = CopyOnWriteArrayList<WsSession>()
    private var statusCallback: ((String, Int, Int) -> Unit)? = null
    private var autoStopCallback: ((String) -> Unit)? = null
    @Volatile private var lastNotifPushMs: Long = 0L

    private class MatchContext(
        val rid: Long,
        val leaderUid: Long,
        val leaderSecret: String
    ) {
        @Volatile var startMs: Long = 0L
        @Volatile var serverAheadMs: Double = 0.0
        @Volatile var gamerCount: Int = 1
        @Volatile var roomMode: String = "SOLO"
        @Volatile var rttSec: Double = 0.028
        @Volatile var propFired: Boolean = false
        @Volatile var heldSeq: List<ActionCmd>? = null
        @Volatile var heldFired: Boolean = false
        @Volatile var frozenElapsedLabel: String = ""
        @Volatile var lastTargetOffMs: Double = 45220.0
        @Volatile var lastStuckCmdKey: String = ""
        @Volatile var stuckCmdAttempts: Int = 0
        @Volatile var pauseOldHb: Boolean = false
        @Volatile var planReady: Boolean = false
        @Volatile var leaderDone: Boolean = false
        @Volatile var prefixDone: Boolean = false
        @Volatile var supWaitForPrefix: Boolean = false

        // Live UI block progress tracking (includes Hot-Time type elimination counts)
        @Volatile var uiStageBadge: String = "STAGE 1"
        @Volatile var uiStageTitle: String = "Stage 1"
        @Volatile var uiCleared: Int = 0
        @Volatile var uiTotal: Int = 0
        @Volatile var plannedCleared: Int = 0
        @Volatile var plannedIsFull: Boolean = false
        @Volatile var planProfile: String = ""
        val uiRemByType = ConcurrentHashMap<Int, Int>()
        val uiBlockTypeById = ConcurrentHashMap<String, Int>()
        val liveTrayLock = Any()
        val liveTrayTypes = ArrayList<Int>(8)

        val planReadyEvent = CompletableDeferred<Boolean>()
        val prefixDoneEvent = CompletableDeferred<Boolean>()

        @Volatile var soloS1Rem: List<ActionCmd> = emptyList()
        @Volatile var soloS2Rem: List<ActionCmd> = emptyList()
        @Volatile var soloS2Started: Boolean = false

        @Volatile var sup1Blocks: List<BlockInfo>? = null
        @Volatile var sup2Blocks: List<BlockInfo>? = null
        @Volatile var leaderBlocks: List<BlockInfo>? = null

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

        val supActIdx = ConcurrentHashMap<String, Int>()
        val supPreDone = ConcurrentHashMap<String, Boolean>()
        val supBarrierDone = ConcurrentHashMap<String, Boolean>()
        val supPreRem = ConcurrentHashMap<String, List<ActionCmd>>()
        val supBarrierRem = ConcurrentHashMap<String, List<ActionCmd>>()
        val supPrefetched = ConcurrentHashMap<String, MutableSet<Int>>()

        fun initUiBoard(stageBadge: String, stageTitle: String, blocks: List<BlockInfo>) {
            uiStageBadge = stageBadge
            uiStageTitle = stageTitle
            uiCleared = 0
            uiTotal = blocks.size
            plannedCleared = 0
            plannedIsFull = false
            planProfile = ""
            uiRemByType.clear()
            uiBlockTypeById.clear()
            synchronized(liveTrayLock) { liveTrayTypes.clear() }
            for (b in blocks) {
                uiBlockTypeById[b.id] = b.type
                uiRemByType[b.type] = (uiRemByType[b.type] ?: 0) + 1
            }
            LiveBoardBus.loadBoard(stageBadge, stageTitle, blocks)
        }

        fun wouldOverflowTray(blockId: String): Boolean {
            val t = uiBlockTypeById[blockId] ?: return false
            synchronized(liveTrayLock) {
                if (liveTrayTypes.size < 6) return false
                var same = 0
                for (x in liveTrayTypes) if (x == t) same++
                return same < 2
            }
        }

        fun syncLiveTrayFromServer(handTypes: List<Int>?) {
            if (handTypes == null) return
            synchronized(liveTrayLock) {
                liveTrayTypes.clear()
                for (t in handTypes.take(7)) liveTrayTypes.add(t)
            }
        }

        fun recordUiTouch(blockId: String, skipLiveBus: Boolean = false) {
            val t = uiBlockTypeById.remove(blockId)
            if (t != null) {
                val cur = uiRemByType[t] ?: 0
                if (cur > 0) uiRemByType[t] = cur - 1
                synchronized(liveTrayLock) {
                    var same = 0
                    for (x in liveTrayTypes) if (x == t) same++
                    if (same >= 2) {
                        var rem2 = 2
                        val it = liveTrayTypes.iterator()
                        while (it.hasNext() && rem2 > 0) {
                            if (it.next() == t) { it.remove(); rem2-- }
                        }
                    } else if (liveTrayTypes.size < 7) {
                        liveTrayTypes.add(t)
                    }
                }
            }
            uiCleared = (uiCleared + 1).coerceAtMost(uiTotal)
            if (!skipLiveBus) LiveBoardBus.onTileTouched(blockId)
        }

        fun recordUiHotTime(elimType: Int) {
            val cnt = uiRemByType.remove(elimType) ?: 0
            if (cnt > 0) {
                uiCleared = (uiCleared + cnt).coerceAtMost(uiTotal)
            }
            synchronized(liveTrayLock) { liveTrayTypes.clear() }
            LiveBoardBus.onHotTime(elimType)
        }
    }

    private val matchMap = ConcurrentHashMap<Long, MatchContext>()

    private fun getMatch(rid: Long): MatchContext {
        return matchMap.computeIfAbsent(rid) {
            MatchContext(rid, cfg.leaderUid, cfg.leaderSecret)
        }
    }

    private fun getCalMs(m: MatchContext): Double {
        return if (m.roomMode == "SOLO") sessionSoloCalMs else sessionTrioCalMs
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
        if (raw is String) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() && trimmed[0] == '\u007B') {
                return try { JSONObject(trimmed) } catch (_: Exception) { JSONObject() }
            }
        }
        return JSONObject()
    }

    private fun cmdKey(c: ActionCmd): String = when (c) {
        is ActionCmd.Touch -> "T:${c.blockId}"
        is ActionCmd.WhPush -> "P:${c.blockId}"
        is ActionCmd.WhPull -> "U:${c.blockId}"
        is ActionCmd.HotTime -> "H:${c.blockType}"
        is ActionCmd.Prop -> "R:${c.propId}"
        is ActionCmd.HoldFinal153 -> "F:${c.blockId}"
    }

    private fun extractPayloadObject(resp: JSONObject): JSONObject {
        val rawData = resp.opt("data")
        if (rawData is JSONObject && rawData.length() > 0) return rawData
        if (rawData is String) {
            val tr = rawData.trim()
            if (tr.startsWith("{")) {
                try {
                    val parsed = JSONObject(tr)
                    if (parsed.length() > 0) return parsed
                } catch (_: Exception) {}
            }
        }
        val msgObj = extractMsgDict(resp)
        if (msgObj.length() > 0) return msgObj
        return resp
    }

    private fun extractHandTypes(payload: JSONObject): List<Int>? {
        val arr = payload.optJSONArray("hand_blocks") ?: return null
        val out = ArrayList<Int>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optInt("type", -1)
            if (t > 0) out.add(t)
        }
        return out
    }

    /**
     * Calls official WePlay CMD_SYNC on mid-game reconnect so we know EXACTLY which leading
     * tiles the server already processed before the drop, and NEVER skip an unplayed tile (Zero-SOS)!
     * Also snaps LiveBoardBus pile + tray to the exact live server state.
     * Returns Pair(reconciledRemaining, matchStillAlive).
     */
    private suspend fun reconcileRemainingWithServerSync(
        sess: WsSession,
        mCtx: MatchContext,
        remaining: List<ActionCmd>,
        trackProgress: Boolean
    ): Pair<List<ActionCmd>, Boolean> {
        if (remaining.isEmpty()) return remaining to true
        val syncResp = sess.sendSync(sess.rid, 2200L)
        if (syncResp == null || syncResp.optInt("code", -1) != 200) {
            return remaining to true
        }
        val payload = extractPayloadObject(syncResp)
        val gameState = payload.optInt("state", -1)
        if (gameState == 4 || gameState == 5) {
            // GameState.Ended (4) or Delete (5) from c_2.txt Enums.GameState
            return emptyList<ActionCmd>() to false
        }
        val liveBlocks = BoardGraph.extractBlocks(payload, sess.cred.uid)
        // CRITICAL SAFETY GUARD: if CMD_SYNC payload did not contain pile_blocks (empty), NEVER skip moves!
        if (liveBlocks.isEmpty()) {
            return remaining to true
        }
        val liveIds = HashSet<String>(liveBlocks.size * 2)
        for (b in liveBlocks) liveIds.add(b.id)

        val liveHand = extractHandTypes(payload)
        // Snap 3D Map + 7-Slot Hand Tray + Zero-SOS Local Tray Guard directly to WePlay's live server state!
        if (trackProgress) {
            if (LiveBoardBus.snapshot.value.totalCount == 0 && liveBlocks.isNotEmpty()) {
                LiveBoardBus.loadBoard(mCtx.uiStageBadge, mCtx.uiStageTitle, liveBlocks)
            }
            mCtx.syncLiveTrayFromServer(liveHand)
            LiveBoardBus.syncFromServer(liveIds, liveHand)
        }

        // Advance strictly past leading Touch/HotTime commands already completed on WePlay server
        var skip = 0
        while (skip < remaining.size) {
            val head = remaining[skip]
            if (head is ActionCmd.Touch && !liveIds.contains(head.blockId)) {
                if (trackProgress) {
                    mCtx.recordUiTouch(head.blockId, skipLiveBus = true)
                    publishBlockProgress(mCtx)
                }
                skip++
            } else if (head is ActionCmd.HotTime && liveBlocks.none { it.type == head.blockType } && (liveHand == null || liveHand.isEmpty())) {
                if (trackProgress) {
                    mCtx.recordUiHotTime(head.blockType)
                    publishBlockProgress(mCtx)
                }
                skip++
            } else {
                break
            }
        }
        var out = if (skip > 0) remaining.subList(skip, remaining.size) else remaining

        // ZERO-SOS SAFETY CHECK: If server tray is at 6/7 and next Touch won't complete a triplet,
        // NEVER send a 7th tile (which triggers instant SOS)! Re-solve from live server state or halt safely!
        if (trackProgress && liveHand != null && liveHand.size >= 6 && out.isNotEmpty()) {
            val nextHead = out[0]
            if (nextHead is ActionCmd.Touch) {
                val nextType = liveBlocks.firstOrNull { it.id == nextHead.blockId }?.type ?: -1
                if (nextType > 0 && liveHand.count { it == nextType } < 2) {
                    BotLogBus.log("Zero-SOS Shield: Server tray at ${liveHand.size}/7 — halting unsafe move to prevent SOS ✓")
                    return emptyList<ActionCmd>() to true
                }
            }
        }
        if (skip > 0 && trackProgress) {
            BotLogBus.log("CMD_SYNC Reconciled ✓ (skipped $skip already-cleared tile(s), ${out.size} left)")
        }
        return out to true
    }

    private fun extractRid(data: JSONObject, msg: JSONObject): Long {
        val r1 = data.optLong("rid", 0L)
        if (r1 > 0L) return r1
        return msg.optLong("rid", 0L)
    }

    private fun findIntKeyRecursive(node: Any?, keyName: String): Int? {
        when (node) {
            is JSONObject -> {
                if (node.has(keyName) && !node.isNull(keyName)) {
                    val v = node.optDouble(keyName, Double.NaN)
                    if (!v.isNaN()) return v.toInt()
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val res = findIntKeyRecursive(node.opt(keys.next()), keyName)
                    if (res != null) return res
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until node.length()) {
                    val res = findIntKeyRecursive(node.opt(i), keyName)
                    if (res != null) return res
                }
            }
        }
        return null
    }

    private fun currentMatchElapsedSec(m: MatchContext): Double {
        if (m.startMs <= 0L) return 0.0
        val effMs = NtpClock.trueUtcMs() + m.serverAheadMs - m.startMs.toDouble()
        return (effMs / 1000.0).coerceIn(0.0, 99.9)
    }

    private fun freezeMatchTimer(m: MatchContext) {
        timerJob?.cancel()
        timerJob = null
        val targetSec = cfg.targetDisplaySec
        val es = currentMatchElapsedSec(m).coerceAtMost(cfg.targetSec)
        val lbl = String.format(Locale.US, "%.1fs / %ds", es, targetSec)
        m.frozenElapsedLabel = lbl
        BotLogBus.updateTimerOnly(lbl)
    }

    private fun pushNotificationUpdate(text: String, cleared: Int = 0, total: Int = 0, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force || now - lastNotifPushMs >= 450L) {
            lastNotifPushMs = now
            statusCallback?.invoke(text, cleared, total)
        }
    }


    private fun toSavedCmds(list: List<ActionCmd>?): List<SavedCmd> {
        if (list.isNullOrEmpty()) return emptyList()
        val out = ArrayList<SavedCmd>(list.size)
        for (c in list) {
            when (c) {
                is ActionCmd.Touch -> out.add(SavedCmd("T", c.blockId, 0, c.uid))
                is ActionCmd.WhPush -> out.add(SavedCmd("P", c.blockId, 0, c.uid))
                is ActionCmd.WhPull -> out.add(SavedCmd("U", c.blockId, 0, c.uid))
                is ActionCmd.HotTime -> out.add(SavedCmd("H", "", c.blockType, c.uid, c.fallbacks))
                is ActionCmd.Prop -> out.add(SavedCmd("R", c.propId, 0, c.uid))
                is ActionCmd.HoldFinal153 -> { /* final 153 already stored in heldSeq */ }
            }
        }
        return out
    }

    private fun fromSavedCmds(list: List<SavedCmd>): List<ActionCmd> {
        val out = ArrayList<ActionCmd>(list.size)
        for (c in list) {
            when (c.kind) {
                "T" -> out.add(ActionCmd.Touch(c.strVal, c.uid))
                "P" -> out.add(ActionCmd.WhPush(c.strVal, c.uid))
                "U" -> out.add(ActionCmd.WhPull(c.strVal, c.uid))
                "H" -> out.add(ActionCmd.HotTime(c.intVal, c.uid, c.fallbacks))
                "R" -> out.add(ActionCmd.Prop(c.strVal, c.uid))
            }
        }
        return out
    }

    private fun saveCheckpoint(
        mCtx: MatchContext,
        remaining: List<ActionCmd>,
        stageOverride: String? = null,
        rawBlocks: List<BlockInfo> = emptyList()
    ) {
        val ctx = appCtx ?: return
        if (mCtx.rid <= 0L || mCtx.uiTotal <= 0) return
        val cp = MatchCheckpoint(
            rid = mCtx.rid,
            startMs = mCtx.startMs,
            serverAheadMs = mCtx.serverAheadMs,
            gamerCount = mCtx.gamerCount,
            roomMode = mCtx.roomMode,
            stageBadge = stageOverride ?: mCtx.uiStageBadge,
            uiCleared = mCtx.uiCleared,
            uiTotal = mCtx.uiTotal,
            plannedCleared = mCtx.plannedCleared,
            plannedIsFull = mCtx.plannedIsFull,
            planProfile = mCtx.planProfile,
            propFired = mCtx.propFired,
            heldFired = mCtx.heldFired,
            remainingCmds = toSavedCmds(remaining),
            heldSeq = toSavedCmds(mCtx.heldSeq),
            rawBlocks = rawBlocks,
            savedAtMs = System.currentTimeMillis()
        )
        MatchCheckpointPrefs.save(ctx, cp)
    }

    private fun advanceCheckpointCursor(nextIdx: Int, uiCleared: Int) {
        val ctx = appCtx ?: return
        MatchCheckpointPrefs.advanceCursor(ctx, nextIdx, uiCleared)
    }

    private fun clearCheckpoint() {
        val ctx = appCtx ?: return
        MatchCheckpointPrefs.clear(ctx)
    }

    fun start(
        scope: CoroutineScope,
        onStatusUpdate: (String, Int, Int) -> Unit,
        onMatchAutoStop: (String) -> Unit,
        resumeCheckpoint: MatchCheckpoint? = null
    ) {
        if (!running.compareAndSet(false, true)) return
        autoStopTriggered.set(false)
        statusCallback = onStatusUpdate
        autoStopCallback = onMatchAutoStop
        BotLogBus.setRunning(true)
        appCtx?.let { MatchCheckpointPrefs.markEngineRunning(it, true) }

        rootJob = scope.launch(Dispatchers.IO) {
            try {
                val modeName = if (cfg.isTrioMode) "Trio Co-op" else "Solo"
                if (resumeCheckpoint != null) {
                    val pStat = if (resumeCheckpoint.plannedTotalOk()) {
                        if (resumeCheckpoint.plannedIsFull) "FULL" else "PARTIAL"
                    } else ""
                    val pct = if (resumeCheckpoint.uiTotal > 0) {
                        ((resumeCheckpoint.uiCleared * 100) / resumeCheckpoint.uiTotal).coerceIn(0, 100)
                    } else 0
                    BotLogBus.updateProgress(
                        stageBadge = resumeCheckpoint.stageBadge,
                        headline = "Resuming Match...",
                        detail = "Restoring ${resumeCheckpoint.uiCleared}/${resumeCheckpoint.uiTotal} blocks...",
                        clearedBlocks = resumeCheckpoint.uiCleared,
                        totalBlocks = resumeCheckpoint.uiTotal,
                        percent = pct,
                        isCompleted = false,
                        planStatus = pStat,
                        plannedBlocks = resumeCheckpoint.plannedCleared,
                        planProfile = resumeCheckpoint.planProfile
                    )
                    pushNotificationUpdate(
                        "Resuming • ${resumeCheckpoint.uiCleared}/${resumeCheckpoint.uiTotal} blocks ($pct%)",
                        resumeCheckpoint.uiCleared,
                        resumeCheckpoint.uiTotal,
                        force = true
                    )
                    NtpClock.sync()
                    runResumeFromCheckpoint(resumeCheckpoint)
                    return@launch
                }

                BotLogBus.updateProgress(
                    stageBadge = "WAITING",
                    headline = "Connecting...",
                    detail = "Syncing clock and preparing $modeName mode",
                    clearedBlocks = 0,
                    totalBlocks = 0,
                    percent = 0,
                    isCompleted = false,
                    planStatus = "",
                    plannedBlocks = 0,
                    planProfile = ""
                )
                pushNotificationUpdate("Connecting ($modeName)...", 0, 0, force = true)
                NtpClock.sync()

                val leaderCred = AccountCred("LEADER", cfg.leaderUid, cfg.leaderSecret)
                if (!cfg.isTrioMode) {
                    runAccountLoop(leaderCred, isLeader = true)
                } else {
                    val creds = mutableListOf(leaderCred)
                    if (cfg.sup1Uid > 0L && cfg.sup1Secret.isNotBlank()) {
                        creds.add(AccountCred("SUPPORTER1", cfg.sup1Uid, cfg.sup1Secret))
                    }
                    if (cfg.sup2Uid > 0L && cfg.sup2Secret.isNotBlank()) {
                        creds.add(AccountCred("SUPPORTER2", cfg.sup2Uid, cfg.sup2Secret))
                    }
                    coroutineScope {
                        creds.forEach { acc ->
                            launch {
                                runAccountLoop(acc, isLeader = (acc.role == "LEADER"))
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Silent clean stop
            } catch (e: Exception) {
                if (!autoStopTriggered.get()) {
                    BotLogBus.log("Error: ${e.message ?: "Connection interrupted"}")
                }
            } finally {
                stopAllSessions()
                running.set(false)
                BotLogBus.setRunning(false)
                if (!autoStopTriggered.get()) {
                    BotLogBus.setStatus("Ready")
                    BotLogBus.updateProgress(
                        stageBadge = "READY",
                        headline = "Ready to Play",
                        detail = "Tap Start to connect and wait for your match",
                        clearedBlocks = 0,
                        totalBlocks = 0,
                        percent = 0,
                        isCompleted = false
                    )
                    pushNotificationUpdate("Stopped", 0, 0, force = true)
                }
            }
        }
    }

    fun stop(preserveCompletedState: Boolean = false) {
        if (preserveCompletedState) autoStopTriggered.set(true)
        running.set(false)
        clearCheckpoint()
        rootJob?.cancel()
        stopAllSessions()
        BotLogBus.setRunning(false)
        if (!preserveCompletedState) {
            BotLogBus.setStatus("Ready")
            BotLogBus.updateProgress(
                stageBadge = "READY",
                headline = "Ready to Play",
                detail = "Tap Start to connect and wait for your match",
                clearedBlocks = 0,
                totalBlocks = 0,
                percent = 0,
                isCompleted = false
            )
        }
    }

    private fun triggerAutoStopAfterCompletion(summaryText: String) {
        if (!autoStopTriggered.compareAndSet(false, true)) return
        running.set(false)
        clearCheckpoint()
        BotLogBus.setRunning(false)
        BotLogBus.setStatus("Match Complete ✓")
        autoStopCallback?.invoke(summaryText)
    }

    private fun stopAllSessions() {
        timerJob?.cancel()
        timerJob = null
        engineSupervisor.cancelChildren()
        for (s in activeSessions) s.close()
        activeSessions.clear()
        matchMap.clear()
    }

    private fun startLiveMatchTimer(mCtx: MatchContext) {
        if (mCtx.startMs <= 0L) return
        timerJob?.cancel()
        timerJob = engineScope.launch {
            val targetSec = cfg.targetDisplaySec
            var notifTick = 0
            while (isActive && running.get() && !autoStopTriggered.get() && !mCtx.propFired) {
                val elapsedS = currentMatchElapsedSec(mCtx)
                val label = String.format(Locale.US, "%.1fs / %ds", elapsedS, targetSec)
                BotLogBus.updateTimerOnly(label)
                notifTick++
                if (notifTick % 2 == 0 && mCtx.uiStageBadge != "FINISHING") {
                    val title = if (mCtx.uiTotal > 0) {
                        "${mCtx.uiStageTitle} • ${mCtx.uiCleared}/${mCtx.uiTotal} • $label"
                    } else {
                        "${mCtx.uiStageTitle} • $label"
                    }
                    pushNotificationUpdate(title, mCtx.uiCleared, mCtx.uiTotal, force = false)
                }
                delay(500L)
            }
        }
    }

    private fun MatchCheckpoint.plannedTotalOk(): Boolean = uiTotal > 0 && plannedCleared > 0

    private suspend fun runResumeFromCheckpoint(cp: MatchCheckpoint) {
        val leaderCred = AccountCred("LEADER", cfg.leaderUid, cfg.leaderSecret)
        val sess = WsSession(leaderCred, cfg.wsUrl, httpClient)
        activeSessions.add(sess)
        sess.rid = cp.rid

        val mCtx = getMatch(cp.rid)
        mCtx.startMs = cp.startMs
        mCtx.serverAheadMs = cp.serverAheadMs
        mCtx.gamerCount = cp.gamerCount
        mCtx.roomMode = cp.roomMode
        val displayStage = if (cp.stageBadge == "STAGE 2_SOLVE") "STAGE 2" else cp.stageBadge
        mCtx.uiStageBadge = displayStage
        mCtx.uiStageTitle = when (cp.stageBadge) {
            "STAGE 1" -> "Stage 1"
            "FINISHING" -> "Hold 45s"
            else -> "Stage 2"
        }
        mCtx.uiCleared = cp.uiCleared
        mCtx.uiTotal = cp.uiTotal
        mCtx.plannedCleared = cp.plannedCleared
        mCtx.plannedIsFull = cp.plannedIsFull
        mCtx.planProfile = cp.planProfile
        mCtx.propFired = cp.propFired
        mCtx.heldFired = cp.heldFired
        mCtx.heldSeq = fromSavedCmds(cp.heldSeq).ifEmpty { null }

        startLiveMatchTimer(mCtx)
        BotLogBus.log("Auto-Resumed ${mCtx.uiStageTitle} ✓ (${cp.uiCleared}/${cp.uiTotal} blocks)")

        // Case 1: Killed mid-Stage 1 -> finish remaining Stage 1 moves, then catch Stage 2 live!
        if (cp.stageBadge == "STAGE 1") {
            mCtx.soloS1Rem = fromSavedCmds(cp.remainingCmds)
            var attempts = 0
            while (running.get()) {
                attempts++
                if (!sess.connect(timeoutMs = 5000L, hbTimeoutMs = 2500L)) {
                    delay(350L)
                    continue
                }
                sess.sendEnterGame(cp.rid, 1500L)
                val hbJob = engineScope.launch {
                    while (running.get() && sess.isConnected) {
                        delay(5000L)
                        if (!sess.isConnected) break
                        if (mCtx.pauseOldHb) continue
                        sess.sendHeartbeat(3000L)
                    }
                }
                try {
                    if (mCtx.soloS1Rem.isNotEmpty()) {
                        saveCheckpoint(mCtx, mCtx.soloS1Rem, stageOverride = "STAGE 1")
                        val out = fireBurstAndTrack(
                            sess, mCtx.soloS1Rem, mCtx,
                            isPreset = true, trackProgress = true,
                            updateCursor = true, resumeTolerance = true
                        )
                        if (out is BurstOutcome.Dropped) {
                            mCtx.soloS1Rem = out.remaining
                            saveCheckpoint(mCtx, out.remaining, stageOverride = "STAGE 1")
                            continue
                        }
                        mCtx.soloS1Rem = emptyList()
                    }
                    // Wait for Stage 2 (Event 14/15) on this active session!
                    BotLogBus.updateProgress(
                        stageBadge = "STAGE 1",
                        headline = "Stage 1 Complete",
                        detail = "Waiting for Stage 2...",
                        clearedBlocks = mCtx.uiTotal,
                        totalBlocks = mCtx.uiTotal,
                        percent = 100
                    )
                    val waitEnd = System.currentTimeMillis() + 18_000L
                    while (running.get() && sess.isConnected && System.currentTimeMillis() < waitEnd) {
                        val data = withTimeoutOrNull(1500L) { sess.events.receive() } ?: continue
                        val msg = extractMsgDict(data)
                        val ev = data.optInt("event", -1)
                        if (ev == 14 || ev == 15) {
                            val s2Blocks = BoardGraph.extractBlocks(msg, leaderCred.uid)
                            if (s2Blocks.size >= 30) {
                                runSoloStage2Exact(sess, s2Blocks, mCtx)
                                return
                            }
                        }
                    }
                    break
                } catch (_: IOException) {
                    delay(300L)
                } finally {
                    hbJob.cancel()
                    sess.close()
                }
            }
            appCtx?.let { MatchCheckpointPrefs.clearMatchOnly(it) }
            if (running.get()) runAccountLoop(leaderCred, isLeader = true)
            return
        }

        // Case 2: Killed while Stage 2 C++ solver was running -> reload saved raw board & finish solving!
        if (cp.stageBadge == "STAGE 2_SOLVE" && cp.rawBlocks.size >= 30) {
            var attempts = 0
            while (running.get()) {
                attempts++
                if (!sess.connect(timeoutMs = 5000L, hbTimeoutMs = 2500L)) {
                    delay(350L)
                    continue
                }
                sess.sendEnterGame(cp.rid, 1500L)
                val hbJob = engineScope.launch {
                    while (running.get() && sess.isConnected) {
                        delay(5000L)
                        if (!sess.isConnected) break
                        if (mCtx.pauseOldHb) continue
                        sess.sendHeartbeat(3000L)
                    }
                }
                try {
                    runSoloStage2Exact(sess, cp.rawBlocks, mCtx)
                    return
                } catch (_: IOException) {
                    delay(300L)
                } finally {
                    hbJob.cancel()
                    sess.close()
                }
            }
            appCtx?.let { MatchCheckpointPrefs.clearMatchOnly(it) }
            return
        }

        // Case 3: Killed mid-Stage 2 clearing or during 45s Hold -> resume at EXACT next unplayed move!
        mCtx.soloS2Started = true
        mCtx.soloS2Rem = fromSavedCmds(cp.remainingCmds)
        var attempts = 0
        while (running.get()) {
            attempts++
            if (!sess.connect(timeoutMs = 5000L, hbTimeoutMs = 2500L)) {
                delay(350L)
                continue
            }
            sess.sendEnterGame(cp.rid, 1500L)
            val hbJob = engineScope.launch {
                while (running.get() && sess.isConnected) {
                    delay(5000L)
                    if (!sess.isConnected) break
                    if (mCtx.pauseOldHb) continue
                    sess.sendHeartbeat(3000L)
                }
            }
            try {
                if (mCtx.soloS2Rem.isNotEmpty()) {
                    val (syncedCp, aliveCp) = reconcileRemainingWithServerSync(sess, mCtx, mCtx.soloS2Rem, trackProgress = true)
                    if (!aliveCp) {
                        clearCheckpoint()
                        finishMatchAndAutoStop(mCtx)
                        return
                    }
                    mCtx.soloS2Rem = syncedCp
                }
                if (mCtx.soloS2Rem.isNotEmpty()) {
                    saveCheckpoint(mCtx, mCtx.soloS2Rem, stageOverride = "STAGE 2")
                    val out = fireBurstAndTrack(
                        sess, mCtx.soloS2Rem, mCtx,
                        isPreset = false, trackProgress = true,
                        updateCursor = true, resumeTolerance = true
                    )
                    if (out is BurstOutcome.Dropped) {
                        mCtx.soloS2Rem = out.remaining
                        saveCheckpoint(mCtx, out.remaining, stageOverride = "STAGE 2")
                        continue
                    }
                    mCtx.soloS2Rem = emptyList()
                }
                handlePostStage2Hammer(sess, mCtx)
                return
            } catch (_: IOException) {
                delay(300L)
            } finally {
                hbJob.cancel()
                sess.close()
            }
        }
        clearCheckpoint()
    }

    private suspend fun runAccountLoop(cred: AccountCred, isLeader: Boolean) {
        val sess = WsSession(cred, cfg.wsUrl, httpClient)
        activeSessions.add(sess)
        var connectedOnce = false
        var failCount = 0

        while (running.get()) {
            val ok = sess.connect()
            if (!ok) {
                failCount++
                if (isLeader && failCount == 3) {
                    BotLogBus.log("Error: Unable to connect — check UID/Secret or internet")
                }
                delay(500L)
                continue
            }
            failCount = 0
            if (isLeader && !connectedOnce) {
                connectedOnce = true
                val modeName = if (cfg.isTrioMode) "Trio" else "Solo"
                BotLogBus.log("Connected ($modeName)")
                BotLogBus.notifyConnected(modeName)
                BotLogBus.updateProgress(
                    stageBadge = "WAITING",
                    headline = "Waiting for Match",
                    detail = "Start Crazy Alpaca in WePlay to begin automatically",
                    clearedBlocks = 0,
                    totalBlocks = 0,
                    percent = 0,
                    isCompleted = false
                )
                pushNotificationUpdate("Waiting for match ($modeName)...", 0, 0, force = true)
            }

            val hbJob = engineScope.launch {
                while (running.get() && sess.isConnected) {
                    delay(5000L)
                    if (!sess.isConnected) break
                    val mCtx = if (sess.rid > 0L) matchMap[sess.rid] else null
                    if (mCtx != null && mCtx.pauseOldHb) continue
                    sess.sendHeartbeat(3000L)
                }
            }

            try {
                // Mid-game reconnect resume (exact new.py & three2.py behavior)
                val activeRid = sess.rid
                if (activeRid > 0L) {
                    val mCtx = matchMap[activeRid]
                    if (mCtx != null) {
                        sess.sendEnterGame(activeRid, 1500L)
                        delay(200L)
                        if (isLeader) {
                            if (mCtx.soloS1Rem.isNotEmpty()) {
                                val (syncedS1, alive1) = reconcileRemainingWithServerSync(sess, mCtx, mCtx.soloS1Rem, trackProgress = true)
                                if (!alive1) {
                                    mCtx.soloS1Rem = emptyList()
                                    finishMatchAndAutoStop(mCtx)
                                    return
                                }
                                mCtx.soloS1Rem = syncedS1
                                if (mCtx.soloS1Rem.isNotEmpty()) {
                                    val out = fireBurstAndTrack(sess, mCtx.soloS1Rem, mCtx, isPreset = true, trackProgress = true)
                                    if (out is BurstOutcome.Dropped) {
                                        mCtx.soloS1Rem = out.remaining
                                        throw IOException("Reconnect S1")
                                    }
                                    mCtx.soloS1Rem = emptyList()
                                }
                            }
                            if (mCtx.soloS2Started) {
                                if (mCtx.soloS2Rem.isNotEmpty()) {
                                    val (syncedS2, alive2) = reconcileRemainingWithServerSync(sess, mCtx, mCtx.soloS2Rem, trackProgress = true)
                                    if (!alive2) {
                                        mCtx.soloS2Rem = emptyList()
                                        finishMatchAndAutoStop(mCtx)
                                        return
                                    }
                                    mCtx.soloS2Rem = syncedS2
                                    if (mCtx.soloS2Rem.isNotEmpty()) {
                                        val headKey = cmdKey(mCtx.soloS2Rem[0])
                                        if (headKey == mCtx.lastStuckCmdKey) mCtx.stuckCmdAttempts++
                                        else { mCtx.lastStuckCmdKey = headKey; mCtx.stuckCmdAttempts = 1 }
                                        val out = fireBurstAndTrack(sess, mCtx.soloS2Rem, mCtx, isPreset = false, trackProgress = true, updateCursor = true)
                                        if (out is BurstOutcome.Dropped) {
                                            mCtx.soloS2Rem = out.remaining
                                            throw IOException("Reconnect S2")
                                        }
                                        mCtx.soloS2Rem = emptyList()
                                    }
                                    handlePostStage2Hammer(sess, mCtx)
                                } else if (!mCtx.propFired || (mCtx.heldSeq != null && !mCtx.heldFired)) {
                                    handlePostStage2Hammer(sess, mCtx)
                                }
                            } else if (mCtx.leaderBlocks != null && (!mCtx.leaderDone || (mCtx.heldSeq != null && !mCtx.heldFired))) {
                                if (!mCtx.leaderPrefixDone && mCtx.leaderPrefixRem.isNotEmpty()) {
                                    val (sp, alP) = reconcileRemainingWithServerSync(sess, mCtx, mCtx.leaderPrefixRem, trackProgress = true)
                                    if (!alP) { finishMatchAndAutoStop(mCtx); return }
                                    mCtx.leaderPrefixRem = sp
                                } else if (mCtx.leaderSegRem.isNotEmpty()) {
                                    val (ss, alS) = reconcileRemainingWithServerSync(sess, mCtx, mCtx.leaderSegRem, trackProgress = true)
                                    if (!alS) { finishMatchAndAutoStop(mCtx); return }
                                    mCtx.leaderSegRem = ss
                                }
                                executeLeaderStage2Coordinated(sess, mCtx)
                            }
                        } else if (mCtx.planReady && (mCtx.sup2Blocks != null || mCtx.sup1Blocks != null)) {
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
                        }

                        if (isLeader) {
                            startLiveMatchTimer(mCtx)
                            mCtx.initUiBoard("STAGE 1", "Stage 1", blocksS1)
                            BotLogBus.updateProgress(
                                stageBadge = "STAGE 1",
                                headline = "Stage 1",
                                detail = "Clearing ${blocksS1.size} blocks...",
                                clearedBlocks = 0,
                                totalBlocks = blocksS1.size
                            )
                            pushNotificationUpdate("Stage 1 • 0/${blocksS1.size} blocks", 0, blocksS1.size, force = true)
                        }

                        if (justEntered) delay(if (cfg.isTrioMode) 150L else 120L)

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
                                mCtx.soloS1Rem = seq1
                                if (!cfg.isTrioMode) saveCheckpoint(mCtx, seq1, stageOverride = "STAGE 1")
                            }
                            val out1 = fireBurstAndTrack(sess, seq1, mCtx, isPreset = true, trackProgress = isLeader, updateCursor = (isLeader && !cfg.isTrioMode))
                            if (out1 is BurstOutcome.Dropped) {
                                if (isLeader) mCtx.soloS1Rem = out1.remaining
                                throw IOException("Socket drop in Stage 1")
                            }
                            if (isLeader) {
                                mCtx.soloS1Rem = emptyList()
                                mCtx.uiCleared = blocksS1.size
                                BotLogBus.updateProgress(
                                    stageBadge = "STAGE 1",
                                    headline = "Stage 1 Complete",
                                    detail = "Waiting for Stage 2...",
                                    clearedBlocks = blocksS1.size,
                                    totalBlocks = blocksS1.size,
                                    percent = 100
                                )
                                BotLogBus.log("Stage 1 Complete ✓")
                                pushNotificationUpdate("Stage 1 Complete ✓ • Waiting for Stage 2...", blocksS1.size, blocksS1.size, force = true)
                            }
                        } else if (isLeader) {
                            BotLogBus.log("Error: Stage 1 solver returned empty moves")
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
                            if (isLeader) startLiveMatchTimer(mCtx)
                        }

                        val useTrioCoop = cfg.isTrioMode && mCtx.gamerCount >= 2
                        if (!useTrioCoop) {
                            if (isLeader) {
                                runSoloStage2Exact(sess, s2Blocks, mCtx)
                            }
                        } else {
                            when (cred.role) {
                                "SUPPORTER1" -> {
                                    mCtx.sup1Blocks = s2Blocks
                                    mCtx.planReadyEvent.await()
                                    if (mCtx.supActions.isNotEmpty()) {
                                        executeSupporterActions(sess, "SUPPORTER1", mCtx)
                                    }
                                }
                                "SUPPORTER2" -> {
                                    mCtx.sup2Blocks = s2Blocks
                                    mCtx.planReadyEvent.await()
                                    if (mCtx.supActions.isNotEmpty()) {
                                        executeSupporterActions(sess, "SUPPORTER2", mCtx)
                                    }
                                }
                                else -> {
                                    mCtx.leaderBlocks = s2Blocks
                                    runTrioLeaderStage2Exact(sess, s2Blocks, mCtx)
                                }
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                // UNSTOPPABLE BACKGROUND RECONNECT: NEVER exit runAccountLoop on socket drop/stall!
                if (isLeader && running.get() && !autoStopTriggered.get()) {
                    BotLogBus.log("Reconnecting to continue from exact tile... (${e.message ?: "network"})")
                }
            } finally {
                hbJob.cancel()
                sess.close()
            }
            if (running.get()) {
                delay(300L)
            }
        }
    }

    // ==========================================================================
    // 1. EXACT new_2.py SOLO STAGE 2 (3-Wave 18-Profile + Exact 45.22s Hold/Fire)
    // ==========================================================================
    private suspend fun runSoloStage2Exact(
        sess: WsSession,
        blocks: List<BlockInfo>,
        mCtx: MatchContext
    ) {
        mCtx.soloS2Started = true
        mCtx.initUiBoard("STAGE 2", "Stage 2", blocks)
        saveCheckpoint(mCtx, emptyList(), stageOverride = "STAGE 2_SOLVE", rawBlocks = blocks)

        val elapsedMs = maxOf(0.0, NtpClock.trueUtcMs() - mCtx.startMs.toDouble())
        // 58ms send-to-send pacing frees ~3s extra deep-search budget for Wave 4 full-clear rescue!
        val wireEstMs = blocks.size * 59.0 + 3600.0
        val targetOff = NtpClock.computeTargetOffsetMs(mCtx.startMs, cfg.targetOffsetMs, getCalMs(mCtx))
        val availMs = (targetOff - elapsedMs - wireEstMs).toInt().coerceIn(6_500, 16_500)

        BotLogBus.updateProgress(
            stageBadge = "STAGE 2",
            headline = "Deep Solving...",
            detail = "4-Wave C++17 analyzing ${blocks.size} blocks...",
            clearedBlocks = 0,
            totalBlocks = blocks.size,
            percent = 0,
            planStatus = "",
            plannedBlocks = 0,
            planProfile = ""
        )
        pushNotificationUpdate("Stage 2 • Deep solving ${blocks.size} blocks...", 0, blocks.size, force = true)

        val res = withContext(Dispatchers.Default) {
            NativeSolver.solveMode0(
                blocks = blocks,
                allowHT = true,
                allowWH = false,
                timeoutMs = availMs,
                beamMultPct = 100,
                waveCount = 4,
                maxThreads = cfg.maxThreads
            )
        }
        if (res == null || res.moves.isEmpty()) {
            BotLogBus.log("Error: Stage 2 solver failed to find moves")
            triggerAutoStopAfterCompletion("Error in Stage 2 • Auto-stopped")
            return
        }

        val isFull = res.cleared >= blocks.size && res.effTrayLen <= 6
        val solveSec = String.format(Locale.US, "%.1fs", res.elapsedMs / 1000.0)
        mCtx.plannedCleared = res.cleared
        mCtx.plannedIsFull = isFull
        mCtx.planProfile = res.profileName
        val planTag = if (isFull) "FULL" else "PARTIAL"
        if (isFull) {
            BotLogBus.log("Stage 2 Planned: FULL PUZZLE (${res.cleared}/${blocks.size} blocks) ✓ [${res.profileName} • $solveSec • B${res.avgBeam}]")
        } else {
            BotLogBus.log("Stage 2 Planned: PARTIAL (${res.cleared}/${blocks.size} blocks) [${res.profileName} • $solveSec • B${res.avgBeam}]")
        }
        // Trim any trailing partial moves that leave 6 dead tiles in tray (Zero-SOS Solo Guarantee!)
        val effectiveMoves = if (isFull) {
            res.moves
        } else {
            val simTray = ArrayList<Int>(8)
            var lastSafeIdx = 0
            for (idx in res.moves.indices) {
                val mv = res.moves[idx]
                if (mv.cmd == 150 && mv.value in blocks.indices) {
                    val t = blocks[mv.value].type
                    var same = 0
                    for (x in simTray) if (x == t) same++
                    if (same >= 2) {
                        var rem2 = 2
                        val it = simTray.iterator()
                        while (it.hasNext() && rem2 > 0) {
                            if (it.next() == t) { it.remove(); rem2-- }
                        }
                    } else {
                        simTray.add(t)
                    }
                } else if (mv.cmd == 21) {
                    simTray.clear()
                }
                if (simTray.size <= 5) lastSafeIdx = idx + 1
            }
            if (lastSafeIdx > 0 && lastSafeIdx < res.moves.size) res.moves.subList(0, lastSafeIdx) else res.moves
        }

        val allCmds = ArrayList<ActionCmd>(effectiveMoves.size)
        for (mv in effectiveMoves) {
            when (mv.cmd) {
                150 -> if (mv.value in blocks.indices) allCmds.add(ActionCmd.Touch(blocks[mv.value].id, sess.cred.uid))
                21 -> allCmds.add(ActionCmd.HotTime(mv.value, sess.cred.uid, mv.htFallbacks))
            }
        }

        if (isFull && allCmds.size > 1 && allCmds.last() is ActionCmd.Touch) {
            mCtx.heldSeq = listOf(allCmds.removeAt(allCmds.lastIndex))
        } else if (isFull && allCmds.size > 2 && allCmds.last() is ActionCmd.HotTime && allCmds[allCmds.size - 2] is ActionCmd.Touch) {
            val htLast = allCmds.removeAt(allCmds.lastIndex)
            val tLast = allCmds.removeAt(allCmds.lastIndex)
            mCtx.heldSeq = listOf(tLast, htLast)
        } else {
            mCtx.heldSeq = null
        }

        BotLogBus.updateProgress(
            stageBadge = "STAGE 2",
            headline = if (isFull) "FULL ${res.cleared}/${blocks.size} ✓" else "PARTIAL ${res.cleared}/${blocks.size}",
            detail = if (isFull) "Full puzzle locked — clearing ${blocks.size} blocks..." else "Partial plan — clearing ${res.cleared}/${blocks.size} blocks...",
            clearedBlocks = 0,
            totalBlocks = blocks.size,
            percent = 0,
            planStatus = planTag,
            plannedBlocks = res.cleared,
            planProfile = res.profileName
        )
        pushNotificationUpdate(
            if (isFull) "FULL ${res.cleared}/${blocks.size} ✓ • Clearing..." else "PARTIAL ${res.cleared}/${blocks.size} • Clearing...",
            0,
            blocks.size,
            force = true
        )

        mCtx.soloS2Rem = allCmds
        saveCheckpoint(mCtx, allCmds, stageOverride = "STAGE 2")
        val out = fireBurstAndTrack(sess, allCmds, mCtx, isPreset = false, trackProgress = true, updateCursor = true)
        if (out is BurstOutcome.Dropped) {
            mCtx.soloS2Rem = out.remaining
            throw IOException("Socket drop during Solo Stage 2")
        }
        mCtx.soloS2Rem = emptyList()
        handlePostStage2Hammer(sess, mCtx)
    }

    // ==========================================================================
    // 2. EXACT three2_2.py TRIO STAGE 2 (BitSet 320-Block + Full Co-op Parity)
    // ==========================================================================
    private suspend fun runTrioLeaderStage2Exact(
        sess: WsSession,
        leaderBlocks: List<BlockInfo>,
        mCtx: MatchContext
    ) {
        val leaderTopo = withContext(Dispatchers.Default) { BoardGraph.buildTopology(leaderBlocks) }
        val n = leaderBlocks.size

        mCtx.initUiBoard("STAGE 2", "Stage 2", leaderBlocks)
        BotLogBus.updateProgress(
            stageBadge = "STAGE 2",
            headline = "Solving Stage 2...",
            detail = "Analyzing $n blocks (Trio Co-op)...",
            clearedBlocks = 0,
            totalBlocks = n,
            percent = 0
        )
        pushNotificationUpdate("Stage 2 (Trio) • Solving $n blocks...", 0, n, force = true)

        // Wait up to 1.0s for Supporters' Stage 2 boards just like three2.py
        val waitUntil = System.currentTimeMillis() + 1000L
        while ((mCtx.sup1Blocks == null || mCtx.sup2Blocks == null) && System.currentTimeMillis() < waitUntil && running.get()) {
            val needSup1 = cfg.sup1Uid > 0L && cfg.sup1Secret.isNotBlank()
            val needSup2 = cfg.sup2Uid > 0L && cfg.sup2Secret.isNotBlank()
            if ((!needSup1 || mCtx.sup1Blocks != null) && (!needSup2 || mCtx.sup2Blocks != null)) break
            delay(60L)
        }

        val sup1Blocks = mCtx.sup1Blocks
        val sup2Blocks = mCtx.sup2Blocks
        val hasAnySup = (sup1Blocks != null || sup2Blocks != null)
        val sup1Topo = if (sup1Blocks != null) withContext(Dispatchers.Default) { BoardGraph.buildTopology(sup1Blocks) } else null
        val sup2Topo = if (sup2Blocks != null) withContext(Dispatchers.Default) { BoardGraph.buildTopology(sup2Blocks) } else null

        val elapsedMs = maxOf(0.0, NtpClock.trueUtcMs() - mCtx.startMs.toDouble())
        val targetOff = NtpClock.computeTargetOffsetMs(mCtx.startMs, cfg.targetOffsetMs, getCalMs(mCtx))
        val pass1Cap = if (hasAnySup) 8_500 else 12_000
        val pass1Ms = (targetOff - elapsedMs - 18_000.0).toInt().coerceIn(5_000, pass1Cap)

        val res1 = withContext(Dispatchers.Default) {
            NativeSolver.solveMode0(
                blocks = leaderBlocks,
                allowHT = true,
                allowWH = true,
                timeoutMs = pass1Ms,
                beamMultPct = 100,
                waveCount = 3,
                maxThreads = cfg.maxThreads
            )
        }

        val p1Moves = res1?.moves ?: emptyList()
        val p1Cleared = res1?.cleared ?: 0
        val p1Tray = res1?.effTrayLen ?: 6
        val isSoloFull = (p1Cleared >= n && p1Tray <= 6)

        if (isSoloFull) {
            val supActsSolo = ArrayList<SupActionSpec>()
            val taggedP1 = p1Moves.map { TaggedMove(it.cmd.toString(), it.value) }.toMutableList()
            val s1Init = sup1Topo?.let { SupBitState(BitSet(it.blocks.size), buildInitVisBits(it), emptyList(), 0) }
            val s2Init = sup2Topo?.let { SupBitState(BitSet(it.blocks.size), buildInitVisBits(it), emptyList(), 0) }
            val conv = if (hasAnySup) {
                convertRawLeaderHts(taggedP1, 0, s1Init, sup1Topo, s2Init, sup2Topo, supActsSolo)
            } else {
                LeaderHtConvertResult(taggedP1, s1Init, s2Init, 0)
            }

            val verified = verifyLeaderPlan(conv.moves, leaderTopo)
            val soloPlanFull = verified.cleared >= n
            val profName = res1?.profileName ?: "Trio-Solo"
            mCtx.plannedCleared = verified.cleared
            mCtx.plannedIsFull = soloPlanFull
            mCtx.planProfile = profName
            if (soloPlanFull) {
                BotLogBus.log("Stage 2 Planned: FULL PUZZLE (${verified.cleared}/$n blocks) ✓ [$profName]")
            } else {
                BotLogBus.log("Stage 2 Planned: PARTIAL (${verified.cleared}/$n blocks) [$profName]")
            }
            BotLogBus.updateProgress(
                stageBadge = "STAGE 2",
                headline = if (soloPlanFull) "FULL ${verified.cleared}/$n ✓" else "PARTIAL ${verified.cleared}/$n",
                detail = if (soloPlanFull) "Full puzzle locked — clearing $n blocks..." else "Partial plan — clearing ${verified.cleared}/$n blocks...",
                clearedBlocks = 0,
                totalBlocks = n,
                percent = 0,
                planStatus = if (soloPlanFull) "FULL" else "PARTIAL",
                plannedBlocks = verified.cleared,
                planProfile = profName
            )
            val built = buildSegmentsFromVerified(
                verified = verified,
                leaderTopo = leaderTopo,
                supActions = supActsSolo,
                prefixLen = 0,
                safePrefix = emptyList()
            )
            val kActs = built.finalSupActions.size
            mCtx.leaderPrefixRem = emptyList()
            mCtx.leaderPrefixDone = true
            mCtx.prefixDone = true
            mCtx.prefixDoneEvent.complete(true)
            mCtx.supActions = built.finalSupActions
            mCtx.leaderReadyEvents = List(kActs) { CompletableDeferred() }
            mCtx.supDoneEvents = built.finalSupActions.map { act ->
                act.participants.keys.associateWith { CompletableDeferred<Boolean>() }
            }
            mCtx.leaderAckEvents = List(kActs) { CompletableDeferred() }
            mCtx.leaderSegments = built.segments
            mCtx.leaderSegIdx = 0
            mCtx.leaderSegRem = emptyList()
            mCtx.leaderBarrierDone = false
            mCtx.heldSeq = built.heldSeq
            mCtx.planReady = true
            mCtx.planReadyEvent.complete(true)
            executeLeaderStage2Coordinated(sess, mCtx)
            return
        }

        BotLogBus.updateProgress(
            stageBadge = "STAGE 2",
            headline = "Co-op Rescue...",
            detail = "Coordinating teammates for full clear...",
            clearedBlocks = 0,
            totalBlocks = n,
            percent = 0
        )
        pushNotificationUpdate("Stage 2 (Trio) • Planning Co-op rescue...", 0, n, force = true)

        val safePrefix = ArrayList<ActionCmd>()
        var prefixLen = 0
        var prefixHasWh = false
        if (hasAnySup && p1Cleared > 65) {
            val candPrefLen = minOf(p1Moves.size, (p1Moves.size * 0.45).toInt())
            val firstHtIdx = p1Moves.indexOfFirst { it.cmd == 21 }.let { if (it < 0) p1Moves.size else it }
            val safeLim = minOf(candPrefLen, firstHtIdx)
            if (safeLim >= 25) {
                val simCheck = BoardGraph.simulateLeaderPrefix(leaderTopo, p1Moves, safeLim)
                if (simCheck.valid && simCheck.whIdx < 0 && simCheck.trayIndices.size <= 4 && simCheck.cleared <= minOf(110, p1Cleared - 48)) {
                    prefixLen = safeLim
                    for (k in 0 until prefixLen) {
                        val mv = p1Moves[k]
                        if (mv.cmd == 150 && mv.value in leaderBlocks.indices) {
                            safePrefix.add(ActionCmd.Touch(leaderBlocks[mv.value].id, sess.cred.uid))
                        } else if (mv.cmd == 16 && mv.value in leaderBlocks.indices) {
                            safePrefix.add(ActionCmd.WhPush(leaderBlocks[mv.value].id, sess.cred.uid))
                            prefixHasWh = true
                        } else if (mv.cmd == 153 && mv.value in leaderBlocks.indices) {
                            safePrefix.add(ActionCmd.WhPull(leaderBlocks[mv.value].id, sess.cred.uid))
                        }
                    }
                }
            }
        }

        mCtx.leaderPrefixRem = safePrefix
        mCtx.leaderPrefixDone = safePrefix.isEmpty()
        mCtx.supWaitForPrefix = prefixHasWh
        if (safePrefix.isEmpty()) {
            mCtx.prefixDone = true
            mCtx.prefixDoneEvent.complete(true)
        }

        val planJob = engineScope.async(Dispatchers.Default) {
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
                startMs = mCtx.startMs
            )
        }

        if (safePrefix.isNotEmpty()) {
            val pOut = fireBurstAndTrack(sess, safePrefix, mCtx, isPreset = false, trackProgress = true)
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
        val coopPlanFull = planResult.cleared >= n
        mCtx.plannedCleared = planResult.cleared
        mCtx.plannedIsFull = coopPlanFull
        mCtx.planProfile = "Trio-Coop"
        if (coopPlanFull) {
            BotLogBus.log("Stage 2 Planned: FULL PUZZLE (${planResult.cleared}/$n blocks) ✓ [Trio-Coop]")
        } else {
            BotLogBus.log("Stage 2 Planned: PARTIAL (${planResult.cleared}/$n blocks) [Trio-Coop]")
        }
        BotLogBus.updateProgress(
            stageBadge = "STAGE 2",
            headline = if (coopPlanFull) "FULL ${planResult.cleared}/$n ✓" else "PARTIAL ${planResult.cleared}/$n",
            detail = if (coopPlanFull) "Co-op full clear locked — clearing $n blocks..." else "Co-op partial — clearing ${planResult.cleared}/$n blocks...",
            clearedBlocks = mCtx.uiCleared,
            totalBlocks = n,
            planStatus = if (coopPlanFull) "FULL" else "PARTIAL",
            plannedBlocks = planResult.cleared,
            planProfile = "Trio-Coop"
        )
        val acts: List<SupActionSpec> = planResult.supActions
        val kActs: Int = acts.size
        mCtx.supActions = acts
        mCtx.leaderReadyEvents = List(kActs) { CompletableDeferred() }
        mCtx.supDoneEvents = acts.map { act: SupActionSpec ->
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

        executeLeaderStage2Coordinated(sess, mCtx)
    }

    private fun tileType(u: Int, blocks: List<BlockInfo>): Int {
        return if (u >= 0) blocks[u].type else (-100 - u)
    }

    private fun buildInitVisBits(topo: BoardTopology): BitSet {
        val bs = BitSet(topo.blocks.size)
        for (i in topo.blocks.indices) {
            if (topo.covers[i].isEmpty()) bs.set(i)
        }
        return bs
    }

    private fun bitSetToSet(bs: BitSet): Set<Int> {
        val s = HashSet<Int>(bs.cardinality() + 8)
        var i = bs.nextSetBit(0)
        while (i >= 0) {
            s.add(i)
            i = bs.nextSetBit(i + 1)
        }
        return s
    }

    private fun applySingleMoveBits(
        bi: Int,
        remIn: BitSet,
        visIn: BitSet,
        topo: BoardTopology
    ): Pair<BitSet, BitSet> {
        val rem = remIn.clone() as BitSet
        val vis = visIn.clone() as BitSet
        rem.set(bi)
        vis.clear(bi)
        for (ch in topo.coveredBy[bi]) {
            if (!rem.get(ch)) {
                var unc = true
                for (cv in topo.covers[ch]) if (!rem.get(cv)) { unc = false; break }
                if (unc) vis.set(ch)
            }
        }
        return rem to vis
    }

    private fun applySpecificHotTimeBits(
        remIn: BitSet,
        visIn: BitSet,
        elimType: Int,
        topo: BoardTopology
    ): Pair<BitSet, BitSet> {
        val n = topo.blocks.size
        val rem = remIn.clone() as BitSet
        val vis = visIn.clone() as BitSet
        for (j in 0 until n) {
            if (!rem.get(j) && topo.blocks[j].type == elimType) {
                rem.set(j)
                vis.clear(j)
            }
        }
        for (j in 0 until n) {
            if (!rem.get(j) && !vis.get(j)) {
                var unc = true
                for (cv in topo.covers[j]) {
                    if (!rem.get(cv)) { unc = false; break }
                }
                if (unc) vis.set(j)
            }
        }
        return rem to vis
    }

    private fun pickValidHtTypeAndFallbacks(
        preferred: Int,
        rem: BitSet,
        vis: BitSet,
        topo: BoardTopology
    ): Pair<Int, List<Int>> {
        val blocks = topo.blocks
        val visNon1 = HashSet<Int>()
        val visAll = HashSet<Int>()
        var bi = vis.nextSetBit(0)
        while (bi >= 0) {
            if (bi in blocks.indices) {
                val bt = blocks[bi].type
                visAll.add(bt)
                if (bt != 1) visNon1.add(bt)
            }
            bi = vis.nextSetBit(bi + 1)
        }
        val rankedNon1 = visNon1.sortedByDescending { t ->
            var sum = 0
            for (idx in blocks.indices) {
                if (!rem.get(idx) && blocks[idx].type == t) sum += topo.depthW[idx]
            }
            sum
        }
        val rankedAll = ArrayList<Int>(rankedNon1.size + 1)
        rankedAll.addAll(rankedNon1)
        if (visAll.contains(1)) rankedAll.add(1)

        if (rankedAll.isEmpty()) {
            for (idx in blocks.indices) {
                if (!rem.get(idx) && blocks[idx].type != 1) {
                    return blocks[idx].type to emptyList()
                }
            }
            return preferred to emptyList()
        }
        return if (visAll.contains(preferred)) {
            preferred to rankedAll.filter { it != preferred }.take(5)
        } else {
            rankedAll[0] to rankedAll.drop(1).take(5)
        }
    }

    private fun convertRawLeaderHts(
        moves: List<TaggedMove>,
        startScanIdx: Int,
        sup1In: SupBitState?,
        sup1Topo: BoardTopology?,
        sup2In: SupBitState?,
        sup2Topo: BoardTopology?,
        supActions: MutableList<SupActionSpec>
    ): LeaderHtConvertResult {
        val out = ArrayList<TaggedMove>(moves.size)
        val safeStart = startScanIdx.coerceIn(0, moves.size)
        for (i in 0 until safeStart) out.add(moves[i])

        var lastHtLen = safeStart
        var curS1 = sup1In
        var curS2 = sup2In

        for (i in safeStart until moves.size) {
            val mv = moves[i]
            if (mv.kind == "21") {
                val lHtT = mv.val1
                val parts = LinkedHashMap<String, SupParticipantSpec>()
                if (sup1Topo != null && curS1 != null && cfg.sup1Uid > 0L) {
                    val (s1Ht, s1Fb) = pickValidHtTypeAndFallbacks(lHtT, curS1.rem, curS1.vis, sup1Topo)
                    parts["SUPPORTER1"] = SupParticipantSpec(
                        preSeq = ArrayList(),
                        barrierCmds = listOf(ActionCmd.HotTime(s1Ht, cfg.sup1Uid, s1Fb)),
                        canPushEarly = false,
                        waitForOwner = null
                    )
                    val (nr, nv) = applySpecificHotTimeBits(curS1.rem, curS1.vis, s1Ht, sup1Topo)
                    curS1 = SupBitState(nr, nv, emptyList(), 0)
                }
                if (sup2Topo != null && curS2 != null && cfg.sup2Uid > 0L) {
                    val (s2Ht, s2Fb) = pickValidHtTypeAndFallbacks(lHtT, curS2.rem, curS2.vis, sup2Topo)
                    parts["SUPPORTER2"] = SupParticipantSpec(
                        preSeq = ArrayList(),
                        barrierCmds = listOf(ActionCmd.HotTime(s2Ht, cfg.sup2Uid, s2Fb)),
                        canPushEarly = false,
                        waitForOwner = null
                    )
                    val (nr, nv) = applySpecificHotTimeBits(curS2.rem, curS2.vis, s2Ht, sup2Topo)
                    curS2 = SupBitState(nr, nv, emptyList(), 0)
                }
                if (parts.isNotEmpty()) {
                    supActions.add(SupActionSpec("LEADER_HT", null, parts, desc = "Leader HT"))
                    out.add(TaggedMove("LEADER_HT", lHtT))
                    lastHtLen = out.size
                } else {
                    out.add(mv)
                }
            } else {
                out.add(mv)
            }
        }
        return LeaderHtConvertResult(out, curS1, curS2, lastHtLen)
    }

    // Exact port of three2.py `_verify_leader_plan`: verifies every move legally and computes exact verifiedCleared + htFbMap!
    private fun verifyLeaderPlan(moves: List<TaggedMove>, topo: BoardTopology): VerifiedPlan {
        val blocks = topo.blocks
        val n = blocks.size
        val rem = BitSet(n)
        val vis = buildInitVisBits(topo)
        val tray = ArrayList<Int>(8)
        var wh = -1
        var banked = 0
        var diam = 0

        val validMoves = ArrayList<TaggedMove>(moves.size)
        val htFbMap = HashMap<Int, List<Int>>()
        var safeLen = 0
        var safeCleared = 0

        for (mv in moves) {
            when (mv.kind) {
                "150" -> {
                    val bi = mv.val1
                    if (bi !in 0 until n || rem.get(bi) || !vis.get(bi)) break
                    val pt = blocks[bi].type
                    val same = tray.count { tileType(it, blocks) == pt }
                    if (same == 2) {
                        tray.removeAll { tileType(it, blocks) == pt }
                        if (pt == 1) diam++
                        if (wh < 0 && banked < 3) banked++
                    } else {
                        if (tray.size >= 6) break
                        tray.add(bi)
                    }
                    rem.set(bi)
                    vis.clear(bi)
                    for (ch in topo.coveredBy[bi]) {
                        if (!rem.get(ch)) {
                            var unc = true
                            for (cv in topo.covers[ch]) if (!rem.get(cv)) { unc = false; break }
                            if (unc) vis.set(ch)
                        }
                    }
                    validMoves.add(mv)
                }
                "16" -> {
                    val bi = mv.val1
                    if (wh >= 0 || banked < 3 || !tray.contains(bi)) break
                    tray.remove(bi)
                    wh = bi
                    banked = 0
                    validMoves.add(mv)
                }
                "153" -> {
                    val bi = mv.val1
                    if (wh != bi || bi !in 0 until n) break
                    val wt = blocks[bi].type
                    val same = tray.count { tileType(it, blocks) == wt }
                    if (same < 2) break
                    tray.removeAll { tileType(it, blocks) == wt }
                    if (wt == 1) diam++
                    wh = -1
                    banked = 0
                    validMoves.add(mv)
                }
                "SUP_PULL" -> {
                    val bt = mv.val1
                    if (wh >= 0) break
                    val same = tray.count { tileType(it, blocks) == bt }
                    if (same >= 2) {
                        tray.removeAll { tileType(it, blocks) == bt }
                        if (bt == 1) diam++
                    } else {
                        if (tray.size >= 6) break
                        tray.add(-100 - bt)
                    }
                    banked = 0
                    validMoves.add(mv)
                }
                "21", "LEADER_HT", "COOP_HT" -> {
                    val ht = mv.val1
                    val (_, fbs) = pickValidHtTypeAndFallbacks(ht, rem, vis, topo)
                    htFbMap[validMoves.size] = fbs
                    val (nr, nv) = applySpecificHotTimeBits(rem, vis, ht, topo)
                    rem.clear(); rem.or(nr)
                    vis.clear(); vis.or(nv)
                    tray.clear()
                    diam = 0
                    if (mv.kind == "COOP_HT") banked = 0
                    validMoves.add(mv)
                }
            }

            val clrNow = rem.cardinality()
            val isSafe = (tray.size <= 5 && tray.all { it >= 0 }) || (clrNow == n && tray.size <= 6 && wh < 0)
            if (isSafe) {
                safeLen = validMoves.size
                safeCleared = clrNow
            }
        }
        return VerifiedPlan(safeCleared, validMoves.subList(0, safeLen).toList(), htFbMap)
    }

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
        startMs: Long
    ): CoopPlanOutput {
        val n = leaderBlocks.size
        val supActions = ArrayList<SupActionSpec>()

        var s1State = sup1Topo?.let { SupBitState(BitSet(it.blocks.size), buildInitVisBits(it), emptyList(), 0) }
        var s2State = sup2Topo?.let { SupBitState(BitSet(it.blocks.size), buildInitVisBits(it), emptyList(), 0) }

        val initTagged = p1Moves.map { TaggedMove(it.cmd.toString(), it.value) }
        val initConv = convertRawLeaderHts(initTagged, prefixLen, s1State, sup1Topo, s2State, sup2Topo, supActions)
        var working = initConv.moves
        s1State = initConv.sup1
        s2State = initConv.sup2
        var lastLockedLen = maxOf(prefixLen, initConv.lastHtLockLen)

        var bestCleanCleared = p1Cleared
        var bestCleanTray = p1Tray
        var bestWorking = working.toMutableList()

        val elapsedS = if (startMs > 0L) maxOf(0.0, (NtpClock.trueUtcMs() - startMs) / 1000.0) else 0.0
        val remWireEst = maxOf(6.0, (n - safePrefix.size) * 0.068 + 3.8)
        val hardClockBudget = maxOf(4.5, (cfg.targetOffsetMs / 1000.0) - elapsedS - remWireEst)
        val effCoopBudgetMs = (minOf(16.5, hardClockBudget) * 1000.0).toLong()
        val planDeadlineMs = System.currentTimeMillis() + effCoopBudgetMs

        var lastBorrowOwner: String? = null
        var bridgesUsed = 0
        var deepStallsUsed = 0

        val totalDiamAvail = (leaderBlocks.count { it.type == 1 }) +
            (sup1Blocks?.count { it.type == 1 } ?: 0) +
            (sup2Blocks?.count { it.type == 1 } ?: 0)
        val coopHtPossible = totalDiamAvail >= 15

        fun replayCheckpoints(): List<Triple<Int, LeaderSimState, List<TaggedMove>>> {
            val out = ArrayList<Triple<Int, LeaderSimState, List<TaggedMove>>>()
            val rem = BitSet(n)
            val vis = buildInitVisBits(leaderTopo)
            val tray = ArrayList<Int>(8)
            var wh = -1
            var banked = 0
            var diam = 0
            val acc = ArrayList<TaggedMove>()

            for (tm in working) {
                when (tm.kind) {
                    "150" -> {
                        val bi = tm.val1
                        if (bi !in 0 until n || rem.get(bi)) break
                        var covOk = true
                        for (c in leaderTopo.covers[bi]) if (!rem.get(c)) { covOk = false; break }
                        if (!covOk) break
                        rem.set(bi)
                        vis.clear(bi)
                        val pt = leaderBlocks[bi].type
                        val same = tray.count { tileType(it, leaderBlocks) == pt }
                        if (same == 2) {
                            tray.removeAll { tileType(it, leaderBlocks) == pt }
                            if (pt == 1) diam++
                            if (wh < 0 && banked < 3) banked++
                        } else {
                            if (tray.size >= 6) break
                            tray.add(bi)
                        }
                        for (ch in leaderTopo.coveredBy[bi]) {
                            if (!rem.get(ch)) {
                                var unc = true
                                for (cv in leaderTopo.covers[ch]) if (!rem.get(cv)) { unc = false; break }
                                if (unc) vis.set(ch)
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
                        val same = tray.count { tileType(it, leaderBlocks) == wt }
                        if (same >= 2) {
                            tray.removeAll { tileType(it, leaderBlocks) == wt }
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
                        val same = tray.count { tileType(it, leaderBlocks) == bt }
                        if (same >= 2) {
                            tray.removeAll { tileType(it, leaderBlocks) == bt }
                            if (bt == 1) diam++
                        } else {
                            if (tray.size >= 6) break
                            tray.add(-100 - bt)
                        }
                        banked = 0
                        acc.add(tm)
                    }
                    "21", "COOP_HT", "LEADER_HT" -> {
                        val ht = tm.val1
                        val (nr, nv) = applySpecificHotTimeBits(rem, vis, ht, leaderTopo)
                        rem.clear(); rem.or(nr)
                        vis.clear(); vis.or(nv)
                        tray.clear()
                        diam = 0
                        if (tm.kind == "COOP_HT") banked = 0
                        acc.add(tm)
                    }
                }
                if (tray.all { it >= 0 }) {
                    val remSet = bitSetToSet(rem)
                    val sim = LeaderSimState(remSet.size, remSet, tray.toList(), diam, banked, wh, true)
                    out.add(Triple(acc.size, sim, acc.toList()))
                }
            }
            return out
        }

        for (_round in 1..32) {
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

            // PHASE A: Co-op Supporter Diamond Farm (Single OR Split Sup1+Sup2) + Synchronized Hot Time
            val bestDCk = picked.maxByOrNull { it.second.diamonds * 1000 + it.second.cleared }
            if (coopHtPossible && bestDCk != null && (planDeadlineMs - System.currentTimeMillis()) > 900L) {
                val lDiam = bestDCk.second.diamonds
                val needD = 5 - lDiam
                if (needD in 1..4) {
                    val d1Avail = if (sup1Blocks != null && s1State != null) countDiamondTripletsBits(sup1Blocks, s1State) else 0
                    val d2Avail = if (sup2Blocks != null && s2State != null) countDiamondTripletsBits(sup2Blocks, s2State) else 0

                    var farmerRole: String? = null
                    var farmerUid = 0L
                    var farmerBlocks: List<BlockInfo>? = null
                    var farmerTopo: BoardTopology? = null
                    var singleFarm: SupporterDiamondFarmPlan? = null
                    var splitFarm: Pair<SupporterDiamondFarmPlan, SupporterDiamondFarmPlan>? = null

                    if (d1Avail >= needD && needD <= 3 && sup1Blocks != null && sup1Topo != null && s1State != null) {
                        singleFarm = BoardGraph.solveSupporterDiamondFarm(sup1Topo, bitSetToSet(s1State.rem), s1State.tray, s1State.banked, needD, 28)
                        if (singleFarm != null) {
                            farmerRole = "SUPPORTER1"; farmerUid = cfg.sup1Uid; farmerBlocks = sup1Blocks; farmerTopo = sup1Topo
                        }
                    }
                    if (singleFarm == null && d2Avail >= needD && needD <= 3 && sup2Blocks != null && sup2Topo != null && s2State != null) {
                        singleFarm = BoardGraph.solveSupporterDiamondFarm(sup2Topo, bitSetToSet(s2State.rem), s2State.tray, s2State.banked, needD, 28)
                        if (singleFarm != null) {
                            farmerRole = "SUPPORTER2"; farmerUid = cfg.sup2Uid; farmerBlocks = sup2Blocks; farmerTopo = sup2Topo
                        }
                    }
                    // Split-Supporter Team Diamond Farming (exact three2.py!)
                    if (singleFarm == null && needD >= 2 && d1Avail >= 1 && d2Avail >= 1 && (d1Avail + d2Avail) >= needD &&
                        sup1Blocks != null && sup1Topo != null && s1State != null &&
                        sup2Blocks != null && sup2Topo != null && s2State != null
                    ) {
                        val d1 = minOf(d1Avail, needD - 1, 2)
                        val d2 = needD - d1
                        if (d2 in 1..minOf(d2Avail, 2)) {
                            val f1 = BoardGraph.solveSupporterDiamondFarm(sup1Topo, bitSetToSet(s1State.rem), s1State.tray, s1State.banked, d1, 28)
                            val f2 = if (f1 != null) BoardGraph.solveSupporterDiamondFarm(sup2Topo, bitSetToSet(s2State.rem), s2State.tray, s2State.banked, d2, 28) else null
                            if (f1 != null && f2 != null) {
                                splitFarm = f1 to f2
                            }
                        }
                    }

                    if (singleFarm != null || splitFarm != null) {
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
                                val parts = LinkedHashMap<String, SupParticipantSpec>()
                                var ownerVal = "SUPPORTER2"

                                if (splitFarm != null && sup1Blocks != null && sup1Topo != null && s1State != null && sup2Blocks != null && sup2Topo != null && s2State != null) {
                                    val (f1, f2) = splitFarm
                                    // Sup1 completes ALL d1 diamond triplets in preSeq; Sup2 holds its final trigger tile for barrier!
                                    val s1All = f1.prePath + f1.triggerIdx
                                    var r1 = s1State.rem; var v1 = s1State.vis
                                    val s1Pre = ArrayList<ActionCmd.Touch>(s1All.size)
                                    for (bi in s1All) {
                                        s1Pre.add(ActionCmd.Touch(sup1Blocks[bi].id, cfg.sup1Uid))
                                        val rv = applySingleMoveBits(bi, r1, v1, sup1Topo)
                                        r1 = rv.first; v1 = rv.second
                                    }
                                    val (s1HtT, s1HtFb) = pickValidHtTypeAndFallbacks(winHtT, r1, v1, sup1Topo)
                                    val (nr1, nv1) = applySpecificHotTimeBits(r1, v1, s1HtT, sup1Topo)
                                    s1State = SupBitState(nr1, nv1, emptyList(), 0)

                                    var r2 = s2State.rem; var v2 = s2State.vis
                                    val s2Pre = ArrayList<ActionCmd.Touch>(f2.prePath.size)
                                    for (bi in f2.prePath) {
                                        s2Pre.add(ActionCmd.Touch(sup2Blocks[bi].id, cfg.sup2Uid))
                                        val rv = applySingleMoveBits(bi, r2, v2, sup2Topo)
                                        r2 = rv.first; v2 = rv.second
                                    }
                                    val rv2Trig = applySingleMoveBits(f2.triggerIdx, r2, v2, sup2Topo)
                                    r2 = rv2Trig.first; v2 = rv2Trig.second
                                    val (s2HtT, s2HtFb) = pickValidHtTypeAndFallbacks(winHtT, r2, v2, sup2Topo)
                                    val (nr2, nv2) = applySpecificHotTimeBits(r2, v2, s2HtT, sup2Topo)
                                    s2State = SupBitState(nr2, nv2, emptyList(), 0)

                                    parts["SUPPORTER1"] = SupParticipantSpec(
                                        preSeq = s1Pre,
                                        barrierCmds = listOf(ActionCmd.HotTime(s1HtT, cfg.sup1Uid, s1HtFb)),
                                        canPushEarly = false,
                                        waitForOwner = "SUPPORTER2"
                                    )
                                    parts["SUPPORTER2"] = SupParticipantSpec(
                                        preSeq = s2Pre,
                                        barrierCmds = listOf(
                                            ActionCmd.Touch(sup2Blocks[f2.triggerIdx].id, cfg.sup2Uid),
                                            ActionCmd.HotTime(s2HtT, cfg.sup2Uid, s2HtFb)
                                        ),
                                        canPushEarly = false,
                                        waitForOwner = null
                                    )
                                    ownerVal = "SUPPORTER2"
                                } else if (singleFarm != null && farmerRole != null && farmerBlocks != null && farmerTopo != null) {
                                    val fCur = if (farmerRole == "SUPPORTER1") s1State!! else s2State!!
                                    var rF = fCur.rem; var vF = fCur.vis
                                    val preCmds = ArrayList<ActionCmd.Touch>(singleFarm.prePath.size)
                                    for (bi in singleFarm.prePath) {
                                        preCmds.add(ActionCmd.Touch(farmerBlocks[bi].id, farmerUid))
                                        val rv = applySingleMoveBits(bi, rF, vF, farmerTopo)
                                        rF = rv.first; vF = rv.second
                                    }
                                    val rvTrig = applySingleMoveBits(singleFarm.triggerIdx, rF, vF, farmerTopo)
                                    rF = rvTrig.first; vF = rvTrig.second
                                    val (supHtT, supHtFb) = pickValidHtTypeAndFallbacks(winHtT, rF, vF, farmerTopo)
                                    val (postFRem, postFVis) = applySpecificHotTimeBits(rF, vF, supHtT, farmerTopo)
                                    val newFarmerState = SupBitState(postFRem, postFVis, emptyList(), 0)

                                    parts[farmerRole] = SupParticipantSpec(
                                        preSeq = preCmds,
                                        barrierCmds = listOf(
                                            ActionCmd.Touch(farmerBlocks[singleFarm.triggerIdx].id, farmerUid),
                                            ActionCmd.HotTime(supHtT, farmerUid, supHtFb)
                                        ),
                                        canPushEarly = false,
                                        waitForOwner = null
                                    )
                                    val otherRole = if (farmerRole == "SUPPORTER1") "SUPPORTER2" else "SUPPORTER1"
                                    val otherUid = if (farmerRole == "SUPPORTER1") cfg.sup2Uid else cfg.sup1Uid
                                    val otherTopo = if (farmerRole == "SUPPORTER1") sup2Topo else sup1Topo
                                    val otherCur = if (farmerRole == "SUPPORTER1") s2State else s1State
                                    var newOtherState = otherCur
                                    if (otherTopo != null && otherCur != null && otherUid > 0L) {
                                        val (oHtT, oHtFb) = pickValidHtTypeAndFallbacks(winHtT, otherCur.rem, otherCur.vis, otherTopo)
                                        parts[otherRole] = SupParticipantSpec(
                                            preSeq = ArrayList(),
                                            barrierCmds = listOf(ActionCmd.HotTime(oHtT, otherUid, oHtFb)),
                                            canPushEarly = false,
                                            waitForOwner = farmerRole
                                        )
                                        val (postORem, postOVis) = applySpecificHotTimeBits(otherCur.rem, otherCur.vis, oHtT, otherTopo)
                                        newOtherState = SupBitState(postORem, postOVis, emptyList(), 0)
                                    }
                                    if (farmerRole == "SUPPORTER1") {
                                        s1State = newFarmerState
                                        s2State = newOtherState
                                    } else {
                                        s2State = newFarmerState
                                        s1State = newOtherState
                                    }
                                    ownerVal = farmerRole
                                }

                                supActions.add(SupActionSpec("COOP_HT", ownerVal, parts, desc = "Co-op HT"))
                                val newList = ArrayList<TaggedMove>()
                                newList.addAll(bestDCk.third)
                                newList.add(TaggedMove("COOP_HT", winHtT))
                                for (sm in winEntry.moves) {
                                    when (sm.cmd) {
                                        150 -> if (sm.value in leaderBlocks.indices) newList.add(TaggedMove("150", sm.value, leaderBlocks[sm.value].id))
                                        16 -> if (sm.value in leaderBlocks.indices) newList.add(TaggedMove("16", sm.value, leaderBlocks[sm.value].id))
                                        153 -> if (sm.value in leaderBlocks.indices) newList.add(TaggedMove("153", sm.value, leaderBlocks[sm.value].id))
                                        21 -> newList.add(TaggedMove("21", sm.value))
                                    }
                                }
                                val htLock = bestDCk.first + 1
                                val postConv = convertRawLeaderHts(newList, htLock, s1State, sup1Topo, s2State, sup2Topo, supActions)
                                working = postConv.moves
                                s1State = postConv.sup1
                                s2State = postConv.sup2
                                lastLockedLen = maxOf(htLock, postConv.lastHtLockLen)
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

            // PHASE B: ALL 4 Borrow Candidate Patterns from three2.py (full scan, dedup, parity_bon, banked=0)
            data class BorrowCandSpec(
                val prio: Int,
                val clr: Int,
                val subPrio: Int,
                val borrowCnt: Int,
                val borrowType: Int,
                val remList: List<Int>,
                val trayList: List<Int>,
                val diam: Int,
                val prefixTagged: List<TaggedMove>
            )

            val singleCands = ArrayList<BorrowCandSpec>()
            val doubleCands = ArrayList<BorrowCandSpec>()
            val seenCandSig = HashSet<String>()

            for ((_, sim, accMoves) in picked) {
                val trayLen = sim.trayIndices.size
                val tCounts = HashMap<Int, Int>()
                for (ti in sim.trayIndices) {
                    val t = leaderBlocks[ti].type
                    tCounts[t] = (tCounts[t] ?: 0) + 1
                }

                // Remaining unremoved count by type + visible blocks by type (sorted by drillW descending)
                val unremByType = HashMap<Int, Int>()
                val visByType = HashMap<Int, MutableList<Int>>()
                for (bi in leaderBlocks.indices) {
                    if (!sim.remIndices.contains(bi)) {
                        val bt = leaderBlocks[bi].type
                        unremByType[bt] = (unremByType[bt] ?: 0) + 1
                        if (isUncoveredSet(bi, sim.remIndices, leaderTopo)) {
                            visByType.computeIfAbsent(bt) { ArrayList() }.add(bi)
                        }
                    }
                }
                for (list in visByType.values) list.sortByDescending { leaderTopo.drillW[it] }

                for ((tVal, cnt) in tCounts) {
                    val supAvail = countTypeAvailableBits(sup1Blocks, s1State, tVal) + countTypeAvailableBits(sup2Blocks, s2State, tVal)
                    if (supAvail < 1) continue
                    val diamBoost = if (coopHtPossible && tVal == 1) 1 else 0
                    val remTotalT = (unremByType[tVal] ?: 0) + cnt
                    val mod3 = remTotalT % 3

                    // Pattern 1: cnt >= 2 in tray + 1x Supporter borrow
                    if (cnt >= 2) {
                        val parityBon = when (mod3) { 2 -> 2; 1 -> 1; else -> 0 }
                        val remTray = sim.trayIndices.filter { leaderBlocks[it].type != tVal }
                        val remTrayTypes = remTray.map { leaderBlocks[it].type }.sorted().joinToString(",")
                        val sig = "${sim.remIndices.size}:${sim.remIndices.hashCode()}:$remTrayTypes:1:$tVal"
                        if (seenCandSig.add(sig)) {
                            val nd = sim.diamonds + if (tVal == 1) 1 else 0
                            val pref = accMoves.toMutableList().apply { add(TaggedMove("SUP_PULL", tVal)) }
                            singleCands.add(BorrowCandSpec(4 + parityBon + diamBoost, sim.cleared, -remTray.size, 1, tVal, sim.remIndices.toList(), remTray, nd, pref))
                        }
                    }

                    // Pattern 2: cnt == 1 in tray + 1 visible board tile + 1x Supporter borrow
                    if (cnt == 1 && trayLen < 6) {
                        val vList = visByType[tVal]
                        if (vList != null && vList.isNotEmpty()) {
                            val parityBon = when (mod3) { 2 -> 2; 1 -> 1; else -> 0 }
                            val bestV = vList[0]
                            val newRemSet = HashSet<Int>(sim.remIndices.size + 1).apply { addAll(sim.remIndices); add(bestV) }
                            val remTray = sim.trayIndices.filter { leaderBlocks[it].type != tVal }
                            val remTrayTypes = remTray.map { leaderBlocks[it].type }.sorted().joinToString(",")
                            val sig = "${newRemSet.size}:${newRemSet.hashCode()}:$remTrayTypes:1:$tVal"
                            if (seenCandSig.add(sig)) {
                                val nd = sim.diamonds + if (tVal == 1) 1 else 0
                                val pref = accMoves.toMutableList().apply {
                                    add(TaggedMove("150", bestV, leaderBlocks[bestV].id))
                                    add(TaggedMove("SUP_PULL", tVal))
                                }
                                singleCands.add(BorrowCandSpec(3 + parityBon + diamBoost, sim.cleared, -remTray.size, 1, tVal, newRemSet.toList(), remTray, nd, pref))
                            }
                        }
                    }

                    // Pattern 3: cnt == 1 in tray + 2x Supporter borrow
                    if (cnt == 1 && trayLen <= 5 && supAvail >= 2) {
                        val parityBon = when (mod3) { 1 -> 3; 2 -> 1; else -> 0 }
                        val remTray = sim.trayIndices.filter { leaderBlocks[it].type != tVal }
                        val remTrayTypes = remTray.map { leaderBlocks[it].type }.sorted().joinToString(",")
                        val sig = "${sim.remIndices.size}:${sim.remIndices.hashCode()}:$remTrayTypes:2:$tVal"
                        if (seenCandSig.add(sig)) {
                            val nd = sim.diamonds + if (tVal == 1) 1 else 0
                            val pref = accMoves.toMutableList().apply {
                                add(TaggedMove("SUP_PULL", tVal))
                                add(TaggedMove("SUP_PULL", tVal))
                            }
                            doubleCands.add(BorrowCandSpec(2 + parityBon + diamBoost, sim.cleared, -remTray.size, 2, tVal, sim.remIndices.toList(), remTray, nd, pref))
                        }
                    }
                }

                // Pattern 4: cnt == 0 in tray (L <= 4) + 2 visible board tiles + 1x Supporter borrow
                if (trayLen <= 4) {
                    for ((tVal, vList) in visByType) {
                        if ((tCounts[tVal] ?: 0) != 0 || vList.size < 2) continue
                        val supAvail = countTypeAvailableBits(sup1Blocks, s1State, tVal) + countTypeAvailableBits(sup2Blocks, s2State, tVal)
                        if (supAvail < 1) continue
                        val parityBon = if (((unremByType[tVal] ?: 0) % 3) == 2) 2 else 0
                        val diamBoost = if (coopHtPossible && tVal == 1) 1 else 0
                        val v1 = vList[0]
                        val v2 = vList[1]
                        val newRemSet = HashSet<Int>(sim.remIndices.size + 2).apply { addAll(sim.remIndices); add(v1); add(v2) }
                        val remTrayTypes = sim.trayIndices.map { leaderBlocks[it].type }.sorted().joinToString(",")
                        val sig = "${newRemSet.size}:${newRemSet.hashCode()}:$remTrayTypes:1:$tVal"
                        if (seenCandSig.add(sig)) {
                            val nd = sim.diamonds + if (tVal == 1) 1 else 0
                            val pref = accMoves.toMutableList().apply {
                                add(TaggedMove("150", v1, leaderBlocks[v1].id))
                                add(TaggedMove("150", v2, leaderBlocks[v2].id))
                                add(TaggedMove("SUP_PULL", tVal))
                            }
                            singleCands.add(BorrowCandSpec(2 + parityBon + diamBoost, sim.cleared, leaderTopo.drillW[v1] + leaderTopo.drillW[v2], 1, tVal, newRemSet.toList(), sim.trayIndices, nd, pref))
                        }
                    }
                }
            }

            val candComp = compareByDescending<BorrowCandSpec> { it.prio }
                .thenByDescending { it.clr }
                .thenByDescending { it.subPrio }
            singleCands.sortWith(candComp)
            doubleCands.sortWith(candComp)

            val topCands = ArrayList<BorrowCandSpec>(10)
            topCands.addAll(singleCands.take(6))
            topCands.addAll(doubleCands.take(4))
            if (topCands.size < 10) {
                val extras = singleCands.drop(6) + doubleCands.drop(4)
                topCands.addAll(extras.take(10 - topCands.size))
            }
            if (topCands.isEmpty()) break

            val batchInputs = ArrayList<CoopCandidateInput>(topCands.size)
            val candMeta = HashMap<Int, BorrowCandSpec>(topCands.size)
            for ((cid, spec) in topCands.withIndex()) {
                // Exact three2.py: banked resets to 0 after a Supporter borrow!
                batchInputs.add(CoopCandidateInput(cid, spec.remList, spec.trayList, spec.diam, 0))
                candMeta[cid] = spec
            }

            val remBudgetMs = planDeadlineMs - System.currentTimeMillis()
            val batchMs = (remBudgetMs * 260L / 1000L).toInt().coerceIn(350, 1050)
            val bRes = NativeSolver.solveMode1Batch(leaderBlocks, batchInputs, true, batchMs, 100, false, cfg.maxThreads)
            if (bRes == null || bRes.results.isEmpty()) break

            data class RankedCand(
                val isFull: Int,
                val effProg: Double,
                val cleared: Int,
                val effTrayLen: Int,
                val borrowCnt: Int,
                val borrowType: Int,
                val prefTagged: List<TaggedMove>,
                val suffixMoves: List<SolverMove>
            )

            val rankedList = ArrayList<RankedCand>(bRes.results.size)
            for (r in bRes.results.values) {
                val spec = candMeta[r.candId] ?: continue
                val isFull = if (r.cleared >= n && r.effTrayLen <= 6) 1 else 0
                val trayDrop = maxOf(0, bestCleanTray - r.effTrayLen)
                val dblPen = if (spec.borrowCnt == 2 && (r.cleared - bestCleanCleared) < 6) 1.5 else 0.0
                val effProg = r.cleared.toDouble() + trayDrop * 4.0 - dblPen
                rankedList.add(RankedCand(isFull, effProg, r.cleared, r.effTrayLen, spec.borrowCnt, spec.borrowType, spec.prefixTagged, r.moves))
            }

            fun sortRanked() {
                rankedList.sortWith(
                    compareByDescending<RankedCand> { it.isFull }
                        .thenByDescending { it.effProg }
                        .thenByDescending { it.cleared }
                        .thenBy { it.effTrayLen }
                        .thenBy { it.borrowCnt }
                )
            }
            sortRanked()

            fun tryLockBorrowCandidate(rc: RankedCand, allowBridge: Boolean): Boolean {
                val strictOk = rc.cleared > bestCleanCleared ||
                    (rc.cleared == bestCleanCleared && rc.effTrayLen < bestCleanTray) ||
                    (bestCleanCleared > maxCkClr + 12 && rc.cleared > maxCkClr + 6)
                val bridgeOk = allowBridge && (rc.cleared > maxCkClr || rc.cleared >= maxOf(0, bestCleanCleared - 25))
                if (!strictOk && !bridgeOk) return false

                if (rc.borrowCnt == 1) {
                    val hunt = hunt1x(rc.borrowType, sup1Blocks, sup1Topo, s1State, sup2Blocks, sup2Topo, s2State, lastBorrowOwner, allowDiamMatch = false)
                        ?: hunt1x(rc.borrowType, sup1Blocks, sup1Topo, s1State, sup2Blocks, sup2Topo, s2State, lastBorrowOwner, allowDiamMatch = true)
                        ?: return false
                    val (ownerRole, ownerUid, bidStr, prepCmds, updS1, updS2) = hunt
                    if (updS1 != null) s1State = updS1
                    if (updS2 != null) s2State = updS2
                    lastBorrowOwner = ownerRole

                    val patchedPref = rc.prefTagged.map { tm ->
                        if (tm.kind == "SUP_PULL" && tm.val1 == rc.borrowType && tm.bidStr.isEmpty()) tm.copy(bidStr = bidStr) else tm
                    }
                    val nextWork = ArrayList<TaggedMove>(patchedPref.size + rc.suffixMoves.size)
                    nextWork.addAll(patchedPref)
                    for (sm in rc.suffixMoves) {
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
                    supActions.add(SupActionSpec("SUP_BORROW", ownerRole, parts, desc = "Borrow 1x"))
                    if (!strictOk) bridgesUsed++
                    val postConv = convertRawLeaderHts(nextWork, patchedPref.size, s1State, sup1Topo, s2State, sup2Topo, supActions)
                    working = postConv.moves
                    s1State = postConv.sup1
                    s2State = postConv.sup2
                    lastLockedLen = maxOf(patchedPref.size, postConv.lastHtLockLen)
                    bestCleanCleared = rc.cleared
                    bestCleanTray = rc.effTrayLen
                    if (bestCleanCleared > p1Cleared || (bestCleanCleared == n && bestCleanTray <= 6) || bestCleanCleared >= bestWorking.count { it.kind == "150" }) {
                        bestWorking = working.toMutableList()
                    }
                    return true
                } else {
                    val hunt2 = hunt2x(rc.borrowType, sup1Blocks, sup1Topo, s1State, sup2Blocks, sup2Topo, s2State, lastBorrowOwner, allowDiamMatch = false)
                        ?: hunt2x(rc.borrowType, sup1Blocks, sup1Topo, s1State, sup2Blocks, sup2Topo, s2State, lastBorrowOwner, allowDiamMatch = true)
                        ?: return false
                    val (aRole, aUid, aBid, aPrep, bRole, bUid, bBid, bPrep, updS1, updS2) = hunt2
                    if (updS1 != null) s1State = updS1
                    if (updS2 != null) s2State = updS2
                    lastBorrowOwner = bRole

                    var pullIdx = 0
                    val pulls = listOf(aBid, bBid)
                    val patchedPref = rc.prefTagged.map { tm ->
                        if (tm.kind == "SUP_PULL" && tm.bidStr.isEmpty() && pullIdx < pulls.size) tm.copy(bidStr = pulls[pullIdx++]) else tm
                    }
                    val nextWork = ArrayList<TaggedMove>(patchedPref.size + rc.suffixMoves.size)
                    nextWork.addAll(patchedPref)
                    for (sm in rc.suffixMoves) {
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
                            desc = "Borrow 2x(A)"
                        )
                    )
                    supActions.add(
                        SupActionSpec(
                            "SUP_BORROW", bRole,
                            mapOf(bRole to SupParticipantSpec(bPrep.toMutableList(), listOf(ActionCmd.WhPush(bBid, bUid)), false, null)),
                            desc = "Borrow 2x(B)"
                        )
                    )
                    if (!strictOk) bridgesUsed++
                    val postConv = convertRawLeaderHts(nextWork, patchedPref.size, s1State, sup1Topo, s2State, sup2Topo, supActions)
                    working = postConv.moves
                    s1State = postConv.sup1
                    s2State = postConv.sup2
                    lastLockedLen = maxOf(patchedPref.size, postConv.lastHtLockLen)
                    bestCleanCleared = rc.cleared
                    bestCleanTray = rc.effTrayLen
                    if (bestCleanCleared > p1Cleared || (bestCleanCleared == n && bestCleanTray <= 6) || bestCleanCleared >= bestWorking.count { it.kind == "150" }) {
                        bestWorking = working.toMutableList()
                    }
                    return true
                }
            }

            // Pass 1: Strict Progress Only (exact three2.py)
            val triedSig = HashSet<Pair<Int, Int>>()
            for (rc in rankedList) {
                if (!triedSig.add(rc.borrowCnt to rc.borrowType)) continue
                if (tryLockBorrowCandidate(rc, allowBridge = false)) {
                    lockedThisRound = true
                    break
                }
            }

            // STALL BREAKER TIER 1 (Deep Jittered 140% Re-Solve) + TIER 2 (Bridge Escape up to 10 bridges)
            if (!lockedThisRound && (planDeadlineMs - System.currentTimeMillis()) > 1200L) {
                if (deepStallsUsed < 2 && batchInputs.isNotEmpty()) {
                    deepStallsUsed++
                    val topDeepIn = batchInputs.take(minOf(4, batchInputs.size))
                    val deepMs = ((planDeadlineMs - System.currentTimeMillis()) * 320L / 1000L).toInt().coerceIn(650, 1500)
                    val dRes = NativeSolver.solveMode1Batch(leaderBlocks, topDeepIn, true, deepMs, 140, true, cfg.maxThreads)
                    if (dRes != null) {
                        for (dr in dRes.results.values) {
                            val spec = candMeta[dr.candId] ?: continue
                            if (dr.cleared > bestCleanCleared || (dr.cleared == bestCleanCleared && dr.effTrayLen < bestCleanTray)) {
                                val isF = if (dr.cleared >= n && dr.effTrayLen <= 6) 1 else 0
                                rankedList.add(0, RankedCand(isF, dr.cleared + 50.0, dr.cleared, dr.effTrayLen, spec.borrowCnt, spec.borrowType, spec.prefixTagged, dr.moves))
                            }
                        }
                    }
                }

                if (bridgesUsed < 10 && rankedList.isNotEmpty()) {
                    sortRanked()
                    for (rc in rankedList.take(8)) {
                        if (tryLockBorrowCandidate(rc, allowBridge = true)) {
                            lockedThisRound = true
                            break
                        }
                    }
                }
            }

            if (!lockedThisRound) break
        }

        if (bestCleanCleared >= n && bestCleanTray <= 6) {
            bestWorking = working.toMutableList()
        }
        val verified = verifyLeaderPlan(bestWorking, leaderTopo)
        val built = buildSegmentsFromVerified(
            verified = verified,
            leaderTopo = leaderTopo,
            supActions = supActions,
            prefixLen = prefixLen,
            safePrefix = safePrefix
        )
        return CoopPlanOutput(verified.cleared, built.segments, built.finalSupActions, built.heldSeq)
    }

    // Exact port of three2.py final hold + swap + segmentation (works even when Hot Time reduces move count < N!)
    private fun buildSegmentsFromVerified(
        verified: VerifiedPlan,
        leaderTopo: BoardTopology,
        supActions: List<SupActionSpec>,
        prefixLen: Int,
        safePrefix: List<ActionCmd>
    ): BuiltSegments {
        val blocks = leaderTopo.blocks
        val n = blocks.size
        var vMoves = verified.moves.toMutableList()
        val htFbMap = verified.htFbMap

        var heldSeq: List<ActionCmd>? = null
        var holdFinalBarrier153 = false

        if (verified.cleared >= n && vMoves.size > 1 && vMoves.last().kind == "SUP_PULL") {
            val prev = vMoves[vMoves.size - 2]
            if (prev.kind == "150" && prev.val1 in blocks.indices && blocks[prev.val1].type == vMoves.last().val1) {
                val tmp = vMoves[vMoves.size - 2]
                vMoves[vMoves.size - 2] = vMoves[vMoves.size - 1]
                vMoves[vMoves.size - 1] = tmp
            } else {
                holdFinalBarrier153 = true
            }
        }

        if (verified.cleared >= n && vMoves.size > 2 && vMoves.last().kind == "153" && vMoves[vMoves.size - 2].kind == "150") {
            // Keep at least 1 real pile block unpicked until 45.22s so WePlay never ends the match early at 39s!
            val lastWh = vMoves.removeAt(vMoves.lastIndex)
            val prevTouch = vMoves.removeAt(vMoves.lastIndex)
            if (prevTouch.val1 in blocks.indices && lastWh.val1 in blocks.indices) {
                heldSeq = listOf(
                    ActionCmd.Touch(blocks[prevTouch.val1].id, cfg.leaderUid),
                    ActionCmd.WhPull(blocks[lastWh.val1].id, cfg.leaderUid)
                )
            }
        } else if (verified.cleared >= n && vMoves.size > 1 && (vMoves.last().kind == "150" || vMoves.last().kind == "153")) {
            val lastMv = vMoves.removeAt(vMoves.lastIndex)
            if (lastMv.val1 in blocks.indices) {
                val bid = blocks[lastMv.val1].id
                heldSeq = listOf(
                    if (lastMv.kind == "153") ActionCmd.WhPull(bid, cfg.leaderUid)
                    else ActionCmd.Touch(bid, cfg.leaderUid)
                )
            }
        } else if (verified.cleared >= n && vMoves.size > 2 &&
            (vMoves.last().kind == "21" || vMoves.last().kind == "LEADER_HT") &&
            (vMoves[vMoves.size - 2].kind == "150" || vMoves[vMoves.size - 2].kind == "153")
        ) {
            val lastIdx = vMoves.lastIndex
            val htMv = vMoves.removeAt(vMoves.lastIndex)
            val preMv = vMoves.removeAt(vMoves.lastIndex)
            if (preMv.val1 in blocks.indices) {
                val bid = blocks[preMv.val1].id
                val preCmd = if (preMv.kind == "153") ActionCmd.WhPull(bid, cfg.leaderUid) else ActionCmd.Touch(bid, cfg.leaderUid)
                val fbs = htFbMap[lastIdx] ?: emptyList()
                heldSeq = listOf(preCmd, ActionCmd.HotTime(htMv.val1, cfg.leaderUid, fbs))
            }
        }

        val actualPref = minOf(prefixLen, vMoves.size)
        val segs = ArrayList<ArrayList<ActionCmd>>()
        segs.add(ArrayList())
        var syncUsed = 0

        for (i in actualPref until vMoves.size) {
            val mv = vMoves[i]
            when (mv.kind) {
                "SUP_PULL" -> {
                    if (mv.bidStr.isNotEmpty()) {
                        syncUsed++
                        segs.add(arrayListOf(ActionCmd.WhPull(mv.bidStr, cfg.leaderUid)))
                    }
                }
                "COOP_HT", "LEADER_HT" -> {
                    syncUsed++
                    val fbs = htFbMap[i] ?: emptyList()
                    segs.add(arrayListOf(ActionCmd.HotTime(mv.val1, cfg.leaderUid, fbs)))
                }
                "150" -> if (mv.val1 in blocks.indices) segs.last().add(ActionCmd.Touch(blocks[mv.val1].id, cfg.leaderUid))
                "16" -> if (mv.val1 in blocks.indices) segs.last().add(ActionCmd.WhPush(blocks[mv.val1].id, cfg.leaderUid))
                "153" -> if (mv.val1 in blocks.indices) segs.last().add(ActionCmd.WhPull(blocks[mv.val1].id, cfg.leaderUid))
                "21" -> {
                    val fbs = htFbMap[i] ?: emptyList()
                    segs.last().add(ActionCmd.HotTime(mv.val1, cfg.leaderUid, fbs))
                }
            }
        }

        if (holdFinalBarrier153 && segs.size > 1 && segs.last().size == 1 && segs.last()[0] is ActionCmd.WhPull) {
            val hp = segs.last()[0] as ActionCmd.WhPull
            heldSeq = listOf(hp)
            segs.last()[0] = ActionCmd.HoldFinal153(hp.blockId, hp.uid)
        }

        val finalActs = supActions.take(syncUsed)
        for ((j, act) in finalActs.withIndex()) {
            if (act.kind == "SUP_BORROW") {
                val prec: List<ActionCmd> = if (j == 0) {
                    safePrefix + segs[0]
                } else {
                    segs.getOrNull(j)?.drop(1) ?: emptyList()
                }
                val earlyOk = prec.all { it is ActionCmd.Touch }
                for (pInfo in act.participants.values) {
                    pInfo.canPushEarly = earlyOk
                }
            }
        }

        return BuiltSegments(segs, finalActs, heldSeq)
    }

    private fun isUncoveredSet(idx: Int, remSet: Set<Int>, topo: BoardTopology): Boolean {
        for (c in topo.covers[idx]) if (!remSet.contains(c)) return false
        return true
    }

    private fun countDiamondTripletsBits(blocks: List<BlockInfo>, st: SupBitState): Int {
        var remD = 0
        for ((i, b) in blocks.withIndex()) {
            if (b.type == 1 && !st.rem.get(i)) remD++
        }
        val trayD = st.tray.count { idx -> idx >= 0 && idx in blocks.indices && blocks[idx].type == 1 }
        return (remD + trayD) / 3
    }

    private fun countTypeAvailableBits(blocks: List<BlockInfo>?, st: SupBitState?, tVal: Int): Int {
        if (blocks == null || st == null) return 0
        var c = st.tray.count { idx -> idx >= 0 && idx in blocks.indices && blocks[idx].type == tVal }
        for ((i, b) in blocks.withIndex()) {
            if (b.type == tVal && !st.rem.get(i)) c++
        }
        return c
    }

    private fun preferSup2First(s1: SupBitState?, s2: SupBitState?, lastOwner: String?): Boolean {
        if (s2 == null) return false
        if (s1 == null) return true
        val s1Load = s1.rem.cardinality() + s1.tray.size * 12
        val s2Load = s2.rem.cardinality() + s2.tray.size * 12
        if (lastOwner == "SUPPORTER1" && s2Load <= s1Load + 36) return true
        if (lastOwner == "SUPPORTER2" && s1Load <= s2Load + 36) return false
        return s2Load + 6 < s1Load
    }

    private fun hunt1x(
        targetType: Int,
        sup1Blocks: List<BlockInfo>?, sup1Topo: BoardTopology?, s1State: SupBitState?,
        sup2Blocks: List<BlockInfo>?, sup2Topo: BoardTopology?, s2State: SupBitState?,
        lastOwner: String?,
        allowDiamMatch: Boolean
    ): Hunt1Result? {
        val flip = preferSup2First(s1State, s2State, lastOwner)
        val order = if (flip) {
            listOf(
                Triple("SUPPORTER2", cfg.sup2Uid, Triple(sup2Blocks, sup2Topo, s2State)),
                Triple("SUPPORTER1", cfg.sup1Uid, Triple(sup1Blocks, sup1Topo, s1State))
            )
        } else {
            listOf(
                Triple("SUPPORTER1", cfg.sup1Uid, Triple(sup1Blocks, sup1Topo, s1State)),
                Triple("SUPPORTER2", cfg.sup2Uid, Triple(sup2Blocks, sup2Topo, s2State))
            )
        }
        for ((role, uid, trio) in order) {
            val bList = trio.first ?: continue
            val bTopo = trio.second ?: continue
            val st = trio.third ?: continue
            if (uid <= 0L) continue
            val plan = BoardGraph.solveSupporterHunt(
                topo = bTopo,
                targetType = targetType,
                alreadyRemoved = bitSetToSet(st.rem),
                startTray = st.tray,
                startBanked = st.banked,
                allowDiamMatch = allowDiamMatch,
                maxSteps = 42
            ) ?: continue
            val prep = plan.path.map { ActionCmd.Touch(bList[it].id, uid) }
            var newRem = st.rem
            var newVis = st.vis
            for (bi in plan.path) {
                val rv = applySingleMoveBits(bi, newRem, newVis, bTopo)
                newRem = rv.first; newVis = rv.second
            }
            val upd = SupBitState(newRem, newVis, plan.finalTray, plan.finalBanked)
            return if (role == "SUPPORTER1") Hunt1Result(role, uid, plan.targetBlockId, prep, upd, null)
            else Hunt1Result(role, uid, plan.targetBlockId, prep, null, upd)
        }
        return null
    }

    private fun hunt2x(
        targetType: Int,
        sup1Blocks: List<BlockInfo>?, sup1Topo: BoardTopology?, s1State: SupBitState?,
        sup2Blocks: List<BlockInfo>?, sup2Topo: BoardTopology?, s2State: SupBitState?,
        lastOwner: String?,
        allowDiamMatch: Boolean
    ): Hunt2Result? {
        val hA = hunt1x(targetType, sup1Blocks, sup1Topo, s1State, sup2Blocks, sup2Topo, s2State, lastOwner, allowDiamMatch) ?: return null
        val midS1 = hA.updS1 ?: s1State
        val midS2 = hA.updS2 ?: s2State
        val hB = hunt1x(targetType, sup1Blocks, sup1Topo, midS1, sup2Blocks, sup2Topo, midS2, hA.role, allowDiamMatch) ?: return null
        val finalS1 = hB.updS1 ?: midS1
        val finalS2 = hB.updS2 ?: midS2
        return Hunt2Result(hA.role, hA.uid, hA.bid, hA.prep, hB.role, hB.uid, hB.bid, hB.prep, finalS1, finalS2)
    }

    // ==========================================================================
    // 3. COORDINATED LOCKSTEP STAGE 2 EXECUTION + RETRY + MID-BURST 45s GUARD
    // ==========================================================================
    private suspend fun executeLeaderStage2Coordinated(ws: WsSession, mCtx: MatchContext) {
        if (!mCtx.leaderPrefixDone) {
            if (mCtx.leaderPrefixRem.isNotEmpty()) {
                val out = fireBurstAndTrack(ws, mCtx.leaderPrefixRem, mCtx, isPreset = false, trackProgress = true)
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
                    val outB = fireBurstAndTrack(ws, listOf(barrierCmd), mCtx, isPreset = false, trackProgress = true)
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
                        val outB = fireBurstAndTrack(ws, listOf(barrierCmd), mCtx, isPreset = false, trackProgress = true)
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
                val out = fireBurstAndTrack(ws, mCtx.leaderSegRem, mCtx, isPreset = false, trackProgress = true)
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
        handlePostStage2Hammer(ws, mCtx)
    }

    private suspend fun executeSupporterActions(ws: WsSession, role: String, mCtx: MatchContext) {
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
                            val out = fireBurstAndTrack(ws, remList, mCtx, isPreset = false, trackProgress = false)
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
                    val outB = fireBurstAndTrack(ws, bRem, mCtx, isPreset = false, trackProgress = false)
                    if (outB is BurstOutcome.Dropped) {
                        mCtx.supBarrierRem[role] = outB.remaining
                        throw IOException("Drop in $role barrier")
                    }
                    mCtx.supBarrierRem.remove(role)
                    mCtx.supBarrierDone[role] = true
                    mCtx.supDoneEvents.getOrNull(idx)?.get(role)?.complete(true)
                }
            } else if (act.kind == "SUP_BORROW") {
                for (k in (idx + 1) until acts.size) {
                    val ak = acts[k]
                    if (ak.kind == "COOP_HT" || ak.kind == "LEADER_HT") break
                    val pk = ak.participants[role] ?: continue
                    if (!prefSet.contains(k) && pk.preSeq.isNotEmpty()) {
                        val outLa = fireBurstAndTrack(ws, pk.preSeq.toList(), mCtx, isPreset = false, trackProgress = false)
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

    private fun publishBlockProgress(mCtx: MatchContext) {
        if (mCtx.uiTotal <= 0) return
        val pct = ((mCtx.uiCleared * 100) / mCtx.uiTotal).coerceIn(0, 100)
        val tLbl = if (mCtx.startMs > 0L) {
            val es = currentMatchElapsedSec(mCtx)
            String.format(Locale.US, "%.1fs / %ds", es, cfg.targetDisplaySec)
        } else ""
        val det = if (tLbl.isNotEmpty()) {
            "Clearing ${mCtx.uiStageTitle} (${mCtx.uiCleared}/${mCtx.uiTotal}) • $tLbl"
        } else {
            "Clearing ${mCtx.uiStageTitle} (${mCtx.uiCleared}/${mCtx.uiTotal})"
        }
        BotLogBus.updateProgress(
            stageBadge = mCtx.uiStageBadge,
            headline = mCtx.uiStageTitle,
            detail = det,
            clearedBlocks = mCtx.uiCleared,
            totalBlocks = mCtx.uiTotal,
            percent = pct,
            elapsedLabel = tLbl.ifEmpty { null }
        )
        val nTxt = if (tLbl.isNotEmpty()) {
            "${mCtx.uiStageTitle} • ${mCtx.uiCleared}/${mCtx.uiTotal} • $tLbl"
        } else {
            "${mCtx.uiStageTitle} • ${mCtx.uiCleared}/${mCtx.uiTotal} ($pct%)"
        }
        pushNotificationUpdate(nTxt, mCtx.uiCleared, mCtx.uiTotal, force = false)
    }

    private suspend fun fireBurstAndTrack(
        ws: WsSession,
        sequence: List<ActionCmd>,
        mCtx: MatchContext,
        isPreset: Boolean,
        trackProgress: Boolean,
        updateCursor: Boolean = false,
        resumeTolerance: Boolean = false
    ): BurstOutcome {
        val paceMs = 58.0
        var lastTouchSendMs = 0.0
        var consecDead = 0

        for ((i, cmdItem) in sequence.withIndex()) {
            if (!running.get() || !ws.isConnected) {
                return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
            }

            // Mid-burst 45s guard: fire ONLY 'p' if clock reaches 45.22s mid-burst
            if (!isPreset && ws.cred.role == "LEADER" && mCtx.startMs > 0L && !mCtx.propFired && cmdItem !is ActionCmd.Prop) {
                val sendMs = computeHammerSendMs(mCtx, mCtx.rttSec)
                if (sendMs != null && NtpClock.trueUtcMs() >= sendMs) {
                    fire45sDualTrigger(ws, mCtx, includeHeld = false)
                }
            }

            when (cmdItem) {
                is ActionCmd.HoldFinal153 -> continue
                is ActionCmd.Touch -> {
                    // HARD ZERO-SOS PRE-FLIGHT GUARD: NEVER send a 7th unmatched tile!
                    if (trackProgress && mCtx.wouldOverflowTray(cmdItem.blockId)) {
                        BotLogBus.log("Zero-SOS Shield: Blocked 7th unmatched tile — syncing server state ✓")
                        val (syncedNow, aliveNow) = reconcileRemainingWithServerSync(ws, mCtx, sequence.subList(i, sequence.size), trackProgress = true)
                        if (!aliveNow || syncedNow.isEmpty() || (syncedNow[0] is ActionCmd.Touch && mCtx.wouldOverflowTray((syncedNow[0] as ActionCmd.Touch).blockId))) {
                            return BurstOutcome.Completed
                        }
                    }
                    // Exact new.py / three2.py send-to-send 58ms pacing (RTT overlaps with 58ms interval!)
                    if (lastTouchSendMs > 0.0) {
                        val gap = paceMs - (NtpClock.trueUtcMs() - lastTouchSendMs)
                        if (gap > 0.5) delay(gap.toLong().coerceAtLeast(1L))
                    }
                    val p = JSONObject()
                        .put("block_id", cmdItem.blockId)
                        .put("block_state", 0)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    lastTouchSendMs = NtpClock.trueUtcMs()
                    val isResumeEdge = resumeTolerance && i < 2
                    val ok = sendWithExactRetry(
                        ws, "CMD_TOUCH_BLOCK", p,
                        maxAttempts = if (isResumeEdge) 3 else 18,
                        retryDelayMs = 75L
                    )
                    if (!ok) {
                        if (isResumeEdge && ws.isConnected) {
                            // Tile already cleared right before OS kill -> advance cursor cleanly
                            if (updateCursor) advanceCheckpointCursor(i + 1, mCtx.uiCleared)
                            continue
                        }
                        // STRICT ZERO-SOS NO-SKIP: NEVER jump to move i+1 when move i is unconfirmed!
                        // Close stalled socket & return Dropped at exact index i -> CMD_SYNC reconciles & retries cleanly!
                        if (trackProgress) BotLogBus.log("Syncing move ${i + 1}/${sequence.size} after network stall...")
                        if (ws.isConnected) ws.close()
                        return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                    } else {
                        consecDead = 0
                        mCtx.lastStuckCmdKey = ""
                        mCtx.stuckCmdAttempts = 0
                        if (trackProgress) {
                            mCtx.recordUiTouch(cmdItem.blockId)
                            publishBlockProgress(mCtx)
                        }
                        if (updateCursor) {
                            advanceCheckpointCursor(i + 1, mCtx.uiCleared)
                        }
                    }
                }
                is ActionCmd.WhPush -> {
                    // Exact three2.py: immediate warehouse push (16) without extra artificial sleeps
                    val p = JSONObject()
                        .put("id", cmdItem.blockId)
                        .put("type", 0)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    val ok = sendWithExactRetry(ws, "CMD_CHOOSE_COMMON_BLOCK", p, maxAttempts = 18, retryDelayMs = 75L)
                    if (!ok) {
                        if (ws.isConnected) ws.close()
                        return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                    }
                }
                is ActionCmd.WhPull -> {
                    // Exact three2.py: immediate warehouse pull (153) without extra artificial sleeps
                    val p = JSONObject()
                        .put("id", cmdItem.blockId)
                        .put("type", 0)
                        .put("rid", ws.rid)
                        .put("uid", cmdItem.uid)
                    val ok = sendWithExactRetry(ws, "CMD_USE_COMMON_BLOCK", p, maxAttempts = 18, retryDelayMs = 75L)
                    if (!ok) {
                        if (ws.isConnected) ws.close()
                        return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                    }
                }
                is ActionCmd.HotTime -> {
                    delay(70L)
                    val tryTypes = (listOf(cmdItem.blockType) + cmdItem.fallbacks).distinct()
                    var acceptedType = -1
                    for ((tIdx, htType) in tryTypes.withIndex()) {
                        // Give planned blockType 6 retries (~510ms) so server animation lag NEVER triggers wrong fallback!
                        val triesPerType = if (tIdx == 0) 6 else 2
                        for (rep in 0 until triesPerType) {
                            val p = JSONObject()
                                .put("block_type", htType)
                                .put("rid", ws.rid)
                                .put("uid", cmdItem.uid)
                            val resp = ws.sendRawCmd("CMD_CHOOSE_HOT_TIME_BLOCK", p, 1600L)
                            if (resp?.optInt("code", -1) == 200) {
                                acceptedType = htType
                                break
                            }
                            delay(85L)
                        }
                        if (acceptedType >= 0) break
                    }
                    if (acceptedType >= 0) {
                        if (trackProgress) {
                            mCtx.recordUiHotTime(acceptedType)
                            publishBlockProgress(mCtx)
                        }
                        if (updateCursor) {
                            advanceCheckpointCursor(i + 1, mCtx.uiCleared)
                        }
                        // CRITICAL ZERO-SOS GUARD: If fallback HotTime type fired instead of planned type in Solo,
                        // re-solve live board immediately via CMD_SYNC so stale moves NEVER cause Tray Full (SOS)!
                        if (trackProgress && acceptedType != cmdItem.blockType && mCtx.soloS2Started && i + 1 < sequence.size) {
                            BotLogBus.log("Hot Time used fallback type $acceptedType — re-solving live board to prevent SOS...")
                            delay(140L)
                            val syncResp = ws.sendSync(ws.rid, 2200L)
                            if (syncResp != null && syncResp.optInt("code", -1) == 200) {
                                val pay = extractPayloadObject(syncResp)
                                val liveB = BoardGraph.extractBlocks(pay, ws.cred.uid)
                                val liveH = extractHandTypes(pay)
                                mCtx.syncLiveTrayFromServer(liveH)
                                if (liveB.isNotEmpty()) {
                                    val liveIdSet = HashSet<String>(liveB.size * 2)
                                    for (b in liveB) liveIdSet.add(b.id)
                                    LiveBoardBus.syncFromServer(liveIdSet, liveH)
                                    val reRes = withContext(Dispatchers.Default) {
                                        NativeSolver.solveMode0(
                                            blocks = liveB,
                                            allowHT = true,
                                            allowWH = false,
                                            timeoutMs = 2400,
                                            beamMultPct = 100,
                                            waveCount = 2,
                                            maxThreads = cfg.maxThreads
                                        )
                                    }
                                    if (reRes != null && reRes.moves.isNotEmpty()) {
                                        val freshCmds = ArrayList<ActionCmd>(reRes.moves.size)
                                        for (mv in reRes.moves) {
                                            when (mv.cmd) {
                                                150 -> if (mv.value in liveB.indices) freshCmds.add(ActionCmd.Touch(liveB[mv.value].id, ws.cred.uid))
                                                21 -> freshCmds.add(ActionCmd.HotTime(mv.value, ws.cred.uid, mv.htFallbacks))
                                            }
                                        }
                                        val isReFull = reRes.cleared >= liveB.size && reRes.effTrayLen <= 6
                                        if (isReFull && freshCmds.size > 1 && freshCmds.last() is ActionCmd.Touch) {
                                            mCtx.heldSeq = listOf(freshCmds.removeAt(freshCmds.lastIndex))
                                        } else {
                                            mCtx.heldSeq = null
                                        }
                                        BotLogBus.log("Re-solved live board ✓ (${reRes.cleared}/${liveB.size} tiles)")
                                        return fireBurstAndTrack(ws, freshCmds, mCtx, isPreset = false, trackProgress = true, updateCursor = updateCursor)
                                    }
                                }
                            }
                            return BurstOutcome.Completed
                        }
                    } else if (acceptedType < 0) {
                        // STRICT ZERO-SOS NO-SKIP: never keep touching tiles if Hot Time didn't fire!
                        if (trackProgress) BotLogBus.log("Syncing Hot Time after network stall...")
                        if (ws.isConnected) ws.close()
                        return BurstOutcome.Dropped(sequence.subList(i, sequence.size))
                    }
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
        var timeoutStreak = 0
        val sentPids = HashSet<Int>()

        while (attempt < maxAttempts) {
            if (sentPids.any { ws.lateAckPids.contains(it) }) return true
            if (!ws.isConnected) return false
            attempt++
            val t0 = NtpClock.trueUtcMs()
            val (pid, json) = ws.buildRawPacket(cmdName, param)
            sentPids.add(pid)
            val def = ws.registerPendingOnly(pid)
            if (!ws.sendRawJsonNow(json)) {
                ws.cancelPending(pid)
                return false
            }
            val resp = withTimeoutOrNull(1600L) { def.await() }
            ws.cancelPending(pid)

            if (resp != null) {
                timeoutStreak = 0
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
                if (hadTimeout && sc == 500) return false // Let CMD_SYNC verify server state (Zero-SOS!)
            } else {
                hadTimeout = true
                timeoutStreak++
                if (sentPids.any { ws.lateAckPids.contains(it) }) return true
                if (timeoutStreak >= 3) {
                    ws.close()
                    return false
                }
            }
            delay(retryDelayMs)
        }
        return false
    }

    private suspend fun fire45sDualTrigger(ws: WsSession, mCtx: MatchContext, includeHeld: Boolean) {
        mCtx.propFired = true
        val propCmd = listOf(ActionCmd.Prop("4-${mCtx.leaderUid}", mCtx.leaderUid))
        val hSeq = mCtx.heldSeq
        if (includeHeld && hSeq != null && hSeq.isNotEmpty() && !mCtx.heldFired) {
            mCtx.heldFired = true
            val d1 = engineScope.async { fireBurstAndTrack(ws, hSeq, mCtx, isPreset = false, trackProgress = true) }
            val d2 = engineScope.async { fireBurstAndTrack(ws, propCmd, mCtx, isPreset = false, trackProgress = false) }
            val r1 = d1.await()
            d2.await()
            if (r1 is BurstOutcome.Dropped) {
                mCtx.heldSeq = r1.remaining
                mCtx.heldFired = false
                throw IOException("Drop on held tile at 45s")
            }
        } else {
            fireBurstAndTrack(ws, propCmd, mCtx, isPreset = false, trackProgress = false)
        }
    }

    // ==========================================================================
    // 4. EXACT ZERO-JITTER 45.22s DUAL-FIRE + SILENT AUTO-CALIBRATION + AUTO-STOP
    // ==========================================================================
    private suspend fun handlePostStage2Hammer(ws: WsSession, mCtx: MatchContext) {
        if (mCtx.startMs <= 0L) {
            finishMatchAndAutoStop(mCtx)
            return
        }
        val sendMs = computeHammerSendMs(mCtx, mCtx.rttSec)
        if (sendMs == null) {
            finishMatchAndAutoStop(mCtx)
            return
        }

        val hSeq = mCtx.heldSeq
        val heldCleared = if (hSeq != null && mCtx.uiTotal > 0) {
            (mCtx.uiTotal - 1).coerceAtLeast(mCtx.uiCleared)
        } else {
            mCtx.uiCleared.coerceAtMost(mCtx.uiTotal)
        }
        saveCheckpoint(mCtx, emptyList(), stageOverride = "FINISHING")
        BotLogBus.updateProgress(
            stageBadge = "FINISHING",
            headline = "Holding for 45s",
            detail = "Timing exact 45.22s dual-fire...",
            clearedBlocks = heldCleared,
            totalBlocks = mCtx.uiTotal
        )
        pushNotificationUpdate("Holding for 45s finish...", heldCleared, mCtx.uiTotal, force = true)

        if (!mCtx.propFired) {
            var wsFresh: WsSession? = null
            var freshHb: Job? = null
            var activeWs = ws
            try {
                // Phase 1: Sleep until 2.1s before target
                val preWakeMs = (computeHammerSendMs(mCtx, mCtx.rttSec) ?: sendMs) - 2100.0
                while (running.get() && NtpClock.trueUtcMs() < preWakeMs) {
                    val left = (preWakeMs - NtpClock.trueUtcMs()).toLong()
                    val elapsedS = currentMatchElapsedSec(mCtx)
                    val tLbl = String.format(Locale.US, "%.1fs / %ds", elapsedS, cfg.targetDisplaySec)
                    val holdTxt = "Hold • $tLbl"
                    BotLogBus.updateProgress(
                        stageBadge = "FINISHING",
                        headline = holdTxt,
                        detail = "Holding final tile until ${cfg.targetDisplaySec}s...",
                        clearedBlocks = heldCleared,
                        totalBlocks = mCtx.uiTotal,
                        elapsedLabel = tLbl
                    )
                    pushNotificationUpdate(holdTxt, heldCleared, mCtx.uiTotal, force = false)
                    delay(left.coerceAtMost(250L).coerceAtLeast(5L))
                }

                // Reclaim push slot via Fresh-WS ONLY if > 900ms remains (tight timeouts matching new.py / three2.py!)
                if (cfg.verifyEvent4FreshWs && ((computeHammerSendMs(mCtx, mCtx.rttSec) ?: sendMs) - NtpClock.trueUtcMs()) > 900.0) {
                    mCtx.pauseOldHb = true
                    val fs = WsSession(AccountCred("FRESH", mCtx.leaderUid, mCtx.leaderSecret), cfg.wsUrl, httpClient)
                    fs.rid = mCtx.rid
                    if (fs.connect(timeoutMs = 850L, hbTimeoutMs = 600L)) {
                        fs.sendEnterGame(mCtx.rid, timeoutMs = 600L)
                        wsFresh = fs
                        activeWs = fs
                        freshHb = engineScope.launch {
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

                // Measure warm RTT ONLY if > 550ms remains (exact new.py / three2.py guard so it NEVER delays past 45s!)
                if (((computeHammerSendMs(mCtx, mCtx.rttSec) ?: sendMs) - NtpClock.trueUtcMs()) > 550.0) {
                    val warmRttMs = activeWs.measureWarmRttMs(mCtx.rttSec * 1000.0)
                    mCtx.rttSec = warmRttMs / 1000.0
                }

                // Phase 2: Sleep until 400ms before target, drain stale queue, pre-serialize final JSON frames (DO NOT SEND YET!)
                val finalSendMs = computeHammerSendMs(mCtx, mCtx.rttSec) ?: sendMs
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
                val propDef = activeWs.registerPendingOnly(propPid)

                var heldPid: Int? = null
                var heldJson: String? = null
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
                    heldJson = pairH.second
                    heldDef = activeWs.registerPendingOnly(pairH.first)
                }

                // Phase 3: Coarse sleep to 30ms -> fine sleep to 12ms -> tight sub-ms spin-wait -> send ONCE!
                while (running.get()) {
                    val rem = finalSendMs - NtpClock.trueUtcMs()
                    if (rem <= 0.0) break
                    when {
                        rem > 30.0 -> delay((rem - 20.0).toLong().coerceAtLeast(1L))
                        rem > 12.0 -> delay(2L)
                        else -> { /* tight spin */ }
                    }
                }

                if (!running.get()) {
                    activeWs.cancelPending(propPid)
                    if (heldPid != null) activeWs.cancelPending(heldPid)
                    return
                }

                mCtx.propFired = true
                if (usePreHeld) mCtx.heldFired = true
                freezeMatchTimer(mCtx)

                var sendOk = true
                if (usePreHeld && heldJson != null) {
                    if (!activeWs.sendRawJsonNow(heldJson)) sendOk = false
                }
                if (!activeWs.sendRawJsonNow(propJson)) sendOk = false

                if (!sendOk) {
                    activeWs.cancelPending(propPid)
                    if (heldPid != null) {
                        activeWs.cancelPending(heldPid)
                        mCtx.heldFired = false
                    }
                    throw IOException("Socket drop on 45s dual-fire")
                }

                val hResp = if (heldDef != null) withTimeoutOrNull(1600L) { heldDef.await() } else null
                if (heldPid != null) activeWs.cancelPending(heldPid)
                withTimeoutOrNull(1200L) { propDef.await() }
                activeWs.cancelPending(propPid)

                val hCode = hResp?.optInt("code", -1) ?: if (heldPid != null && activeWs.lateAckPids.contains(heldPid)) 200 else -1
                if (usePreHeld && hCode == 200 && hSeq != null) {
                    val f0 = hSeq[0]
                    if (f0 is ActionCmd.Touch) {
                        mCtx.recordUiTouch(f0.blockId)
                        publishBlockProgress(mCtx)
                    }
                }
                if (usePreHeld && hCode != 200 && hSeq != null) {
                    val rRetry = fireBurstAndTrack(activeWs, hSeq, mCtx, isPreset = false, trackProgress = false)
                    if (rRetry is BurstOutcome.Dropped) {
                        mCtx.heldSeq = rRetry.remaining
                        mCtx.heldFired = false
                        throw IOException("Socket drop retrying held tile")
                    }
                } else if (usePreHeld && hSeq != null && hSeq.size > 1) {
                    val rTail = fireBurstAndTrack(activeWs, hSeq.drop(1), mCtx, isPreset = false, trackProgress = false)
                    if (rTail is BurstOutcome.Dropped) {
                        mCtx.heldSeq = rTail.remaining
                        mCtx.heldFired = false
                        throw IOException("Socket drop on held tail")
                    }
                }

                // Silent Event 4 auto-calibration (returns immediately when Event 4 arrives; max 3.0s)
                val ev4 = withTimeoutOrNull(if (wsFresh != null) 3000L else 800L) {
                    activeWs.event4Channel.receive()
                }
                if (ev4 != null) {
                    val em = extractMsgDict(ev4)
                    val pt = findIntKeyRecursive(em, "passed_time")
                        ?: findIntKeyRecursive(ev4, "passed_time")
                        ?: -1
                    val tgtSec = cfg.targetDisplaySec
                    if (pt == tgtSec + 1) {
                        if (mCtx.roomMode == "SOLO") sessionSoloCalMs = (sessionSoloCalMs - 140.0).coerceIn(-380.0, 380.0)
                        else sessionTrioCalMs = (sessionTrioCalMs - 120.0).coerceIn(-380.0, 380.0)
                    } else if (pt == tgtSec - 1) {
                        if (mCtx.roomMode == "SOLO") sessionSoloCalMs = (sessionSoloCalMs + 140.0).coerceIn(-380.0, 380.0)
                        else sessionTrioCalMs = (sessionTrioCalMs + 120.0).coerceIn(-380.0, 380.0)
                    }
                }
            } finally {
                freshHb?.cancel()
                wsFresh?.close()
                mCtx.pauseOldHb = false
            }
        } else if (hSeq != null && !mCtx.heldFired) {
            mCtx.heldFired = true
            val out = fireBurstAndTrack(ws, hSeq, mCtx, isPreset = false, trackProgress = true)
            if (out is BurstOutcome.Dropped) {
                mCtx.heldSeq = out.remaining
                mCtx.heldFired = false
                throw IOException("Drop on trailing held tile")
            }
        }

        finishMatchAndAutoStop(mCtx)
    }

    private fun finishMatchAndAutoStop(mCtx: MatchContext) {
        if (mCtx.frozenElapsedLabel.isEmpty() && mCtx.startMs > 0L) {
            freezeMatchTimer(mCtx)
        } else {
            timerJob?.cancel()
            timerJob = null
        }
        val total = mCtx.uiTotal
        val isFull = mCtx.plannedIsFull || (total > 0 && mCtx.uiCleared >= total)
        val finalCleared = if (isFull && total > 0) {
            total
        } else if (total > 0) {
            maxOf(mCtx.uiCleared, mCtx.plannedCleared).coerceAtMost(total)
        } else {
            mCtx.uiCleared
        }
        val finalPct = if (total > 0) ((finalCleared * 100) / total).coerceIn(0, 100) else 100
        val wins = if (isFull) BotLogBus.incrementSessionWins() else BotLogBus.progress.value.sessionWins
        val summary = if (total > 0) {
            if (isFull) "FULL PUZZLE ($total/$total blocks) • Auto-stopped"
            else "PARTIAL ($finalCleared/$total blocks) • Auto-stopped"
        } else {
            "Stage 2 Complete • Auto-stopped"
        }
        BotLogBus.updateProgress(
            stageBadge = "COMPLETE",
            headline = if (isFull) "FULL PUZZLE ✓ ($total/$total)" else "PARTIAL ($finalCleared/$total)",
            detail = if (isFull) "All $total blocks cleared • Auto-stopped" else "Cleared $finalCleared/$total blocks • Auto-stopped",
            clearedBlocks = finalCleared,
            totalBlocks = total,
            percent = finalPct,
            isCompleted = true,
            sessionWins = wins,
            planStatus = if (total > 0) (if (isFull) "FULL" else "PARTIAL") else "",
            plannedBlocks = finalCleared,
            elapsedLabel = mCtx.frozenElapsedLabel
        )
        if (total > 0) {
            if (isFull) {
                BotLogBus.log("Stage 2 Complete: FULL PUZZLE ($total/$total blocks) ✓ — Auto-stopped")
            } else {
                BotLogBus.log("Stage 2 Complete: PARTIAL ($finalCleared/$total blocks) — Auto-stopped")
            }
        } else {
            BotLogBus.log("Stage 2 Complete ✓ — Auto-stopped")
        }
        LiveBoardBus.onMatchFinished(isFull)
        triggerAutoStopAfterCompletion(summary)
    }
}
