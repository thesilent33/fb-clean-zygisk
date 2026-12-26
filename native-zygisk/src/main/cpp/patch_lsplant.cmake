# Patches LSPlant v6.4 sources for Android 13+ (Tiramisu+) GC and reflection safety:
# 1. Upstream 43fbc873: do not clear kAccMemorySharedMethod (0x40000000) on API 33+.
# 2. Upstream 10942ed2: pass JNI_TRUE to JNI_ToReflectedMethod for generated static hook/backup.
# 3. Upstream 276d9a47: pass "." instead of "" to PathClassLoader constructor.
# 4. Pin generated java_dex_file and target_class with NewGlobalRef so ART Concurrent Copying GC
#    and FinalizerDaemon cannot finalize/unload FBCleanHooker_ while hooks remain active.

set(ART_METHOD_HPP "${LSPLANT_SRC_DIR}/lsplant/src/main/jni/art/runtime/art_method.hpp")
set(LSPLANT_CC "${LSPLANT_SRC_DIR}/lsplant/src/main/jni/lsplant.cc")

file(READ "${ART_METHOD_HPP}" ART_METHOD_CONTENT)
set(OLD_T_FLAG "if (sdk_int < __ANDROID_API_Q__) kAccFastInterpreterToInterpreterInvoke = 0;")
set(NEW_T_FLAG "if (sdk_int < __ANDROID_API_Q__ || sdk_int >= 33) kAccFastInterpreterToInterpreterInvoke = 0;")
string(FIND "${ART_METHOD_CONTENT}" "${NEW_T_FLAG}" ALREADY_PATCHED_T)
if(ALREADY_PATCHED_T EQUAL -1)
    string(FIND "${ART_METHOD_CONTENT}" "${OLD_T_FLAG}" FOUND_T)
    if(FOUND_T EQUAL -1)
        message(FATAL_ERROR "patch_lsplant: could not find kAccFastInterpreterToInterpreterInvoke line")
    endif()
    string(REPLACE "${OLD_T_FLAG}" "${NEW_T_FLAG}" ART_METHOD_CONTENT "${ART_METHOD_CONTENT}")
    file(WRITE "${ART_METHOD_HPP}" "${ART_METHOD_CONTENT}")
endif()

file(READ "${LSPLANT_CC}" LSPLANT_CONTENT)

set(OLD_CL "JNI_NewStringUTF(env, \"\"), class_loader);")
set(NEW_CL "JNI_NewStringUTF(env, \".\"), class_loader);")
string(REPLACE "${OLD_CL}" "${NEW_CL}" LSPLANT_CONTENT "${LSPLANT_CONTENT}")

set(OLD_REF1 "auto reflected_hook = JNI_ToReflectedMethod(env, built_class, hook_method, is_static);")
set(NEW_REF1 "auto reflected_hook = JNI_ToReflectedMethod(env, built_class, hook_method, JNI_TRUE);")
string(REPLACE "${OLD_REF1}" "${NEW_REF1}" LSPLANT_CONTENT "${LSPLANT_CONTENT}")

set(OLD_REF2 "auto reflected_backup = JNI_ToReflectedMethod(env, built_class, backup_method, is_static);")
set(NEW_REF2 "auto reflected_backup = JNI_ToReflectedMethod(env, built_class, backup_method, JNI_TRUE);")
string(REPLACE "${OLD_REF2}" "${NEW_REF2}" LSPLANT_CONTENT "${LSPLANT_CONTENT}")

set(OLD_PIN "    if (target_class) {\n        return {")
set(NEW_PIN "    if (target_class) {\n        if (java_dex_file) env->NewGlobalRef(java_dex_file.get());\n        env->NewGlobalRef(target_class);\n        return {")
string(FIND "${LSPLANT_CONTENT}" "env->NewGlobalRef(target_class);" ALREADY_PINNED)
if(ALREADY_PINNED EQUAL -1)
    string(FIND "${LSPLANT_CONTENT}" "${OLD_PIN}" FOUND_PIN)
    if(FOUND_PIN EQUAL -1)
        message(FATAL_ERROR "patch_lsplant: could not find target_class return block in lsplant.cc")
    endif()
    string(REPLACE "${OLD_PIN}" "${NEW_PIN}" LSPLANT_CONTENT "${LSPLANT_CONTENT}")
endif()

file(WRITE "${LSPLANT_CC}" "${LSPLANT_CONTENT}")
message(STATUS "Applied Android 13+ GC & reflection safety patches to LSPlant v6.4")
