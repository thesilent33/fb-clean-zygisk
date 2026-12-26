#pragma once

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <string>
#include <unistd.h>
#include <vector>

namespace fbclean::ipc {

static constexpr uint32_t kMagicRequest = 0x46424331u;   // "FBC1"
static constexpr uint32_t kMagicResponse = 0x46425231u;  // "FBR1"
static constexpr uint32_t kMaxDexBytes = 8u * 1024u * 1024u;
static constexpr uint32_t kMaxConfigBytes = 512u * 1024u;

inline bool writeExact(int fd, const void *buf, size_t len) {
    const auto *ptr = static_cast<const uint8_t *>(buf);
    size_t written = 0;
    while (written < len) {
        ssize_t n = ::write(fd, ptr + written, len - written);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        written += static_cast<size_t>(n);
    }
    return true;
}

inline bool readExact(int fd, void *buf, size_t len) {
    auto *ptr = static_cast<uint8_t *>(buf);
    size_t got = 0;
    while (got < len) {
        ssize_t n = ::read(fd, ptr + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

inline bool writeU32(int fd, uint32_t value) {
    return writeExact(fd, &value, sizeof(value));
}

inline bool readU32(int fd, uint32_t &value) {
    return readExact(fd, &value, sizeof(value));
}

inline bool writeBlob(int fd, const void *data, uint32_t len) {
    if (!writeU32(fd, len)) return false;
    if (len == 0) return true;
    return writeExact(fd, data, len);
}

inline bool readBlob(int fd, std::vector<uint8_t> &out, uint32_t maxLen) {
    uint32_t len = 0;
    if (!readU32(fd, len)) return false;
    if (len > maxLen) return false;
    out.resize(len);
    if (len == 0) return true;
    return readExact(fd, out.data(), len);
}

inline bool readString(int fd, std::string &out, uint32_t maxLen) {
    uint32_t len = 0;
    if (!readU32(fd, len)) return false;
    if (len > maxLen) return false;
    out.resize(len);
    if (len == 0) return true;
    return readExact(fd, out.data(), len);
}

}  // namespace fbclean::ipc
