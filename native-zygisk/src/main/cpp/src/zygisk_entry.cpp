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
            return;
        }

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
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs * /*args*/) override {
        if (!active_ || modDex_.empty()) {
            return;
        }

        if (!fbclean::initArtHookEngine(env_)) {
            LOGE("postAppSpecialize: LSPlant initialization failed");
            return;
        }

        if (!loadAndBootstrapModDex()) {
            LOGE("postAppSpecialize: failed to bootstrap mod.dex");
        }
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs * /*args*/) override {
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

private:
    bool loadAndBootstrapModDex() {
        // Pin mod.dex bytes for process lifetime so DirectByteBuffer remains valid for ART.
        gPinnedModDex = new std::vector<uint8_t>(std::move(modDex_));
        jobject dexBuffer = env_->NewDirectByteBuffer(gPinnedModDex->data(),
                                                      static_cast<jlong>(gPinnedModDex->size()));
        if (!dexBuffer) return false;

        jclass clClass = env_->FindClass("java/lang/ClassLoader");
        jmethodID getSysCl = env_->GetStaticMethodID(clClass, "getSystemClassLoader",
                                                     "()Ljava/lang/ClassLoader;");
        jobject sysCl = env_->CallStaticObjectMethod(clClass, getSysCl);

        jclass inMemClClass = env_->FindClass("dalvik/system/InMemoryDexClassLoader");
        jmethodID inMemCtor = env_->GetMethodID(inMemClClass, "<init>",
                                                "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
        jobject dexCl = env_->NewObject(inMemClClass, inMemCtor, dexBuffer, sysCl);
        if (env_->ExceptionCheck() || !dexCl) {
            env_->ExceptionDescribe();
            env_->ExceptionClear();
            return false;
        }
        // Keep InMemoryDexClassLoader strongly rooted for process lifetime
        env_->NewGlobalRef(dexCl);

        jmethodID loadClassMid = env_->GetMethodID(clClass, "loadClass",
                                                   "(Ljava/lang/String;)Ljava/lang/Class;");

        jstring bridgeName = env_->NewStringUTF("id.fbclean.NativeBridge");
        auto bridgeClass = static_cast<jclass>(env_->CallObjectMethod(dexCl, loadClassMid, bridgeName));
        if (env_->ExceptionCheck() || !bridgeClass) {
            env_->ExceptionDescribe();
            env_->ExceptionClear();
            return false;
        }

        if (!fbclean::registerArtHookNatives(env_, bridgeClass) ||
            !fbclean_register_dexkit_natives(env_, bridgeClass)) {
            LOGE("RegisterNatives failed on id.fbclean.NativeBridge");
            return false;
        }

        jstring mainName = env_->NewStringUTF("id.fbclean.ModMain");
        auto mainClass = static_cast<jclass>(env_->CallObjectMethod(dexCl, loadClassMid, mainName));
        if (env_->ExceptionCheck() || !mainClass) {
            env_->ExceptionDescribe();
            env_->ExceptionClear();
            return false;
        }

        jmethodID bootstrapMid = env_->GetStaticMethodID(mainClass, "bootstrap",
                                                         "(Ljava/lang/String;)V");
        if (!bootstrapMid) {
            env_->ExceptionClear();
            return false;
        }

        jstring restoredArg = restoredConfig_.empty()
                                  ? nullptr
                                  : env_->NewStringUTF(restoredConfig_.c_str());
        env_->CallStaticVoidMethod(mainClass, bootstrapMid, restoredArg);
        if (env_->ExceptionCheck()) {
            env_->ExceptionDescribe();
            env_->ExceptionClear();
            return false;
        }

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
