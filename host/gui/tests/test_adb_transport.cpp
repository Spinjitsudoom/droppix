#include <gtest/gtest.h>

#include "adb_transport.h"

using namespace droppix;

// The Android client's "Connect via USB" button dials 127.0.0.1:<port>, which only reaches
// the PC through `adb reverse`. Picking the wrong set of serials here is the difference
// between that button working and it silently connecting to nothing.

TEST(AdbTransport, TakesReadyDevices) {
  const QString out =
      "List of devices attached\n"
      "d44407270407\tdevice\n";
  const auto ready = parse_ready_serials(out);
  EXPECT_EQ(ready.size(), 1);
  EXPECT_TRUE(ready.contains("d44407270407"));
}

// A phone sitting on the "Allow USB debugging?" dialog is attached but cannot carry a
// tunnel. Accepting it would mark it done and never retry once the user tapped Allow.
TEST(AdbTransport, SkipsUnauthorizedAndOffline) {
  const QString out =
      "List of devices attached\n"
      "AAAA\tunauthorized\n"
      "BBBB\toffline\n"
      "CCCC\tdevice\n";
  const auto ready = parse_ready_serials(out);
  EXPECT_EQ(ready.size(), 1);
  EXPECT_TRUE(ready.contains("CCCC"));
  EXPECT_FALSE(ready.contains("AAAA"));
  EXPECT_FALSE(ready.contains("BBBB"));
}

// A cold `adb devices` starts the daemon first and prints its chatter above the list.
TEST(AdbTransport, IgnoresDaemonChatterAndHeader) {
  const QString out =
      "* daemon not running; starting now at tcp:5037\n"
      "* daemon started successfully\n"
      "List of devices attached\n"
      "ZZZZ\tdevice\n";
  const auto ready = parse_ready_serials(out);
  EXPECT_EQ(ready.size(), 1);
  EXPECT_TRUE(ready.contains("ZZZZ"));
}

TEST(AdbTransport, NoDevicesIsEmptyNotAPhantom) {
  EXPECT_TRUE(parse_ready_serials("List of devices attached\n\n").isEmpty());
  EXPECT_TRUE(parse_ready_serials("").isEmpty());
}

// Serials must survive verbatim — a mangled one addresses no device.
TEST(AdbTransport, KeepsSerialExact) {
  const auto ready = parse_ready_serials("List of devices attached\nemulator-5554\tdevice\n");
  EXPECT_TRUE(ready.contains("emulator-5554"));
}

TEST(AdbTransport, HandlesMultipleReadyDevices) {
  const QString out =
      "List of devices attached\n"
      "AAAA\tdevice\n"
      "BBBB\tdevice\n";
  const auto ready = parse_ready_serials(out);
  EXPECT_EQ(ready.size(), 2);
}

// `adb devices -l`: space-separated, with a transport_id that changes on every reconnect.
TEST(AdbTransport, ParsesDevicesWithTheirConnection) {
  const QString out =
      "List of devices attached\n"
      "R32D204ZH6J            device usb:1-4 product:mantaray model:Nexus_10 device:manta transport_id:7\n"
      "d44407270407           unauthorized usb:1-6 transport_id:8\n"
      "emulator-5554          device product:sdk model:sdk transport_id:3\n";
  const auto d = parse_ready_devices(out);
  ASSERT_EQ(d.size(), 2);
  EXPECT_EQ(d.value("R32D204ZH6J"), "7");
  EXPECT_EQ(d.value("emulator-5554"), "3");
  EXPECT_FALSE(d.contains("d44407270407"));   // not authorized: no adb reverse possible
}

TEST(AdbTransport, OldAdbWithoutTransportIdStillParses) {
  const auto d = parse_ready_devices("List of devices attached\nR32D204ZH6J  device usb:1-4\n");
  ASSERT_EQ(d.size(), 1);
  EXPECT_EQ(d.value("R32D204ZH6J"), "");
}

TEST(AdbTransport, AReconnectedDeviceNeedsItsTunnelAgain) {
  // Switching the tablet into accessory mode re-enumerates it between two polls under the
  // same serial; adb drops its reverse rules, so the client's 127.0.0.1 dial was refused
  // forever because the serial alone looked "already tunnelled" (Nexus 10, 2026-12-01).
  QMap<QString, QString> tunnelled{{"R32D204ZH6J", "7"}, {"other", "2"}};
  QMap<QString, QString> present{{"R32D204ZH6J", "9"}, {"other", "2"}, {"new", "11"}};
  QStringList need = devices_needing_tunnel(present, tunnelled);
  need.sort();
  EXPECT_EQ(need, (QStringList{"R32D204ZH6J", "new"}));
}
