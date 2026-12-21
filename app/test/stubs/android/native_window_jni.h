#ifndef ORONIX_TEST_ANDROID_NATIVE_WINDOW_JNI_H
#define ORONIX_TEST_ANDROID_NATIVE_WINDOW_JNI_H
#include <android/native_window.h>
#include <jni.h>
static inline ANativeWindow *ANativeWindow_fromSurface(JNIEnv *env, jobject surface) {
    (void)env; (void)surface;
    return NULL;
}
#endif
