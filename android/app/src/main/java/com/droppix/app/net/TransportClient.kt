package com.droppix.app.net

import com.droppix.app.protocol.MessageParser
import com.droppix.app.protocol.MsgType
import com.droppix.app.protocol.Protocol
import com.droppix.app.stats.RateMeter
import com.droppix.app.stats.StatsSink
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket

interface StreamListener {
    fun onConfig(config: Protocol.Config)
    fun onVideo(video: Protocol.Video)
    fun onAudio(pcm: ByteArray) {}
    fun onOverlay(show: Boolean) {}
}

class TransportClient {
    private val sendLock = Any()
    @Volatile private var out: java.io.OutputStream? = null
    // app->host sends originate on the UI thread (touch, orientation); socket I/O there
    // throws NetworkOnMainThreadException. Serialize every send onto one background thread.
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "droppix-send").apply { isDaemon = true }
    }
    fun close() { sender.shutdown() }

    private fun longToBytes(x: Long) = ByteArray(8) { i -> (x ushr (56 - i * 8)).toByte() }
    private fun bytesToLong(b: ByteArray): Long {
        var x = 0L; for (i in 0 until 8) x = (x shl 8) or (b[i].toLong() and 0xFF); return x
    }

    // Thread-safe: called from the UI thread while run() reads on the net thread.
    fun sendTouch(contacts: List<com.droppix.app.protocol.Contact>) {
        val o = out ?: return
        val msg = Protocol.encodeMessage(MsgType.TOUCH, Protocol.encodeTouch(contacts))
        submitSend(o, msg)
    }

    fun sendOrientation(code: Int) {
        val o = out ?: return
        val msg = Protocol.encodeMessage(MsgType.ORIENTATION, Protocol.encodeOrientation(code))
        submitSend(o, msg)
    }

    // Thread-safe: called from the UI thread while run() reads on the net thread.
    fun sendScroll(dx: Int, dy: Int, x: Int, y: Int) {
        val o = out ?: return
        val msg = Protocol.encodeMessage(MsgType.SCROLL, Protocol.encodeScroll(dx, dy, x, y))
        submitSend(o, msg)
    }

    fun sendMouseButton(button: Int, action: Int, x: Int, y: Int) {
        val o = out ?: return
        val msg = Protocol.encodeMessage(MsgType.MOUSE_BUTTON, Protocol.encodeMouseButton(button, action, x, y))
        submitSend(o, msg)
    }

    fun sendKey(keycode: Int, action: Int) {
        val o = out ?: return
        val msg = Protocol.encodeMessage(MsgType.KEY, Protocol.encodeKey(keycode, action))
        submitSend(o, msg)
    }

    // Change fps / bitrate / audio on the RUNNING session. The host reopens its encoder and
    // resends CONFIG, so the change lands without a reconnect.
    fun sendStreamParams(fps: Int, bitrateKbps: Int, audioWanted: Boolean) {
        val o = out ?: return
        submitSend(o, Protocol.encodeMessage(MsgType.STREAM_PARAMS,
            Protocol.encodeStreamParams(fps, bitrateKbps, if (audioWanted) 1 else 0)))
    }

    // Ask the host for an immediate IDR after we had to drop a NAL: the reference chain is
    // broken, so every later delta decodes into garbage until a keyframe arrives.
    fun sendKeyframeRequest() {
        val o = out ?: return
        submitSend(o, Protocol.encodeMessage(MsgType.KEYFRAME_REQUEST, ByteArray(0)))
    }

    /**
     * Tell the host this is a deliberate disconnect, and wait for it to actually leave.
     *
     * Unlike every other send this one cannot be fire-and-forget: the caller tears the
     * session down immediately afterwards, and a BYE still queued on the sender would die
     * with the socket. The host would then see an ordinary dropped link, assume the tablet
     * is coming back, and keep the monitor alive — over USB it would even re-run the
     * accessory handshake and relaunch the app the user just left.
     *
     * `sender` is single-threaded, so draining a no-op behind the write proves the BYE went
     * out. Blocks briefly — call it off the UI thread.
     */
    fun sendBye() {
        val o = out ?: return
        submitSend(o, Protocol.encodeMessage(MsgType.BYE, ByteArray(0)))
        try {
            sender.submit { }.get(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) { /* best effort — we are disconnecting either way */ }
    }

    fun sendPen(x: Int, y: Int, pressure: Int, flags: Int) {
        val o = out ?: return
        val msg = Protocol.encodeMessage(MsgType.PEN, Protocol.encodePen(x, y, pressure, flags))
        submitSend(o, msg)
    }

    // Encode on the caller; write on the background sender so UI-thread callers don't
    // hit NetworkOnMainThreadException. sendLock still serializes against net-thread writes.
    private fun submitSend(o: java.io.OutputStream, msg: ByteArray) {
        try {
            sender.execute {
                synchronized(sendLock) {
                    try { o.write(msg); o.flush() } catch (_: Exception) { /* dropped; loop will close */ }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { /* sender shut down */ }
    }

    // Wi-Fi/localhost path: open a TLS socket (pinning the host cert for non-localhost), then
    // run the protocol over its streams.
    fun run(host: String, port: Int, width: Int, height: Int, density: Int,
            fps: Int, audioWanted: Int, orientationCode: Int, bitrateKbps: Int,
            wallCol: Int, wallRow: Int,
            listener: StreamListener, isRunning: () -> Boolean,
            stats: StatsSink? = null, pingIntervalMs: Long = 1000,
            name: String = "", id: String = "", tlsTrust: TlsTrust, silenceTimeoutMs: Long = 0) {
        var serverCert: X509Certificate? = null
        val socket = tlsTrust.socketFactory { cert -> serverCert = cert }.createSocket() as SSLSocket
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 5000)
            socket.soTimeout = 5000  // a host that accepts but never answers must not hang us
            socket.startHandshake()

            if (host != "127.0.0.1") {
                val cert = serverCert ?: throw java.io.IOException("no server certificate captured")
                val fp = certFingerprint(cert)
                val pinned = tlsTrust.pinnedFp(host)
                when {
                    pinned == null -> throw NotPairedException(host)
                    pinned != fp -> throw CertChangedException(host)
                }
            }

            socket.soTimeout = 1000  // periodic wakeups so isRunning() is checked
            runOverChannel(socket.getInputStream(), socket.getOutputStream(),
                width, height, density, fps, audioWanted, orientationCode, bitrateKbps,
                wallCol, wallRow,
                listener, isRunning, stats, pingIntervalMs, name, id, silenceTimeoutMs = silenceTimeoutMs)
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    // Transport-agnostic protocol loop: sends HELLO, then reads CONFIG/VIDEO/AUDIO/OVERLAY and
    // answers PING while isRunning(). Used over a TLS socket (run) or a USB-accessory FD (AOA).
    // The caller owns `input`/`output` and closes them; this only nulls `out` on exit.
    fun runOverChannel(input: InputStream, output: OutputStream, width: Int, height: Int, density: Int,
                       fps: Int, audioWanted: Int, orientationCode: Int, bitrateKbps: Int,
                       wallCol: Int, wallRow: Int,
                       listener: StreamListener, isRunning: () -> Boolean,
                       stats: StatsSink? = null, pingIntervalMs: Long = 1000,
                       name: String = "", id: String = "", configTimeoutMs: Long = 0,
                       silenceTimeoutMs: Long = 0) {
        val helloAt = System.currentTimeMillis()
        // Shared with the watchdog thread.
        val gotConfig = java.util.concurrent.atomic.AtomicBoolean(false)
        val lastRxMs = java.util.concurrent.atomic.AtomicLong(helloAt)
        val stallReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
        // Why this session is stuck, or null:
        //  - no CONFIG long after the HELLO: over USB this reader may have opened in the middle
        //    of one of the PC's messages and be waiting on a length that is really picture data;
        //  - nothing at all from the PC while streaming: it died or vanished (the PC pings or
        //    answers our pings every second, so a live one is never quiet this long).
        // A fresh open re-sends HELLO, which the PC answers with a new session.
        fun stalled(nowMs: Long): String? = when {
            configTimeoutMs > 0 && !gotConfig.get() && nowMs - helloAt > configTimeoutMs ->
                "no CONFIG within $configTimeoutMs ms"
            silenceTimeoutMs > 0 && gotConfig.get() && nowMs - lastRxMs.get() > silenceTimeoutMs ->
                "nothing from the PC for $silenceTimeoutMs ms"
            else -> null
        }
        // A USB accessory read has no timeout, so the loop below can't notice a stall itself
        // while blocked: this closes the input, which wakes the read.
        val watchdog = if (configTimeoutMs > 0 || silenceTimeoutMs > 0) Thread({
            try {
                while (true) {
                    Thread.sleep(250)
                    val why = stalled(System.currentTimeMillis()) ?: continue
                    stallReason.set(why)
                    try { input.close() } catch (_: Exception) {}
                    break
                }
            } catch (_: InterruptedException) { /* session over */ }
        }, "droppix-watchdog").apply { isDaemon = true; start() } else null
        try {
            out = output
            synchronized(sendLock) {
                output.write(Protocol.encodeMessage(MsgType.HELLO,
                    Protocol.encodeHello(Protocol.VERSION, width, height, density, name, id,
                        fps, audioWanted, orientationCode, bitrateKbps, wallCol, wallRow)))
                output.flush()
            }

            val parser = MessageParser()
            val chunk = ByteArray(65536)
            val frameRate = RateMeter(1000)
            var lastPing = 0L
            while (isRunning()) {
                val nowMs = System.currentTimeMillis()
                // No CONFIG yet, long after the HELLO: over USB this reader may have opened in
                // the middle of one of the PC's messages and be waiting on a length that is
                // really picture data. End the session; a fresh open re-sends HELLO, which the
                // PC answers with a new session (see the host's client_restarted()).
                stalled(nowMs)?.let { throw java.io.IOException(it) }
                if (stats != null && nowMs - lastPing >= pingIntervalMs) {
                    synchronized(sendLock) {
                        output.write(Protocol.encodeMessage(MsgType.PING, longToBytes(System.nanoTime())))
                        output.flush()
                    }
                    lastPing = nowMs
                }
                val n = try { input.read(chunk) } catch (e: java.net.SocketTimeoutException) { 0 }
                          catch (e: java.io.IOException) { throw stallReason.get()?.let { java.io.IOException(it) } ?: e }
                if (n > 0) {
                    lastRxMs.set(System.currentTimeMillis())
                    parser.feed(chunk, n)
                    var msg = parser.next()
                    while (msg != null) {
                        when (msg.type) {
                            MsgType.CONFIG -> Protocol.decodeConfig(msg.body)?.let {
                                gotConfig.set(true)
                                listener.onConfig(it)
                            }
                            MsgType.VIDEO -> {
                                Protocol.decodeVideo(msg.body)?.let(listener::onVideo)
                                if (stats != null) {
                                    frameRate.mark(System.currentTimeMillis())
                                    stats.fps = frameRate.ratePerSec(System.currentTimeMillis())
                                }
                            }
                            MsgType.PING -> {
                                val pong = Protocol.encodeMessage(MsgType.PONG, msg.body)
                                synchronized(sendLock) { output.write(pong); output.flush() }
                            }
                            MsgType.PONG -> if (stats != null && msg.body.size >= 8) {
                                stats.rttMs = (System.nanoTime() - bytesToLong(msg.body)) / 1_000_000.0
                            }
                            MsgType.AUDIO -> listener.onAudio(msg.body)
                            MsgType.OVERLAY -> listener.onOverlay(msg.body.isNotEmpty() && msg.body[0].toInt() != 0)
                            MsgType.BYE -> return
                            else -> { /* ignore */ }
                        }
                        msg = parser.next()
                    }
                } else if (n < 0) {
                    return  // peer closed
                }
            }
        } finally {
            out = null
            watchdog?.interrupt()
        }
    }
}
