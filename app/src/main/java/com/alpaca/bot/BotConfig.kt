package com.alpaca.bot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class AccountCred(
    val role: String,
    val uid: Long,
    val secret: String
)

data class BotConfig(
    val wsUrl: String = "ws://35.154.196.40:14501/ws",
    val isTrioMode: Boolean = false,
    val targetSec: Double = 45.22,
    val maxThreads: Int = 0,
    val verifyEvent4FreshWs: Boolean = true,
    val leaderUid: Long = 0L,
    val leaderSecret: String = "",
    val sup1Uid: Long = 0L,
    val sup1Secret: String = "",
    val sup2Uid: Long = 0L,
    val sup2Secret: String = ""
) {
    val targetOffsetMs: Double get() = targetSec * 1000.0
    val targetDisplaySec: Int get() = targetSec.toInt().coerceAtLeast(1)

    fun save(ctx: Context) {
        ctx.getSharedPreferences("alpaca_bot_prefs", Context.MODE_PRIVATE).edit()
            .putString("ws_url", wsUrl)
            .putBoolean("is_trio", isTrioMode)
            .putString("target_sec", targetSec.toString())
            .putInt("max_threads", maxThreads)
            .putBoolean("verify_e4", verifyEvent4FreshWs)
            .putLong("leader_uid", leaderUid)
            .putString("leader_secret", leaderSecret)
            .putLong("sup1_uid", sup1Uid)
            .putString("sup1_secret", sup1Secret)
            .putLong("sup2_uid", sup2Uid)
            .putString("sup2_secret", sup2Secret)
            .apply()
    }

    companion object {
        fun load(ctx: Context): BotConfig {
            val p = ctx.getSharedPreferences("alpaca_bot_prefs", Context.MODE_PRIVATE)
            return BotConfig(
                wsUrl = p.getString("ws_url", "ws://35.154.196.40:14501/ws") ?: "ws://35.154.196.40:14501/ws",
                isTrioMode = p.getBoolean("is_trio", false),
                targetSec = 45.22,
                maxThreads = 0,
                verifyEvent4FreshWs = true,
                leaderUid = p.getLong("leader_uid", 0L),
                leaderSecret = p.getString("leader_secret", "") ?: "",
                sup1Uid = p.getLong("sup1_uid", 0L),
                sup1Secret = p.getString("sup1_secret", "") ?: "",
                sup2Uid = p.getLong("sup2_uid", 0L),
                sup2Secret = p.getString("sup2_secret", "") ?: ""
            )
        }
    }
}

object WidgetPrefs {
    private const val PREF_NAME = "alpaca_widget_state"

    fun isPinned(ctx: Context): Boolean {
        return ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean("widget_pinned", false)
    }

    fun setPinned(ctx: Context, pinned: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("widget_pinned", pinned).apply()
    }

    fun savePosition(ctx: Context, x: Int, y: Int) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt("widget_x", x).putInt("widget_y", y).apply()
    }

    fun loadPosition(ctx: Context, defaultX: Int, defaultY: Int): Pair<Int, Int> {
        val p = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return p.getInt("widget_x", defaultX) to p.getInt("widget_y", defaultY)
    }

    fun saveLastUdpCapture(ctx: Context, hexToken: String, wpdid: String, fullString: String) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("udp_hex", hexToken)
            .putString("udp_wpdid", wpdid)
            .putString("udp_full", fullString)
            .apply()
    }

    fun loadUdpFullString(ctx: Context): String {
        return ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString("udp_full", "") ?: ""
    }

    fun loadUdpWpdid(ctx: Context): String {
        return ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString("udp_wpdid", "") ?: ""
    }

    fun loadUdpHex(ctx: Context): String {
        return ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString("udp_hex", "") ?: ""
    }
}

data class SavedCmd(
    val kind: String, // "T"=Touch, "P"=WhPush, "U"=WhPull, "H"=HotTime, "R"=Prop
    val strVal: String,
    val intVal: Int,
    val uid: Long,
    val fallbacks: List<Int> = emptyList()
)

data class MatchCheckpoint(
    val rid: Long,
    val startMs: Long,
    val serverAheadMs: Double,
    val gamerCount: Int,
    val roomMode: String,
    val stageBadge: String, // "STAGE 1", "STAGE 2_SOLVE", "STAGE 2", "FINISHING"
    val uiCleared: Int,
    val uiTotal: Int,
    val plannedCleared: Int,
    val plannedIsFull: Boolean,
    val planProfile: String,
    val propFired: Boolean,
    val heldFired: Boolean,
    val remainingCmds: List<SavedCmd>,
    val heldSeq: List<SavedCmd>,
    val rawBlocks: List<BlockInfo> = emptyList(),
    val savedAtMs: Long
)

