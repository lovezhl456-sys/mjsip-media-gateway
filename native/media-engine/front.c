#include <jni.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdlib.h>
#include <speex/speex_echo.h>
#if __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error "Audio PCM is S16LE"
#endif

#define ENTRY(name) Java_com_remond_speechgateway_media_dsp_AcousticProcessor_##name
extern void *front_new(int32_t max_gain_db);
extern float front_process(void *, int16_t *, bool, bool);
extern void front_drop(void *);

typedef struct {
    SpeexEchoState *aec;
    void *model;
} Front;

JNIEXPORT jlong JNICALL ENTRY(createWithGain)(JNIEnv *env, jclass cls, jint max_gain_db) {
    if (max_gain_db<0 || max_gain_db>12) return 0;
    Front *front=calloc(1,sizeof(Front));
    if (!front) return 0;
    front->aec=speex_echo_state_init(160,1600);
    front->model=front_new(max_gain_db);
    int rate=8000;
    if (!front->model || !front->aec || speex_echo_ctl(front->aec,SPEEX_ECHO_SET_SAMPLING_RATE,&rate)) {
        if (front->aec) speex_echo_state_destroy(front->aec);
        if (front->model) front_drop(front->model);
        free(front);
        return 0;
    }
    return (jlong)(intptr_t)front;
}

JNIEXPORT jfloat JNICALL ENTRY(process)(JNIEnv *env,jclass cls,jlong ptr,jbyteArray pcm,jboolean gain,jboolean eligible) {
    Front *front=(Front *)(intptr_t)ptr;
    if (!front || !pcm || (*env)->GetArrayLength(env,pcm)!=640) return -2;
    int16_t samples[320];
    (*env)->GetByteArrayRegion(env,pcm,0,640,(jbyte *)samples);
    if ((*env)->ExceptionCheck(env)) return -2;
    float score=front_process(front->model,samples,gain,eligible);
    if (score>=-1 && gain && eligible) (*env)->SetByteArrayRegion(env,pcm,0,640,(jbyte *)samples);
    return score;
}

JNIEXPORT jboolean JNICALL ENTRY(cancel)(JNIEnv *env,jclass cls,jlong ptr,jbyteArray near,jbyteArray far,jbyteArray result) {
    Front *front=(Front *)(intptr_t)ptr;
    if (!front || !near || !far || !result || (*env)->GetArrayLength(env,near)!=320 ||
            (*env)->GetArrayLength(env,far)!=320 || (*env)->GetArrayLength(env,result)!=320) return JNI_FALSE;
    int16_t mic[160],speaker[160],out[160];
    (*env)->GetByteArrayRegion(env,near,0,320,(jbyte *)mic);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env,far,0,320,(jbyte *)speaker);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    speex_echo_cancellation(front->aec,mic,speaker,out);
    (*env)->SetByteArrayRegion(env,result,0,320,(jbyte *)out);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT void JNICALL ENTRY(release)(JNIEnv *env,jclass cls,jlong ptr) {
    Front *front=(Front *)(intptr_t)ptr;
    if (front) {
        speex_echo_state_destroy(front->aec);
        front_drop(front->model);
        free(front);
    }
}
