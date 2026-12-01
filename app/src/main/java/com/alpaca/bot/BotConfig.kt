package com.alpaca.bot

import android.content.Context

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
    val verifyEvent4FreshWs: Boolean = false,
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
                targetSec = p.getString("target_sec", "45.22")?.toDoubleOrNull() ?: 45.22,
                maxThreads = p.getInt("max_threads", 0),
                verifyEvent4FreshWs = p.getBoolean("verify_e4", false),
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
