#pragma once

#include <atomic>
#include <cstdint>
#include <string_view>
#include <vector>

// Role marker is in the existing authenticated host's label, not a new
// database field or wire protocol. It is generated locally and never secret.
// Old companion hosts and ordinary phone Clone hosts retain their behavior.
inline bool isWearCloneSourceLabel(std::string_view label) {
  if (label.size() != 15 || !label.starts_with("WCS-"))
    return false;
  for (const char digit : label.substr(4))
    if (!((digit >= '0' && digit <= '9') || (digit >= 'a' && digit <= 'f')))
      return false;
  return true;
}

template <class Host> bool isWearCloneSourceHost(const Host &host) {
#ifdef WEAROS
  return !host.wearos && host.hasname && !host.receivedatafrom() &&
         host.haspass() && isWearCloneSourceLabel(host.getname());
#else
  return false;
#endif
}


// No persistent state is needed: the corresponding radio acceptance receipt is
// also process-local. Only a completed terminal store creates authority.
class WearCloneCommitProof {
  std::atomic<uint32_t> localSeconds{0};
public:
  void note(uint32_t seconds, bool local) {
    localSeconds.store(local ? seconds : 0, std::memory_order_release);
  }
  bool matches(uint32_t seconds) const {
    return seconds && localSeconds.load(std::memory_order_acquire) == seconds;
  }
};


// Called under the native poll writer's lock. The network sender only reads
// this owned range; new peer/native appends do not change its sample count or
// values. The caller rechecks the exact local ownership receipt after unlock.
template <class Poll, class Raw> struct WearClonePollSnapshot {
  std::vector<Poll> polls;
  std::vector<Raw> raw;
  std::vector<uint16_t> temperatures;
  uint32_t terminal = 0;

  template <class Committed>
  bool capture(const Poll *source, const Raw *sourceRaw,
               const uint16_t *sourceTemps, int start, int end,
               Committed committed) {
    if (!source || start < 0 || end <= 0) return false;
    for (int i = end - 1; i >= 0; --i) {
      if (source[i].valid()) {
        terminal = source[i].t;
        break;
      }
    }
    if (!terminal || !committed(terminal)) return false;
    if (start < end) {
      polls.assign(source + start, source + end);
      if (sourceRaw) raw.assign(sourceRaw + start, sourceRaw + end);
      if (sourceTemps) temperatures.assign(sourceTemps + start, sourceTemps + end);
    }
    return true;
  }
};
