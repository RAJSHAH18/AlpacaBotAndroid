package com.alpaca.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Inflater

sealed class CaptureUiState {
    object Idle : CaptureUiState()
    data class Listening(val message: String) : CaptureUiState()
    data class Success(val uid: Long, val secret: String) : CaptureUiState()
    data class Error(val message: String) : CaptureUiState()
}

object CaptureStateBus {
    private val _state = MutableStateFlow<CaptureUiState>(CaptureUiState.Idle)
    val state: StateFlow<CaptureUiState> = _state

    fun set(s: CaptureUiState) {
        _state.value = s
    }

    fun reset() {
        _state.value = CaptureUiState.Idle
    }
}

class WePlayCaptureVpnService : VpnService() {

    companion object {
        const val ACTION_START_CAPTURE = "com.alpaca.bot.ACTION_START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "com.alpaca.bot.ACTION_STOP_CAPTURE"
        private const val CAPTURE_CHANNEL_ID = "alpaca_capture_channel"
        private const val CAPTURE_NOTIF_ID = 4601

        // Crazy Alpaca game server IP (strict /32 route — zero other traffic ever enters the VPN)
        private const val TARGET_IP_STR = "35.154.196.40"
        private const val TARGET_PORT = 14501
        private const val TUN_IP_STR = "10.215.173.1"

        val WEPLAY_PACKAGES = listOf(
            "com.wejoy.weplay",
            "com.wejoy.weplay.ar",
            "com.wejoy.weplay.in",
            "com.wejoy.weplay.us",
            "com.wejoy.weplay.global",
            "com.wejoy.weplay.sea",
            "com.wejoy.weplay.tw",
            "com.wejoy.weplay.id",
            "com.wejoy.weplay.vn"
        )

        fun findInstalledWePlayPackage(ctx: Context): String? {
            val pm = ctx.packageManager
            for (pkg in WEPLAY_PACKAGES) {
                try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, 0)
                    }
                    return pkg
                } catch (_: Exception) {}
            }
            return null
        }
    }

    private val svcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean(false)
    private val captured = AtomicBoolean(false)
    private val pktCount = AtomicInteger(0)
    private val tunWriteLock = Any()
    private val rng = Random()

    @Volatile private var tunPfd: ParcelFileDescriptor? = null
    @Volatile private var tunOut: FileOutputStream? = null
    private var readerJob: Job? = null
    private var timeoutJob: Job? = null
    private var hintJob: Job? = null

    private class TcpConn(
        val clientIp: ByteArray,
        val clientPort: Int,
        val serverIp: ByteArray,
        val serverPort: Int,
        val initClientSynSeq: Long,
        var clientNextSeq: Long,
        var serverSeq: Long
    ) {
        val stateLock = Any()
        @Volatile var socket: Socket? = null
        @Volatile var closed: Boolean = false
        @Volatile var synAckSent: Boolean = false
        val toServer = Channel<ByteArray>(Channel.UNLIMITED)
        val clientSniffer = WsStreamSniffer(isClientToServer = true)
        val serverSniffer = WsStreamSniffer(isClientToServer = false)
        var readerJob: Job? = null
        var writerJob: Job? = null
    }

    private val conns = ConcurrentHashMap<Int, TcpConn>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CAPTURE -> {
                BotLogBus.log("Setup: Cancelled by user")
                stopCapture(resetIfNotSuccess = true)
                return START_NOT_STICKY
            }
            ACTION_START_CAPTURE, null -> {
                if (active.compareAndSet(false, true)) {
                    captured.set(false)
                    pktCount.set(0)
                    startCaptureSession()
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureCaptureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CAPTURE_CHANNEL_ID,
                "One-Time WePlay Setup",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active only during one-time WePlay credential auto-setup"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildCaptureNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 10, openIntent, piFlags)

        val cancelIntent = Intent(this, WePlayCaptureVpnService::class.java).apply {
            action = ACTION_STOP_CAPTURE
        }
        val cancelPi = PendingIntent.getService(this, 11, cancelIntent, piFlags)

        return NotificationCompat.Builder(this, CAPTURE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bot_notif)
            .setContentTitle("Alpaca Pro • One-Time Setup")
            .setContentText("Open WePlay & enter Crazy Alpaca once to auto-save")
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(0, 0, true)
            .setContentIntent(openPi)
            .addAction(0, "CANCEL", cancelPi)
            .build()
    }

    private fun startCaptureSession() {
        ensureCaptureChannel()
        val notif = buildCaptureNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(CAPTURE_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(CAPTURE_NOTIF_ID, notif)
        }

        val builder = Builder()
            .setSession("Alpaca One-Time WePlay Setup")
            .setMtu(1500)
            .setBlocking(true) // CRITICAL: prevents non-blocking EAGAIN from aborting FileInputStream.read()!
            .addAddress(TUN_IP_STR, 24)
            .addRoute(TARGET_IP_STR, 32)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        // Lock VPN strictly to installed WePlay packages (zero other apps touched!)
        val allowedPkgs = ArrayList<String>()
        for (pkg in WEPLAY_PACKAGES) {
            try {
                builder.addAllowedApplication(pkg)
                allowedPkgs.add(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            } catch (_: Exception) {}
        }
        if (allowedPkgs.isEmpty()) {
            // Fallback for cloned/custom WePlay packages: still routes ONLY 35.154.196.40/32
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) {}
        }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            BotLogBus.log("Setup Error: VPN establish failed (${e.message})")
            null
        }

        if (pfd == null) {
            CaptureStateBus.set(CaptureUiState.Error("VPN could not start. Tap Retry Auto and allow VPN."))
            stopCapture(resetIfNotSuccess = false)
            return
        }

        tunPfd = pfd
        tunOut = FileOutputStream(pfd.fileDescriptor)
        val scopeTag = if (allowedPkgs.isNotEmpty()) allowedPkgs.joinToString(",") else "IP-only"
        BotLogBus.log("Setup: VPN active [$scopeTag] -> $TARGET_IP_STR:$TARGET_PORT")
        CaptureStateBus.set(CaptureUiState.Listening("Open WePlay & enter Crazy Alpaca once..."))

        // Diagnostic hint if 0 packets arrive after 18s (e.g. user was already inside Crazy Alpaca before enabling VPN)
        hintJob?.cancel()
        hintJob = svcScope.launch {
            delay(18_000L)
            if (active.get() && !captured.get() && pktCount.get() == 0) {
                BotLogBus.log("Setup: No WePlay packets yet — exit Crazy Alpaca and re-enter it fresh")
            }
        }

        // Auto-cancel after 3 minutes so VPN never lingers
        timeoutJob?.cancel()
        timeoutJob = svcScope.launch {
            delay(180_000L)
            if (active.get() && !captured.get()) {
                BotLogBus.log("Setup Error: Timed out (packets seen=${pktCount.get()})")
                CaptureStateBus.set(CaptureUiState.Error("Setup timed out. Tap Auto-Capture again when ready."))
                stopCapture(resetIfNotSuccess = false)
            }
        }

        readerJob = svcScope.launch {
            val fis = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(32768)
            try {
                while (active.get()) {
                    val len = try {
                        fis.read(buf)
                    } catch (e: Exception) {
                        val m = e.message ?: ""
                        if (active.get() && (m.contains("EAGAIN") || m.contains("Try again"))) {
                            delay(5L)
                            continue
                        }
                        if (active.get()) {
                            BotLogBus.log("Setup Error: TUN read stopped (${e.javaClass.simpleName}: $m)")
                        }
                        break
                    }
                    if (len < 0) break
                    if (len == 0) {
                        delay(5L)
                        continue
                    }
                    pktCount.incrementAndGet()
                    handleOutgoingIpv4Packet(buf, len)
                }
            } catch (e: Exception) {
                if (active.get()) {
                    BotLogBus.log("Setup Error: Reader failed (${e.message})")
                }
            }
        }
    }

    private fun handleOutgoingIpv4Packet(pkt: ByteArray, len: Int) {
        if (len < 40) return
        val version = (pkt[0].toInt() ushr 4) and 0x0F
        if (version != 4) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 20) return
        val proto = pkt[9].toInt() and 0xFF
        if (proto != 6) return // TCP only

        val ipTotalLen = (((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)).coerceAtMost(len)
        val srcIp = pkt.copyOfRange(12, 16)
        val dstIp = pkt.copyOfRange(16, 20)

        val tcpOff = ihl
        val srcPort = ((pkt[tcpOff].toInt() and 0xFF) shl 8) or (pkt[tcpOff + 1].toInt() and 0xFF)
        val dstPort = ((pkt[tcpOff + 2].toInt() and 0xFF) shl 8) or (pkt[tcpOff + 3].toInt() and 0xFF)
        val seq = readU32(pkt, tcpOff + 4)
        val tcpHdrLen = ((pkt[tcpOff + 12].toInt() ushr 4) and 0x0F) * 4
        if (tcpHdrLen < 20 || tcpOff + tcpHdrLen > ipTotalLen) return
        val flags = pkt[tcpOff + 13].toInt() and 0xFF

        val payloadOff = tcpOff + tcpHdrLen
        val payloadLen = (ipTotalLen - payloadOff).coerceAtLeast(0)

        val isSyn = (flags and 0x02) != 0
        val isAck = (flags and 0x10) != 0
        val isFin = (flags and 0x01) != 0
        val isRst = (flags and 0x04) != 0

        if (isRst) {
            closeConn(srcPort)
            return
        }

        if (isSyn && !isAck) {
            val existing = conns[srcPort]
            if (existing != null && !existing.closed && existing.initClientSynSeq == seq) {
                // Ignore duplicate SYN retransmit while upstream connect is in progress
                return
            }
            closeConn(srcPort)
            val initSrvSeq = (rng.nextInt() and 0x7FFFFFFF).toLong() + 1000L
            val dstIpStr = "${dstIp[0].toInt() and 0xFF}.${dstIp[1].toInt() and 0xFF}.${dstIp[2].toInt() and 0xFF}.${dstIp[3].toInt() and 0xFF}"
            BotLogBus.log("Setup: WePlay connected -> $dstIpStr:$dstPort")
            val conn = TcpConn(
                clientIp = srcIp,
                clientPort = srcPort,
                serverIp = dstIp,
                serverPort = dstPort,
                initClientSynSeq = seq,
                clientNextSeq = (seq + 1L) and 0xFFFFFFFFL,
                serverSeq = initSrvSeq
            )
            conns[srcPort] = conn
            conn.readerJob = svcScope.launch { openUpstreamConnection(conn) }
            return
        }

        val conn = conns[srcPort] ?: return
        if (conn.closed) return

        var bytesToForward: ByteArray? = null
        var sendAckOnly = false
        var handleClientFin = false

        synchronized(conn.stateLock) {
            if (payloadLen > 0) {
                val diff = ((seq - conn.clientNextSeq) and 0xFFFFFFFFL).toInt()
                if (diff == 0) {
                    bytesToForward = pkt.copyOfRange(payloadOff, payloadOff + payloadLen)
                    conn.clientNextSeq = (conn.clientNextSeq + payloadLen.toLong()) and 0xFFFFFFFFL
                    sendAckOnly = true
                } else if (diff < 0) {
                    val overlap = -diff
                    if (overlap < payloadLen) {
                        val freshLen = payloadLen - overlap
                        bytesToForward = pkt.copyOfRange(payloadOff + overlap, payloadOff + payloadLen)
                        conn.clientNextSeq = (conn.clientNextSeq + freshLen.toLong()) and 0xFFFFFFFFL
                    }
                    sendAckOnly = true
                } else {
                    sendAckOnly = true
                }
            }

            if (isFin) {
                val finSeq = (seq + payloadLen.toLong()) and 0xFFFFFFFFL
                if (finSeq == conn.clientNextSeq) {
                    conn.clientNextSeq = (conn.clientNextSeq + 1L) and 0xFFFFFFFFL
                }
                handleClientFin = true
            }

            if (sendAckOnly && !handleClientFin) {
                sendTcpToTun(conn, flags = 0x10, payload = null)
            }
            if (handleClientFin) {
                sendTcpToTun(conn, flags = 0x11, payload = null)
                conn.serverSeq = (conn.serverSeq + 1L) and 0xFFFFFFFFL
            }
        }

        val fwd = bytesToForward
        if (fwd != null && fwd.isNotEmpty()) {
            // Inspect outgoing WePlay packets (HTTP Upgrade WS URL + first WS frame + raw JSON)
            if (!captured.get()) {
                val creds = conn.clientSniffer.feed(fwd) { diagMsg ->
                    BotLogBus.log("Setup: $diagMsg")
                }
                if (creds != null) {
                    onCredentialsCaptured(creds.first, creds.second)
                }
            }

            // Strict FIFO queue to real WePlay server (preserves exact TCP byte order!)
            conn.toServer.trySend(fwd)
        }

        if (handleClientFin) {
            closeConn(srcPort)
        }
    }

    private suspend fun openUpstreamConnection(conn: TcpConn) {
        val sock = Socket()
        try {
            // CRITICAL: An unbound Java Socket() has fd = -1 so VpnService.protect(sock) ALWAYS returns false!
            // Binding to ephemeral port 0 allocates the native OS socket fd first so protect(sock) succeeds.
            sock.bind(InetSocketAddress(0))
            val protectedOk = protect(sock)
            if (!protectedOk) {
                // Safe to continue because com.alpaca.bot is already excluded from the VPN route
                BotLogBus.log("Setup: Bypass protect fallback (app excluded from VPN)")
            }
            val addr = InetAddress.getByAddress(conn.serverIp)
            sock.connect(InetSocketAddress(addr, conn.serverPort), 6000)
            sock.tcpNoDelay = true
            conn.socket = sock

            synchronized(conn.stateLock) {
                if (conn.closed) {
                    try { sock.close() } catch (_: Exception) {}
                    return
                }
                val mssOpt = byteArrayOf(0x02, 0x04, 0x05, 0xB4.toByte())
                sendTcpToTun(conn, flags = 0x12, payload = null, tcpOptions = mssOpt)
                conn.serverSeq = (conn.serverSeq + 1L) and 0xFFFFFFFFL
                conn.synAckSent = true
            }

            val outStream = sock.getOutputStream()
            conn.writerJob = svcScope.launch {
                try {
                    for (chunk in conn.toServer) {
                        if (conn.closed) break
                        outStream.write(chunk)
                        outStream.flush()
                    }
                } catch (_: Exception) {
                    closeConn(conn.clientPort)
                }
            }

            // Upstream -> TUN reader loop (also inspects server responses for WS URL / uid / secret!)
            val inp = sock.getInputStream()
            val rbuf = ByteArray(1360)
            while (active.get() && !conn.closed) {
                val n = inp.read(rbuf)
                if (n <= 0) break
                val chunk = rbuf.copyOf(n)

                if (!captured.get()) {
                    val creds = conn.serverSniffer.feed(chunk) { diagMsg ->
                        BotLogBus.log("Setup: $diagMsg")
                    }
                    if (creds != null) {
                        onCredentialsCaptured(creds.first, creds.second)
                    }
                }

                synchronized(conn.stateLock) {
                    if (!conn.closed) {
                        sendTcpToTun(conn, flags = 0x18, payload = chunk) // PSH + ACK
                        conn.serverSeq = (conn.serverSeq + n.toLong()) and 0xFFFFFFFFL
                    }
                }
            }

            synchronized(conn.stateLock) {
                if (!conn.closed) {
                    sendTcpToTun(conn, flags = 0x11, payload = null) // FIN + ACK
                    conn.serverSeq = (conn.serverSeq + 1L) and 0xFFFFFFFFL
                }
            }
        } catch (e: Exception) {
            if (active.get() && !captured.get()) {
                BotLogBus.log("Setup Error: Upstream failed (${e.javaClass.simpleName}: ${e.message})")
            }
            synchronized(conn.stateLock) {
                if (!conn.closed) {
                    sendTcpToTun(conn, flags = 0x14, payload = null) // RST + ACK
                }
            }
        } finally {
            closeConn(conn.clientPort)
        }
    }

    private fun onCredentialsCaptured(uid: Long, secret: String) {
        if (!captured.compareAndSet(false, true)) return

        val prev = BotConfig.load(this)
        prev.copy(
            isTrioMode = false,
            leaderUid = uid,
            leaderSecret = secret
        ).save(this)

        BotLogBus.log("Setup Complete ✓ Solo UID $uid & Secret saved — VPN off")
        CaptureStateBus.set(CaptureUiState.Success(uid, secret))

        svcScope.launch {
            delay(550L)
            stopCapture(resetIfNotSuccess = false)
        }
    }

    private fun sendTcpToTun(conn: TcpConn, flags: Int, payload: ByteArray?, tcpOptions: ByteArray? = null) {
        val out = tunOut ?: return
        val ipHdrLen = 20
        val optLen = tcpOptions?.size ?: 0
        val tcpHdrLen = 20 + optLen
        val payLen = payload?.size ?: 0
        val totalLen = ipHdrLen + tcpHdrLen + payLen
        val pkt = ByteArray(totalLen)

        // IPv4 Header (server -> client)
        pkt[0] = 0x45
        pkt[1] = 0x00
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        val ipId = rng.nextInt(65535)
        pkt[4] = ((ipId ushr 8) and 0xFF).toByte()
        pkt[5] = (ipId and 0xFF).toByte()
        pkt[6] = 0x40
        pkt[7] = 0x00
        pkt[8] = 64
        pkt[9] = 6
        System.arraycopy(conn.serverIp, 0, pkt, 12, 4)
        System.arraycopy(conn.clientIp, 0, pkt, 16, 4)
        val ipSum = computeChecksum(pkt, 0, ipHdrLen)
        pkt[10] = ((ipSum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        // TCP Header (serverPort -> clientPort)
        val t = ipHdrLen
        pkt[t] = ((conn.serverPort ushr 8) and 0xFF).toByte()
        pkt[t + 1] = (conn.serverPort and 0xFF).toByte()
        pkt[t + 2] = ((conn.clientPort ushr 8) and 0xFF).toByte()
        pkt[t + 3] = (conn.clientPort and 0xFF).toByte()
        writeU32(pkt, t + 4, conn.serverSeq)
        writeU32(pkt, t + 8, conn.clientNextSeq)
        pkt[t + 12] = (((tcpHdrLen / 4) shl 4) and 0xF0).toByte()
        pkt[t + 13] = (flags and 0xFF).toByte()
        pkt[t + 14] = 0xFF.toByte()
        pkt[t + 15] = 0xFF.toByte()
        if (tcpOptions != null && optLen > 0) {
            System.arraycopy(tcpOptions, 0, pkt, t + 20, optLen)
        }
        if (payload != null && payLen > 0) {
            System.arraycopy(payload, 0, pkt, t + tcpHdrLen, payLen)
        }

        val tcpSum = computeTcpChecksum(pkt, t, tcpHdrLen + payLen, conn.serverIp, conn.clientIp)
        pkt[t + 16] = ((tcpSum ushr 8) and 0xFF).toByte()
        pkt[t + 17] = (tcpSum and 0xFF).toByte()

        synchronized(tunWriteLock) {
            try {
                out.write(pkt)
            } catch (_: Exception) {}
        }
    }

    private fun closeConn(clientPort: Int) {
        val c = conns.remove(clientPort) ?: return
        c.closed = true
        c.toServer.close()
        c.writerJob?.cancel()
        c.readerJob?.cancel()
        try { c.socket?.close() } catch (_: Exception) {}
        c.socket = null
    }

    private fun stopCapture(resetIfNotSuccess: Boolean) {
        active.set(false)
        hintJob?.cancel()
        hintJob = null
        timeoutJob?.cancel()
        timeoutJob = null
        readerJob?.cancel()
        readerJob = null

        val keys = conns.keys.toList()
        for (k in keys) closeConn(k)

        try { tunOut?.close() } catch (_: Exception) {}
        tunOut = null
        try { tunPfd?.close() } catch (_: Exception) {}
        tunPfd = null

        if (resetIfNotSuccess && !captured.get()) {
            CaptureStateBus.reset()
        }

        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(CAPTURE_NOTIF_ID)
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onRevoke() {
        stopCapture(resetIfNotSuccess = true)
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopCapture(resetIfNotSuccess = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopCapture(resetIfNotSuccess = false)
        svcScope.cancel()
        super.onDestroy()
    }

    private fun readU32(b: ByteArray, off: Int): Long {
        return (((b[off].toLong() and 0xFFL) shl 24) or
            ((b[off + 1].toLong() and 0xFFL) shl 16) or
            ((b[off + 2].toLong() and 0xFFL) shl 8) or
            (b[off + 3].toLong() and 0xFFL))
    }

    private fun writeU32(b: ByteArray, off: Int, v: Long) {
        b[off] = ((v ushr 24) and 0xFFL).toByte()
        b[off + 1] = ((v ushr 16) and 0xFFL).toByte()
        b[off + 2] = ((v ushr 8) and 0xFFL).toByte()
        b[off + 3] = (v and 0xFFL).toByte()
    }

    private fun computeChecksum(buf: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += (((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun computeTcpChecksum(pkt: ByteArray, tcpOff: Int, tcpLen: Int, srcIp: ByteArray, dstIp: ByteArray): Int {
        var sum = 0L
        sum += (((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)).toLong()
        sum += (((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)).toLong()
        sum += (((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)).toLong()
        sum += (((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)).toLong()
        sum += 6L
        sum += tcpLen.toLong()

        var i = tcpOff
        val end = tcpOff + tcpLen
        while (i + 1 < end) {
            sum += (((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)).toLong()
            i += 2
        }
        if (i < end) {
            sum += ((pkt[i].toInt() and 0xFF) shl 8).toLong()
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }
}

/**
 * Bidirectional HTTP/1.1 + RFC 6455 WebSocket + RFC 7692 permessage-deflate sniffer.
 * Extracts `uid` and `secret` from:
 *  - HTTP Upgrade request / query string / headers (e.g. GET /ws?uid=...&secret=...)
 *  - HTTP response headers or body
 *  - Masked OR unmasked WebSocket frames (both plain UTF-8 AND permessage-deflate RSV1 compressed)
 *  - Raw plaintext JSON streams
 */
class WsStreamSniffer(private val isClientToServer: Boolean) {
    private var buf = ByteArray(0)
    private var upgraded = false
    private var framesLogged = 0
    private var inflater: Inflater? = null

    private val jsonSecretRegex = Regex("\"secret\"\\s*:\\s*\"([A-Za-z0-9_\\-]{8,128})\"")
    private val jsonUidRegex = Regex("\"uid\"\\s*:\\s*\"?(\\d{5,15})\"?")
    private val querySecretRegex = Regex("(?:[?&]|\\b)secret=([A-Za-z0-9_\\-]{8,128})")
    private val queryUidRegex = Regex("(?:[?&]|\\b)uid=(\\d{5,15})")

    @Synchronized
    fun feed(chunk: ByteArray, onDiag: (String) -> Unit): Pair<Long, String>? {
        if (chunk.isEmpty()) return null
        val merged = ByteArray(buf.size + chunk.size)
        System.arraycopy(buf, 0, merged, 0, buf.size)
        System.arraycopy(chunk, 0, merged, buf.size, chunk.size)
        buf = merged

        if (buf.size > 262_144) {
            buf = buf.copyOfRange(buf.size - 32_768, buf.size)
        }

        // Fast raw-text check (catches plain JSON or query params even before full frame framing)
        val rawStr = String(chunk, Charsets.UTF_8)
        extractUidAndSecret(rawStr)?.let { return it }

        if (!upgraded) {
            val endHdr = findHeaderEnd(buf)
            if (endHdr < 0) return null
            val hdrText = String(buf, 0, endHdr, Charsets.UTF_8)
            val firstLine = hdrText.lineSequence().firstOrNull()?.trim() ?: ""
            if (firstLine.isNotEmpty()) {
                val dir = if (isClientToServer) "WS Req" else "WS Resp"
                onDiag("$dir -> ${firstLine.take(64)}")
            }
            val fromHdr = extractUidAndSecret(hdrText)
            buf = buf.copyOfRange(endHdr + 4, buf.size)
            upgraded = true
            if (fromHdr != null) return fromHdr
        }

        // Parse RFC 6455 WebSocket frames
        while (buf.size >= 2) {
            val b0 = buf[0].toInt() and 0xFF
            val rsv1 = (b0 and 0x40) != 0
            val opcode = b0 and 0x0F
            val b1 = buf[1].toInt() and 0xFF
            val masked = (b1 and 0x80) != 0
            var payLen = (b1 and 0x7F).toLong()
            var pos = 2

            if (payLen == 126L) {
                if (buf.size < pos + 2) return null
                payLen = (((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)).toLong()
                pos += 2
            } else if (payLen == 127L) {
                if (buf.size < pos + 8) return null
                var v = 0L
                for (k in 0 until 8) {
                    v = (v shl 8) or (buf[pos + k].toLong() and 0xFFL)
                }
                payLen = v
                pos += 8
            }

            if (payLen < 0L || payLen > 131_072L) {
                buf = ByteArray(0)
                return null
            }

            val maskLen = if (masked) 4 else 0
            val totalFrame = pos + maskLen + payLen.toInt()
            if (buf.size < totalFrame) return null

            val payload = ByteArray(payLen.toInt())
            if (masked) {
                val mask = byteArrayOf(buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3])
                val pStart = pos + 4
                for (i in payload.indices) {
                    payload[i] = (buf[pStart + i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            } else {
                System.arraycopy(buf, pos, payload, 0, payload.size)
            }

            buf = buf.copyOfRange(totalFrame, buf.size)

            if (opcode == 1 || opcode == 2 || opcode == 0) {
                val finalBytes = if (rsv1) inflateDeflate(payload) else payload
                val text = String(finalBytes, Charsets.UTF_8)
                if (framesLogged < 3 && isClientToServer) {
                    framesLogged++
                    val cmdHint = try {
                        val jo = JSONObject(text)
                        val cmd = jo.optString("command", "")
                        if (cmd.isNotEmpty()) cmd else jo.keys().asSequence().take(4).joinToString(",")
                    } catch (_: Exception) { "" }
                    onDiag("WS Frame #$framesLogged (len=${finalBytes.size}, cmp=$rsv1${if (cmdHint.isNotEmpty()) ", $cmdHint" else ""})")
                }
                val found = extractUidAndSecret(text)
                if (found != null) return found
            }
        }
        return null
    }

    private fun inflateDeflate(compressed: ByteArray): ByteArray {
        val withTail = ByteArray(compressed.size + 4)
        System.arraycopy(compressed, 0, withTail, 0, compressed.size)
        withTail[compressed.size] = 0x00
        withTail[compressed.size + 1] = 0x00
        withTail[compressed.size + 2] = 0xFF.toByte()
        withTail[compressed.size + 3] = 0xFF.toByte()

        fun runInflater(inf: Inflater): ByteArray? {
            return try {
                inf.setInput(withTail)
                val out = ByteArrayOutputStream()
                val tmp = ByteArray(2048)
                while (!inf.needsInput() && !inf.finished()) {
                    val n = inf.inflate(tmp)
                    if (n > 0) out.write(tmp, 0, n) else break
                }
                val res = out.toByteArray()
                if (res.isNotEmpty()) res else null
            } catch (_: Exception) {
                null
            }
        }

        val curInf = inflater ?: Inflater(true).also { inflater = it }
        runInflater(curInf)?.let { return it }

        // Retry with a fresh stateless Inflater if server disabled context takeover
        val fresh = Inflater(true)
        inflater = fresh
        return runInflater(fresh) ?: compressed
    }

    private fun findHeaderEnd(data: ByteArray): Int {
        for (i in 0 until data.size - 3) {
            if (data[i] == 13.toByte() && data[i + 1] == 10.toByte() &&
                data[i + 2] == 13.toByte() && data[i + 3] == 10.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun extractUidAndSecret(text: String): Pair<Long, String>? {
        if (!text.contains("secret", ignoreCase = true) || !text.contains("uid", ignoreCase = true)) return null

        // 1. Structured JSON (handles CMD_HEART_BEAT, CMD_ENTER_GAME, nested param, or top-level)
        try {
            val root = JSONObject(text)
            val param = root.optJSONObject("param") ?: root
            val sec = param.optString("secret", "").trim()
            val uid = param.optLong("uid", 0L)
            if (uid > 10_000L && sec.length >= 8) {
                return uid to sec
            }
        } catch (_: Exception) {}

        // 2. JSON regex fallback
        val jsm = jsonSecretRegex.find(text)
        val jum = jsonUidRegex.find(text)
        if (jsm != null && jum != null) {
            val sec = jsm.groupValues[1].trim()
            val uid = jum.groupValues[1].toLongOrNull() ?: 0L
            if (uid > 10_000L && sec.length >= 8) return uid to sec
        }

        // 3. URL query / form-encoded fallback (?uid=...&secret=...)
        val qsm = querySecretRegex.find(text)
        val qum = queryUidRegex.find(text)
        if (qsm != null && qum != null) {
            val sec = qsm.groupValues[1].trim()
            val uid = qum.groupValues[1].toLongOrNull() ?: 0L
            if (uid > 10_000L && sec.length >= 8) return uid to sec
        }

        return null
    }
}
