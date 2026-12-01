package com.droppix.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import com.droppix.app.R
import com.droppix.app.audio.AudioPlayer
import com.droppix.app.decode.VideoDecoder
import com.droppix.app.net.CertChangedException
import com.droppix.app.net.DeviceIdentity
import com.droppix.app.net.StreamListener
import com.droppix.app.net.TlsTrust
import com.droppix.app.net.TransportClient
import com.droppix.app.protocol.Protocol
import com.droppix.app.stats.StatsSink
import kotlin.concurrent.thread

class StreamActivity : Activity(), GlDisplayView.SurfaceListener {
    companion object {
        private const val TAG = "droppix"
        // Over USB a session that has not started within this long is treated as stuck and
        // reopened (see TransportClient.runOverChannel). The PC normally answers a HELLO with
        // CONFIG in 1-3 s (building its virtual screen); USB needs no approval step.
        private const val AOA_CONFIG_TIMEOUT_MS = 8_000L
        // A streaming PC is never quiet this long (it pings, and answers our pings, every
        // second); past it the PC is gone, and the session is ended and retried.
        private const val SILENCE_TIMEOUT_MS = 6_000L
        private val aoaInstances = java.util.concurrent.atomic.AtomicInteger(0)
        // An accessory can only be opened once; ConnectActivity must not start a second stream
        // screen for it while one (e.g. the system-launched one, in its own task) exists.
        val aoaSessionActive: Boolean get() = aoaInstances.get() > 0
        // The user pressed Disconnect on a USB session. The accessory usually stays attached, so
        // the connect screen must not adopt it again (that relaunched the session just ended).
        // Cleared by a fresh attach (a stream screen started for an accessory) or the USB button.
        @Volatile var aoaUserDisconnected = false
    }

    private val host by lazy { intent.getStringExtra("host") ?: "127.0.0.1" }
    private val port by lazy { intent.getIntExtra("port", 27000) }
    // Set only when the system launched us from a USB_ACCESSORY_ATTACHED intent => stream over AOA.
    private val aoaAccessory: UsbAccessory? by lazy {
        intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
    }

    // Run flag of the CURRENT session. Each session gets its own, so a previous network thread
    // still stuck in I/O after stopStreaming() gave up on it cannot keep looping into (or
    // clear the fields of) the session that replaced it.
    @Volatile private var live: AtomicBoolean? = null
    // The AOA read stream, so stopStreaming() can close it: an accessory read has no timeout
    // and the host sends nothing on a static silent screen. Closing the FileInputStream
    // signals the blocked reader.
    @Volatile private var aoaIn: FileInputStream? = null
    @Volatile private var orientationMode = com.droppix.app.settings.OrientationMode.AUTO
    @Volatile private var localOverlayWanted = false

    // Live quick-toggles from the floating menu. Both take effect on the running stream with
    // no renegotiation: audio gates PLAYBACK of received PCM, touch gates FORWARDING of input.
    //
    // `audioEnabled` mirrors the persisted AppSettings.audio rather than standing apart from
    // it: the floating menu's Audio button and the settings panel's Audio switch are the same
    // setting, and previously each kept its own state, so one would read "on" while the other
    // read "off". The gate stays local so muting is instant, but every change is also written
    // through to the setting and pushed to the host, which then stops capturing instead of
    // sending PCM we throw away.
    @Volatile private var audioEnabled = true
    @Volatile private var touchEnabled = true

    private val settingsStore by lazy { com.droppix.app.settings.SettingsStore(this) }

    /**
     * In-stream settings overlay. Display params apply to the running stream immediately;
     * negotiated params (resolution/fps/quality/audio) restart the session in place, without
     * ever leaving this screen.
     */
    // Built on first use, but held nullably rather than by `lazy` so that code which only
    // wants to nudge an already-open panel can do so without constructing one.
    private var openedSettingsPanel: StreamSettingsPanel? = null

