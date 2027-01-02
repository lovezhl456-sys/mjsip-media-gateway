#include <jni.h>
#include <opus/opus.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdlib.h>

#define ENTRY(name) Java_com_remond_speechgateway_media_dsp_NativeCodec_##name
#define OPUS_KIND 111
extern void *speech_codec_new(int type);
extern void speech_codec_drop(void *state);
extern bool speech_codec_reset(void *state,bool encoding);
extern int speech_encode(void *state,const int16_t *pcm,uint8_t *bytes);
extern int speech_decode(void *state,const uint8_t *data,int len,int16_t *pcm);

typedef struct {
    int type, samples;
    void *itu;
    OpusEncoder *encoder;
    OpusDecoder *decoder;
} Codec;

static void destroy(Codec *c) {
    if (c->itu) speech_codec_drop(c->itu);
    if (c->encoder) opus_encoder_destroy(c->encoder);
    if (c->decoder) opus_decoder_destroy(c->decoder);
    free(c);
}

// 只在可能错过恢复截止时间时读取包头，既不推进解码器，也不把 PLC 计为冗余。
JNIEXPORT jboolean JNICALL ENTRY(containsLbrr)(JNIEnv *env,jclass cls,jbyteArray packet) {
    if (!packet) return JNI_FALSE;
    jsize size=(*env)->GetArrayLength(env,packet);
    if (size<=0 || size>1275) return JNI_FALSE;
    unsigned char bytes[1275];
    (*env)->GetByteArrayRegion(env,packet,0,size,(jbyte *)bytes);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    return opus_packet_get_nb_samples(bytes,size,16000)==320 && opus_packet_has_lbrr(bytes,size)==1;
}

JNIEXPORT jlong JNICALL ENTRY(create)(JNIEnv *env,jclass cls,jint type,jint rate,jboolean fec,jint playbackRate) {
    if (type!=9 && type!=18 && type!=OPUS_KIND) return 0;
    Codec *c=calloc(1,sizeof(Codec));
    if (!c) return 0;
    c->type=type;
    c->samples=type==18 ? 160:320;
    if (type==OPUS_KIND) {
        int err=0;
        c->encoder=opus_encoder_create(16000,1,OPUS_APPLICATION_VOIP,&err);
        c->decoder=opus_decoder_create(16000,1,&err);
        if (!c->encoder || !c->decoder || err ||
            opus_encoder_ctl(c->encoder,OPUS_SET_BITRATE(rate)) ||
            opus_encoder_ctl(c->encoder,OPUS_SET_INBAND_FEC((int)fec)) ||
            opus_encoder_ctl(c->encoder,OPUS_SET_MAX_BANDWIDTH(playbackRate<12000?OPUS_BANDWIDTH_NARROWBAND:(playbackRate<16000?OPUS_BANDWIDTH_MEDIUMBAND:OPUS_BANDWIDTH_WIDEBAND)))) {
            destroy(c);
            return 0;
        }
    } else if (!(c->itu=speech_codec_new(type))) {
        destroy(c);
        return 0;
    }
    return (jlong)(intptr_t)c;
}

JNIEXPORT jboolean JNICALL ENTRY(reset)(JNIEnv *env,jclass cls,jlong ptr,jboolean encoding) {
    Codec *c=(Codec *)(intptr_t)ptr;
    if (!c) return JNI_FALSE;
    if (c->itu) return speech_codec_reset(c->itu,encoding);
    return (encoding?opus_encoder_ctl(c->encoder,OPUS_RESET_STATE):opus_decoder_ctl(c->decoder,OPUS_RESET_STATE))==OPUS_OK;
}

JNIEXPORT jbyteArray JNICALL ENTRY(compress)(JNIEnv *env,jclass cls,jlong ptr,jshortArray frame,jint loss) {
    Codec *c=(Codec *)(intptr_t)ptr;
    if (!c || !frame || (*env)->GetArrayLength(env,frame)!=c->samples || loss<0 || loss>100) return NULL;
    int16_t samples[320];
    uint8_t bytes[1275];
    (*env)->GetShortArrayRegion(env,frame,0,c->samples,samples);
    if ((*env)->ExceptionCheck(env)) return NULL;
    if (c->encoder && opus_encoder_ctl(c->encoder,OPUS_SET_PACKET_LOSS_PERC(loss))) return NULL;
    int n=c->itu ? speech_encode(c->itu,samples,bytes) :
        opus_encode(c->encoder,samples,c->samples,bytes,sizeof(bytes));
    if (n<1 || n>(int)sizeof(bytes)) return NULL;
    jbyteArray result=(*env)->NewByteArray(env,n);
    if (result) (*env)->SetByteArrayRegion(env,result,0,n,(jbyte *)bytes);
    return result;
}

// 正数表示正常解码或确有 LBRR 的恢复，负数表示仅靠历史的补偿，零表示失败。
JNIEXPORT jint JNICALL ENTRY(expand)(JNIEnv *env,jclass cls,jlong ptr,jbyteArray packet,jboolean missing,jshortArray out) {
    Codec *c=(Codec *)(intptr_t)ptr;
    if (!c || !out || (*env)->GetArrayLength(env,out)!=c->samples) return 0;
    int size=packet ? (*env)->GetArrayLength(env,packet) : 0;
    if (size<0 || size>1275 || (!size && !missing)) return 0;
    int16_t samples[320];
    uint8_t bytes[1275];
    if (size>0) {
        (*env)->GetByteArrayRegion(env,packet,0,size,(jbyte *)bytes);
        if ((*env)->ExceptionCheck(env)) return 0;
    }
    int n,used=0;
    if (c->itu) {
        if (!missing && size!=(c->type==9?160:20)) return 0;
        n=speech_decode(c->itu,bytes,missing?0:size,samples);
    } else {
        if (size && opus_packet_get_nb_samples(bytes,size,16000)!=320) {
            if (!missing) return 0;
            size=0;
        }
        used=missing && size>0 && opus_packet_has_lbrr(bytes,size)>0;
        int available=(!missing || used)?size:0;
        n=opus_decode(c->decoder,available?bytes:NULL,available,samples,320,used);
    }
    if (n!=c->samples) return 0;
    (*env)->SetShortArrayRegion(env,out,0,n,samples);
    return missing&&!used ? -n:n;
}

JNIEXPORT void JNICALL ENTRY(release)(JNIEnv *env,jclass cls,jlong ptr) {
    if (ptr) destroy((Codec *)(intptr_t)ptr);
}
