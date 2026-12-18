#include <jni.h>
#include <mpv/client.h>
#include <mpv/stream_cb.h>
#include <errno.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdint.h>
#include "jni_utils.h"

extern JavaVM *g_vm;
static jmethodID open_video;

// Called on mpv's file-loading thread, never on the main looper.
static int open_directory_item(void *, char *uri, mpv_stream_cb_info *info)
{
    JNIEnv *env = nullptr;
    bool attach = g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED;
    if (!acquire_jni_env(g_vm, &env)) return MPV_ERROR_LOADING_FAILED;
    jstring path = env->NewStringUTF(uri);
    int fd = path ? env->CallStaticIntMethod(mpv_MPVLib, open_video, path) : -1;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        fd = -1;
    }
    if (path) env->DeleteLocalRef(path);
    if (attach) g_vm->DetachCurrentThread();
    if (fd < 0) return MPV_ERROR_LOADING_FAILED;

    info->cookie = new int(fd);
    info->read_fn = [](void *cookie, char *buf, uint64_t len) -> int64_t {
        ssize_t n;
        do { n = read(*static_cast<int *>(cookie), buf, len); } while (n < 0 && errno == EINTR);
        return n;
    };
    if (lseek(fd, 0, SEEK_SET) >= 0) {
        info->seek_fn = [](void *cookie, int64_t offset) -> int64_t {
            return lseek(*static_cast<int *>(cookie), offset, SEEK_SET);
        };
        info->size_fn = [](void *cookie) -> int64_t {
            struct stat st;
            return fstat(*static_cast<int *>(cookie), &st) == 0 ? st.st_size : -1;
        };
    }
    info->close_fn = [](void *cookie) {
        auto owned = static_cast<int *>(cookie);
        close(*owned);
        delete owned;
    };
    return 0;
}

int register_directory_stream(JNIEnv *env, mpv_handle *handle)
{
    open_video = env->GetStaticMethodID(mpv_MPVLib, "openDirectoryVideo", "(Ljava/lang/String;)I");
    return open_video ? mpv_stream_cb_add_ro(handle, "fgvideo", nullptr, open_directory_item) : -1;
}
