#include "include/elf_img.hpp"
#include "include/fbclean_log.hpp"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <elf.h>
#include <fcntl.h>
#include <mutex>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
extern "C" {
#include <xz.h>
}

namespace fbclean {

namespace {

std::once_flag gXzInitOnce;

void initXzTables() {
    std::call_once(gXzInitOnce, []() {
        xz_crc32_init();
        xz_crc64_init();
    });
}

bool endsWith(std::string_view str, std::string_view suffix) {
    return str.size() >= suffix.size() &&
           str.compare(str.size() - suffix.size(), suffix.size(), suffix) == 0;
}

}  // namespace

ElfImg::ElfImg(std::string_view librarySuffix) {
    if (!findLoadedLibrary(librarySuffix)) {
        LOGE("ElfImg: failed to find loaded library matching '%.*s'",
             static_cast<int>(librarySuffix.size()), librarySuffix.data());
        return;
    }

    int fd = ::open(libPath_.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        LOGE("ElfImg: open('%s') failed", libPath_.c_str());
        return;
    }

    struct stat st{};
    if (::fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(Elf64_Ehdr))) {
        ::close(fd);
        return;
    }

    auto fileSize = static_cast<size_t>(st.st_size);
    void *mapped = ::mmap(nullptr, fileSize, PROT_READ, MAP_PRIVATE, fd, 0);
    ::close(fd);
    if (mapped == MAP_FAILED) {
        LOGE("ElfImg: mmap('%s') failed", libPath_.c_str());
        return;
    }

    const auto *base = static_cast<const uint8_t *>(mapped);
    const auto *ehdr = reinterpret_cast<const Elf64_Ehdr *>(base);
    if (std::memcmp(ehdr->e_ident, ELFMAG, SELFMAG) == 0 && ehdr->e_ident[EI_CLASS] == ELFCLASS64) {
        // Compute runtime load bias from the first PT_LOAD segment
        if (ehdr->e_phoff + static_cast<size_t>(ehdr->e_phnum) * sizeof(Elf64_Phdr) <= fileSize) {
            const auto *phdrs = reinterpret_cast<const Elf64_Phdr *>(base + ehdr->e_phoff);
            for (uint16_t i = 0; i < ehdr->e_phnum; ++i) {
                if (phdrs[i].p_type == PT_LOAD) {
                    uintptr_t minVaddr = phdrs[i].p_vaddr - phdrs[i].p_offset;
                    loadBias_ = static_cast<intptr_t>(loadBase_) - static_cast<intptr_t>(minVaddr);
                    break;
                }
            }
        }
        symbols_.reserve(16384);
        indexElfBuffer(base, fileSize, true);
        std::sort(symbols_.begin(), symbols_.end(),
                  [](const auto &a, const auto &b) { return a.first < b.first; });
        symbols_.erase(
            std::unique(symbols_.begin(), symbols_.end(),
                        [](const auto &a, const auto &b) { return a.first == b.first; }),
            symbols_.end());
        valid_ = !symbols_.empty();
        LOGI("ElfImg: indexed %zu symbols from %s (base=0x%lx, bias=0x%lx)",
             symbols_.size(), libPath_.c_str(),
             static_cast<unsigned long>(loadBase_),
             static_cast<unsigned long>(loadBias_));
    }

    ::munmap(mapped, fileSize);
}

ElfImg::~ElfImg() = default;

bool ElfImg::findLoadedLibrary(std::string_view librarySuffix) {
    FILE *fp = ::fopen("/proc/self/maps", "re");
    if (!fp) return false;

    char line[1024];
    bool found = false;
    while (::fgets(line, sizeof(line), fp) != nullptr) {
        unsigned long start = 0, end = 0, offset = 0;
        char perms[8] = {};
        int pathStart = 0;
        if (std::sscanf(line, "%lx-%lx %7s %lx %*x:%*x %*u %n",
                        &start, &end, perms, &offset, &pathStart) < 4) {
            continue;
        }
        if (pathStart <= 0 || line[pathStart] == '\0') continue;

        char *path = line + pathStart;
        size_t len = std::strlen(path);
        while (len > 0 && (path[len - 1] == '\n' || path[len - 1] == '\r')) {
            path[--len] = '\0';
        }
        std::string_view pathView(path, len);
        if (!endsWith(pathView, librarySuffix)) continue;

        // First mapping (usually offset 0) gives the module base address
        if (!found || offset == 0) {
            loadBase_ = static_cast<uintptr_t>(start - offset);
            libPath_.assign(pathView);
            found = true;
            if (offset == 0) break;
        }
    }
    ::fclose(fp);
    return found;
}

