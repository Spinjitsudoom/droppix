package com.droppix.app.decode

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.droppix.app.stats.StatsSink

// Hardware H.264 decode straight onto a Surface. SPS/PPS arrive in-band, so we
// configure with only width/height and let the codec sync on the first IDR.
class VideoDecoder(surface: Surface, width: Int, height: Int,
                   private val stats: StatsSink? = null) {
    private companion object { const val TAG = "droppix" }

    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    @Volatile private var released = false
    // ptsUs -> submit SystemClock ns. Written by submit(), read by the output thread.
    private val submitNs = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    // Decoded pictures are collected on their own thread. They used to be collected only inside
    // submit(), right after queueing the next input, so a picture still decoding at that moment
    // sat in the codec until the NEXT frame arrived. The PC sends frames only when the screen
    // changes, so on a still desktop the tablet stayed one update behind (the last keystroke or
    // click not shown) indefinitely.
    private val outputThread = Thread({ drainOutput() }, "droppix-decode-out").apply { isDaemon = true }

    // Set by StreamActivity to ask the host for an IDR. Dropping a NAL breaks the decoder's
    // reference chain, so without this the picture stays corrupt until the host's next
    // scheduled keyframe (gop = fps*2, i.e. up to ~2s).
    var onNeedKeyframe: (() -> Unit)? = null
    private var lastRequestMs = 0L

    // Rate-limited: a burst of drops must not turn the stream all-intra.
    private fun requestKeyframe() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRequestMs < 500) return
        lastRequestMs = now
        onNeedKeyframe?.invoke()
    }

    init {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        // Ask for frames to come out as soon as they are decoded. The stream has no B-frames, but
        // it doesn't say so in a way decoders trust, so many hold a few frames back for
        // reordering: on a still desktop the last 2-3 updates then never appear (measured: the
        // Redmi's MediaTek decoder held 3). Android 11+ has a standard key; before that each
        // vendor has its own (the same set Moonlight uses). Unknown keys are ignored.
        if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        fmt.setInteger("vdec-lowlatency", 1)                               // MediaTek
        fmt.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)       // Qualcomm
        fmt.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
        fmt.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)         // Samsung Exynos
        fmt.setInteger("vendor.low-latency.enable", 1)                     // Amlogic
        // Generously size input buffers so a large IDR (with in-band SPS/PPS)
        // can't overflow the default allocation on conservative OEM decoders.
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 1024 * 1024))
        try {
            codec.configure(fmt, surface, null, 0)
            codec.start()
            outputThread.start()
        } catch (e: Exception) {
            // Hardware decoder instances are scarce (few on a Nexus 10); a leaked one makes
            // every later create fail until the process dies.
            codec.release()
            throw e
        }
    }

    @Synchronized
    fun submit(nal: ByteArray, ptsUs: Long) {
        if (released) return
        try {
            val inIndex = codec.dequeueInputBuffer(100_000)  // wait up to 100ms
            if (inIndex >= 0) {
                val buf = codec.getInputBuffer(inIndex)!!
                buf.clear()
                if (nal.size > buf.capacity()) {
                    // Don't crash on an oversized NAL; queue an empty buffer to keep
                    // the index accounted for and log so a frozen stream is diagnosable.
                    Log.w(TAG, "NAL ${nal.size}B exceeds input buffer ${buf.capacity()}B; dropping")
                    codec.queueInputBuffer(inIndex, 0, 0, ptsUs, 0)
                    requestKeyframe()
                } else {
                    buf.put(nal)
                    if (stats != null) submitNs[ptsUs] = SystemClock.elapsedRealtimeNanos()
                    codec.queueInputBuffer(inIndex, 0, nal.size, ptsUs, 0)
                }
            } else {
                Log.w(TAG, "no input buffer available; dropping ${nal.size}B NAL")
                requestKeyframe()
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "decoder submit failed: ${e.message}")
            requestKeyframe()
        }
    }

    private fun drainOutput() {
        val info = MediaCodec.BufferInfo()
        while (!released) {
            val outIndex = try { codec.dequeueOutputBuffer(info, 10_000) }   // 10 ms, then recheck
                           catch (e: IllegalStateException) {
                               if (released) return
                               Thread.sleep(10); continue   // never spin on a codec in error
                           }
            if (outIndex < 0) continue   // timeout, or format/buffers changed (nothing to render)
            if (stats != null) {
                val t0 = submitNs.remove(info.presentationTimeUs)
                if (t0 != null) {
                    stats.decodeLagMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0
                }
                if (submitNs.size > 240) submitNs.clear()  // safety bound
            }
            try { codec.releaseOutputBuffer(outIndex, true) }   // render to the surface
            catch (e: IllegalStateException) { if (released) return }
        }
    }

    @Synchronized
    fun release() {
        if (released) return   // the stream thread and stopStreaming() can both release
        released = true
        // The output thread wakes within its 10 ms dequeue timeout; stop it before the codec.
        if (Thread.currentThread() !== outputThread) try { outputThread.join(500) } catch (_: InterruptedException) {}
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
        submitNs.clear()
    }
}
