#include "include/fbclean_log.hpp"
#include "include/ipc_protocol.hpp"
#include "include/zygisk.hpp"

#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <string_view>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace {

constexpr const char *kModDexPath = "/data/adb/modules/fb_clean_zygisk/assets/mod.dex";
constexpr const char *kModuleConfigPath = "/data/adb/modules/fb_clean_zygisk/config.json";
constexpr uint32_t kMinAppUid = 10000u;
constexpr uint32_t kMaxUserId = 1000u;

struct UserPaths {
    std::string appConfig;
    std::string publicDocsDir;
    std::string publicBackupDir;
    std::string publicBackup;
    std::string moduleConfig;
};

UserPaths buildUserPaths(uint32_t userId) {
    UserPaths p;
    std::string uStr = std::to_string(userId);
    p.appConfig = "/data/user/" + uStr + "/com.facebook.katana/files/fbclean_config.json";
    p.publicDocsDir = "/data/media/" + uStr + "/Documents";
    p.publicBackupDir = p.publicDocsDir + "/FBClean";
    p.publicBackup = p.publicBackupDir + "/config.json";
    p.moduleConfig = (userId == 0)
                         ? std::string(kModuleConfigPath)
                         : ("/data/adb/modules/fb_clean_zygisk/config_u" + uStr + ".json");
    return p;
}

bool readRegularFileBytes(const char *path, std::vector<uint8_t> &out, size_t maxBytes) {
    int fd = ::open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return false;
    struct stat st{};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size <= 0 ||
        static_cast<size_t>(st.st_size) > maxBytes) {
        ::close(fd);
        return false;
    }
    out.resize(static_cast<size_t>(st.st_size));
    bool ok = fbclean::ipc::readExact(fd, out.data(), out.size());
    ::close(fd);
    if (!ok) out.clear();
    return ok;
}

bool readModDexVerified(std::vector<uint8_t> &out) {
    int fd = ::open(kModDexPath, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) {
        LOGE("Companion failed to open %s (errno=%d)", kModDexPath, errno);
        return false;
    }
    struct stat st{};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        LOGE("Companion rejected non-regular mod.dex");
        return false;
    }
    if (st.st_uid != 0 || (st.st_mode & 0022) != 0) {
        ::close(fd);
        LOGE("Companion rejected mod.dex with unsafe ownership/mode (uid=%u mode=0%o)",
             static_cast<unsigned>(st.st_uid), static_cast<unsigned>(st.st_mode & 0777));
        return false;
    }
    if (st.st_size < 112 || static_cast<size_t>(st.st_size) > fbclean::ipc::kMaxDexBytes) {
        ::close(fd);
        LOGE("Companion rejected mod.dex with invalid size (%lld)", static_cast<long long>(st.st_size));
        return false;
    }

    out.resize(static_cast<size_t>(st.st_size));
    bool ok = fbclean::ipc::readExact(fd, out.data(), out.size());
    ::close(fd);
    if (!ok) {
        out.clear();
        return false;
    }

    // Verify DEX magic ("dex\n")
    if (out[0] != 'd' || out[1] != 'e' || out[2] != 'x' || out[3] != '\n') {
        out.clear();
        LOGE("Companion rejected mod.dex with invalid DEX magic");
        return false;
    }
    return true;
}

bool isPlausibleJsonConfig(const std::vector<uint8_t> &data) {
    if (data.size() < 2 || data.size() > fbclean::ipc::kMaxConfigBytes) return false;
    size_t first = data.size();
    size_t last = 0;
    for (size_t i = 0; i < data.size(); ++i) {
        uint8_t b = data[i];
        if (b == 0) return false;  // reject embedded NUL bytes
        if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
            if (first == data.size()) first = i;
            last = i;
        }
    }
    return first < data.size() && data[first] == '{' && data[last] == '}';
}

bool isAutoBackupDisabled(const std::vector<uint8_t> &data) {
    std::string_view sv(reinterpret_cast<const char *>(data.data()), data.size());
    constexpr std::string_view kKey = "\"auto_backup\"";
    size_t pos = sv.find(kKey);
    if (pos == std::string_view::npos) return false;
    pos += kKey.size();
    while (pos < sv.size() && std::isspace(static_cast<unsigned char>(sv[pos]))) ++pos;
    if (pos >= sv.size() || sv[pos] != ':') return false;
    ++pos;
    while (pos < sv.size() && std::isspace(static_cast<unsigned char>(sv[pos]))) ++pos;
    return sv.compare(pos, 5, "false") == 0;
}

