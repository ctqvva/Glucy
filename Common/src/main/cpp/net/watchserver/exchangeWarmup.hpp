#pragma once
#include <jni.h>
#include <vector>

// Keep wire values in sync with NightscoutCalibration.warmupWindows.
enum class WarmupTarget : jint { Nightscout = 0, WebServer = 1, LibreView = 2 };

// False leaves retry cursors in place until the first eligible poll is known.
bool loadWarmupWindows(const SensorGlucoseData *sens, std::vector<jlong> &windows, WarmupTarget target);

struct ExchangeWarmup {
    std::vector<jlong> windows;
    const bool ready;

    ExchangeWarmup(const SensorGlucoseData *sens, WarmupTarget target)
        : ready(loadWarmupWindows(sens, windows, target)) {}

    bool excludes(uint32_t time) const {
        if (!ready) return true;
        for (size_t i = 0; i + 1 < windows.size(); i += 2)
            if (time >= windows[i] && time < windows[i+1]) return true;
        return false;
    }
};
