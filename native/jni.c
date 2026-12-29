#include <jni.h>
#include <stdlib.h>
#include "_cgo_export.h"

#define JNI(type, name) JNIEXPORT type JNICALL Java_com_n2k02_ytmvpn_NativeTunnel_##name

static jstring take(JNIEnv *env, char *text) {
    jstring result = (*env)->NewStringUTF(env, text);
    free(text);
    return result;
}

JNI(jstring, validate)(JNIEnv *env, jclass type, jstring config) {
    const char *c = (*env)->GetStringUTFChars(env, config, NULL);
    if (c == NULL) return NULL;
    char *reason = goValidate((char *) c);
    (*env)->ReleaseStringUTFChars(env, config, c);
    return take(env, reason);
}

JNI(jint, start)(JNIEnv *env, jclass type, jstring config, jstring user, jstring password, jstring crashes) {
    const char *c = (*env)->GetStringUTFChars(env, config, NULL);
    const char *u = (*env)->GetStringUTFChars(env, user, NULL);
    const char *p = (*env)->GetStringUTFChars(env, password, NULL);
    const char *f = (*env)->GetStringUTFChars(env, crashes, NULL);
    jint port = 0;
    if (c != NULL && u != NULL && p != NULL && f != NULL) {
        port = goStart((char *) c, (char *) u, (char *) p, (char *) f);
    }
    if (c != NULL) (*env)->ReleaseStringUTFChars(env, config, c);
    if (u != NULL) (*env)->ReleaseStringUTFChars(env, user, u);
    if (p != NULL) (*env)->ReleaseStringUTFChars(env, password, p);
    if (f != NULL) (*env)->ReleaseStringUTFChars(env, crashes, f);
    return port;
}

JNI(void, networkChanged)(JNIEnv *env, jclass type) {
    goNetworkChanged();
}

JNI(jstring, status)(JNIEnv *env, jclass type) {
    return take(env, goStatus());
}

JNI(jint, test)(JNIEnv *env, jclass type, jstring config) {
    const char *c = (*env)->GetStringUTFChars(env, config, NULL);
    if (c == NULL) return -1;
    jint result = goTest((char *) c);
    (*env)->ReleaseStringUTFChars(env, config, c);
    return result;
}

JNI(jboolean, isActive)(JNIEnv *env, jclass type, jstring config) {
    const char *c = (*env)->GetStringUTFChars(env, config, NULL);
    if (c == NULL) return JNI_FALSE;
    jboolean result = goIsActive((char *) c) ? JNI_TRUE : JNI_FALSE;
    (*env)->ReleaseStringUTFChars(env, config, c);
    return result;
}

JNI(jstring, proton)(JNIEnv *env, jclass type, jstring account, jstring logicals, jstring what, jstring held) {
    const char *a = (*env)->GetStringUTFChars(env, account, NULL);
    const char *l = (*env)->GetStringUTFChars(env, logicals, NULL);
    const char *w = (*env)->GetStringUTFChars(env, what, NULL);
    const char *h = (*env)->GetStringUTFChars(env, held, NULL);
    char *result = NULL;
    if (a != NULL && l != NULL && w != NULL && h != NULL) {
        result = goProton((char *) a, (char *) l, (char *) w, (char *) h);
    }
    if (a != NULL) (*env)->ReleaseStringUTFChars(env, account, a);
    if (l != NULL) (*env)->ReleaseStringUTFChars(env, logicals, l);
    if (w != NULL) (*env)->ReleaseStringUTFChars(env, what, w);
    if (h != NULL) (*env)->ReleaseStringUTFChars(env, held, h);
    return result == NULL ? NULL : take(env, result);
}

JNI(jstring, details)(JNIEnv *env, jclass type) {
    return take(env, goDetails());
}

JNI(jstring, address)(JNIEnv *env, jclass type) {
    return take(env, goAddress());
}

JNI(jboolean, use)(JNIEnv *env, jclass type, jstring config) {
    const char *c = (*env)->GetStringUTFChars(env, config, NULL);
    if (c == NULL) return JNI_FALSE;
    jboolean result = goUse((char *) c) ? JNI_TRUE : JNI_FALSE;
    (*env)->ReleaseStringUTFChars(env, config, c);
    return result;
}

JNI(jboolean, update)(JNIEnv *env, jclass type, jstring configs) {
    const char *c = (*env)->GetStringUTFChars(env, configs, NULL);
    if (c == NULL) return JNI_FALSE;
    jboolean result = goUpdate((char *) c) ? JNI_TRUE : JNI_FALSE;
    (*env)->ReleaseStringUTFChars(env, configs, c);
    return result;
}
