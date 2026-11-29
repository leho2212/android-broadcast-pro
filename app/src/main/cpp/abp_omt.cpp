// Puente JNI con libvmx (códec VMX de Open Media Transport, MIT) para la salida OMT.
// El transporte OMT (TCP, metadatos, descubrimiento) está en Kotlin: broadcast-core/omt y app/output/OmtOutput.kt.
#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <vector>
#include "vmxcodec.h"

#define TAG "BroadcastPro-OMT"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {
struct Encoder {
    VMX_INSTANCE* vmx = nullptr;
    int width = 0, height = 0;
    std::vector<uint8_t> nv12; // conversión cuando el decodificador entrega NV21 u otra disposición
};
uint8_t* addr(JNIEnv* env, jobject buf) { return buf ? static_cast<uint8_t*>(env->GetDirectBufferAddress(buf)) : nullptr; }
}

extern "C" {

JNIEXPORT jlong JNICALL Java_com_broadcastpro_app_output_OmtNative_nCreate(
        JNIEnv*, jclass, jint width, jint height, jint profile, jint colorSpace) {
    VMX_SIZE sz; sz.width = width; sz.height = height;
    VMX_INSTANCE* v = VMX_Create(sz, static_cast<VMX_PROFILE>(profile), static_cast<VMX_COLORSPACE>(colorSpace));
    if (!v) return 0;
    auto* e = new Encoder();
    e->vmx = v; e->width = width; e->height = height;
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT void JNICALL Java_com_broadcastpro_app_output_OmtNative_nDestroy(JNIEnv*, jclass, jlong h) {
    auto* e = reinterpret_cast<Encoder*>(h);
    if (!e) return;
    if (e->vmx) VMX_Destroy(e->vmx);
    delete e;
}

JNIEXPORT jint JNICALL Java_com_broadcastpro_app_output_OmtNative_nThreads(JNIEnv*, jclass, jlong h) {
    auto* e = reinterpret_cast<Encoder*>(h);
    return e ? VMX_GetThreads(e->vmx) : 0;
}

JNIEXPORT jint JNICALL Java_com_broadcastpro_app_output_OmtNative_nQuality(JNIEnv*, jclass, jlong h) {
    auto* e = reinterpret_cast<Encoder*>(h);
    return e ? VMX_GetQuality(e->vmx) : 0;
}

/**
 * Codifica un fotograma YUV 4:2:0 (planos de MediaCodec.getOutputImage) y lo guarda en out.
 * Devuelve la longitud del VMX (0 si falla); previewOut[0] recibe la longitud de la parte de vista previa.
 */
JNIEXPORT jint JNICALL Java_com_broadcastpro_app_output_OmtNative_nEncodeYuv420(
        JNIEnv* env, jclass, jlong h, jobject yBuf, jint yStride, jobject uBuf, jobject vBuf, jint uvStride,
        jint uvPixelStride, jbyteArray out, jintArray previewOut) {
    auto* e = reinterpret_cast<Encoder*>(h);
    if (!e || !e->vmx) return 0;
    uint8_t* y = addr(env, yBuf); uint8_t* u = addr(env, uBuf); uint8_t* v = addr(env, vBuf);
    if (!y || !u || !v) return 0;
    VMX_ERR err;
    if (uvPixelStride == 2 && v == u + 1) {
        // NV12 (UV entrelazado): se codifica sin copiar.
        err = VMX_EncodeNV12(e->vmx, y, yStride, u, uvStride, 0);
    } else if (uvPixelStride == 1) {
        // I420 planar: VMX_EncodeYV12 recibe U y V por separado.
        err = VMX_EncodeYV12(e->vmx, y, yStride, u, uvStride, v, uvStride, 0);
    } else {
        // Otra disposición (p. ej. NV21): se reordena a NV12.
        const int cw = e->width / 2, ch = e->height / 2;
        e->nv12.resize(static_cast<size_t>(e->width) * ch);
        for (int r = 0; r < ch; ++r) {
            uint8_t* d = e->nv12.data() + static_cast<size_t>(r) * e->width;
            const uint8_t* su = u + static_cast<size_t>(r) * uvStride;
            const uint8_t* sv = v + static_cast<size_t>(r) * uvStride;
            for (int c = 0; c < cw; ++c) { d[2 * c] = su[c * uvPixelStride]; d[2 * c + 1] = sv[c * uvPixelStride]; }
        }
        err = VMX_EncodeNV12(e->vmx, y, yStride, e->nv12.data(), e->width, 0);
    }
    if (err != VMX_ERR_OK) { LOGW("VMX_Encode error %d", static_cast<int>(err)); return 0; }
    jsize cap = env->GetArrayLength(out);
    auto* dst = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (!dst) return 0;
    int len = VMX_SaveTo(e->vmx, dst, cap);
    env->ReleasePrimitiveArrayCritical(out, dst, 0);
    jint prev = VMX_GetEncodedPreviewLength(e->vmx);
    env->SetIntArrayRegion(previewOut, 0, 1, &prev);
    return len;
}

}
