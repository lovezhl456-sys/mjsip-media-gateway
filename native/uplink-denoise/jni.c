#include <jni.h>
#include <stdint.h>
#include <stdbool.h>

extern void *denoise_create(void);
extern bool denoise_process(void *state, unsigned char *pcm);
extern bool denoise_wide(void *state, unsigned char *pcm);
extern void denoise_destroy(void *state);

JNIEXPORT jlong JNICALL Java_com_remond_speechgateway_media_UplinkDenoiser_create(JNIEnv *env, jclass cls) {
    return (jlong)(intptr_t)denoise_create();
}

JNIEXPORT jboolean JNICALL Java_com_remond_speechgateway_media_UplinkDenoiser_process(
        JNIEnv *env, jclass cls, jlong handle, jbyteArray pcm) {
    if (!handle || !pcm) return JNI_FALSE;
    jsize n=(*env)->GetArrayLength(env,pcm);
    if (n!=320 && n!=640) return JNI_FALSE;
    jbyte frame[640];
    (*env)->GetByteArrayRegion(env,pcm,0,n,frame);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    void *stream=(void *)(intptr_t)handle;
    bool ok=n==640 ? denoise_wide(stream,(unsigned char *)frame)
                   : denoise_process(stream,(unsigned char *)frame);
    if (!ok) return JNI_FALSE;
    (*env)->SetByteArrayRegion(env,pcm,0,n,frame);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT void JNICALL Java_com_remond_speechgateway_media_UplinkDenoiser_destroy(JNIEnv *env, jclass cls, jlong handle) {
    if (handle) denoise_destroy((void *)(intptr_t)handle);
}
