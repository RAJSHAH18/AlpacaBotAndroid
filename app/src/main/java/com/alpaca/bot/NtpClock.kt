package com.alpaca.bot

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs

object NtpClock {
    private val NTP_HOSTS = listOf(
        "time.aws.com",
        "time.google.com",
        "time.cloudflare.com",
        "pool.ntp.org"
    )
    private const val NTP_EPOCH_OFFSET_SEC = 2208988800L

    @Volatile
    private var monoBaseNs: Long = SystemClock.elapsedRealtimeNanos()

    @Volatile
    private var utcBaseMs: Double = System.currentTimeMillis().toDouble()

    @Volatile
    var isSynced: Boolean = false
        private set

    fun trueUtcMs(): Double {
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - monoBaseNs) / 1_000_000.0
        return utcBaseMs + elapsedMs
    }

    private fun queryHostOnce(host: String): Triple<Double, Double, String>? {
        return try {
            val addr = InetAddress.getByName(host)
            val req = ByteArray(48)
            req[0] = 0x1B // LI=0, VN=3, Mode=3 (client)

            DatagramSocket().use { sock ->
                sock.soTimeout = 1500
                val t0Ns = SystemClock.elapsedRealtimeNanos()
                val t0WallMs = System.currentTimeMillis().toDouble()
                sock.send(DatagramPacket(req, req.size, addr, 123))

                val respBuf = ByteArray(48)
                val resp = DatagramPacket(respBuf, respBuf.size)
                sock.receive(resp)
                val t1Ns = SystemClock.elapsedRealtimeNanos()

                val rttMs = (t1Ns - t0Ns) / 1_000_000.0
                val bb = ByteBuffer.wrap(respBuf)
                val secUnsigned = bb.getInt(40).toLong() and 0xFFFFFFFFL
                val fracUnsigned = bb.getInt(44).toLong() and 0xFFFFFFFFL
                val srvMs = (secUnsigned - NTP_EPOCH_OFFSET_SEC) * 1000.0 + (fracUnsigned * 1000.0 / 4294967296.0)
                val estUtcAtT0 = srvMs - (rttMs / 2.0)
                Triple(rttMs, estUtcAtT0 - t0WallMs, host)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun sync(): Boolean = withContext(Dispatchers.IO) {
        val samples = coroutineScope {
            NTP_HOSTS.map { host ->
                async {
                    val best = (0 until 2).mapNotNull { queryHostOnce(host) }.minByOrNull { it.first }
                    best
                }
            }.awaitAll().filterNotNull()
        }

        val best = samples.minByOrNull { it.first }
        if (best != null) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val nowWall = System.currentTimeMillis().toDouble()
            monoBaseNs = nowNs
            utcBaseMs = nowWall + best.second
            isSynced = true
            BotLogBus.log(
                String.format(
                    Locale.US,
                    "True UTC Synced (%s, best RTT=%.0fms) | Drift Removed: %+.3fs",
                    best.third, best.first, best.second / 1000.0
                )
            )
            true
        } else {
            monoBaseNs = SystemClock.elapsedRealtimeNanos()
            utcBaseMs = System.currentTimeMillis().toDouble()
            isSynced = false
            BotLogBus.log("NTP sync failed — falling back to phone UTC clock")
            false
        }
    }

    fun computeTargetOffsetMs(startMs: Long, baseTargetMs: Double, calibMs: Double): Double {
        var target = baseTargetMs + calibMs
        val targetSec = (baseTargetMs / 1000.0).toInt()
        val floorMs = targetSec * 1000.0 + 70.0
        val startFrac = (startMs % 1000L).toDouble()
        val rawEndFrac = startFrac + (target - targetSec * 1000.0)
        if (rawEndFrac > 900.0) {
            val safeCapped = targetSec * 1000.0 + (900.0 - startFrac)
            target = maxOf(floorMs, safeCapped)
        }
        return maxOf(floorMs, target)
    }

    fun absDiff(a: Double, b: Double): Double = abs(a - b)
}
