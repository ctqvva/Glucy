#pragma once
#include <jni.h>
#include <vector>

// Keep wire values in sync with NightscoutCalibration.warmupWindows.
enum class WarmupTarget : jint { Nightscout = 0, WebServer = 1, LibreView = 2, Watchdrip = 3, Local = 4 };

// False leaves retry cursors in place until the first eligible poll is known.
bool loadWarmupWindows(const SensorGlucoseData *sens, std::vector<jlong> &windows, WarmupTarget target);

struct ExchangeWarmup {
    std::vector<jlong> windows;
    const bool ready;

    ExchangeWarmup(const SensorGlucoseData *sens, WarmupTarget target)
        : ready(loadWarmupWindows(sens, windows, target)) {}

    // Reports consume contiguous pointer ranges. Split around excluded samples
    // without modifying storage or copying a second set of calibrated readings.
    template<class Sample, class Ranges>
    void appendVisible(const Sample *first, const Sample *end, Ranges &ranges) const {
        if (!ready || !first || first == end) return;
        if (!windows.empty()) {
            for (auto p = first; p < end; ++p) {
                if (!excludes(p->gettime())) continue;
                if (first < p) ranges.emplace_back(first, p);
                first = p + 1;
            }
        }
        if (first < end) ranges.emplace_back(first, end);
    }

    bool excludes(uint32_t time) const {
        if (!ready) return true;
        for (size_t i = 0; i + 1 < windows.size(); i += 2)
            if (time >= windows[i] && time < windows[i+1]) return true;
        return false;
    }
};
