#pragma once

#include <cstddef>
#include <cstdint>
#include <string_view>

namespace qualified_clone {
inline constexpr std::string_view prefix = "mirror/qualified-source/";
inline constexpr std::string_view capabilityPath = "mirror/qualified-source/capabilities-v1";
inline constexpr std::string_view batchPath = "mirror/qualified-source/batch-v1";
inline constexpr std::string_view lanePrefix = "mirror/qualified-source/lane-v1/";
inline constexpr std::string_view laneSerial(std::string_view path) {
    if (!path.starts_with(lanePrefix)) return {};
    const auto serial = path.substr(lanePrefix.size());
    if (serial.empty() || serial.size() > 255 || serial == "." || serial == ".." ||
        serial.find_first_of("/\\") != std::string_view::npos ||
        serial.find('\0') != std::string_view::npos) return {};
    return serial;
}
inline constexpr std::string_view capability = "qualified-source-v1";
// Bound one in-memory transaction and the number of transactions per lane
// export. These are transport caps, not glucose validation or storage policy.
inline constexpr size_t maximumBatchBytes = 64U * 1024U;
inline constexpr size_t maximumBatches = 64U;
inline constexpr bool owns(std::string_view path) { return path.starts_with(prefix); }
inline constexpr bool validRead(std::string_view path, uint32_t offset, uint32_t length) {
    return (path == capabilityPath || !laneSerial(path).empty()) &&
           offset == 0 && length == capability.size();
}
inline constexpr bool validBatch(std::string_view path, uint32_t offset, size_t length) {
    return path == batchPath && offset == 0 && length > 0 && length <= maximumBatchBytes;
}
} // namespace qualified_clone
