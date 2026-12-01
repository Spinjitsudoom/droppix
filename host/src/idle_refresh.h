#pragma once
#include <cstdint>

namespace droppix {

// When to re-send the last picture after the screen goes still.
//
// Hardware decoders often hold a few frames before showing them: the stream declares a
// decode buffer (NVENC: 3 frames) and many Android decoders wait for it to fill. The PC sends
// frames only when the screen changes, so on a still desktop the last few updates sat in the
// tablet's decoder indefinitely: the last click or keystroke didn't show (measured on a
// Redmi 9: 3 frames held). Encoding the last picture again a few times once the screen goes
// still pushes the real frames out; an unchanged picture encodes to almost nothing.
// Pure (no I/O); the stream loop calls on_frame() for every real frame and due() while idle.
class IdleRefresh {
 public:
  static constexpr int64_t kIdleMs = 50;      // still this long after a real frame
  static constexpr int64_t kSpacingMs = 10;   // between repeats
  static constexpr int kRepeats = 3;          // the declared decode buffer

  void on_frame(int64_t now_ms) { remaining_ = kRepeats; next_ms_ = now_ms + kIdleMs; }
  // True when a repeat should be sent now (and counts it).
  bool due(int64_t now_ms) {
    if (remaining_ <= 0 || now_ms < next_ms_) return false;
    --remaining_;
    next_ms_ = now_ms + kSpacingMs;
    return true;
  }
  bool pending() const { return remaining_ > 0; }

 private:
  int remaining_ = 0;
  int64_t next_ms_ = 0;
};

}  // namespace droppix
