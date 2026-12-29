#pragma once
#include <jni.h>
#include <vector>

// False leaves retry cursors in place until the first eligible poll is known.
bool loadWarmupWindows(const SensorGlucoseData *sens, std::vector<jlong> &windows);

struct ExchangeWarmup {
    std::vector<jlong> windows;
    const bool ready;

    explicit ExchangeWarmup(const SensorGlucoseData *sens) : ready(loadWarmupWindows(sens, windows)) {}

    bool excludes(uint32_t time) const {
        if (!ready) return true;
        for (size_t i = 0; i + 1 < windows.size(); i += 2)
            if (time >= windows[i] && time < windows[i+1]) return true;
        return false;
    }
};
