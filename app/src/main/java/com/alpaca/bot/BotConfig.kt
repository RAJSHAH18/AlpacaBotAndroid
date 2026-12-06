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
    val stageBadge: String,
    val uiCleared: Int,
    val uiTotal: Int,
    val plannedCleared: Int,
    val plannedIsFull: Boolean,
    val planProfile: String,
    val propFired: Boolean,
    val heldFired: Boolean,
    val remainingCmds: List<SavedCmd>,
    val heldSeq: List<SavedCmd>,
    val savedAtMs: Long
)

object MatchCheckpointPrefs {
    private const val PREF_NAME = "alpaca_match_checkpoint"
    private const val KEY_ACTIVE = "active_match"
    private const val KEY_JSON = "checkpoint_json"
    private const val MAX_AGE_MS = 90_000L

    fun markEngineRunning(ctx: Context, running: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ACTIVE, running).apply()
    }

    fun wasEngineRunning(ctx: Context): Boolean {
        return ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)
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
            ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ACTIVE, true)
                .putString(KEY_JSON, root.toString())
                .apply()
        } catch (_: Exception) {}
    }

    fun loadFresh(ctx: Context): MatchCheckpoint? {
        return try {
            val p = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (!p.getBoolean(KEY_ACTIVE, false)) return null
            val raw = p.getString(KEY_JSON, null) ?: return null
            val root = JSONObject(raw)
            val savedAt = root.optLong("savedAtMs", 0L)
            val age = System.currentTimeMillis() - savedAt
            if (savedAt <= 0L || age < -5_000L || age > MAX_AGE_MS) {
                clear(ctx)
                return null
            }
            val rid = root.optLong("rid", 0L)
            if (rid <= 0L) return null
            MatchCheckpoint(
                rid = rid,
                startMs = root.optLong("startMs", 0L),
                serverAheadMs = root.optDouble("serverAheadMs", 0.0),
                gamerCount = root.optInt("gamerCount", 1),
                roomMode = root.optString("roomMode", "SOLO"),
                stageBadge = root.optString("stageBadge", "STAGE 2"),
                uiCleared = root.optInt("uiCleared", 0),
                uiTotal = root.optInt("uiTotal", 0),
                plannedCleared = root.optInt("plannedCleared", 0),
                plannedIsFull = root.optBoolean("plannedIsFull", false),
                planProfile = root.optString("planProfile", ""),
                propFired = root.optBoolean("propFired", false),
                heldFired = root.optBoolean("heldFired", false),
                remainingCmds = decodeCmds(root.optJSONArray("rem")),
                heldSeq = decodeCmds(root.optJSONArray("held")),
                savedAtMs = savedAt
            )
        } catch (_: Exception) {
            null
        }
    }

    fun clear(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_JSON)
            .apply()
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