bool getRegularFileMeta(const std::string &path, time_t &mtimeOut, off_t &sizeOut) {
    struct stat st{};
    if (::lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return false;
    mtimeOut = st.st_mtime;
    sizeOut = st.st_size;
    return true;
}

bool resolveDocsOwner(const std::string &docsDir, uid_t &uidOut, gid_t &gidOut) {
    uidOut = 1023;  // media_rw fallback
    gidOut = 1023;
    struct stat st{};
    if (::lstat(docsDir.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) {
        uidOut = st.st_uid;
        gidOut = st.st_gid;
        return true;
    }
    return false;
}

bool ensurePublicBackupDir(const UserPaths &paths) {
    uid_t ownerUid = 1023;
    gid_t ownerGid = 1023;
    resolveDocsOwner(paths.publicDocsDir, ownerUid, ownerGid);

    if (::mkdir(paths.publicBackupDir.c_str(), 0770) != 0 && errno != EEXIST) {
        return false;
    }
    int dirFd = ::open(paths.publicBackupDir.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dirFd < 0) {
        LOGW("Companion refused non-directory/symlink backup dir: %s", paths.publicBackupDir.c_str());
        return false;
    }
    ::fchown(dirFd, ownerUid, ownerGid);
    ::fchmod(dirFd, 0770);
    ::close(dirFd);
    return true;
}

bool writeFileAtomic(const std::string &path,
                     const std::vector<uint8_t> &data,
                     mode_t mode,
                     bool matchMediaOwner,
                     const std::string &docsDir) {
    // Refuse to replace a symlink at the destination path
    struct stat existingSt{};
    if (::lstat(path.c_str(), &existingSt) == 0 && !S_ISREG(existingSt.st_mode)) {
        LOGW("Companion refused to overwrite non-regular path: %s", path.c_str());
        return false;
    }

    std::string tmpPath = path + ".tmp." + std::to_string(static_cast<long>(::getpid()));
    ::unlink(tmpPath.c_str());
    int fd = ::open(tmpPath.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, mode);
    if (fd < 0) return false;

    bool ok = fbclean::ipc::writeExactFile(fd, data.data(), data.size());
    if (ok && matchMediaOwner) {
        uid_t ownerUid = 1023;
        gid_t ownerGid = 1023;
        resolveDocsOwner(docsDir, ownerUid, ownerGid);
        ::fchown(fd, ownerUid, ownerGid);
    }
    if (ok) {
        ::fchmod(fd, mode);
        ::fsync(fd);
    }
    ::close(fd);

    if (!ok) {
        ::unlink(tmpPath.c_str());
        return false;
    }
    if (::rename(tmpPath.c_str(), path.c_str()) != 0) {
        ::unlink(tmpPath.c_str());
        return false;
    }
    return true;
}

std::string syncAndMaybeRestoreConfig(const UserPaths &paths) {
    time_t appMtime = 0, pubMtime = 0, modMtime = 0;
    off_t appSize = 0, pubSize = 0, modSize = 0;

    bool hasApp = getRegularFileMeta(paths.appConfig, appMtime, appSize) && appSize > 2;
    bool hasPub = getRegularFileMeta(paths.publicBackup, pubMtime, pubSize) && pubSize > 2;
    bool hasMod = getRegularFileMeta(paths.moduleConfig, modMtime, modSize) && modSize > 2;

    if (hasApp) {
        std::vector<uint8_t> appBytes;
        if (readRegularFileBytes(paths.appConfig.c_str(), appBytes, fbclean::ipc::kMaxConfigBytes) &&
            isPlausibleJsonConfig(appBytes)) {
            bool autoBackupEnabled = !isAutoBackupDisabled(appBytes);
            if (autoBackupEnabled && (!hasPub || appMtime > pubMtime)) {
                if (ensurePublicBackupDir(paths)) {
                    writeFileAtomic(paths.publicBackup, appBytes, 0660, true, paths.publicDocsDir);
                }
            }
            if (!hasMod || appMtime > modMtime) {
                writeFileAtomic(paths.moduleConfig, appBytes, 0600, false, paths.publicDocsDir);
            }
        }
        return {};
    }

    // App internal config missing (fresh install or clear data): restore newest valid backup.
    std::string restoreSrc;
    if (hasPub && hasMod) {
        restoreSrc = (pubMtime >= modMtime) ? paths.publicBackup : paths.moduleConfig;
    } else if (hasPub) {
        restoreSrc = paths.publicBackup;
    } else if (hasMod) {
        restoreSrc = paths.moduleConfig;
    }

    if (!restoreSrc.empty()) {
        std::vector<uint8_t> restored;
        if (readRegularFileBytes(restoreSrc.c_str(), restored, fbclean::ipc::kMaxConfigBytes) &&
            isPlausibleJsonConfig(restored)) {
            LOGI("Companion restoring config from %s (%zu bytes)", restoreSrc.c_str(), restored.size());
            return std::string(reinterpret_cast<const char *>(restored.data()), restored.size());
        }
    }
    return {};
}

void companion_handler(int clientFd) {
    fbclean::ipc::setSocketTimeouts(clientFd);

    struct ucred cred{};
    socklen_t credLen = sizeof(cred);
    if (::getsockopt(clientFd, SOL_SOCKET, SO_PEERCRED, &cred, &credLen) != 0 || cred.uid != 0) {
        LOGE("Companion rejected unauthorized peer (uid=%u)", static_cast<unsigned>(cred.uid));
        return;
    }

    uint32_t magic = 0;
    uint32_t uid = 0;
    if (!fbclean::ipc::readU32(clientFd, magic) || magic != fbclean::ipc::kMagicRequest) {
        LOGE("Companion rejected invalid request magic");
        return;
    }
    if (!fbclean::ipc::readU32(clientFd, uid)) {
        return;
    }

    uint32_t userId = uid / 100000u;
    if (uid < kMinAppUid || userId > kMaxUserId) {
        LOGE("Companion rejected out-of-range target uid=%u", uid);
        return;
    }

    std::vector<uint8_t> dexBytes;
    bool dexOk = readModDexVerified(dexBytes);

    UserPaths paths = buildUserPaths(userId);
    std::string restoredConfig = dexOk ? syncAndMaybeRestoreConfig(paths) : std::string{};

    fbclean::ipc::writeU32(clientFd, fbclean::ipc::kMagicResponse);
    fbclean::ipc::writeU32(clientFd, dexOk ? 1u : 0u);
    fbclean::ipc::writeBlob(clientFd, dexBytes.data(), static_cast<uint32_t>(dexBytes.size()));
    fbclean::ipc::writeBlob(clientFd, restoredConfig.data(), static_cast<uint32_t>(restoredConfig.size()));
}

}  // namespace

REGISTER_ZYGISK_COMPANION(companion_handler)
