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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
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

    private val _udpFullString = MutableStateFlow("")
    val udpFullString: StateFlow<String> = _udpFullString

    fun set(s: CaptureUiState) {
        _state.value = s
    }

    fun setUdpFullString(value: String) {
        _udpFullString.value = value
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

        // Target ports ONLY (independent of server IP/hostname rotation!)
        private const val CRAZY_TCP_PORT = 14501
        private const val WEPLAY_UDP_PORT = 11000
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

    private data class TcpFlowKey(
        val clientPort: Int,
        val serverIpInt: Int,
        val serverPort: Int
    )

    private val svcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean(false)
    private val udpCaptured = AtomicBoolean(false)
    private val crazyCaptured = AtomicBoolean(false)
    private val pktCount = AtomicInteger(0)
    private val udp11000Logged = ConcurrentHashMap.newKeySet<String>()
    private val tunWriteLock = Any()
    private val rng = Random()

    @Volatile private var tunPfd: ParcelFileDescriptor? = null
    @Volatile private var tunOut: FileOutputStream? = null
    private var readerJob: Job? = null
    private var timeoutJob: Job? = null
    private var hintJob: Job? = null
    private var shutdownJob: Job? = null

    private class TcpConn(
        val key: TcpFlowKey,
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
        @Volatile var clientFinReceived: Boolean = false
        @Volatile var clientAckSeq: Long = (serverSeq + 1L) and 0xFFFFFFFFL
        @Volatile var clientWindow: Int = 32768
        val toServer = Channel<ByteArray>(Channel.UNLIMITED)
        val clientSniffer: WsStreamSniffer? = if (serverPort == CRAZY_TCP_PORT) WsStreamSniffer(isClientToServer = true) else null
        val serverSniffer: WsStreamSniffer? = if (serverPort == CRAZY_TCP_PORT) WsStreamSniffer(isClientToServer = false) else null
        var readerJob: Job? = null
        var writerJob: Job? = null
    }

    private class UdpConn(
        val clientIp: ByteArray,
        val clientPort: Int,
        val defaultServerIp: ByteArray,
        val defaultServerPort: Int,
        val socket: DatagramSocket,
        @Volatile var lastActivityMs: Long = System.currentTimeMillis(),
        var readerJob: Job? = null
    ) {
        @Volatile var closed: Boolean = false
    }

    private val conns = ConcurrentHashMap<TcpFlowKey, TcpConn>()
    private val udpConns = ConcurrentHashMap<Int, UdpConn>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CAPTURE -> {
                BotLogBus.log("Setup: Cancelled by user")
                stopCapture(resetIfNotSuccess = true)
                return START_NOT_STICKY
            }
            ACTION_START_CAPTURE, null -> {
                if (active.get()) {
                    teardownTunnelOnly()
                }
                active.set(true)
                udpCaptured.set(false)
                crazyCaptured.set(false)
                pktCount.set(0)
                udp11000Logged.clear()
                startCaptureSession()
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
            .setContentText("Reopen WePlay (UDP 11000) & enter Crazy Alpaca (14501) once")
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

        // Route ALL IPv4 traffic strictly for WePlay packages ONLY (port-based capture: works even if WePlay rotates server IPs daily!)
        val builder = Builder()
            .setSession("Alpaca One-Time WePlay Setup")
            .setMtu(1500)
            .setBlocking(true)
            .addAddress(TUN_IP_STR, 24)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("8.8.8.8")
            .addDnsServer("1.1.1.1")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        // Lock VPN strictly to installed WePlay packages — ZERO other apps on the phone are touched!
        val allowedPkgs = ArrayList<String>()
        for (pkg in WEPLAY_PACKAGES) {
            try {
                builder.addAllowedApplication(pkg)
                allowedPkgs.add(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
            } catch (_: Exception) {}
        }
        if (allowedPkgs.isEmpty()) {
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
        val scopeTag = if (allowedPkgs.isNotEmpty()) allowedPkgs.joinToString(",") else "all-fallback"
        BotLogBus.log("Setup: VPN active [$scopeTag] -> ANY IP (UDP $WEPLAY_UDP_PORT + TCP $CRAZY_TCP_PORT)")
        CaptureStateBus.set(CaptureUiState.Listening("Close & reopen WePlay fresh (UDP 11000), then enter Crazy Alpaca once..."))

        hintJob?.cancel()
        hintJob = svcScope.launch {
            delay(18_000L)
            if (active.get() && !crazyCaptured.get() && pktCount.get() == 0) {
                BotLogBus.log("Setup: No WePlay packets yet — close WePlay from Recents, reopen it, then enter Crazy Alpaca")
            }
        }

        timeoutJob?.cancel()
        timeoutJob = svcScope.launch {
            delay(180_000L)
            if (active.get() && !crazyCaptured.get()) {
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
        if (len < 28) return
        val version = (pkt[0].toInt() ushr 4) and 0x0F
        if (version != 4) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl + 8) return
        val proto = pkt[9].toInt() and 0xFF

        if (proto == 17) {
            handleOutgoingUdpPacket(pkt, len, ihl)
            return
        }
        if (proto != 6 || len < ihl + 20) return // TCP

        val ipTotalLen = (((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)).coerceAtMost(len)
        val srcIp = pkt.copyOfRange(12, 16)
        val dstIp = pkt.copyOfRange(16, 20)
        val dstIpInt = ((dstIp[0].toInt() and 0xFF) shl 24) or
            ((dstIp[1].toInt() and 0xFF) shl 16) or
            ((dstIp[2].toInt() and 0xFF) shl 8) or
            (dstIp[3].toInt() and 0xFF)

        val tcpOff = ihl
        val srcPort = ((pkt[tcpOff].toInt() and 0xFF) shl 8) or (pkt[tcpOff + 1].toInt() and 0xFF)
        val dstPort = ((pkt[tcpOff + 2].toInt() and 0xFF) shl 8) or (pkt[tcpOff + 3].toInt() and 0xFF)
        val seq = readU32(pkt, tcpOff + 4)
        val ack = readU32(pkt, tcpOff + 8)
        val tcpHdrLen = ((pkt[tcpOff + 12].toInt() ushr 4) and 0x0F) * 4
        if (tcpHdrLen < 20 || tcpOff + tcpHdrLen > ipTotalLen) return
        val flags = pkt[tcpOff + 13].toInt() and 0xFF
        val win = ((pkt[tcpOff + 14].toInt() and 0xFF) shl 8) or (pkt[tcpOff + 15].toInt() and 0xFF)

        val payloadOff = tcpOff + tcpHdrLen
        val payloadLen = (ipTotalLen - payloadOff).coerceAtLeast(0)

        val isSyn = (flags and 0x02) != 0
        val isAck = (flags and 0x10) != 0
        val isFin = (flags and 0x01) != 0
        val isRst = (flags and 0x04) != 0

        val flowKey = TcpFlowKey(srcPort, dstIpInt, dstPort)

        if (isRst) {
            closeConn(flowKey)
            return
        }

        if (isSyn && !isAck) {
            val existing = conns[flowKey]
            if (existing != null && !existing.closed && existing.initClientSynSeq == seq) {
                return
            }
            closeConn(flowKey)
            val initSrvSeq = (rng.nextInt() and 0x7FFFFFFF).toLong() + 1000L
            if (dstPort == CRAZY_TCP_PORT) {
                val dstIpStr = formatIp(dstIp)
                BotLogBus.log("Setup: Crazy Alpaca connected -> $dstIpStr:$dstPort")
            }
            val conn = TcpConn(
                key = flowKey,
                clientIp = srcIp,
                clientPort = srcPort,
                serverIp = dstIp,
                serverPort = dstPort,
                initClientSynSeq = seq,
                clientNextSeq = (seq + 1L) and 0xFFFFFFFFL,
                serverSeq = initSrvSeq
            )
            conns[flowKey] = conn
            conn.readerJob = svcScope.launch { openUpstreamConnection(conn) }
            return
        }

        val conn = conns[flowKey] ?: return
        if (conn.closed) return

        var bytesToForward: ByteArray? = null
        var sendAckOnly = false
        var handleClientFin = false

        synchronized(conn.stateLock) {
            if (isAck) {
                conn.clientAckSeq = ack
                if (win > 0) conn.clientWindow = win
            }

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

            if (isFin && !conn.clientFinReceived) {
                val finSeq = (seq + payloadLen.toLong()) and 0xFFFFFFFFL
                if (finSeq == conn.clientNextSeq) {
                    conn.clientNextSeq = (conn.clientNextSeq + 1L) and 0xFFFFFFFFL
                    conn.clientFinReceived = true
                    handleClientFin = true
                    sendAckOnly = true
                }
            }

            if (sendAckOnly) {
                sendTcpToTun(conn, flags = 0x10, payload = null)
            }
        }

        val fwd = bytesToForward
        if (fwd != null && fwd.isNotEmpty()) {
            // Inspect ONLY Crazy Alpaca port 14501 (any IP!) — zero CPU spent on HTTPS 443!
            if (conn.serverPort == CRAZY_TCP_PORT && !crazyCaptured.get()) {
                val creds = conn.clientSniffer?.feed(fwd) { diagMsg ->
                    BotLogBus.log("Setup: $diagMsg")
                }
                if (creds != null) {
                    onCrazyCredentialsCaptured(creds.first, creds.second, formatIp(conn.serverIp))
                }
            }
            conn.toServer.trySend(fwd)
        }

        if (handleClientFin) {
            // Half-close cleanly: flush queued client bytes, then send EOF upstream while server finishes response
            conn.toServer.close()
        }
    }

    private suspend fun openUpstreamConnection(conn: TcpConn) {
        val sock = Socket()
        try {
            sock.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)), 0))
            protect(sock)
            val addr = InetAddress.getByAddress(conn.serverIp)
            sock.connect(InetSocketAddress(addr, conn.serverPort), 8000)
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
                conn.clientAckSeq = conn.serverSeq
            }

            val outStream = sock.getOutputStream()
            conn.writerJob = svcScope.launch {
                try {
                    for (chunk in conn.toServer) {
                        if (conn.closed) break
                        outStream.write(chunk)
                        outStream.flush()
                    }
                    if (!conn.closed && !sock.isClosed && !sock.isOutputShutdown) {
                        try { sock.shutdownOutput() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                    closeConn(conn.key)
                }
            }

            val inp = sock.getInputStream()
            val rbuf = ByteArray(1360)
            while (active.get() && !conn.closed) {
                val n = inp.read(rbuf)
                if (n <= 0) break
                val chunk = rbuf.copyOf(n)

                if (conn.serverPort == CRAZY_TCP_PORT && !crazyCaptured.get()) {
                    val creds = conn.serverSniffer?.feed(chunk) { diagMsg ->
                        BotLogBus.log("Setup: $diagMsg")
                    }
                    if (creds != null) {
                        onCrazyCredentialsCaptured(creds.first, creds.second, formatIp(conn.serverIp))
                    }
                }

                // Lightweight TCP flow control so large HTTPS 443 downloads never overflow Android's unscaled receive window
                var waitSpins = 0
                while (active.get() && !conn.closed && waitSpins < 300) {
                    val inFlight = ((conn.serverSeq - conn.clientAckSeq) and 0xFFFFFFFFL).toInt()
                    val maxWin = conn.clientWindow.coerceIn(4096, 32768)
                    if (inFlight < maxWin) break
                    waitSpins++
                    delay(2L)
                }

                synchronized(conn.stateLock) {
                    if (!conn.closed) {
                        sendTcpToTun(conn, flags = 0x18, payload = chunk)
                        conn.serverSeq = (conn.serverSeq + n.toLong()) and 0xFFFFFFFFL
                    }
                }
            }

            synchronized(conn.stateLock) {
                if (!conn.closed) {
                    sendTcpToTun(conn, flags = 0x11, payload = null)
                    conn.serverSeq = (conn.serverSeq + 1L) and 0xFFFFFFFFL
                }
            }
        } catch (e: Exception) {
            if (active.get() && !crazyCaptured.get() && conn.serverPort == CRAZY_TCP_PORT) {
                BotLogBus.log("Setup Error: Crazy upstream failed (${e.javaClass.simpleName}: ${e.message})")
            }
            synchronized(conn.stateLock) {
                if (!conn.closed) {
                    sendTcpToTun(conn, flags = 0x14, payload = null)
                }
            }
        } finally {
            closeConn(conn.key)
        }
    }

    private fun handleOutgoingUdpPacket(pkt: ByteArray, len: Int, ihl: Int) {
        val ipTotalLen = (((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)).coerceAtMost(len)
        if (ipTotalLen < ihl + 8) return
        val srcIp = pkt.copyOfRange(12, 16)
        val dstIp = pkt.copyOfRange(16, 20)

        val srcPort = ((pkt[ihl].toInt() and 0xFF) shl 8) or (pkt[ihl + 1].toInt() and 0xFF)
        val dstPort = ((pkt[ihl + 2].toInt() and 0xFF) shl 8) or (pkt[ihl + 3].toInt() and 0xFF)
        val udpLen = ((pkt[ihl + 4].toInt() and 0xFF) shl 8) or (pkt[ihl + 5].toInt() and 0xFF)
        val payloadOff = ihl + 8
        val payloadLen = (udpLen - 8).coerceIn(0, (ipTotalLen - payloadOff).coerceAtLeast(0))
        if (payloadLen <= 0) return

        val payload = pkt.copyOfRange(payloadOff, payloadOff + payloadLen)
        val dstIpStr = formatIp(dstIp)

        // Port-based detection: catches UDP 11000 on ANY server IP (172.65.x.x, 35.154.x.x, or any future IP!)
        if (dstPort == WEPLAY_UDP_PORT) {
            val epKey = "$dstIpStr:$dstPort"
            if (udp11000Logged.size < 3 && udp11000Logged.add(epKey)) {
                BotLogBus.log("UDP 11000 active -> $epKey (${payload.size}B)")
            }
            if (!udpCaptured.get()) {
                inspectUdpWpdidPacket(dstIpStr, dstPort, payload)
            }
        } else if (!udpCaptured.get() && dstPort != 53 && dstPort != 443 && containsAscii(payload, "wpdid_")) {
            inspectUdpWpdidPacket(dstIpStr, dstPort, payload)
        }

        // Forward ALL WePlay UDP (including DNS 53, 7010, 11000) via explicit IPv4-bound protected DatagramSocket
        val conn = udpConns.computeIfAbsent(srcPort) {
            val ds = DatagramSocket(null)
            try {
                ds.reuseAddress = true
                ds.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)), 0))
                protect(ds)
                ds.soTimeout = if (dstPort == 53) 8_000 else 25_000
            } catch (_: Exception) {}
            val uc = UdpConn(srcIp, srcPort, dstIp, dstPort, ds)
            uc.readerJob = svcScope.launch { readUpstreamUdpLoop(uc) }
            uc
        }
        conn.lastActivityMs = System.currentTimeMillis()

        svcScope.launch {
            try {
                if (!conn.closed) {
                    val dp = DatagramPacket(payload, payload.size, InetAddress.getByAddress(dstIp), dstPort)
                    conn.socket.send(dp)
                }
            } catch (_: Exception) {}
        }
    }

    private suspend fun readUpstreamUdpLoop(conn: UdpConn) {
        val rbuf = ByteArray(4096)
        val idleLimitMs = if (conn.defaultServerPort == 53) 10_000L else 45_000L
        try {
            while (active.get() && !conn.closed) {
                val dp = DatagramPacket(rbuf, rbuf.size)
                try {
                    conn.socket.receive(dp)
                } catch (_: java.net.SocketTimeoutException) {
                    if (System.currentTimeMillis() - conn.lastActivityMs >= idleLimitMs) break
                    continue
                }
                if (dp.length <= 0) continue
                conn.lastActivityMs = System.currentTimeMillis()
                val respData = dp.data.copyOfRange(dp.offset, dp.offset + dp.length)

                val rawAddr = dp.address
                val replyIp: ByteArray = when {
                    rawAddr is Inet4Address -> rawAddr.address
                    rawAddr != null && rawAddr.address.size == 16 -> rawAddr.address.copyOfRange(12, 16)
                    else -> conn.defaultServerIp
                }
                val replyPort = if (dp.port > 0) dp.port else conn.defaultServerPort

                if (!udpCaptured.get() && (replyPort == WEPLAY_UDP_PORT || containsAscii(respData, "wpdid_"))) {
                    inspectUdpWpdidPacket(formatIp(replyIp), replyPort, respData)
                }

                sendUdpToTun(conn, replyIp, replyPort, respData)
            }
        } catch (_: Exception) {
        } finally {
            closeUdpConn(conn.clientPort)
        }
    }

    private fun sendUdpToTun(conn: UdpConn, fromServerIp: ByteArray, fromServerPort: Int, payload: ByteArray) {
        val out = tunOut ?: return
        val ipHdrLen = 20
        val udpHdrLen = 8
        val totalLen = ipHdrLen + udpHdrLen + payload.size
        val pkt = ByteArray(totalLen)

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
        pkt[9] = 17 // UDP
        System.arraycopy(fromServerIp, 0, pkt, 12, 4)
        System.arraycopy(conn.clientIp, 0, pkt, 16, 4)
        val ipSum = computeChecksum(pkt, 0, ipHdrLen)
        pkt[10] = ((ipSum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        val u = ipHdrLen
        val udpLen = udpHdrLen + payload.size
        pkt[u] = ((fromServerPort ushr 8) and 0xFF).toByte()
        pkt[u + 1] = (fromServerPort and 0xFF).toByte()
        pkt[u + 2] = ((conn.clientPort ushr 8) and 0xFF).toByte()
        pkt[u + 3] = (conn.clientPort and 0xFF).toByte()
        pkt[u + 4] = ((udpLen ushr 8) and 0xFF).toByte()
        pkt[u + 5] = (udpLen and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, u + udpHdrLen, payload.size)

        val udpSum = computeL4Checksum(pkt, u, udpLen, fromServerIp, conn.clientIp, proto = 17)
        val finalSum = if (udpSum == 0) 0xFFFF else udpSum
        pkt[u + 6] = ((finalSum ushr 8) and 0xFF).toByte()
        pkt[u + 7] = (finalSum and 0xFF).toByte()

        synchronized(tunWriteLock) {
            try {
                out.write(pkt)
            } catch (_: Exception) {}
        }
    }

    private fun closeUdpConn(clientPort: Int) {
        val c = udpConns.remove(clientPort) ?: return
        c.closed = true
        c.readerJob?.cancel()
        try { c.socket.close() } catch (_: Exception) {}
    }

    private fun formatIp(ip: ByteArray): String {
        return "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
    }

    private fun containsAscii(data: ByteArray, needle: String): Boolean {
        val nBytes = needle.toByteArray(Charsets.US_ASCII)
        if (nBytes.isEmpty() || data.size < nBytes.size) return false
        outer@ for (i in 0..(data.size - nBytes.size)) {
            for (j in nBytes.indices) {
                if (data[i + j] != nBytes[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun indexOfAscii(data: ByteArray, needle: String): Int {
        val nBytes = needle.toByteArray(Charsets.US_ASCII)
        if (nBytes.isEmpty() || data.size < nBytes.size) return -1
        outer@ for (i in 0..(data.size - nBytes.size)) {
            for (j in nBytes.indices) {
                if (data[i + j] != nBytes[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun inspectUdpWpdidPacket(dstIpStr: String, dstPort: Int, payload: ByteArray) {
        val wIdx = indexOfAscii(payload, "wpdid_")
        if (wIdx < 0) return
        if (!udpCaptured.compareAndSet(false, true)) return

        // Exact protobuf length-prefixed WPDID extraction (avoids trailing varint bytes like "08 P")
        var wpdidVal: String? = null
        if (wIdx >= 1) {
            val declaredLen = payload[wIdx - 1].toInt() and 0xFF
            if (declaredLen in 20..240 && wIdx + declaredLen <= payload.size) {
                var allPrintable = true
                for (k in wIdx until wIdx + declaredLen) {
                    val b = payload[k].toInt() and 0xFF
                    if (b < 33 || b > 126) { allPrintable = false; break }
                }
                if (allPrintable) {
                    wpdidVal = String(payload, wIdx, declaredLen, Charsets.US_ASCII)
                }
            }
        }

        val sbFull = StringBuilder(payload.size)
        var lastWasSpace = false
        for (bRaw in payload) {
            val b = bRaw.toInt() and 0xFF
            if (b in 32..126) {
                sbFull.append(b.toChar())
                lastWasSpace = false
            } else {
                if (!lastWasSpace && sbFull.isNotEmpty()) {
                    sbFull.append(' ')
                    lastWasSpace = true
                }
            }
        }
        val fullReadable = sbFull.toString().trim()

        if (wpdidVal == null) {
            val m = Regex("wpdid_[A-Za-z0-9+/_\\-]+={0,2}").find(fullReadable)
            wpdidVal = m?.value ?: "not-parsed"
        }

        val hexMatch = Regex("(?<![0-9a-fA-F])([0-9a-fA-F]{32})(?![0-9a-fA-F])").find(fullReadable)
        val hexToken = hexMatch?.groupValues?.get(1) ?: ""

        val fullSegment = if (hexToken.isNotEmpty()) {
            val sPos = fullReadable.indexOf(hexToken)
            val ePos = fullReadable.indexOf(wpdidVal)
            if (sPos >= 0 && ePos > sPos) {
                fullReadable.substring(sPos, ePos + wpdidVal.length)
            } else {
                fullReadable
            }
        } else {
            fullReadable
        }

        WidgetPrefs.saveLastUdpCapture(this, hexToken, wpdidVal, fullSegment)
        CaptureStateBus.setUdpFullString(fullSegment)

        BotLogBus.log("UDP CAPTURED ✓ ($dstIpStr:$dstPort | ${payload.size}B)")
        if (hexToken.isNotEmpty()) {
            BotLogBus.log("UDP Secret/Hex: $hexToken")
        }
        BotLogBus.log("UDP WPDID: $wpdidVal")
        BotLogBus.log("UDP Full String: $fullSegment")

        if (crazyCaptured.get()) {
            shutdownJob?.cancel()
            shutdownJob = svcScope.launch {
                delay(450L)
                stopCapture(resetIfNotSuccess = false)
            }
        } else {
            CaptureStateBus.set(CaptureUiState.Listening("UDP Captured ✓ — Now enter Crazy Alpaca once..."))
        }
    }

    private fun onCrazyCredentialsCaptured(uid: Long, secret: String, serverIpStr: String) {
        if (!crazyCaptured.compareAndSet(false, true)) return

        val prev = BotConfig.load(this)
        val liveWsUrl = if (serverIpStr.isNotBlank()) "ws://$serverIpStr:$CRAZY_TCP_PORT/ws" else prev.wsUrl
        prev.copy(
            wsUrl = liveWsUrl,
            isTrioMode = false,
            leaderUid = uid,
            leaderSecret = secret
        ).save(this)

        val udpDone = udpCaptured.get()
        if (udpDone) {
            BotLogBus.log("Setup Complete ✓ Solo UID $uid + UDP saved — VPN off")
        } else {
            BotLogBus.log("Setup Complete ✓ Solo UID $uid saved (UDP not seen — close WePlay from Recents before setup to capture UDP)")
        }
        CaptureStateBus.set(CaptureUiState.Success(uid, secret))

        shutdownJob?.cancel()
        shutdownJob = svcScope.launch {
            delay(if (udpDone) 550L else 2_000L)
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

        val tcpSum = computeL4Checksum(pkt, t, tcpHdrLen + payLen, conn.serverIp, conn.clientIp, proto = 6)
        pkt[t + 16] = ((tcpSum ushr 8) and 0xFF).toByte()
        pkt[t + 17] = (tcpSum and 0xFF).toByte()

        synchronized(tunWriteLock) {
            try {
                out.write(pkt)
            } catch (_: Exception) {}
        }
    }

    private fun closeConn(flowKey: TcpFlowKey) {
        val c = conns.remove(flowKey) ?: return
        c.closed = true
        c.toServer.close()
        c.writerJob?.cancel()
        c.readerJob?.cancel()
        try { c.socket?.close() } catch (_: Exception) {}
        c.socket = null
    }

    private fun teardownTunnelOnly() {
        active.set(false)
        shutdownJob?.cancel(); shutdownJob = null
        hintJob?.cancel(); hintJob = null
        timeoutJob?.cancel(); timeoutJob = null
        readerJob?.cancel(); readerJob = null

        val keys = conns.keys.toList()
        for (k in keys) closeConn(k)
        val uKeys = udpConns.keys.toList()
        for (uk in uKeys) closeUdpConn(uk)

        try { tunOut?.close() } catch (_: Exception) {}
        tunOut = null
        try { tunPfd?.close() } catch (_: Exception) {}
        tunPfd = null
    }

    private fun stopCapture(resetIfNotSuccess: Boolean) {
        teardownTunnelOnly()

        if (resetIfNotSuccess && !crazyCaptured.get()) {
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

    private fun computeL4Checksum(pkt: ByteArray, l4Off: Int, l4Len: Int, srcIp: ByteArray, dstIp: ByteArray, proto: Int): Int {
        var sum = 0L
        sum += (((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)).toLong()
        sum += (((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)).toLong()
        sum += (((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)).toLong()
        sum += (((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)).toLong()
        sum += proto.toLong()
        sum += l4Len.toLong()

        var i = l4Off
        val end = l4Off + l4Len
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

        try {
            val root = JSONObject(text)
            val param = root.optJSONObject("param") ?: root
            val sec = param.optString("secret", "").trim()
            val uid = param.optLong("uid", 0L)
            if (uid > 10_000L && sec.length >= 8) {
                return uid to sec
            }
        } catch (_: Exception) {}

        val jsm = jsonSecretRegex.find(text)
        val jum = jsonUidRegex.find(text)
        if (jsm != null && jum != null) {
            val sec = jsm.groupValues[1].trim()
            val uid = jum.groupValues[1].toLongOrNull() ?: 0L
            if (uid > 10_000L && sec.length >= 8) return uid to sec
        }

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
