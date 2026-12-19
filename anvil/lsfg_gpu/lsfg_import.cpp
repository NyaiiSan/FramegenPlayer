// SPDX-License-Identifier: GPL-3.0-or-later
#include "lsfg_dll.h"
#include <jni.h>

// Called from the import worker before replacing the private DLL. No Vulkan
// device, player instance or Windows loader is involved.
extern "C" JNIEXPORT jint JNICALL
Java_is_xyz_mpv_MPVLib_probeLsfg(JNIEnv* env, jobject, jstring path) {
    if (!path) {
        lsfg::clearTranslationCache();
        return 0;
    }
    const auto* name = env->GetStringUTFChars(path, nullptr);
    if (!name) return 0;
    jint result = 0;
    try {
        result = lsfg::inspectDll(name);
    } catch (...) {
        // An import error must leave the previous file in place.
    }
    env->ReleaseStringUTFChars(path, name);
    return result;
}
