#include "include/fbclean_log.hpp"
#include "include/ipc_protocol.hpp"
#include "include/zygisk.hpp"

#include <cstring>
#include <jni.h>
#include <memory>
#include <string>
#include <unistd.h>
#include <vector>

namespace fbclean {
bool initArtHookEngine(JNIEnv *env);
bool registerArtHookNatives(JNIEnv *env, jclass bridgeClass);
}  // namespace fbclean

extern "C" bool fbclean_register_dexkit_natives(JNIEnv *env, jclass bridgeClass);

namespace {

constexpr const char *kTargetProcess = "com.facebook.katana";
std::vector<uint8_t> *gPinnedModDex = nullptr;

class ScopedLocalFrame {
public:
    ScopedLocalFrame(JNIEnv *env, jint capacity) : env_(env) {
        pushed_ = (env_->PushLocalFrame(capacity) == JNI_OK);
    }
    ~ScopedLocalFrame() {
        if (pushed_) {
            env_->PopLocalFrame(nullptr);
        }
    }
    [[nodiscard]] bool ok() const { return pushed_; }

private:
    JNIEnv *env_;
    bool pushed_ = false;
};

bool clearIfException(JNIEnv *env, const char *stage) {
    if (env->ExceptionCheck()) {
        LOGE("JNI exception at %s", stage);
        env->ExceptionDescribe();
        env->ExceptionClear();
        return true;
    }
    return false;
}

class FBCleanZygiskModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (args == nullptr || args->nice_name == nullptr) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        const char *proc = env_->GetStringUTFChars(args->nice_name, nullptr);
        bool isTarget = (proc != nullptr && std::strcmp(proc, kTargetProcess) == 0);
        if (proc != nullptr) {
            env_->ReleaseStringUTFChars(args->nice_name, proc);
        }