    private val settingsPanel: StreamSettingsPanel
        get() = openedSettingsPanel ?: StreamSettingsPanel(
            activity = this,
            store = settingsStore,
            applyLive = { s -> applyDisplaySettings(s) },
            applyStreamParams = { s ->
                // The panel owns the persisted value; keep the local playback gate (and so
                // the floating menu's label) in step with it.
                audioEnabled = s.audio
                if (!s.audio) audioPlayer?.flush()
                client?.sendStreamParams(s.fps, s.bitrateKbps, s.audio)
            },
            reconnect = { restartSession() },
        ).also { openedSettingsPanel = it }

    /**
     * Floating action menu: a single button that expands to the actions worth reaching
     * mid-stream. Every one of them applies to the LIVE stream.
     */
    private fun wireFloatingMenu() {
        val actions = findViewById<View>(R.id.fab_actions)
        val fab = findViewById<ImageButton>(R.id.fab_main)
        val audioBtn = findViewById<Button>(R.id.act_audio)
        val touchBtn = findViewById<Button>(R.id.act_touch)

        // Start from the persisted setting, not from an assumed "on" — otherwise the button
        // claims audio is on for a session that never negotiated it.
        audioEnabled = settingsStore.load().audio

        fun refresh() {
            audioBtn.text = if (audioEnabled) "Audio: on" else "Audio: off"
            touchBtn.text = if (touchEnabled) "Touch: on" else "Touch: off"
        }
        fun collapse() {
            actions.visibility = View.GONE
            fab.setImageResource(R.drawable.ic_menu)
            fab.contentDescription = "Menu"
        }
        refresh()

        fab.setOnClickListener {
            if (actions.visibility == View.VISIBLE) collapse()
            else {
                refresh()
                actions.visibility = View.VISIBLE
                fab.setImageResource(R.drawable.ic_close)
                fab.contentDescription = "Close menu"
            }
        }
        findViewById<Button>(R.id.act_settings).setOnClickListener {
            collapse()
            settingsPanel.toggle()
        }
        findViewById<Button>(R.id.act_keyboard).setOnClickListener {
            collapse()
            toggleSoftKeyboard()
        }
        audioBtn.setOnClickListener {
            // Instant locally (stop feeding the player), then written through to the setting
            // and pushed to the host so the settings panel agrees and the host stops sending.
            // No renegotiation, no stream interruption.
            setAudioEnabled(!audioEnabled)
            refresh()
        }
        touchBtn.setOnClickListener {
            // Instant: stop forwarding input, so the screen can be handled without driving
            // the desktop.
            touchEnabled = !touchEnabled
            refresh()
        }
        findViewById<Button>(R.id.act_disconnect).setOnClickListener {
            collapse()
            disconnect()
        }
    }

    /**
     * Turn audio on or off from the floating menu.
     *
     * The floating button and the settings panel's Audio switch are one setting with two
     * controls, so this writes through to the store — the panel re-seeds from it every time
     * it opens, which is what keeps the two in agreement.
     */
    private fun setAudioEnabled(on: Boolean) {
        audioEnabled = on
        if (!on) audioPlayer?.flush()
        val s = settingsStore.load().copy(audio = on)
        settingsStore.save(s)
        client?.sendStreamParams(s.fps, s.bitrateKbps, on)
        // The floating button sits above the panel, so it stays tappable while the panel is
        // open — re-seed it rather than leaving its switch showing the previous value.
        openedSettingsPanel?.refreshFromStore()
    }

    /**
     * End the session on purpose and go back to the connect screen.
     *
     * Just leaving the Activity is not enough: the host cannot tell a deliberate exit from a
     * dropped link, so it keeps the monitor and waits — and over USB it re-runs the accessory
     * handshake, which relaunches this app and reconnects the session the user just ended.
     * BYE says "I am done", and the host tears the monitor down.
     *
     * Sent off the UI thread because sendBye() waits for the write to leave, and stopping the
     * session joins the net thread.
     */
    private fun disconnect() {
        if (aoaAccessory != null) aoaUserDisconnected = true
        val c = client
        thread(name = "droppix-bye") {
            try { c?.sendBye() } catch (_: Exception) { /* going away regardless */ }
            runOnUiThread { finish() }
        }
    }

