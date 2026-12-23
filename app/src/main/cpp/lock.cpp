// Minimal flock helper for the main broker process so it never loads
// transcribe.cpp, ggml, or the audio decoder into its privileged address space.

#include <jni.h>
#include <sys/file.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_im_collie_speechdog_ipc_WorkerLease_tryExclusiveLock(JNIEnv *, jclass, jint fd) {
    if (fd < 0) {
        return JNI_FALSE;
    }
    return flock(fd, LOCK_EX | LOCK_NB) == 0 ? JNI_TRUE : JNI_FALSE;
}
