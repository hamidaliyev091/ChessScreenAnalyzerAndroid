#include <jni.h>
#include <cstdint>

extern "C" JNIEXPORT jint JNICALL
Java_com_chessscreenanalyzer_android_core_vision_NativeVisionPrep_nativePing(
    JNIEnv*,
    jobject
) {
    return 1;
}
