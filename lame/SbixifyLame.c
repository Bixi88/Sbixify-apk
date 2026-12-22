#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

/* Dichiarazioni minime dell'API LAME 3.100 (libreria statica in lame/lib/<abi>/). */
typedef struct lame_global_struct lame_global_flags;
typedef lame_global_flags *lame_t;
enum vbr_mode { vbr_off = 0, vbr_mt, vbr_rh, vbr_abr, vbr_mtrh, vbr_max_indicator, vbr_default = vbr_mtrh };
extern lame_t lame_init(void);
extern int lame_set_in_samplerate(lame_t, int);
extern int lame_set_num_channels(lame_t, int);
extern int lame_set_quality(lame_t, int);
extern int lame_set_VBR(lame_t, enum vbr_mode);
extern int lame_set_VBR_q(lame_t, int);
extern int lame_set_write_id3tag_automatic(lame_t, int);
extern int lame_init_params(lame_t);
extern int lame_encode_buffer_interleaved(lame_t, short int *, int, unsigned char *, int);
extern int lame_encode_flush(lame_t, unsigned char *, int);
extern int lame_close(lame_t);

JNIEXPORT jlong JNICALL
Java_it_sbixify_app_NativeHttpPlugin_lameInit(JNIEnv *env, jobject thiz, jint sampleRate, jint channels) {
    (void) env; (void) thiz;
    lame_t lame = lame_init();
    if (!lame) return 0;
    lame_set_in_samplerate(lame, sampleRate);
    lame_set_num_channels(lame, channels);
    lame_set_quality(lame, 2);          /* alta qualita' di codifica */
    lame_set_VBR(lame, vbr_mtrh);
    lame_set_VBR_q(lame, 0);            /* VBR qualita' massima */
    lame_set_write_id3tag_automatic(lame, 0); /* ID3 scritto da Sbixify */
    if (lame_init_params(lame) < 0) {
        lame_close(lame);
        return 0;
    }
    return (jlong) (intptr_t) lame;
}

JNIEXPORT jbyteArray JNICALL
Java_it_sbixify_app_NativeHttpPlugin_lameEncode(JNIEnv *env, jobject thiz, jlong handle, jshortArray pcm, jint frames) {
    (void) thiz;
    lame_t lame = (lame_t) (intptr_t) handle;
    if (!lame || frames <= 0) return NULL;
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (!samples) return NULL;
    int capacity = (int) (frames * 1.25) + 7200;
    unsigned char *out = (unsigned char *) malloc(capacity);
    if (!out) {
        (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
        return NULL;
    }
    int written = lame_encode_buffer_interleaved(lame, samples, frames, out, capacity);
    (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
    if (written < 0) {
        free(out);
        return NULL;
    }
    jbyteArray result = (*env)->NewByteArray(env, written);
    if (result && written > 0) (*env)->SetByteArrayRegion(env, result, 0, written, (jbyte *) out);
    free(out);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_it_sbixify_app_NativeHttpPlugin_lameFlush(JNIEnv *env, jobject thiz, jlong handle) {
    (void) thiz;
    lame_t lame = (lame_t) (intptr_t) handle;
    if (!lame) return NULL;
    unsigned char out[7200];
    int written = lame_encode_flush(lame, out, (int) sizeof(out));
    if (written < 0) return NULL;
    jbyteArray result = (*env)->NewByteArray(env, written);
    if (result && written > 0) (*env)->SetByteArrayRegion(env, result, 0, written, (jbyte *) out);
    return result;
}

JNIEXPORT void JNICALL
Java_it_sbixify_app_NativeHttpPlugin_lameClose(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env; (void) thiz;
    lame_t lame = (lame_t) (intptr_t) handle;
    if (lame) lame_close(lame);
}
