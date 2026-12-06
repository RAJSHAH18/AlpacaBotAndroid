package com.alpaca.bot

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.ByteBuffer
import kotlin.math.abs

object NtpClock {
    private val NTP_HOSTS = listOf(
        "time.aws.com",
        "time.google.com",
        "time.cloudflare.com",
        "pool.ntp.org"
    )
    private val HTTP_TIME_URLS = listOf(
        "https://www.google.com/generate_204",
        "https://1.1.1.1/"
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

    private data class NtpSample(
        val rttSec: Double,
        val trueUtcMs: Double,
        val monoNs: Long
    )

    private fun queryHostOnce(host: String): NtpSample? {
        return try {
            val addr = InetAddress.getByName(host)
            val req = ByteArray(48)
            req[0] = 0x1B

            DatagramSocket().use { sock ->
                sock.soTimeout = 800
                val t1Sec = System.currentTimeMillis() / 1000.0
                val m1Ns = SystemClock.elapsedRealtimeNanos()
                sock.send(DatagramPacket(req, req.size, addr, 123))

                val respBuf = ByteArray(48)
                val resp = DatagramPacket(respBuf, respBuf.size)
                sock.receive(resp)
                val m4Ns = SystemClock.elapsedRealtimeNanos()
                if (resp.length < 48) return null

                val elapsedSec = (m4Ns - m1Ns) / 1_000_000_000.0
                val t4Sec = t1Sec + elapsedSec

                val bb = ByteBuffer.wrap(respBuf)
                val rSec = bb.getInt(32).toLong() and 0xFFFFFFFFL
                val rFrac = bb.getInt(36).toLong() and 0xFFFFFFFFL
                val txSec = bb.getInt(40).toLong() and 0xFFFFFFFFL
                val txFrac = bb.getInt(44).toLong() and 0xFFFFFFFFL

                val t2Sec = (rSec - NTP_EPOCH_OFFSET_SEC).toDouble() + (rFrac.toDouble() / 4294967296.0)
                val t3Sec = (txSec - NTP_EPOCH_OFFSET_SEC).toDouble() + (txFrac.toDouble() / 4294967296.0)
                val offsetSec = ((t2Sec - t1Sec) + (t3Sec - t4Sec)) * 0.5
                val ntpRttSec = maxOf(0.0, elapsedSec - maxOf(0.0, t3Sec - t2Sec))
                val trueMs = (t4Sec + offsetSec) * 1000.0
                NtpSample(ntpRttSec, trueMs, m4Ns)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryHttpDateFallback(): NtpSample? {
        for (urlStr in HTTP_TIME_URLS) {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 1500
                    readTimeout = 1500
                    useCaches = false
                }
                val m1Ns = SystemClock.elapsedRealtimeNanos()
                conn.connect()
                val dateMs = conn.date
                val m2Ns = SystemClock.elapsedRealtimeNanos()
                conn.disconnect()
                if (dateMs > 1_700_000_000_000L) {
                    val rttSec = (m2Ns - m1Ns) / 1_000_000_000.0
                    // HTTP Date has 1s resolution -> +500ms midpoint + half RTT gives ~+/-250ms UTC lock
                    val estUtcMs = dateMs.toDouble() + 500.0 + (rttSec * 500.0)
                    return NtpSample(rttSec, estUtcMs, m2Ns)
                }
            } catch (_: Exception) {}
        }
        return null
    }

    suspend fun sync(): Boolean = withContext(Dispatchers.IO) {
        val samples = coroutineScope {
            NTP_HOSTS.map { host ->
                async {
                    (0 until 2).mapNotNull { queryHostOnce(host) }.minByOrNull { it.rttSec }
                }
            }.awaitAll().filterNotNull()
        }

        val best = samples.minByOrNull { it.rttSec } ?: queryHttpDateFallback()
        if (best != null) {
            monoBaseNs = best.monoNs
            utcBaseMs = best.trueUtcMs
            isSynced = true
            true
        } else {
            monoBaseNs = SystemClock.elapsedRealtimeNanos()
            utcBaseMs = System.currentTimeMillis().toDouble()
            isSynced = false
            false
        }
    }

    fun computeTargetOffsetMs(startMs: Long, baseTargetMs: Double, calibMs: Double): Double {
        val secBase = (baseTargetMs.toInt() / 1000) * 1000
        val frac = (startMs % 1000L).toInt()
        val safeHi = minOf(secBase + 480, secBase + 999 - frac)
        val base = minOf((secBase.toDouble() + safeHi.toDouble()) * 0.5, baseTargetMs)
        return (base + calibMs).coerceIn(secBase.toDouble() + 5.0, secBase.toDouble() + 480.0)
    }

    fun absDiff(a: Double, b: Double): Double = abs(a - b)
}
