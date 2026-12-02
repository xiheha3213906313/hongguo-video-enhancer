#include <android/native_window_jni.h>
#include <errno.h>
#include <jni.h>

JNIEXPORT jint JNICALL
Java_dev_hongguo_enhancer_OutputWindow_setBufferSize(
        JNIEnv *env, jclass cls, jobject surface, jint width, jint height) {
    (void)cls;
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (window == NULL) return -EINVAL;

    // Preserve the format chosen by EGL when changing the producer's dimensions.
    int format = ANativeWindow_getFormat(window);
    int result = format < 0 ? format : ANativeWindow_setBuffersGeometry(window, width, height, format);
    ANativeWindow_release(window);
    return result;
}