    /** Push display-only settings onto the live view. No protocol involvement. */
    private fun applyDisplaySettings(s: com.droppix.app.settings.AppSettings) {
        surfaceView.flipHorizontal = s.flipHorizontal
        surfaceView.brightness = s.brightness
        surfaceView.contrast = s.contrast
        localOverlayWanted = s.showOverlay
        overlay.visibility = if (s.showOverlay) View.VISIBLE else View.GONE
        val changed = s.orientation != orientationMode
        orientationMode = s.orientation
        requestedOrientation = s.orientation.activityOrientation
        // Picked mid-stream: tell the host now, so it rebuilds its monitor in the new shape.
        if (changed) { seedOrientation(); client?.sendOrientation(orientationMapper.currentCode()) }
    }

    /**
     * Start the orientation mapper from the chosen mode: a fixed mode IS the answer (without
     * waiting for Android to finish rotating); AUTO and LOCKED take the display's rotation now.
     */
    private fun seedOrientation() {
        @Suppress("DEPRECATION")
        val rotation = orientationMode.displayRotation(naturalIsPortrait())
            ?: windowManager.defaultDisplay.rotation
        orientationMapper.seedFromDisplayRotation(rotation)
    }

    /**
     * Re-negotiate the session in place: resolution/fps/quality/audio travel in HELLO, so the
     * host can only honour a change on a new session. startStreaming() re-reads settings, so
     * stopping and starting is all that is required — and the Activity is never left, unlike
     * the old trip through SettingsActivity.
     */
    private fun restartSession() {
        stopStreaming()
        if (surface != null) startStreaming()
    }
    @Volatile private var surface: Surface? = null
    private var netThread: Thread? = null
    @Volatile private var decoder: VideoDecoder? = null
    @Volatile private var client: TransportClient? = null
    @Volatile private var audioPlayer: AudioPlayer? = null
    private lateinit var surfaceView: GlDisplayView
    private var imeShown = false

    // Auto-orientation: the Activity follows the sensor (manifest fullSensor) so Android
    // rotates the display naturally. We detect the physical orientation and report it; on
    // a portrait<->landscape change the host restreams at swapped dims and we reconnect,
    // so the SurfaceView then matches the new (portrait/landscape) CONFIG size.
    // Built lazily so the display is available: a phone is portrait-natural, a tablet
    // landscape-natural, and the sensor angle means opposite things on the two.
    private val orientationMapper by lazy { OrientationMapper(naturalIsPortrait = naturalIsPortrait()) }

    /**
     * Is this device's NATURAL orientation (rotation 0) portrait?
     *
     * Compare the current shape against the current rotation: at ROTATION_0/180 the device
     * is in its natural shape, at 90/270 it is turned a quarter from it.
     */
    private fun naturalIsPortrait(): Boolean {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") val display = windowManager.defaultDisplay
        @Suppress("DEPRECATION") display.getRealMetrics(m)
        val tallNow = m.heightPixels >= m.widthPixels
        @Suppress("DEPRECATION") val rot = display.rotation
        val quarterTurned = rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270
        return if (quarterTurned) !tallNow else tallNow
    }
    private var orientationListener: OrientationEventListener? = null

