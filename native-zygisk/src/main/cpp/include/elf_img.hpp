#pragma once

#include <cstdint>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace fbclean {

/**
 * Lightweight ELF64 parser for Android 13+ (arm64-v8a) that resolves exported (.dynsym),
 * static (.symtab), and XZ-compressed MiniDebugInfo (.gnu_debugdata) symbols from loaded libraries.
 * Uses a sorted vector for O(log N) exact and prefix symbol lookups with low heap footprint.
 */
class ElfImg {
public:
    explicit ElfImg(std::string_view librarySuffix);
    ~ElfImg();

    ElfImg(const ElfImg &) = delete;
    ElfImg &operator=(const ElfImg &) = delete;

    [[nodiscard]] bool isValid() const { return valid_; }
    [[nodiscard]] void *getSymbolAddress(std::string_view symbolName) const;
    [[nodiscard]] void *getSymbolPrefixAddress(std::string_view symbolPrefix) const;

private:
    bool findLoadedLibrary(std::string_view librarySuffix);
    void indexElfBuffer(const uint8_t *base, size_t size, bool parseDebugData);
    bool decompressXz(const uint8_t *src, size_t srcLen, std::vector<uint8_t> &out) const;

    bool valid_ = false;
    uintptr_t loadBase_ = 0;
    intptr_t loadBias_ = 0;
    std::string libPath_;
    std::vector<std::pair<std::string, uintptr_t>> symbols_;
};

}  // namespace fbclean