object MatchCheckpointPrefs {
    private const val PREF_NAME = "alpaca_match_checkpoint"
    private const val CURSOR_PREF_NAME = "alpaca_match_cursor"
    private const val KEY_ENGINE_RUNNING = "engine_running"
    private const val KEY_ENGINE_TS = "engine_running_ts"
    private const val KEY_ACTIVE = "active_match"
    private const val KEY_JSON = "checkpoint_json"
    private const val KEY_CURSOR_IDX = "cursor_idx"
    private const val KEY_CURSOR_CLR = "cursor_clr"
    private const val KEY_CURSOR_TS = "cursor_ts"
    private const val MAX_MATCH_AGE_MS = 95_000L
    private const val MAX_ENGINE_AGE_MS = 30L * 60L * 1000L // 30 minutes

    fun markEngineRunning(ctx: Context, running: Boolean) {
        val ed = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENGINE_RUNNING, running)
        if (running) {
            ed.putLong(KEY_ENGINE_TS, System.currentTimeMillis())
        } else {
            ed.remove(KEY_ENGINE_TS)
        }
        ed.commit()
    }

    fun wasEngineRunning(ctx: Context): Boolean {
        val p = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!p.getBoolean(KEY_ENGINE_RUNNING, false)) return false
        val ts = p.getLong(KEY_ENGINE_TS, 0L)
        val age = System.currentTimeMillis() - ts
        if (ts <= 0L || age < -5_000L || age > MAX_ENGINE_AGE_MS) {
            p.edit().putBoolean(KEY_ENGINE_RUNNING, false).commit()
            return false
        }
        return true
    }

    fun save(ctx: Context, cp: MatchCheckpoint) {
        try {
            val root = JSONObject()
            root.put("rid", cp.rid)
            root.put("startMs", cp.startMs)
            root.put("serverAheadMs", cp.serverAheadMs)
            root.put("gamerCount", cp.gamerCount)
            root.put("roomMode", cp.roomMode)
            root.put("stageBadge", cp.stageBadge)
            root.put("uiCleared", cp.uiCleared)
            root.put("uiTotal", cp.uiTotal)
            root.put("plannedCleared", cp.plannedCleared)
            root.put("plannedIsFull", cp.plannedIsFull)
            root.put("planProfile", cp.planProfile)
            root.put("propFired", cp.propFired)
            root.put("heldFired", cp.heldFired)
            root.put("savedAtMs", cp.savedAtMs)
            root.put("rem", encodeCmds(cp.remainingCmds))
            root.put("held", encodeCmds(cp.heldSeq))
            if (cp.rawBlocks.isNotEmpty()) {
                root.put("rawBlocks", encodeBlocks(cp.rawBlocks))
            }
            ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENGINE_RUNNING, true)
                .putLong(KEY_ENGINE_TS, cp.savedAtMs)
                .putBoolean(KEY_ACTIVE, true)
                .putString(KEY_JSON, root.toString())
                .commit()
            ctx.applicationContext.getSharedPreferences(CURSOR_PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_CURSOR_IDX, 0)
                .putInt(KEY_CURSOR_CLR, cp.uiCleared)
                .putLong(KEY_CURSOR_TS, cp.savedAtMs)
                .commit()
        } catch (_: Exception) {}
    }

    /**
     * Truly non-blocking O(1) per-move cursor update (~0.01ms, separate tiny file, ZERO fsync stall!).
     * Never blocks the 58ms tile burst while still preserving exact move index across restarts.
     */
    fun advanceCursor(ctx: Context, nextIdx: Int, uiCleared: Int) {
        try {
            val now = System.currentTimeMillis()
            ctx.applicationContext.getSharedPreferences(CURSOR_PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_CURSOR_IDX, nextIdx)
                .putInt(KEY_CURSOR_CLR, uiCleared)
                .putLong(KEY_CURSOR_TS, now)
                .apply()
        } catch (_: Exception) {}
    }

    fun loadFresh(ctx: Context): MatchCheckpoint? {
        return try {
            val p = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val cpPrefs = ctx.applicationContext.getSharedPreferences(CURSOR_PREF_NAME, Context.MODE_PRIVATE)
            if (!p.getBoolean(KEY_ACTIVE, false)) return null
            val raw = p.getString(KEY_JSON, null) ?: return null
            val root = JSONObject(raw)
            val savedAt = maxOf(root.optLong("savedAtMs", 0L), cpPrefs.getLong(KEY_CURSOR_TS, 0L))
            val age = System.currentTimeMillis() - savedAt
            if (savedAt <= 0L || age < -5_000L || age > MAX_MATCH_AGE_MS) {
                clearMatchOnly(ctx)
                return null
            }
            val rid = root.optLong("rid", 0L)
            if (rid <= 0L) return null
            val fullRem = decodeCmds(root.optJSONArray("rem"))
            val cursorIdx = cpPrefs.getInt(KEY_CURSOR_IDX, 0).coerceIn(0, fullRem.size)
            val effectiveRem = if (cursorIdx > 0) fullRem.subList(cursorIdx, fullRem.size) else fullRem
            val effectiveCleared = maxOf(root.optInt("uiCleared", 0), cpPrefs.getInt(KEY_CURSOR_CLR, 0))
            MatchCheckpoint(
                rid = rid,
                startMs = root.optLong("startMs", 0L),
                serverAheadMs = root.optDouble("serverAheadMs", 0.0),
                gamerCount = root.optInt("gamerCount", 1),
                roomMode = root.optString("roomMode", "SOLO"),
                stageBadge = root.optString("stageBadge", "STAGE 2"),
                uiCleared = effectiveCleared,
                uiTotal = root.optInt("uiTotal", 0),
                plannedCleared = root.optInt("plannedCleared", 0),
                plannedIsFull = root.optBoolean("plannedIsFull", false),
                planProfile = root.optString("planProfile", ""),
                propFired = root.optBoolean("propFired", false),
                heldFired = root.optBoolean("heldFired", false),
                remainingCmds = effectiveRem,
                heldSeq = decodeCmds(root.optJSONArray("held")),
                rawBlocks = decodeBlocks(root.optJSONArray("rawBlocks")),
                savedAtMs = savedAt
            )
        } catch (_: Exception) {
            null
        }
    }

    fun clearMatchOnly(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_JSON)
            .commit()
        ctx.applicationContext.getSharedPreferences(CURSOR_PREF_NAME, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    fun clear(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENGINE_RUNNING, false)
            .remove(KEY_ENGINE_TS)
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_JSON)
            .commit()
        ctx.applicationContext.getSharedPreferences(CURSOR_PREF_NAME, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    private fun encodeBlocks(list: List<BlockInfo>): JSONArray {
        val arr = JSONArray()
        for (b in list) {
            val o = JSONObject()
            o.put("x", b.idx)
            o.put("id", b.id)
            o.put("l", b.layer)
            o.put("r", b.row)
            o.put("c", b.col)
            o.put("t", b.type)
            o.put("s", b.state)
            arr.put(o)
        }
        return arr
    }

    private fun decodeBlocks(arr: JSONArray?): List<BlockInfo> {
        if (arr == null) return emptyList()
        val out = ArrayList<BlockInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                BlockInfo(
                    idx = o.optInt("x", i),
                    id = o.optString("id", ""),
                    layer = o.optInt("l", 0),
                    row = o.optInt("r", 0),
                    col = o.optInt("c", 0),
                    type = o.optInt("t", 1),
                    state = o.optInt("s", 0)
                )
            )
        }
        return out
    }

    private fun encodeCmds(list: List<SavedCmd>): JSONArray {
        val arr = JSONArray()
        for (c in list) {
            val o = JSONObject()
            o.put("k", c.kind)
            if (c.strVal.isNotEmpty()) o.put("s", c.strVal)
            if (c.intVal != 0) o.put("i", c.intVal)
            o.put("u", c.uid)
            if (c.fallbacks.isNotEmpty()) {
                val fa = JSONArray()
                for (fb in c.fallbacks) fa.put(fb)
                o.put("f", fa)
            }
            arr.put(o)
        }
        return arr
    }

    private fun decodeCmds(arr: JSONArray?): List<SavedCmd> {
        if (arr == null) return emptyList()
        val out = ArrayList<SavedCmd>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fa = o.optJSONArray("f")
            val fbs = if (fa != null) {
                (0 until fa.length()).map { fa.optInt(it) }
            } else emptyList()
            out.add(
                SavedCmd(
                    kind = o.optString("k", "T"),
                    strVal = o.optString("s", ""),
                    intVal = o.optInt("i", 0),
                    uid = o.optLong("u", 0L),
                    fallbacks = fbs
                )
            )
        }
        return out
    }
}
