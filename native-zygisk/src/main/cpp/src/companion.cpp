#include "include/fbclean_log.hpp"
#include "include/ipc_protocol.hpp"
#include "include/zygisk.hpp"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace {

constexpr const char *kModDexPath = "/data/adb/modules/fb_clean_zygisk/assets/mod.dex";
constexpr const char *kModuleConfigPath = "/data/adb/modules/fb_clean_zygisk/config.json";
constexpr const char *kPublicDocsDir = "/data/media/0/Documents";
constexpr const char *kPublicBackupDir = "/data/media/0/Documents/FBClean";
constexpr const char *kPublicBackupPath = "/data/media/0/Documents/FBClean/config.json";
constexpr const char *kAppConfigPath = "/data/user/0/com.facebook.katana/files/fbclean_config.json";

bool readFileBytes(const char *path, std::vector<uint8_t> &out, size_t maxBytes) {
    int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    struct stat st{};
    if (::fstat(fd, &st) != 0 || st.st_size <= 0 || static_cast<size_t>(st.st_size) > maxBytes) {
        ::close(fd);
        return false;
    }
    out.resize(static_cast<size_t>(st.st_size));
    bool ok = fbclean::ipc::readExact(fd, out.data(), out.size());
    ::close(fd);
    if (!ok) out.clear();
    return ok;
}

bool getFileMtime(const char *path, time_t &mtimeOut, off_t &sizeOut) {
    struct stat st{};
    if (::stat(path, &st) != 0 || !S_ISREG(st.st_mode)) return false;
    mtimeOut = st.st_mtime;
    sizeOut = st.st_size;
    return true;
}

void ensurePublicBackupDir() {
    struct stat docsSt{};
    uid_t ownerUid = 1023;  // media_rw fallback
    gid_t ownerGid = 1023;
    if (::stat(kPublicDocsDir, &docsSt) == 0) {
        ownerUid = docsSt.st_uid;
        ownerGid = docsSt.st_gid;
    }
    if (::mkdir(kPublicBackupDir, 0770) == 0 || errno == EEXIST) {
        ::chown(kPublicBackupDir, ownerUid, ownerGid);
        ::chmod(kPublicBackupDir, 0770);
    }
}

bool writeFileAtomic(const char *path, const std::vector<uint8_t> &data, mode_t mode, bool matchMediaOwner) {
    std::string tmpPath = std::string(path) + ".tmp";
    int fd = ::open(tmpPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (fd < 0) return false;
    bool ok = fbclean::ipc::writeExact(fd, data.data(), data.size());
    if (ok) ::fsync(fd);
    ::close(fd);
    if (!ok) {
        ::unlink(tmpPath.c_str());
        return false;
    }
    if (matchMediaOwner) {
        struct stat docsSt{};
        if (::stat(kPublicDocsDir, &docsSt) == 0) {
            ::chown(tmpPath.c_str(), docsSt.st_uid, docsSt.st_gid);
        }
    }
    ::chmod(tmpPath.c_str(), mode);
    if (::rename(tmpPath.c_str(), path) != 0) {
        ::unlink(tmpPath.c_str());
        return false;
    }
    return true;
}

std::string syncAndMaybeRestoreConfig() {
    time_t appMtime = 0, pubMtime = 0, modMtime = 0;
    off_t appSize = 0, pubSize = 0, modSize = 0;

    bool hasApp = getFileMtime(kAppConfigPath, appMtime, appSize) && appSize > 2;
    bool hasPub = getFileMtime(kPublicBackupPath, pubMtime, pubSize) && pubSize > 2;
    bool hasMod = getFileMtime(kModuleConfigPath, modMtime, modSize) && modSize > 2;

    if (hasApp) {
        std::vector<uint8_t> appBytes;
        if (readFileBytes(kAppConfigPath, appBytes, fbclean::ipc::kMaxConfigBytes)) {
            // Two-way startup sync: keep external & module backup up-to-date.
            if (!hasPub || appMtime > pubMtime) {
                ensurePublicBackupDir();
                writeFileAtomic(kPublicBackupPath, appBytes, 0660, true);
            }
            if (!hasMod || appMtime > modMtime) {
                writeFileAtomic(kModuleConfigPath, appBytes, 0600, false);
            }
        }
        return {};
    }

    // App internal config missing (fresh install or clear data): restore newest backup.
    const char *restoreSrc = nullptr;
    if (hasPub && hasMod) {
        restoreSrc = (pubMtime >= modMtime) ? kPublicBackupPath : kModuleConfigPath;
    } else if (hasPub) {
        restoreSrc = kPublicBackupPath;
    } else if (hasMod) {
        restoreSrc = kModuleConfigPath;
    }

    if (restoreSrc != nullptr) {
        std::vector<uint8_t> restored;
        if (readFileBytes(restoreSrc, restored, fbclean::ipc::kMaxConfigBytes)) {
            LOGI("Companion restoring config from %s (%zu bytes)", restoreSrc, restored.size());
            return std::string(reinterpret_cast<const char *>(restored.data()), restored.size());
        }
    }
    return {};
}

void companion_handler(int clientFd) {
    uint32_t magic = 0;
    uint32_t uid = 0;
    if (!fbclean::ipc::readU32(clientFd, magic) || magic != fbclean::ipc::kMagicRequest) {
        LOGE("Companion rejected invalid request magic");
        return;
    }
    if (!fbclean::ipc::readU32(clientFd, uid)) {
        return;
    }

    std::vector<uint8_t> dexBytes;
    bool dexOk = readFileBytes(kModDexPath, dexBytes, fbclean::ipc::kMaxDexBytes);
    if (!dexOk) {
        LOGE("Companion failed to read %s (errno=%d)", kModDexPath, errno);
    }

    std::string restoredConfig = syncAndMaybeRestoreConfig();

    fbclean::ipc::writeU32(clientFd, fbclean::ipc::kMagicResponse);
    fbclean::ipc::writeU32(clientFd, dexOk ? 1u : 0u);
    fbclean::ipc::writeBlob(clientFd, dexBytes.data(), static_cast<uint32_t>(dexBytes.size()));
    fbclean::ipc::writeBlob(clientFd, restoredConfig.data(), static_cast<uint32_t>(restoredConfig.size()));
}

}  // namespace

REGISTER_ZYGISK_COMPANION(companion_handler)
