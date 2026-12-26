#pragma once

#include <android/log.h>

#define FBCLEAN_LOG_TAG "FBClean"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, FBCLEAN_LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, FBCLEAN_LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, FBCLEAN_LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, FBCLEAN_LOG_TAG, __VA_ARGS__)