        if (!isTarget) {
            // Unload immediately from every non-Facebook process and Facebook sub-processes.
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        active_ = true;
        // One-shot companion handshake BEFORE specialize; close FD immediately to satisfy Zygote fdsan.
        int fd = api_->connectCompanion();
        if (fd < 0) {
            LOGE("preAppSpecialize: connectCompanion() failed");
            active_ = false;
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        fbclean::ipc::setSocketTimeouts(fd);

        bool ok = fbclean::ipc::writeU32(fd, fbclean::ipc::kMagicRequest) &&
                  fbclean::ipc::writeU32(fd, static_cast<uint32_t>(args->uid));

        uint32_t respMagic = 0;
        uint32_t dexOk = 0;
        if (ok &&
            fbclean::ipc::readU32(fd, respMagic) &&
            respMagic == fbclean::ipc::kMagicResponse &&
            fbclean::ipc::readU32(fd, dexOk) &&
            fbclean::ipc::readBlob(fd, modDex_, fbclean::ipc::kMaxDexBytes) &&
            fbclean::ipc::readString(fd, restoredConfig_, fbclean::ipc::kMaxConfigBytes)) {
            if (dexOk == 0 || modDex_.empty()) {
                LOGE("preAppSpecialize: companion returned empty mod.dex");
                active_ = false;
            } else {
                LOGI("preAppSpecialize: received mod.dex (%zu bytes), restoredConfig (%zu bytes)",
                     modDex_.size(), restoredConfig_.size());
            }
        } else {
            LOGE("preAppSpecialize: companion IPC read failed");
            active_ = false;
        }

        ::close(fd);
        if (!active_) {
            modDex_.clear();
            restoredConfig_.clear();
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs * /*args*/) override {
        if (!active_ || modDex_.empty()) {
            return;
        }

        if (!fbclean::initArtHookEngine(env_)) {
            LOGE("postAppSpecialize: LSPlant initialization failed");
            modDex_.clear();
            restoredConfig_.clear();
            return;
        }

        if (!loadAndBootstrapModDex()) {
            LOGE("postAppSpecialize: failed to bootstrap mod.dex");
        }
        restoredConfig_.clear();
        restoredConfig_.shrink_to_fit();
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs * /*args*/) override {
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

private:
    bool loadAndBootstrapModDex() {
        ScopedLocalFrame frame(env_, 32);
        if (!frame.ok()) {
            LOGE("PushLocalFrame failed");
            return false;
        }

        // Pin mod.dex bytes for process lifetime so DirectByteBuffer remains valid for ART.
        gPinnedModDex = new std::vector<uint8_t>(std::move(modDex_));
        jobject dexBuffer = env_->NewDirectByteBuffer(gPinnedModDex->data(),
                                                      static_cast<jlong>(gPinnedModDex->size()));
        if (clearIfException(env_, "NewDirectByteBuffer") || !dexBuffer) return false;
        // Pin the ByteBuffer wrapper for process lifetime as well
        env_->NewGlobalRef(dexBuffer);

        jclass clClass = env_->FindClass("java/lang/ClassLoader");
        if (clearIfException(env_, "FindClass(ClassLoader)") || !clClass) return false;

        jmethodID getSysCl = env_->GetStaticMethodID(clClass, "getSystemClassLoader",
                                                     "()Ljava/lang/ClassLoader;");
        if (clearIfException(env_, "GetStaticMethodID(getSystemClassLoader)") || !getSysCl) return false;

        jobject sysCl = env_->CallStaticObjectMethod(clClass, getSysCl);
        if (clearIfException(env_, "CallStaticObjectMethod(getSystemClassLoader)") || !sysCl) return false;

        jclass inMemClClass = env_->FindClass("dalvik/system/InMemoryDexClassLoader");
        if (clearIfException(env_, "FindClass(InMemoryDexClassLoader)") || !inMemClClass) return false;

        jmethodID inMemCtor = env_->GetMethodID(inMemClClass, "<init>",
                                                "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
        if (clearIfException(env_, "GetMethodID(InMemoryDexClassLoader.<init>)") || !inMemCtor) return false;

        jobject dexCl = env_->NewObject(inMemClClass, inMemCtor, dexBuffer, sysCl);
        if (clearIfException(env_, "NewObject(InMemoryDexClassLoader)") || !dexCl) return false;

        // Keep InMemoryDexClassLoader strongly rooted for process lifetime
        env_->NewGlobalRef(dexCl);

        jmethodID loadClassMid = env_->GetMethodID(clClass, "loadClass",
                                                   "(Ljava/lang/String;)Ljava/lang/Class;");
        if (clearIfException(env_, "GetMethodID(loadClass)") || !loadClassMid) return false;

        jstring bridgeName = env_->NewStringUTF("id.fbclean.NativeBridge");
        if (clearIfException(env_, "NewStringUTF(NativeBridge)") || !bridgeName) return false;

        auto bridgeClass = static_cast<jclass>(env_->CallObjectMethod(dexCl, loadClassMid, bridgeName));
        if (clearIfException(env_, "loadClass(NativeBridge)") || !bridgeClass) return false;

        if (!fbclean::registerArtHookNatives(env_, bridgeClass) ||
            !fbclean_register_dexkit_natives(env_, bridgeClass)) {
            clearIfException(env_, "RegisterNatives");
            LOGE("RegisterNatives failed on id.fbclean.NativeBridge");
            return false;
        }

        jstring mainName = env_->NewStringUTF("id.fbclean.ModMain");
        if (clearIfException(env_, "NewStringUTF(ModMain)") || !mainName) return false;

        auto mainClass = static_cast<jclass>(env_->CallObjectMethod(dexCl, loadClassMid, mainName));
        if (clearIfException(env_, "loadClass(ModMain)") || !mainClass) return false;

        jmethodID bootstrapMid = env_->GetStaticMethodID(mainClass, "bootstrap", "([B)V");
        if (clearIfException(env_, "GetStaticMethodID(bootstrap)") || !bootstrapMid) return false;

        // Pass restoredConfig as raw UTF-8 bytes so 4-byte UTF-8 emojis never abort NewStringUTF.
        jbyteArray restoredBytes = nullptr;
        if (!restoredConfig_.empty()) {
            auto len = static_cast<jsize>(restoredConfig_.size());
            restoredBytes = env_->NewByteArray(len);
            if (clearIfException(env_, "NewByteArray(restoredConfig)") || !restoredBytes) return false;
            env_->SetByteArrayRegion(
                restoredBytes, 0, len,
                reinterpret_cast<const jbyte *>(restoredConfig_.data()));
            if (clearIfException(env_, "SetByteArrayRegion(restoredConfig)")) return false;
        }

        env_->CallStaticVoidMethod(mainClass, bootstrapMid, restoredBytes);
        if (clearIfException(env_, "ModMain.bootstrap")) return false;

        LOGI("postAppSpecialize: ModMain.bootstrap completed");
        return true;
    }

    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    bool active_ = false;
    std::vector<uint8_t> modDex_;
    std::string restoredConfig_;
};

}  // namespace

REGISTER_ZYGISK_MODULE(FBCleanZygiskModule)
