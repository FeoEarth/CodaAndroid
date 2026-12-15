// SPDX-License-Identifier: AGPL-3.0-or-later
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "_cgo_export.h"

static void release_bytes(char *data, size_t count) {
    volatile unsigned char *bytes = (volatile unsigned char *)data;
    while (count > 0) bytes[--count] = 0;
    free(data);
}

// Bump only when the JNI ABI or JSON exchange contract changes.
JNIEXPORT jint JNICALL
Java_org_feoearth_coda_ICloudNative_interfaceVersion(JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
    return 1;
}

// Byte arrays preserve standard UTF-8 (including supplementary characters).
// Copy before entering Go so a network operation never pins an ART array.
JNIEXPORT jbyteArray JNICALL
Java_org_feoearth_coda_ICloudNative_exchange(JNIEnv *env, jobject self, jbyteArray request) {
    (void)self;
    if (request == NULL) return NULL;
    jsize length = (*env)->GetArrayLength(env, request);
    if (length <= 0 || length > (34 << 20)) return NULL;
    char *input = malloc((size_t)length + 1);
    if (input == NULL) return NULL;
    (*env)->GetByteArrayRegion(env, request, 0, length, (jbyte *)input);
    if ((*env)->ExceptionCheck(env) || memchr(input, 0, (size_t)length) != NULL) {
        release_bytes(input, (size_t)length);
        return NULL;
    }
    input[length] = 0;
    char *output = CodaICloud(input);
    release_bytes(input, (size_t)length);
    if (output == NULL) return NULL;

    size_t count = strlen(output);
    jbyteArray result = NULL;
    if (count > 0 && count <= INT32_MAX) {
        result = (*env)->NewByteArray(env, (jsize)count);
        if (result != NULL) {
            (*env)->SetByteArrayRegion(env, result, 0, (jsize)count, (const jbyte *)output);
        }
    }
    release_bytes(output, count);
    return result;
}
