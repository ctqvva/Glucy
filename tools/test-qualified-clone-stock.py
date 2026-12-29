#!/usr/bin/env python3
"""Exercise the actual bounded qualified Clone sender with fake transport.

The receive commit is represented by senddata's return value here; the real
authenticated dispatch and JNI/Room require Android build/integration tests.
"""
from pathlib import Path
import tempfile
import subprocess
import os

root = Path(__file__).resolve().parents[1]
cpp = root / "Common/src/main/cpp"
source = (cpp / "net/sendcommands.cpp").read_text()
start = source.index("int Connect::pushQualifiedCloneStock(")
method = source[start:source.index("\nint Connect::pushMirrorCalibrationProfile(", start)]

fixture = r'''
#include <algorithm>
#include <atomic>
#include <cassert>
#include <cstdint>
#include <cstring>
#include <functional>
#include <memory>
#include <string>
#include <vector>
#include "net/MirrorQualifiedSourceExchange.hpp"
#include "net/CloneAcknowledgedDelivery.hpp"

using crypt_t = int;
constexpr uint16_t saskfile = 1;
template<int N> constexpr int aligner(int n) { return (n + N - 1) & ~(N - 1); }
struct askfile {
  uint16_t com, namelen;
  uint32_t off, len;
  char name[];
};
struct dataonly {
  int32_t len = 0;
  uint8_t data[64]{};
};
static std::vector<std::vector<uint8_t>> exportBatches{{1, 2}};
static std::string exactProfile = "profile";
std::vector<std::vector<uint8_t>> javaExportQualifiedCloneStock(const char *) {
  return exportBatches;
}
std::string javaExportCalibrationProfile(const char *) { return exactProfile; }

struct Connect {
  bool ice = true, connected = true, capability = true, accepted = true, profileAccepted = true;
  bool laneRegistered = true, pendingLane = false;
  uint64_t generation = 1;
  int probes = 0, profiles = 0, sends = 0;
  std::atomic<bool> receiverCommandsEnabled{true};
  CloneAcknowledgedDelivery<128, 64 * 1024> cloneQualifiedStock;
  std::function<void()> afterProbe, afterProfile, afterSend;
  bool isICE() { return ice; }
  bool isConnectedSender() { return connected; }
  uint64_t senderConnectionGeneration() { return generation; }
  bool s_noacksendcommand(crypt_t *, const uint8_t *bytes, int) {
    auto *ask = reinterpret_cast<const askfile *>(bytes);
    const std::string_view path(ask->name);
    pendingLane = path != qualified_clone::capabilityPath;
    if (pendingLane) assert(qualified_clone::laneSerial(path) == "sensor");
    assert(qualified_clone::validRead(path, ask->off, ask->len));
    ++probes;
    return true;
  }
  std::unique_ptr<dataonly> receivedataonly_s(crypt_t *, int len) {
    auto ret = std::make_unique<dataonly>();
    const bool ready = capability && (!pendingLane || laneRegistered);
    ret->len = ready ? len : -1;
    if (ready) memcpy(ret->data, qualified_clone::capability.data(), len);
    if (afterProbe) afterProbe();
    return ret;
  }
  int pushMirrorCalibrationProfile(crypt_t *, std::string_view path, std::string_view profile) {
    assert(path == "mirror/calibration/sensor.json" && profile == exactProfile);
    ++profiles;
    if (afterProfile) afterProfile();
    return profileAccepted;
  }
  bool senddata(crypt_t *, int offset, const uint8_t *data, int len, std::string_view path) {
    assert(qualified_clone::validBatch(path, offset, len));
    const std::vector<uint8_t> batch(data, data + len);
    assert(std::find(exportBatches.begin(), exportBatches.end(), batch) != exportBatches.end());
    ++sends;
    if (afterSend) afterSend();
    return accepted;
  }
  int pushQualifiedCloneStock(crypt_t *, const char *);
};
'''
main = r'''
int main() {
  crypt_t pass = 1;
  auto send = [&](Connect &c) { return c.pushQualifiedCloneStock(&pass, "sensor"); };
  Connect unauth;
  assert(unauth.pushQualifiedCloneStock(nullptr, "sensor") == 2 && unauth.probes == 0);
  Connect lan; lan.ice = false;
  assert(send(lan) == 2 && lan.probes == 0);
  Connect legacy; legacy.capability = false;
  assert(send(legacy) == 2 && legacy.probes == 1 && legacy.profiles == 0 && legacy.sends == 0);
  Connect unregistered; unregistered.laneRegistered = false;
  assert(send(unregistered) == 2 && unregistered.probes == 2 && unregistered.profiles == 0 && unregistered.sends == 0);
  // Registration becomes valid without reconnecting or accepting unbound data.
  unregistered.laneRegistered = true;
  assert(send(unregistered) == 1 && unregistered.probes == 4 && unregistered.sends == 1);
  Connect success;
  assert(send(success) == 1 && success.probes == 2 && success.profiles == 1 && success.sends == 1);
  assert(send(success) == 2 && success.sends == 1);
  ++success.generation;
  assert(send(success) == 1 && success.sends == 2);
  Connect rejection; rejection.accepted = false;
  assert(send(rejection) == 0 && rejection.sends == 1);
  rejection.accepted = true;
  assert(send(rejection) == 1 && rejection.sends == 2);
  assert(send(rejection) == 2 && rejection.sends == 2);
  Connect badProfile; badProfile.profileAccepted = false;
  assert(send(badProfile) == 0 && badProfile.sends == 0);
  Connect newConnection;
  newConnection.afterProbe = [&] { ++newConnection.generation; };
  assert(send(newConnection) == 0 && newConnection.profiles == 0 && newConnection.sends == 0);
  Connect lostAuthority;
  lostAuthority.afterProfile = [] { exportBatches.clear(); };
  assert(send(lostAuthority) == 2 && lostAuthority.sends == 0);
  exportBatches = {{1, 2}, {3, 4}};
  Connect reprofile;
  reprofile.afterSend = [] { exactProfile = "different"; };
  assert(send(reprofile) == 2 && reprofile.sends == 1);
  exactProfile = "profile";
  Connect replaced;
  replaced.afterSend = [&] { ++replaced.generation; };
  assert(send(replaced) == 0 && replaced.sends == 1);
  exportBatches = {std::vector<uint8_t>(qualified_clone::maximumBatchBytes+1)};
  Connect overlong;
  assert(send(overlong) == 0 && overlong.sends == 0);
}
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "qualified.cpp"
    out = Path(temp) / "qualified"
    src.write_text(fixture + method + main)
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++20", "-DWEAROS",
                    "-Wall", "-Wextra", "-Werror", "-I", str(cpp), str(src),
                    "-o", str(out)], check=True)
    subprocess.run([str(out)], check=True)
print("Qualified Clone sender probe, explicit app acceptance, source/profile loss and legacy peer checks passed")
