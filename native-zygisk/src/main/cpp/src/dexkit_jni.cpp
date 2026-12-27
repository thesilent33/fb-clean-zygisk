#include "include/fbclean_log.hpp"

#include <algorithm>
#include <dexkit.h>
#include <fcntl.h>
#include <jni.h>
#include <memory>
#include <sstream>
#include <string>
#include <unistd.h>
#include <vector>

namespace fbclean {

namespace {

bool isRawDexFile(const std::string &path) {
    int fd = ::open(path.c_str(), O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return false;
    uint8_t magic[4] = {};
    ssize_t n = ::read(fd, magic, sizeof(magic));
    ::close(fd);
    return n == 4 && magic[0] == 'd' && magic[1] == 'e' && magic[2] == 'x' && magic[3] == '\n';
}

std::string jstringToStd(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

std::vector<std::string> jstringArrayToVec(JNIEnv *env, jobjectArray arr) {
    std::vector<std::string> out;
    if (!arr) return out;
    jsize len = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            break;
        }
        out.push_back(jstringToStd(env, item));
        if (item) env->DeleteLocalRef(item);
    }
    return out;
}

std::vector<std::vector<std::string>> jstring2DArrayToVec(JNIEnv *env, jobjectArray arr) {
    std::vector<std::vector<std::string>> out;
    if (!arr) return out;
    jsize len = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        auto sub = static_cast<jobjectArray>(env->GetObjectArrayElement(arr, i));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            break;
        }
        out.push_back(jstringArrayToVec(env, sub));
        if (sub) env->DeleteLocalRef(sub);
    }
    return out;
}

void appendJsonEscaped(std::ostringstream &oss, const std::string &s) {
    oss << '"';
    for (unsigned char c : s) {
        switch (c) {
            case '"': oss << "\\\""; break;
            case '\\': oss << "\\\\"; break;
            case '\n': oss << "\\n"; break;
            case '\r': oss << "\\r"; break;
            case '\t': oss << "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    oss << buf;
                } else {
                    oss << static_cast<char>(c);
                }
        }
    }
    oss << '"';
}

