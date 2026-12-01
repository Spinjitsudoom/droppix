#include <gtest/gtest.h>
#include "idle_refresh.h"

using droppix::IdleRefresh;

// Hardware decoders often hold a few frames before showing them (the stream declares a
// 3-frame decode buffer). The PC sends frames only when the screen changes, so on a still
// desktop the last few updates sat in the tablet's decoder indefinitely (measured on a
// Redmi 9: 3 frames). Re-sending the last picture a few times once the screen goes still
// pushes the real frames out.

TEST(IdleRefresh, RepeatsTheLastFrameOnceTheScreenGoesStill) {
  IdleRefresh r;
  r.on_frame(1000);
  EXPECT_FALSE(r.due(1000 + IdleRefresh::kIdleMs - 1));
  int repeats = 0;
  for (int64_t t = 1000; t < 3000; t += 2) if (r.due(t)) ++repeats;
  EXPECT_EQ(repeats, IdleRefresh::kRepeats);
}

TEST(IdleRefresh, NothingWhileTheScreenKeepsChanging) {
  IdleRefresh r;
  int repeats = 0;
  for (int64_t t = 0; t < 2000; t += 16) {   // 60 fps of real frames
    r.on_frame(t);
    if (r.due(t + 8)) ++repeats;
  }
  EXPECT_EQ(repeats, 0);
}

TEST(IdleRefresh, ANewFrameStartsOver) {
  IdleRefresh r;
  r.on_frame(0);
  ASSERT_TRUE(r.due(IdleRefresh::kIdleMs));     // one repeat sent
  r.on_frame(IdleRefresh::kIdleMs + 5);         // the screen changed again
  EXPECT_FALSE(r.due(IdleRefresh::kIdleMs + 10));
  int repeats = 0;
  for (int64_t t = 100; t < 3000; t += 2) if (r.due(t)) ++repeats;
  EXPECT_EQ(repeats, IdleRefresh::kRepeats);
}

TEST(IdleRefresh, NothingBeforeTheFirstFrame) {
  IdleRefresh r;
  EXPECT_FALSE(r.due(100000));
  EXPECT_FALSE(r.pending());
}

TEST(IdleRefresh, RepeatsAreSpacedOut) {
  IdleRefresh r;
  r.on_frame(0);
  ASSERT_TRUE(r.due(IdleRefresh::kIdleMs));
  EXPECT_FALSE(r.due(IdleRefresh::kIdleMs + IdleRefresh::kSpacingMs - 1));
  EXPECT_TRUE(r.due(IdleRefresh::kIdleMs + IdleRefresh::kSpacingMs));
}
