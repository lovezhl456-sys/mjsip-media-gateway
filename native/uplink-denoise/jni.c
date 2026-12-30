#include <jni.h>
#include <stdint.h>
#include <stdbool.h>

extern void *denoise_create(void);
extern bool denoise_process(void *state, unsigned char *pcm);
extern void denoise_destroy(void *state);

JNIEXPORT jlong JNICALL Java_com_remond_speechgateway_media_UplinkDenoiser_create(JNIEnv *env, jclass cls) {
    return (jlong)(intptr_t)denoise_create();
}

JNIEXPORT jboolean JNICALL Java_com_remond_speechgateway_media_UplinkDenoiser_process(
        JNIEnv *env, jclass cls, jlong handle, jbyteArray pcm) {
    jbyte frame[320];
    if (!handle || !pcm || (*env)->GetArrayLength(env, pcm) != sizeof(frame)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, pcm, 0, sizeof(frame), frame);
    if ((*env)->ExceptionCheck(env) || !denoise_process((void *)(intptr_t)handle, (unsigned char *)frame))
        return JNI_FALSE;
    (*env)->SetByteArrayRegion(env, pcm, 0, sizeof(frame), frame);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT void JNICALL Java_com_remond_speechgateway_media_UplinkDenoiser_destroy(JNIEnv *env, jclass cls, jlong handle) {
    if (handle) denoise_destroy((void *)(intptr_t)handle);
}