jbyteArray JNICALL nativeScanDexPaths(JNIEnv *env, jclass /*clazz*/,
                                      jobjectArray jPaths,
                                      jobjectArray jClassKeys,
                                      jobjectArray jClassStrings,
                                      jobjectArray jMethodKeys,
                                      jobjectArray jMethodStrings) {
    auto paths = jstringArrayToVec(env, jPaths);
    auto classKeys = jstringArrayToVec(env, jClassKeys);
    auto classStrings = jstring2DArrayToVec(env, jClassStrings);
    auto methodKeys = jstringArrayToVec(env, jMethodKeys);
    auto methodStrings = jstring2DArrayToVec(env, jMethodStrings);

    dexkit::DexKit kit;
    long nproc = ::sysconf(_SC_NPROCESSORS_ONLN);
    int threads = static_cast<int>(std::clamp(nproc > 0 ? (nproc / 2) : 2L, 2L, 4L));
    kit.SetThreadNum(threads);

    for (const auto &path : paths) {
        if (path.empty()) continue;
        if (isRawDexFile(path)) {
            auto memMap = std::make_unique<dexkit::MemMap>(path);
            if (memMap->ok()) {
                kit.AddImage(std::move(memMap));
            }
        } else {
            kit.AddDexPath(path, 2);
        }
    }

    int dexNum = kit.GetDexNum();
    LOGI("DexKit loaded %d DEX images from %zu candidate paths (threads=%d)",
         dexNum, paths.size(), threads);

    std::ostringstream oss;
    oss << "{\"scanned_dex_count\":" << dexNum << ",\"classes\":{";

    // 1. Batch class queries
    if (!classKeys.empty() && classKeys.size() == classStrings.size() && dexNum > 0) {
        flatbuffers::FlatBufferBuilder fbb(4096);
        std::vector<flatbuffers::Offset<dexkit::schema::BatchUsingStringsMatcher>> matchers;
        matchers.reserve(classKeys.size());
        for (size_t i = 0; i < classKeys.size(); ++i) {
            std::vector<flatbuffers::Offset<dexkit::schema::StringMatcher>> strMatchers;
            for (const auto &needle : classStrings[i]) {
                strMatchers.push_back(dexkit::schema::CreateStringMatcherDirect(
                    fbb, needle.c_str(), dexkit::schema::StringMatchType::Contains, false));
            }
            matchers.push_back(dexkit::schema::CreateBatchUsingStringsMatcherDirect(
                fbb, classKeys[i].c_str(), &strMatchers));
        }
        auto query = dexkit::schema::CreateBatchFindClassUsingStringsDirect(
            fbb, nullptr, nullptr, false, nullptr, &matchers);
        fbb.Finish(query);

        auto *queryRoot = flatbuffers::GetRoot<dexkit::schema::BatchFindClassUsingStrings>(
            fbb.GetBufferPointer());
        auto resBuf = kit.BatchFindClassUsingStrings(queryRoot);
        if (resBuf && resBuf->GetSize() > 0) {
            auto *holder = flatbuffers::GetRoot<dexkit::schema::BatchClassMetaArrayHolder>(
                resBuf->GetBufferPointer());
            if (holder && holder->items()) {
                bool firstKey = true;
                for (const auto *entry : *holder->items()) {
                    if (!entry || !entry->union_key()) continue;
                    if (!firstKey) oss << ',';
                    firstKey = false;
                    appendJsonEscaped(oss, entry->union_key()->str());
                    oss << ":[";
                    if (entry->classes()) {
                        bool firstVal = true;
                        size_t cap = 0;
                        for (const auto *cls : *entry->classes()) {
                            if (!cls || !cls->dex_descriptor()) continue;
                            if (cap >= 25) break;
                            if (!firstVal) oss << ',';
                            firstVal = false;
                            appendJsonEscaped(oss, cls->dex_descriptor()->str());
                            ++cap;
                        }
                    }
                    oss << ']';
                }
            }
        }
    }

    oss << "},\"methods\":{";

    // 2. Batch method queries
    if (!methodKeys.empty() && methodKeys.size() == methodStrings.size() && dexNum > 0) {
        flatbuffers::FlatBufferBuilder fbb(4096);
        std::vector<flatbuffers::Offset<dexkit::schema::BatchUsingStringsMatcher>> matchers;
        matchers.reserve(methodKeys.size());
        for (size_t i = 0; i < methodKeys.size(); ++i) {
            std::vector<flatbuffers::Offset<dexkit::schema::StringMatcher>> strMatchers;
            for (const auto &needle : methodStrings[i]) {
                strMatchers.push_back(dexkit::schema::CreateStringMatcherDirect(
                    fbb, needle.c_str(), dexkit::schema::StringMatchType::Contains, false));
            }
            matchers.push_back(dexkit::schema::CreateBatchUsingStringsMatcherDirect(
                fbb, methodKeys[i].c_str(), &strMatchers));
        }
        auto query = dexkit::schema::CreateBatchFindMethodUsingStringsDirect(
            fbb, nullptr, nullptr, false, nullptr, nullptr, &matchers);
        fbb.Finish(query);

        auto *queryRoot = flatbuffers::GetRoot<dexkit::schema::BatchFindMethodUsingStrings>(
            fbb.GetBufferPointer());
        auto resBuf = kit.BatchFindMethodUsingStrings(queryRoot);
        if (resBuf && resBuf->GetSize() > 0) {
            auto *holder = flatbuffers::GetRoot<dexkit::schema::BatchMethodMetaArrayHolder>(
                resBuf->GetBufferPointer());
            if (holder && holder->items()) {
                bool firstKey = true;
                for (const auto *entry : *holder->items()) {
                    if (!entry || !entry->union_key()) continue;
                    if (!firstKey) oss << ',';
                    firstKey = false;
                    appendJsonEscaped(oss, entry->union_key()->str());
                    oss << ":[";
                    if (entry->methods()) {
                        bool firstVal = true;
                        size_t cap = 0;
                        for (const auto *m : *entry->methods()) {
                            if (!m || !m->dex_descriptor()) continue;
                            if (cap >= 25) break;
                            if (!firstVal) oss << ',';
                            firstVal = false;
                            appendJsonEscaped(oss, m->dex_descriptor()->str());
                            ++cap;
                        }
                    }
                    oss << ']';
                }
            }
        }
    }

    oss << "}}";
    std::string json = oss.str();

    // Return raw UTF-8 byte[] so arbitrary Unicode in DEX descriptors never aborts NewStringUTF.
    auto len = static_cast<jsize>(json.size());
    jbyteArray outArr = env->NewByteArray(len);
    if (!outArr) return nullptr;
    if (len > 0) {
        env->SetByteArrayRegion(outArr, 0, len, reinterpret_cast<const jbyte *>(json.data()));
    }
    return outArr;
}

}  // namespace

extern "C" __attribute__((visibility("default")))
bool fbclean_register_dexkit_natives(JNIEnv *env, jclass bridgeClass) {
    static const JNINativeMethod kMethods[] = {
        {"nativeScanDexPaths",
         "([Ljava/lang/String;[Ljava/lang/String;[[Ljava/lang/String;[Ljava/lang/String;[[Ljava/lang/String;)[B",
         reinterpret_cast<void *>(nativeScanDexPaths)},
    };
    return env->RegisterNatives(bridgeClass, kMethods,
                                static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0]))) == JNI_OK;
}

}  // namespace fbclean
