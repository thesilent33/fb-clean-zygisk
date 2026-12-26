#include "include/elf_img.hpp"
#include "include/fbclean_log.hpp"

#include <dobby.h>
#include <jni.h>
#include <lsplant.hpp>
#include <sys/mman.h>
#include <unistd.h>

namespace fbclean {

namespace {

bool gLsplantInitialized = false;

void makePageRwx(void *target) {
    long pageSize = ::sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) pageSize = 4096;
    auto addr = reinterpret_cast<uintptr_t>(target);
    auto aligned = addr & ~static_cast<uintptr_t>(pageSize - 1);
    ::mprotect(reinterpret_cast<void *>(aligned), static_cast<size_t>(pageSize) * 2,
               PROT_READ | PROT_WRITE | PROT_EXEC);
}

void *dobbyInlineHook(void *target, void *hooker) {
    makePageRwx(target);
    void *origin = nullptr;
    if (DobbyHook(target, hooker, &origin) == RS_SUCCESS) {
        return origin;
    }
    return nullptr;
}

bool dobbyInlineUnhook(void *func) {
    return DobbyDestroy(func) == RT_SUCCESS;
}

jobject JNICALL nativeHookMethod(JNIEnv *env, jclass /*clazz*/,
                                 jobject targetMethod,
                                 jobject hookerObject,
                                 jobject callbackMethod) {
    if (!gLsplantInitialized || !targetMethod || !hookerObject || !callbackMethod) {
        return nullptr;
    }
    return lsplant::Hook(env, targetMethod, hookerObject, callbackMethod);
}

jboolean JNICALL nativeUnhookMethod(JNIEnv *env, jclass /*clazz*/, jobject targetMethod) {
    if (!gLsplantInitialized || !targetMethod) return JNI_FALSE;
    return lsplant::UnHook(env, targetMethod) ? JNI_TRUE : JNI_FALSE;
}

jboolean JNICALL nativeDeoptimizeMethod(JNIEnv *env, jclass /*clazz*/, jobject method) {
    if (!gLsplantInitialized || !method) return JNI_FALSE;
    return lsplant::Deoptimize(env, method) ? JNI_TRUE : JNI_FALSE;
}

}  // namespace

bool initArtHookEngine(JNIEnv *env) {
    if (gLsplantInitialized) return true;

    ElfImg art("/libart.so");
    if (!art.isValid()) {
        LOGE("LSPlant init aborted: libart.so ElfImg invalid");
        return false;
    }

#if defined(__aarch64__)
    dobby_enable_near_branch_trampoline();
#endif

    lsplant::InitInfo info{
        .inline_hooker = dobbyInlineHook,
        .inline_unhooker = dobbyInlineUnhook,
        .art_symbol_resolver = [&art](std::string_view symbol) -> void * {
            return art.getSymbolAddress(symbol);
        },
        .art_symbol_prefix_resolver = [&art](std::string_view prefix) -> void * {
            return art.getSymbolPrefixAddress(prefix);
        },
        .generated_class_name = "FBCleanHooker_",
        .generated_source_name = "FBClean",
        .generated_field_name = "hooker",
        .generated_method_name = "{target}",
    };

    gLsplantInitialized = lsplant::Init(env, info);
    LOGI("LSPlant init result: %s", gLsplantInitialized ? "OK" : "FAILED");
    return gLsplantInitialized;
}

bool registerArtHookNatives(JNIEnv *env, jclass bridgeClass) {
    static const JNINativeMethod kMethods[] = {
        {"nativeHookMethod",
         "(Ljava/lang/reflect/Member;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;",
         reinterpret_cast<void *>(nativeHookMethod)},
        {"nativeUnhookMethod",
         "(Ljava/lang/reflect/Member;)Z",
         reinterpret_cast<void *>(nativeUnhookMethod)},
        {"nativeDeoptimizeMethod",
         "(Ljava/lang/reflect/Member;)Z",
         reinterpret_cast<void *>(nativeDeoptimizeMethod)},
    };
    return env->RegisterNatives(bridgeClass, kMethods,
                                static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0]))) == JNI_OK;
}

}  // namespace fbclean