    private val stats = StatsSink()
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var overlay: TextView
    private val overlayTick = object : Runnable {
        override fun run() {
            overlay.text = String.format(
                "RTT %.0f ms  |  fps %.0f  |  decode %.0f ms",
                stats.rttMs, stats.fps, stats.decodeLagMs)
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (aoaAccessory != null) { aoaInstances.incrementAndGet(); aoaCounted = true; aoaUserDisconnected = false }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_stream)
        // Don't let the IME resize/pan the window when it appears: the surface is a fixed-size
        // video sink, not scrollable content.
        // STATE_ALWAYS_HIDDEN: the surface is a text editor (for the keyboard button), and on a
        // large screen an unset state makes Android pop the IME open on every focus, covering
        // half the stream so touches there typed instead of reaching the PC. The keyboard
        // button's explicit showSoftInput still opens it.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        surfaceView = findViewById(R.id.surface)
        // In-stream entry point to Settings. Must be a real overlay View (topmost FrameLayout
        // child) rather than a long-press on the surface: GlDisplayView.onTouchEvent
        // consumes MotionEvents without calling super, so View long-press detection never runs.
        wireFloatingMenu()
        overlay = findViewById(R.id.overlay)
        overlay.visibility = View.GONE   // shown only if the host asks (Settings → performance overlay)
        applyImmersive()
        // Android drops the hide flags in some cases (e.g. around the soft keyboard) without a
        // window-focus change, so onWindowFocusChanged never re-applies them: the nav bar then
        // stays over the bottom of the stream and taps there hit Back/Home instead of the PC.
        @Suppress("DEPRECATION")
        window.decorView.setOnSystemUiVisibilityChangeListener { vis ->
            Log.i(TAG, "system ui visibility 0x${Integer.toHexString(vis)}")
            if (vis and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION == 0) {
                uiHandler.removeCallbacks(reapplyImmersive)
                uiHandler.postDelayed(reapplyImmersive, 2500)   // let a deliberate peek breathe
            }
        }
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(angleDeg: Int) {
                // Locked or a fixed orientation: the display stays put, so the stream must keep
                // ITS shape. Feeding the sensor anyway left the mapper on the physical orientation,
                // and the next reconnect's HELLO reported a shape the tablet wasn't showing.
                if (orientationMode.isFixed) return
                val code = orientationMapper.update(angleDeg, SystemClock.elapsedRealtime()) ?: return
                Log.i(TAG, "orientation -> $code")
                client?.sendOrientation(code)
            }
        }
    }

    private val reapplyImmersive = Runnable { if (!imeShown) applyImmersive() }

    // Hide the status + navigation bars for a true full-screen monitor; a swipe from
    // the edge peeks them back, then they auto-hide again (immersive sticky).
    private fun applyImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    // Toggles the Android soft keyboard on/off, targeting surfaceView so IME text lands in
    // Task 2's InputConnection -> keyListener -> client.sendKey path. Dismissing via Back may
    // desync imeShown by one tap (acceptable; the next tap re-syncs).
    private fun toggleSoftKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        if (imeShown) {
            imm.hideSoftInputFromWindow(surfaceView.windowToken, 0)
            uiHandler.postDelayed(reapplyImmersive, 400)   // bars come back with the keyboard
        } else {
            surfaceView.requestFocus()
            imm.showSoftInput(surfaceView, 0)
        }
        imeShown = !imeShown
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // Back should close the overlay, not drop the session the user is looking at.
        val panel = openedSettingsPanel
        if (panel?.isOpen == true) panel.hide() else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        surfaceView.setSurfaceListener(this)  // fires onSurfaceReady if already valid
        surfaceView.setTouchListener(object : GlDisplayView.TouchListener {
            override fun onTouch(contacts: List<com.droppix.app.protocol.Contact>) {
                if (touchEnabled) client?.sendTouch(contacts)
            }
        })
        surfaceView.setMouseListener(object : GlDisplayView.MouseListener {
            override fun onScroll(dx: Int, dy: Int, x: Int, y: Int) {
                if (touchEnabled) client?.sendScroll(dx, dy, x, y)
            }
            override fun onMouseButton(button: Int, action: Int, x: Int, y: Int) {
                if (touchEnabled) client?.sendMouseButton(button, action, x, y)
            }
        })
        surfaceView.setKeyListener(object : GlDisplayView.KeyListener {
            override fun onKey(keycode: Int, action: Int) { client?.sendKey(keycode, action) }
        })
        surfaceView.setPenListener(object : GlDisplayView.PenListener {
            override fun onPen(x: Int, y: Int, pressure: Int, flags: Int) {
                if (touchEnabled) client?.sendPen(x, y, pressure, flags)
            }
        })
        surfaceView.requestFocus()
        // Live-apply: brightness/contrast are display-only shader params, so a settings change
        // that touches only these is pushed straight onto the surface here (every resume) rather
        // than routed through the reconnect path in startStreaming() — cheap field sets, no
        // restream needed.
        val s = com.droppix.app.settings.SettingsStore(this).load()
        surfaceView.brightness = s.brightness
        surfaceView.contrast = s.contrast
        uiHandler.post(overlayTick)
        orientationListener?.takeIf { it.canDetectOrientation() }?.enable()
    }

    override fun onPause() {
        super.onPause()
        // Finishing: release the USB-session count NOW. onDestroy runs only after the connect
        // screen has resumed and checked it, which made that screen skip the accessory.
        if (isFinishing) releaseAoaCount()
        uiHandler.removeCallbacks(overlayTick)
        orientationListener?.disable()
        surfaceView.setTouchListener(null)
        surfaceView.setMouseListener(null)
        surfaceView.setKeyListener(null)
        surfaceView.setPenListener(null)
        surfaceView.setSurfaceListener(null)
        stopStreaming()
    }

    private var aoaCounted = false
    private fun releaseAoaCount() {
        if (aoaCounted) { aoaCounted = false; aoaInstances.decrementAndGet() }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(reapplyImmersive)
        releaseAoaCount()
        super.onDestroy()
    }

    // --- GlDisplayView.SurfaceListener (UI thread) ---
    override fun onSurfaceReady(surface: Surface) {
        this.surface = surface
        startStreaming()
    }

    override fun onSurfaceGone() {
        stopStreaming()
        surface = null
    }

    private fun startStreaming() {
        if (live?.get() == true) return
        val running = AtomicBoolean(true)
        live = running
        // Fresh load each time we start: returning from SettingsActivity resumes the Activity,
        // and the onResume -> setSurfaceListener -> onSurfaceReady -> startStreaming path re-reads
        // the just-saved settings here, so a settings change made mid-stream reconnects with the
        // new resolution/fps/audio. (onPause already stopped the previous session.)
        val settings = com.droppix.app.settings.SettingsStore(this).load()
        surfaceView.flipHorizontal = settings.flipHorizontal
        surfaceView.brightness = settings.brightness
        surfaceView.contrast = settings.contrast
        val real = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(real)
        val (sendW, sendH) = com.droppix.app.settings.Resolutions.resolve(settings, real.widthPixels, real.heightPixels)
        val sendFps = settings.fps
        val sendAudio = if (settings.audio) 1 else 0
        val sendBitrate = settings.bitrateKbps
        orientationMode = settings.orientation
        requestedOrientation = settings.orientation.activityOrientation
        // The HELLO below reports orientationMapper.currentCode(): start it from the chosen
        // orientation, or how the display is actually rotated right now (portrait, flat on a
        // table, or locked).
        seedOrientation()
        localOverlayWanted = settings.showOverlay
        overlay.visibility = if (settings.showOverlay) View.VISIBLE else View.GONE
        netThread = thread(name = "droppix-net") {
            val c = TransportClient()
            val tlsTrust = TlsTrust(this@StreamActivity)
            client = c
            var sawVideo = false
            val player = AudioPlayer().apply { start() }
            audioPlayer = player
            // This session's decoder. The shared `decoder` field is only cleared while it still
            // points here, so a late-exiting thread can't release its successor's decoder.
            var ownDecoder: VideoDecoder? = null
            fun dropDecoder() {
                val d = ownDecoder ?: return
                ownDecoder = null
                if (decoder === d) decoder = null
                d.release()
            }
            val listener = object : StreamListener {
                override fun onConfig(config: Protocol.Config) {
                    Log.i(TAG, "CONFIG ${config.width}x${config.height}@${config.fps}")
                    if (!running.get()) return
                    c.sendOrientation(orientationMapper.currentCode())  // sync host to current orientation
                    val s = surface ?: return
                    runOnUiThread {
                        // Deliberately NOT setFixedSize(config.width, config.height).
                        //
                        // That pinned the GL surface to the VIDEO size, so onSurfaceChanged
                        // reported the video's dimensions as the view size and AspectFit
                        // compared the video against ITSELF — always "perfect fit, no bars".
                        // SurfaceFlinger then scaled that buffer onto the real view rect,
                        // stretching non-uniformly whenever the video aspect differed from
                        // the screen's (e.g. a 2336x1080 stream on a 2340x1080 panel).
                        // Leaving the surface at the view's own size lets AspectFit do the
                        // letterboxing it was written for.
                        surfaceView.setVideoSize(config.width, config.height)
                    }
                    dropDecoder()
                    ownDecoder = try {
                        VideoDecoder(s, config.width, config.height, stats).also { d ->
                            // A dropped NAL breaks the reference chain; ask the host for an
                            // IDR instead of showing corruption until its next scheduled one.
                            d.onNeedKeyframe = { c.sendKeyframeRequest() }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "decoder create failed: ${e.message}"); null
                    }
                    decoder = ownDecoder
                }
                override fun onVideo(video: Protocol.Video) {
                    sawVideo = true
                    ownDecoder?.submit(video.nal, video.ptsUs)
                }
                override fun onAudio(pcm: ByteArray) { if (audioEnabled) player.submit(pcm) }
                override fun onOverlay(show: Boolean) {
                    runOnUiThread { overlay.visibility = if (show || localOverlayWanted) View.VISIBLE else View.GONE }
                }
            }
            val acc = aoaAccessory
            if (acc != null) {
                // AOA (USB cable): open the accessory and stream the protocol over its FD
                // streams — no TLS/PIN (the cable is the trust boundary). Retry the open if it
                // errors before any video arrives: the host's interface-claim can EIO the first
                // read (M0 finding). Keep serving across session ends (host restart, USB hiccup,
                // orientation-driven restream) like the Wi-Fi path does — a successful session
                // resets the retry budget, so we only give up after 20 CONSECUTIVE failures
                // (~4s), which is what an actual unplug looks like (openAccessory returns null).
                val usb = getSystemService(Context.USB_SERVICE) as UsbManager
                // Let the host finish claiming the interface before we open the accessory — opening
                // mid-claim EIOs the first read (M0: opening late, after a manual tap, avoided it).
                Thread.sleep(1200)
                val retry = com.droppix.app.net.AoaRetry().apply { reset(SystemClock.elapsedRealtime()) }
                var attempt = 0
                while (running.get()) {
                    // The PC's handshake re-enumerates the link, which yields a NEW accessory
                    // object: always open the one attached now, not the one we were started with.
                    val current = usb.accessoryList?.firstOrNull {
                        com.droppix.app.net.isDroppixAccessory(it.manufacturer, it.model)
                    }
                    if (!retry.shouldContinue(SystemClock.elapsedRealtime(), current != null)) break
                    if (current == null) { Thread.sleep(300); continue }
                    attempt++
                    sawVideo = false
                    val pfd = try { usb.openAccessory(current) } catch (e: Exception) {
                        Log.w(TAG, "aoa: open failed: ${e.message}"); null
                    }
                    if (pfd == null) {
                        if (attempt % 10 == 1) Log.w(TAG, "aoa: accessory not openable yet ($attempt)")
                        Thread.sleep(300); continue
                    }
                    val input = FileInputStream(pfd.fileDescriptor)
                    aoaIn = input
                    // stopStreaming() may have run between the open and publishing `input`.
                    if (!running.get()) { aoaIn = null; try { pfd.close() } catch (_: Exception) {}; break }
                    try {
                        Log.i(TAG, "aoa: streaming (attempt $attempt)")
                        c.runOverChannel(input,
                            FileOutputStream(pfd.fileDescriptor), sendW, sendH,
                            resources.displayMetrics.densityDpi, sendFps, sendAudio, orientationMapper.currentCode(),
                            sendBitrate,
                            settings.wallCol, settings.wallRow,
                            listener, { running.get() }, stats,
                            name = DeviceIdentity.displayName(this@StreamActivity),
                            id = DeviceIdentity.stableId(this@StreamActivity),
                            configTimeoutMs = AOA_CONFIG_TIMEOUT_MS,
                            silenceTimeoutMs = SILENCE_TIMEOUT_MS)
                        Log.i(TAG, "aoa: session ended")
                    } catch (e: Exception) {
                        Log.w(TAG, "aoa: attempt $attempt ended: ${e.message}")
                    } finally {
                        dropDecoder()
                        if (aoaIn === input) aoaIn = null
                        try { input.close() } catch (_: Exception) {}
                        try { pfd.close() } catch (_: Exception) {}
                    }
                    if (sawVideo) { attempt = 0; retry.reset(SystemClock.elapsedRealtime()) }
                    Thread.sleep(200)
                }
                // Only an unplug (accessory gone 3 s+) or a long dead spell leaves the screen; a
                // stop from onPause must not finish an Activity that is about to resume.
                if (running.getAndSet(false)) {
                    Log.i(TAG, "aoa: giving up (unplugged, or no session for 2 min)")
                    runOnUiThread { finish() }
                }
            } else {
                // The host re-accepts clients in a loop, so keep dialing until paused.
                while (running.get()) {
                    try {
                        Log.i(TAG, "connecting to $host:$port")
                        c.run(host, port, sendW, sendH,
                            resources.displayMetrics.densityDpi, sendFps, sendAudio, orientationMapper.currentCode(),
                            sendBitrate,
                            settings.wallCol, settings.wallRow,
                            listener, { running.get() }, stats,
                            name = DeviceIdentity.displayName(this@StreamActivity),
                            id = DeviceIdentity.stableId(this@StreamActivity),
                            tlsTrust = tlsTrust, silenceTimeoutMs = SILENCE_TIMEOUT_MS)
                        Log.i(TAG, "stream session ended")
                    } catch (e: CertChangedException) {
                        Log.w(TAG, "cert changed for $host: ${e.message}")
                        if (running.getAndSet(false)) runOnUiThread { showCertChangedDialog(tlsTrust) }
                    } catch (e: com.droppix.app.net.NotPairedException) {
                        Log.w(TAG, "not paired for $host: ${e.message}")
                        if (running.getAndSet(false)) runOnUiThread { finish() }
                    } catch (e: Exception) {
                        Log.w(TAG, "connect/stream failed: ${e.message}")
                    }
                    dropDecoder()
                    if (running.get()) Thread.sleep(1000)  // back off before retrying
                }
            }
            dropDecoder()
            if (client === c) client = null
            c.close()
            if (audioPlayer === player) audioPlayer = null
            player.release()
        }
    }

    private fun showCertChangedDialog(tlsTrust: TlsTrust) {
        AlertDialog.Builder(this)
            .setTitle("PC identity changed")
            .setMessage("The PC's security identity changed since you paired. Re-pair?")
            .setPositiveButton("Re-pair") { _, _ ->
                tlsTrust.clear(host)
                finish()
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun stopStreaming() {
        live?.set(false)
        live = null
        try { aoaIn?.close() } catch (_: Exception) {}
        netThread?.join(1500)
        if (netThread?.isAlive == true) Log.w(TAG, "net thread did not exit within 1.5s")
        netThread = null
        decoder?.release()
        decoder = null
    }
}
