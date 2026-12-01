#include "stream_daemon.h"
#include "stat_accumulator.h"
#include "stats_json.h"
#include "send_backlog.h"
#include "input_injector.h"
#include "monitor_geometry.h"
#include "orientation.h"
#include "audio_streamer.h"
#include "session_params.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <future>
#include <string>
#include <sys/file.h>
#include <thread>
#include <unistd.h>
#include "idle_refresh.h"

namespace droppix {

// Clients ping once a second; this much silence means the client is gone (see PeerLiveness).
static constexpr int64_t kPeerSilenceMs = 5000;

bool StreamDaemon::run_until(const volatile std::sig_atomic_t& stop, int max_frames) {
  // We need the droppix output's NAME for orientation (incl. live auto-rotate) and
  // touch: snapshot the outputs BEFORE the source creates its monitor, so we can
  // identify it as the one that newly appears afterwards. Timeout-guarded and graceful
  // (finds nothing for the test-pattern source, which has no droppix output).
  std::vector<OutputInfo> before_outputs = desktop_->outputs();

  // AOA: the caller already adopted a ByteChannel (USB accessory), so skip the TCP accept.
  if (!cfg_.preconnected) {
    if (!tx_.accept_client(60000)) { std::fprintf(stderr, "no client\n"); return false; }
  }
  // Fires during the tablet's TLS pairing probe too (it connects, grabs the cert, then
  // prompts for the PIN) — the GUI uses this to show the pairing code right on time.
  std::fprintf(stderr, "client-connecting ip=%s\n", tx_.peer_ip().c_str());
  uint32_t cver, cw, ch, density, hfps, hbitrate; uint8_t haudio, hori; std::string cname, cid;
  uint16_t hwall_col, hwall_row;
  if (!tx_.read_hello(cver, cw, ch, density, hfps, haudio, hori, hbitrate, hwall_col, hwall_row,
                      cname, cid, 10000)) {
    std::fprintf(stderr, "no HELLO\n"); tx_.end_session(); return false; }
  std::fprintf(stderr, "client HELLO v%u %ux%u fps=%u audio=%u orient=%u name=%s id=%s\n",
               cver, cw, ch, hfps, haudio, hori, cname.c_str(), cid.c_str());
  const SessionParams sp = select_session_params(cver, hfps, haudio, hori,
                                                 hbitrate, cfg_.fps, cfg_.audio, cfg_.orientation, cfg_.bitrate_kbps);
  std::fprintf(stderr, "session params: fps=%d bitrate=%d orient=%d audio=%d\n",
               sp.fps, sp.bitrate, sp.orientation, sp.audio ? 1 : 0);

  // Approval gates real remote (Wi-Fi) peers only. An empty peer ip means USB/AOA
  // (adopt_channel over the cable) — physically trusted, like localhost — so it must
  // never engage the approval gate (which would block until a dialog it should not show).
  if (cfg_.approve && cfg_.gate && !tx_.peer_ip().empty() && tx_.peer_ip() != "127.0.0.1") {
    std::fprintf(stderr, "approve-request id=%s ip=%s name=%s\n",
                 cid.c_str(), tx_.peer_ip().c_str(), cname.c_str());
    bool allow = false;
    if (!cfg_.gate->wait(cid.empty() ? tx_.peer_ip() : cid, 60000, allow) || !allow) {
      std::fprintf(stderr, "connection from %s denied\n", tx_.peer_ip().c_str());
      tx_.end_session();   // reconnect loop continues with a clean socket
      return false;
    }
  }

  // Build the source at the tablet's native resolution (the factory substitutes defaults
  // when the client reports 0). The evdi monitor therefore matches the tablet exactly; on a
  // portrait<->landscape rotation the session restarts and the reconnect's HELLO gives the
  // swapped dims. start() writes the actual chosen dimensions into w/h.
  int w = static_cast<int>(cw), h = static_cast<int>(ch);
  // Build the source in the shape the tablet's ORIENTATION implies, not the shape its HELLO
  // dims happen to have — the two disagree routinely and the orientation is authoritative.
  // (This used to assume "the app always sends landscape HELLO dims", true of the old
  // landscape-natural tablet but not of a portrait-natural phone, which keeps reporting its
  // launch-time dims because configChanges keeps the Activity alive across rotation.)
  // cur_portrait below must agree with the reported orientation or the handler restart-loops
  // forever: every reconnect would rebuild the wrong shape and the tablet would re-report.
  // A v4 client's HELLO orientation is authoritative, so seed the live-orientation slot from
  // it at connect. Without this the ternary below always reads *live_orientation (the slot is
  // never null in the real streamer) and sp.orientation would be dead — a v4 client's chosen
  // 90/180/270 would be silently dropped and we'd build a landscape monitor. Guarded to v4 so a
  // future Android client's mid-session live-ORIENTATION value isn't clobbered on reconnect.
  if (cver >= 4 && cfg_.live_orientation) *cfg_.live_orientation = sp.orientation;
  int ocode = cfg_.live_orientation ? *cfg_.live_orientation : sp.orientation;
  orient_dims(ocode, w, h);
  src_ = make_source_(w, h, sp.fps);
  // X11 (reverse-PRIME evdi) must link + bare-enable the new output before the compositor
  // will ever assign it a mode; Wayland backends' link_providers() is a no-op. Passed as a
  // callback so the evdi source can run it concurrently with its mode-wait (see
  // EvdiFrameSource::start / frame_source.h) — running it only after start() returns would
  // deadlock, since the wait needs the mode this callback produces.
  auto on_connected = [this]{ desktop_->link_providers(); };
  FrameSource* src_raw = src_.get();
  auto on_stalled = [this, src_raw]{ desktop_->revive_output(src_raw->edid_serial()); };
  if (!src_ || !src_->start(w, h, on_connected, on_stalled)) {
    std::fprintf(stderr, "source start failed\n");
    // Without this, a preconnected (web/AOA) channel is never accepted again by this
    // process — WebFrontend::serve_until_stream only waits for a NEW /ws upgrade — so the
    // client's socket sits open forever with no CONFIG ever sent: "connected" in the
    // browser, silently dead server-side. The native TCP path self-heals via the next
    // accept_client()'s close_all(), but closing here makes both paths behave the same.
    tx_.end_session();
    return false;
  }
  std::fprintf(stderr, "source %dx%d\n", w, h);

  if (!enc_.open(w, h, sp.fps, sp.bitrate)) {
    std::fprintf(stderr, "encoder open failed\n");
    tx_.end_session();
    return false;
  }
  if (!tx_.send_config(w, h, sp.fps, enc_.extradata())) { tx_.end_session(); return false; }
  // Seed the app's overlay from the live host-side toggle if present (so a reconnect
  // keeps whatever the GUI last set), else the start-up flag. Tracked below so the
  // stream loop can push later host-side changes mid-session.
  int last_overlay = cfg_.live_overlay ? cfg_.live_overlay->load() : (cfg_.overlay ? 1 : 0);
  tx_.send_overlay(last_overlay ? 1 : 0);  // app shows its perf overlay only if asked

  // Once the evdi source is live, any desktop query/command that makes X re-probe
  // outputs blocks on THIS process answering the evdi connector probe. A plain blocking
  // call here would deadlock until its timeout ("xrandr query returned 0 bytes"), so run
  // backend calls on a helper thread while this thread keeps servicing evdi events.
  auto serviced = [&](auto fn) {
    auto fut = std::async(std::launch::async, fn);
    while (fut.wait_for(std::chrono::milliseconds(0)) != std::future_status::ready)
      src_->next(50);   // pump evdi so X's probe gets its answer
    return fut.get();
  };
  auto query_outputs = [&]() {
    return serviced([this]{ return desktop_->outputs(); });
  };

  // Identify the droppix output (for orientation and/or touch): prefer the
  // newly-appeared one (unambiguous), else fall back to a size match. Right after the
  // evdi mode-set the desktop can be mid-reconfigure (X11 GPU hotplug) — retry briefly.
  auto after_outputs = query_outputs();
  OutputInfo droppix;
  // By identity first (this session's EDID serial), where the backend supports it: the
  // "newly appeared" rule fails when the previous session's output is still listed.
  auto by_serial = [&]() {
    const uint32_t serial = src_->edid_serial();
    const std::string name =
        serial ? serviced([this, serial]{ return desktop_->find_output(serial); }) : std::string{};
    for (const auto& o : after_outputs)
      if (!name.empty() && o.name == name && o.enabled) { droppix = o; return true; }
    return false;
  };
  bool found_output = by_serial() ||
                      select_new_output(before_outputs, after_outputs, droppix) ||
                      select_droppix(after_outputs, before_outputs, w, h, droppix);
  for (int tries = 0; !found_output && !before_outputs.empty() && tries < 10; ++tries) {
    src_->next(500);
    after_outputs = query_outputs();
    found_output = by_serial() ||
                   select_new_output(before_outputs, after_outputs, droppix) ||
                   select_droppix(after_outputs, before_outputs, w, h, droppix);
  }
  const bool have_output = found_output && safe_output_name(droppix.name);
  if (!found_output)
    std::fprintf(stderr, "warning: could not identify the droppix output\n");

  // X11 must explicitly adopt the new output (reverse-PRIME link + placement); Wayland
  // backends no-op. Adoption moves outputs, so refresh the identified geometry after.
  if (have_output) {
    std::string out_name = droppix.name;
    bool adopted = serviced([this, out_name]{ return desktop_->adopt_output(out_name); });
    if (adopted) {
      after_outputs = query_outputs();
      for (const auto& o : after_outputs)
        if (o.name == droppix.name) { droppix = o; break; }
    }
    // Make sure the droppix output EXTENDS the desktop (droppix has no mirror mode). Runs
    // unconditionally (not gated on `adopted`): KWin clears any replication a previous mirror
    // left, COSMIC un-mirrors an arrangement it restored, X11 repeats adopt_output's
    // right-of placement (idempotent). Re-query so touch/encode geometry follow the layout.
    serviced([this, out_name]{ return desktop_->apply_layout(out_name); });
    after_outputs = query_outputs();
    for (const auto& o : after_outputs)
      if (o.name == droppix.name) { droppix = o; break; }

    // Client-declared monitor grid: place the evdi output at the wall cell the tablet
    // reported in HELLO (wall_col/wall_row), anchored at the primary's top-right corner.
    // At (0,0) grid_position resolves to the primary's right edge -- today's single-tablet
    // placement is unchanged. Prefer the flagged primary; fall back to the first enabled
    // non-droppix output if none is flagged.
    const OutputInfo* prim = nullptr;
    for (const auto& o : after_outputs)
      if (o.enabled && o.primary && o.name != droppix.name) { prim = &o; break; }
    if (!prim)
      for (const auto& o : after_outputs)
        if (o.enabled && o.name != droppix.name) { prim = &o; break; }
    if (prim) {
      GridPoint pos = grid_position(hwall_col, hwall_row, droppix.geom.w, droppix.geom.h,
                                    prim->geom.x + prim->geom.w, prim->geom.y);
      serviced([this, out_name, pos]{ return desktop_->place_output(out_name, pos.x, pos.y); });
      after_outputs = query_outputs();     // re-read so set_geometry uses the placed rect
      for (const auto& o : after_outputs)
        if (o.name == droppix.name) { droppix = o; break; }
    }
  }

  // Auto-orientation: the tablet reports its physical orientation. The stream is
  // landscape- or portrait-SHAPED (this session's w/h); when the tablet crosses the
  // portrait<->landscape boundary the dimensions must change, so we record the new
  // orientation and END the session — the caller (stream_main) rebuilds the source at
  // the new dims and the app reconnects. Same-class flips (0<->180, 90<->270) are
  // handled visually by the tablet's Android auto-rotate, so they don't restart.
  bool restart_for_orientation = false;
  const bool cur_portrait = h > w;
  tx_.set_orientation_handler([this, &restart_for_orientation, cur_portrait](uint8_t code) {
    if (cfg_.live_orientation) *cfg_.live_orientation = code;
    if (orientation_is_portrait(code) != cur_portrait) {
      std::fprintf(stderr, "orientation: tablet -> %s; restarting stream at new dims\n",
                   orientation_is_portrait(code) ? "portrait" : "landscape");
      restart_for_orientation = true;
    }
  });

  // Touch input (opt-in via --touch): inject the tablet's touches via a uinput
  // touchscreen (needs root) that KWin binds to the droppix output. OFF by default
  // so a geometry-query or uinput issue can never affect the display-only path.
  InputInjector injector;
  tx_.set_touch_handler(nullptr);  // drop any handler from a prior session (its injector is gone)
  tx_.set_scroll_handler(nullptr);
  tx_.set_mouse_button_handler(nullptr);
  tx_.set_key_handler(nullptr);
  tx_.set_pen_handler(nullptr);
  if (cfg_.touch && !have_output) {
    // We can't pin the touchscreen to the droppix output on this compositor (e.g. GNOME,
    // before its DesktopBackend exists) — injecting anyway moves the WRONG monitor's cursor.
    // Skip touch entirely until the backend can bind it: better no touch than wrong-screen touch.
    std::fprintf(stderr, "input: touch disabled — could not identify/bind the droppix output on "
                 "this desktop; skipping touch injection (it would land on the wrong screen)\n");
  } else if (cfg_.touch) {   // have_output is true here: safe to inject and bind
    if (injector.open(cfg_.touch_name)) {
      tx_.set_touch_handler([&injector](const std::vector<TouchContact>& contacts) {
        injector.inject(contacts);
      });
      tx_.set_scroll_handler([&injector](int16_t dx, int16_t dy, uint16_t x, uint16_t y) {
        injector.scroll(dx, dy, x, y);
      });
      tx_.set_mouse_button_handler([&injector](uint8_t b, uint8_t a, uint16_t x, uint16_t y) {
        injector.mouse_button(b, a != 0, x, y);
      });
      tx_.set_key_handler([&injector](uint16_t kc, uint8_t a) {
        injector.key(kc, a);
      });
      tx_.set_pen_handler([&injector](uint16_t x, uint16_t y, uint16_t p, uint8_t f) {
        injector.pen(x, y, p, (f & 1) != 0, (f & 2) != 0);   // bit0=touching, bit1=eraser
      });
      std::fprintf(stderr, "input: binding touch -> output %s (%dx%d)\n",
                   droppix.name.c_str(), droppix.geom.w, droppix.geom.h);
      auto backend = desktop_;                       // shared_ptr copy keeps it alive
      std::string out_name = droppix.name, tname = cfg_.touch_name;
      std::thread([backend, out_name, tname]{ backend->map_touch(out_name, tname); }).detach();
      if (desktop_->pen_needs_proximity_announce()) injector.announce_pen_tools_in(500);
      std::string pname = tname + "-pen";
      std::thread([backend, out_name, pname]{ backend->map_pen(out_name, pname); }).detach();
      // Desktop bounds for the two-finger-tap right-click pointer: prefer --desktop, else
      // the bounding box of the ENABLED outputs, which is what KWin scales this absolute
      // pointer across. A disabled output still lists its old geometry; counting it skewed
      // every right-click onto another monitor.
      Rect desk{0, 0, cfg_.desktop_w, cfg_.desktop_h};
      if (desk.w <= 0 || desk.h <= 0) desk = desktop_bounds(after_outputs);
      // Some compositors (COSMIC) map an absolute pointer onto one output: scale it to the
      // droppix output alone and bind it there.
      const bool per_output = desktop_->pointer_maps_per_output();
      if (per_output) desk = droppix.geom;
      injector.set_geometry(droppix.geom.x, droppix.geom.y, droppix.geom.w, droppix.geom.h,
                            desk.x, desk.y, desk.w, desk.h);
      if (per_output) {
        std::string rc = injector.pointer_name();
        std::thread([backend, out_name, rc]{ backend->map_pointer(out_name, rc); }).detach();
      }
    } else {
      std::fprintf(stderr, "input: uinput unavailable (need root); input disabled\n");
    }
  }

  // Audio capture (client-requested via HELLO, cfg_.audio as fallback for pre-v4 clients):
  // capture the droppix-audio sink monitor in the user session and stream it. Best-effort;
  // never blocks the video path. Only one session may capture the shared droppix-audio sink
  // at a time: claim an advisory lock; if another session holds it, run video-only.
  AudioStreamer audio;
  int audio_lock_fd = -1;
  // Claim the shared-sink lock and start capture; false (lock released) if either fails.
  // Used for HELLO and for a live "audio on", which used to skip the lock entirely.
  auto start_audio = [&]() -> bool {
    const char* rt = std::getenv("XDG_RUNTIME_DIR");
    std::string lockpath = std::string(rt ? rt : "/tmp") + "/droppix-audio.lock";
    audio_lock_fd = ::open(lockpath.c_str(), O_CREAT | O_RDWR | O_CLOEXEC, 0600);
    if (audio_lock_fd < 0 || ::flock(audio_lock_fd, LOCK_EX | LOCK_NB) != 0) {
      if (audio_lock_fd >= 0) { ::close(audio_lock_fd); audio_lock_fd = -1; }
      std::fprintf(stderr, "audio: already claimed by another session; video-only\n");
      return false;
    }
    if (!audio.start(user_session_prefix())) {
      // Capture never started (pw-record/droppix-audio missing): don't keep starving other
      // sessions of the lock, and drop back to the relaxed frame timeout.
      std::fprintf(stderr, "audio: capture unavailable (pw-record/droppix-audio missing)\n");
      ::close(audio_lock_fd); audio_lock_fd = -1;
      return false;
    }
    std::fprintf(stderr, "audio: capturing droppix-audio.monitor\n");
    return true;
  };
  auto stop_audio = [&]() {
    audio.stop();
    if (audio_lock_fd >= 0) { ::close(audio_lock_fd); audio_lock_fd = -1; }
  };
  bool do_audio = sp.audio && start_audio();

  auto t0 = std::chrono::steady_clock::now();
  int sent = 0;
  // interval_ms = gap between frames the COMPOSITOR delivered (capture-bound when high);
  // send_ms = time blocked pushing a frame into the socket (network-bound when high).
  // Together they split "low fps" into its two possible causes, which plain fps can't.
  StatAccumulator encode_ms, frame_kb, interval_ms, send_ms, backlog_bytes;
  int frames_since_report = 0;
  auto last_report = std::chrono::steady_clock::now();
  auto last_frame_at = std::chrono::steady_clock::now();
  // Link pacing (see send_backlog.h): skip captures while the client's send queue is
  // backed up, so latency stays bounded instead of the stream degrading invisibly.
  // Mutable: a live bitrate change moves the pacing threshold with it.
  size_t backlog_limit = backlog_limit_bytes(sp.bitrate);
  // Current negotiated values, updated in place by live StreamParams changes.
  int cur_fps = sp.fps;
  int cur_bitrate = sp.bitrate;
  bool dropping_for_backlog = false;
  int frames_dropped_backlog = 0;
  // The last picture sent, re-encoded a few times once the screen goes still so a client's
  // decoder releases the frames it holds back (see idle_refresh.h). Moved, never copied.
  IdleRefresh idle_refresh;
  Frame last_frame;
  auto steady_now_ms = [] {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
  };
  while (!stop && !restart_for_orientation && tx_.connected()) {
    injector.tick();   // advances a time-spaced right-click (the loop wakes every <=8 ms with touch on)
    if (cfg_.live_overlay) {  // host-side overlay toggle changed -> tell the app (loop thread = single writer)
      int ov = cfg_.live_overlay->load();
      if (ov != last_overlay) { tx_.send_overlay(ov ? 1 : 0); last_overlay = ov; }
    }
    if (do_audio) {
      std::vector<std::vector<unsigned char>> chunks;
      if (audio.drain(chunks))
        for (auto& c : chunks) tx_.send_audio(c);
    }
    // A client that pings every second and has gone quiet has left, even if the channel can't
    // tell (the tablet app closing its end of the USB accessory looks like "no data yet" here,
    // and a static screen sends nothing that could fail). End the session so the caller can
    // serve the client again; over USB that re-adopts the accessory so the app can reopen it.
    tx_.keepalive(std::chrono::duration_cast<std::chrono::milliseconds>(
                      std::chrono::steady_clock::now().time_since_epoch()).count(), 1000);
    if (tx_.client_restarted()) {
      // The tablet app started a new session on this link (a new resolution, or back from
      // the background over USB, where the PC can't see it close the old one). End this one
      // quietly; the caller serves the new HELLO on the same channel.
      std::fprintf(stderr, "client: started a new session; restarting\n");
      break;
    }
    if (tx_.peer_silent(kPeerSilenceMs)) {
      std::fprintf(stderr, "peer: nothing from the client for %d s; ending the session\n",
                   static_cast<int>(kPeerSilenceMs / 1000));
      tx_.end_session();   // BYE: a stale reader on the tablet wakes and lets go of the accessory
      break;
    }
    // Audio can start/stop mid-session without touching the video path, so it is applied
    // here rather than with fps/bitrate: a still desktop sends no frames to wait for.
    bool want_audio = false;
    if (tx_.take_audio_request(want_audio) && want_audio != do_audio) {
      if (want_audio) {
        do_audio = start_audio();
        std::fprintf(stderr, "live params: audio on (%s)\n", do_audio ? "ok" : "unavailable");
      } else {
        stop_audio();
        do_audio = false;
        std::fprintf(stderr, "live params: audio off\n");
      }
    }
    // With touch or audio on, poll tightly so input and audio are serviced promptly instead
    // of being gated by the up-to-1s damage-driven frame wait. Audio can start mid-session.
    // A pending idle refresh also needs a short wait, to send it on time.
    const int frame_timeout = (cfg_.touch || do_audio || idle_refresh.pending()) ? 8 : 1000;
    Frame f = src_->next(frame_timeout);
    if (!f.valid) {
      if (idle_refresh.due(steady_now_ms()) && last_frame.valid && !dropping_for_backlog &&
          frame_fits_session(last_frame, w, h)) {
        const int64_t pts = std::chrono::duration_cast<std::chrono::microseconds>(
                                std::chrono::steady_clock::now() - t0).count();
        for (auto& pkt : enc_.encode(last_frame, pts))
          if (!tx_.send_video(pkt.pts_us, pkt.keyframe, pkt.data)) break;
      }
      tx_.poll_control();
      continue;
    }
    if (!frame_fits_session(f, w, h)) {
      // The screen mode changed under the session. The encoder, the client's decoder and
      // the touch mapping are all sized for w x h, so restart the session: the source is
      // rebuilt and reports the new mode, and the client reconnects to it.
      std::fprintf(stderr, "mode: screen is now %dx%d (session %dx%d); restarting stream\n",
                   f.width, f.height, w, h);
      restart_for_orientation = true;
      break;
    }
    // Pace against the client's link. If unacknowledged bytes are piling up we are
    // producing faster than the link drains; encoding more only inflates latency (the
    // send itself stays fast — the kernel buffers it). Drop the capture BEFORE the
    // encoder sees it: the reference chain stays intact, so the picture degrades in
    // frame rate only, never into corruption.
    const size_t pending = tx_.pending_bytes();
    backlog_bytes.add(static_cast<double>(pending));
    dropping_for_backlog = should_skip_frame(pending, backlog_limit, dropping_for_backlog);
    if (dropping_for_backlog) {
      ++frames_dropped_backlog;
      tx_.poll_control();
      continue;
    }
    auto frame_at = std::chrono::steady_clock::now();
    interval_ms.add(std::chrono::duration<double, std::milli>(frame_at - last_frame_at).count());
    last_frame_at = frame_at;
    int64_t pts_us = std::chrono::duration_cast<std::chrono::microseconds>(
                         frame_at - t0).count();
    // Live fps/bitrate: apply a client's change to the RUNNING session rather than making it
    // reconnect. Encoders are safe to reopen (see Encoder::reset), and the reopen starts a
    // fresh GOP, so the client resyncs on this frame. (Audio is handled before the frame wait.)
    TransportServer::VideoParamsRequest np{};
    if (tx_.take_video_params(np)) {
      const int new_fps = np.fps > 0 ? clamp_fps(np.fps) : cur_fps;
      const int new_bitrate = np.bitrate_kbps > 0 ? clamp_bitrate_kbps(np.bitrate_kbps) : cur_bitrate;
      if (new_fps != cur_fps || new_bitrate != cur_bitrate) {
        std::fprintf(stderr, "live params: fps %d -> %d, bitrate %d -> %d kbps\n",
                     cur_fps, new_fps, cur_bitrate, new_bitrate);
        if (enc_.open(w, h, new_fps, new_bitrate)) {
          cur_fps = new_fps;
          cur_bitrate = new_bitrate;
          // The client must be told the new fps, and re-reads extradata for the new context.
          tx_.send_config(static_cast<uint32_t>(w), static_cast<uint32_t>(h),
                          static_cast<uint32_t>(cur_fps), enc_.extradata());
          backlog_limit = backlog_limit_bytes(cur_bitrate);
        } else {
          std::fprintf(stderr, "live params: encoder reopen FAILED; keeping %d fps %d kbps\n",
                       cur_fps, cur_bitrate);
        }
      }
    }

    // A client whose decoder lost sync asked for an IDR; honour it before encoding so it
    // recovers on this frame instead of waiting out the rest of the GOP (~2s).
    if (tx_.take_keyframe_request()) {
      enc_.request_keyframe();
      std::fprintf(stderr, "client requested a keyframe; forcing IDR\n");
    }
    auto enc_t0 = std::chrono::steady_clock::now();
    auto packets = enc_.encode(f, pts_us);
    double enc_ms = std::chrono::duration<double, std::milli>(
                        std::chrono::steady_clock::now() - enc_t0).count();
    encode_ms.add(enc_ms);
    auto send_t0 = std::chrono::steady_clock::now();
    for (auto& pkt : packets) {
      frame_kb.add(pkt.data.size() / 1024.0);
      if (!tx_.send_video(pkt.pts_us, pkt.keyframe, pkt.data)) break;
      ++sent;
    }
    if (!packets.empty())
      send_ms.add(std::chrono::duration<double, std::milli>(
          std::chrono::steady_clock::now() - send_t0).count());
    ++frames_since_report;
    idle_refresh.on_frame(steady_now_ms());
    last_frame = std::move(f);   // f is not used past this point

    auto now = std::chrono::steady_clock::now();
    double elapsed_s = std::chrono::duration<double>(now - last_report).count();
    if (elapsed_s >= 1.0) {
      const double backlog_kb = backlog_bytes.avg() / 1024.0;
      const double dropped_per_s = frames_dropped_backlog / elapsed_s;
      if (cfg_.stats_json) {
        std::fprintf(stderr, "%s\n", format_stats_json(
            encode_ms.avg(), encode_ms.peak(), frames_since_report / elapsed_s,
            frame_kb.avg(), frame_kb.peak(), tx_.connected(),
            interval_ms.avg(), send_ms.avg(), send_ms.peak(),
            backlog_kb, dropped_per_s).c_str());
      } else {
        std::fprintf(stderr,
            "stats: encode avg %.1f ms peak %.1f ms | fps %.1f | frame avg %.1f KB peak %.1f KB"
            " | interval avg %.0f ms | send avg %.1f ms peak %.1f ms"
            " | backlog avg %.0f KB | link-dropped %.1f/s\n",
            encode_ms.avg(), encode_ms.peak(), frames_since_report / elapsed_s,
            frame_kb.avg(), frame_kb.peak(),
            interval_ms.avg(), send_ms.avg(), send_ms.peak(),
            backlog_kb, dropped_per_s);
      }
      encode_ms.reset(); frame_kb.reset(); interval_ms.reset(); send_ms.reset();
      backlog_bytes.reset(); frames_dropped_backlog = 0;
      frames_since_report = 0; last_report = now;
    }

    tx_.poll_control();
    if (max_frames > 0 && sent >= max_frames) break;
  }
  for (auto& pkt : enc_.flush()) tx_.send_video(pkt.pts_us, pkt.keyframe, pkt.data);
  std::fprintf(stderr, "sent %d video packets\n", sent);
  // On an orientation- or mode-driven restart, drop the client so it reconnects and the
  // caller rebuilds the source at the new dimensions. Say BYE first: over USB the client can't
  // see a close (the link stays up), so without it the app waited forever on the old session.
  // Every host-side end says BYE (end_session): over USB the client can't see a close. Not
  // when the client itself started over: a BYE now would end its new session.
  if (!tx_.client_restarted()) tx_.end_session();
  // Release the audio claim (if held) so the next session can capture the shared sink.
  if (audio_lock_fd >= 0) ::close(audio_lock_fd);
  return true;
}

}  // namespace droppix