void ElfImg::indexElfBuffer(const uint8_t *base, size_t size, bool parseDebugData) {
    if (size < sizeof(Elf64_Ehdr)) return;
    const auto *ehdr = reinterpret_cast<const Elf64_Ehdr *>(base);
    if (std::memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0 || ehdr->e_ident[EI_CLASS] != ELFCLASS64) {
        return;
    }
    if (ehdr->e_shoff == 0 || ehdr->e_shnum == 0 ||
        ehdr->e_shoff + static_cast<size_t>(ehdr->e_shnum) * sizeof(Elf64_Shdr) > size) {
        return;
    }

    const auto *shdrs = reinterpret_cast<const Elf64_Shdr *>(base + ehdr->e_shoff);
    const char *shstrtab = nullptr;
    size_t shstrtabSize = 0;
    if (ehdr->e_shstrndx < ehdr->e_shnum) {
        const auto &sh = shdrs[ehdr->e_shstrndx];
        if (sh.sh_offset + sh.sh_size <= size) {
            shstrtab = reinterpret_cast<const char *>(base + sh.sh_offset);
            shstrtabSize = sh.sh_size;
        }
    }

    const Elf64_Shdr *debugDataSec = nullptr;

    for (uint16_t i = 0; i < ehdr->e_shnum; ++i) {
        const auto &sh = shdrs[i];
        if ((sh.sh_type == SHT_SYMTAB || sh.sh_type == SHT_DYNSYM) &&
            sh.sh_entsize == sizeof(Elf64_Sym) &&
            sh.sh_link < ehdr->e_shnum &&
            sh.sh_offset + sh.sh_size <= size) {
            const auto &strSh = shdrs[sh.sh_link];
            if (strSh.sh_offset + strSh.sh_size > size) continue;

            const auto *syms = reinterpret_cast<const Elf64_Sym *>(base + sh.sh_offset);
            size_t count = sh.sh_size / sizeof(Elf64_Sym);
            const char *strtab = reinterpret_cast<const char *>(base + strSh.sh_offset);
            size_t strSize = strSh.sh_size;

            for (size_t j = 0; j < count; ++j) {
                const auto &sym = syms[j];
                if (sym.st_value == 0 || sym.st_name == 0 || sym.st_name >= strSize) continue;
                const char *name = strtab + sym.st_name;
                if (name[0] == '\0') continue;
                uintptr_t addr = static_cast<uintptr_t>(loadBias_ + static_cast<intptr_t>(sym.st_value));
                symbols_.emplace_back(name, addr);
            }
        } else if (parseDebugData && shstrtab != nullptr && sh.sh_name < shstrtabSize) {
            const char *secName = shstrtab + sh.sh_name;
            if (std::strcmp(secName, ".gnu_debugdata") == 0 && sh.sh_offset + sh.sh_size <= size) {
                debugDataSec = &sh;
            }
        }
    }

    if (parseDebugData && debugDataSec != nullptr && debugDataSec->sh_size > 0) {
        std::vector<uint8_t> decompressed;
        if (decompressXz(base + debugDataSec->sh_offset, debugDataSec->sh_size, decompressed)) {
            indexElfBuffer(decompressed.data(), decompressed.size(), false);
        } else {
            LOGW("ElfImg: failed to decompress .gnu_debugdata (%llu bytes)",
                 static_cast<unsigned long long>(debugDataSec->sh_size));
        }
    }
}

bool ElfImg::decompressXz(const uint8_t *src, size_t srcLen, std::vector<uint8_t> &out) const {
    initXzTables();
    struct xz_dec *dec = xz_dec_init(XZ_DYNALLOC, 1u << 26);
    if (!dec) return false;

    uint8_t chunk[16384];
    struct xz_buf buf{};
    buf.in = src;
    buf.in_pos = 0;
    buf.in_size = srcLen;
    buf.out = chunk;
    buf.out_pos = 0;
    buf.out_size = sizeof(chunk);

    bool ok = false;
    constexpr size_t kMaxUncompressed = 64u * 1024u * 1024u;
    while (true) {
        enum xz_ret ret = xz_dec_run(dec, &buf);
        if (buf.out_pos > 0) {
            if (out.size() + buf.out_pos > kMaxUncompressed) {
                ok = false;
                break;
            }
            out.insert(out.end(), chunk, chunk + buf.out_pos);
            buf.out_pos = 0;
        }
        if (ret == XZ_STREAM_END) {
            ok = true;
            break;
        }
        if (ret != XZ_OK && ret != XZ_UNSUPPORTED_CHECK) {
            ok = false;
            break;
        }
        if (buf.in_pos == buf.in_size && ret == XZ_OK) {
            ok = false;
            break;
        }
    }

    xz_dec_end(dec);
    return ok;
}

void *ElfImg::getSymbolAddress(std::string_view symbolName) const {
    auto it = std::lower_bound(
        symbols_.begin(), symbols_.end(), symbolName,
        [](const auto &entry, std::string_view key) { return entry.first < key; });
    if (it == symbols_.end() || it->first != symbolName) return nullptr;
    return reinterpret_cast<void *>(it->second);
}

void *ElfImg::getSymbolPrefixAddress(std::string_view symbolPrefix) const {
    auto it = std::lower_bound(
        symbols_.begin(), symbols_.end(), symbolPrefix,
        [](const auto &entry, std::string_view key) { return entry.first < key; });
    if (it != symbols_.end() &&
        it->first.size() >= symbolPrefix.size() &&
        it->first.compare(0, symbolPrefix.size(), symbolPrefix) == 0) {
        return reinterpret_cast<void *>(it->second);
    }
    return nullptr;
}

}  // namespace fbclean
