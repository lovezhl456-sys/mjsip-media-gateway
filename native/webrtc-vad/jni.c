#include <stdint.h>
#include <jni.h>
#include <fvad.h>

#define ENTRY(name) Java_com_remond_speechgateway_provider_atd_audio_WebRtcVad_##name

JNIEXPORT jlong JNICALL ENTRY(open)(JNIEnv *env, jclass klass) {
    Fvad *v = fvad_new();
    if (v && (fvad_set_sample_rate(v, 8000) || fvad_set_mode(v, 1))) {
        fvad_free(v);
        v = NULL;
    }
    return (jlong)(intptr_t)v;
}

JNIEXPORT jint JNICALL ENTRY(classify)(JNIEnv *env, jclass klass, jlong handle, jbyteArray bytes) {
    if (!handle || !bytes || (*env)->GetArrayLength(env, bytes) != 320) return -1;
    jbyte raw[320];
    int16_t frame[160];
    int digital_silence = 1;
    (*env)->GetByteArrayRegion(env, bytes, 0, 320, raw);
    if ((*env)->ExceptionCheck(env)) return -1;
    for (int i = 0; i < 160; i++) {
        frame[i] = (int16_t)((uint8_t)raw[2*i] | ((uint8_t)raw[2*i+1] << 8));
        if (frame[i] > 8 || frame[i] < -8) digital_silence = 0;
    }
    // PCMA 解码后的数字静音可在 0 与 ±8 间切换。只修正整帧静音，保留弱音样本。
    if (digital_silence) {
        for (int i = 0; i < 160; ++i) frame[i] = 0;
    }
    return fvad_process((Fvad *)(intptr_t)handle, frame, 160);
}

JNIEXPORT void JNICALL ENTRY(release)(JNIEnv *env, jclass klass, jlong handle) {
    if (handle) fvad_free((Fvad *)(intptr_t)handle);
}
