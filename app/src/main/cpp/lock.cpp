// Minimal flock helper for the main broker process so it never loads
// transcribe.cpp, ggml, or the audio decoder into its privileged address space.

#include <fcntl.h>
#include <jni.h>
#include <sys/file.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_im_collie_speechdog_ipc_WorkerLease_tryExclusiveLock(JNIEnv *, jclass, jint fd) {
    if (fd < 0) {
        return JNI_FALSE;
    }
    return flock(fd, LOCK_EX | LOCK_NB) == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_im_collie_speechdog_ipc_WorkerLease_nativeGetFlags(JNIEnv *, jclass, jint fd) {
    if (fd < 0) {
        return -1;
    }
    return fcntl(fd, F_GETFL);
}

extern "C" JNIEXPORT jint JNICALL
Java_im_collie_speechdog_ipc_WorkerLease_nativeSetFlags(JNIEnv *, jclass, jint fd, jint flags) {
    if (fd < 0) {
        return -1;
    }
    return fcntl(fd, F_SETFL, flags);
}
