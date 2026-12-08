// Puente JNI entre la app y el NDI SDK para Android (Vizrt). NDI® es una marca registrada de Vizrt NDI AB.
// Funciones: inicializar, crear emisor con nombre, enviar vídeo NV12 y audio PCM 16 bits, contar receptores
// conectados, buscar fuentes NDI en la red y recibir de una fuente (autoprueba).
#include <jni.h>
#include <android/log.h>
#include <Processing.NDI.Lib.h>

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define TAG "BroadcastPro-NDI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

struct Sender {
    NDIlib_send_instance_t send = nullptr;
    // Doble búfer para el envío asíncrono: NDI comprime buf[cur] en su propio hilo mientras se rellena el otro.
    std::vector<uint8_t> buf[2];
    int cur = 0;
    bool inFlight = false;
    // Bloqueos separados: el audio no espera a que termine la compresión de un fotograma de vídeo.
    std::mutex videoLock;
    std::mutex audioLock;
};

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

uint8_t* addr(JNIEnv* env, jobject buf) {
    return buf ? static_cast<uint8_t*>(env->GetDirectBufferAddress(buf)) : nullptr;
}

int64_t nowMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_broadcastpro_app_output_NdiNative_nInit(JNIEnv*, jclass) {
    return NDIlib_initialize() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL Java_com_broadcastpro_app_output_NdiNative_nVersion(JNIEnv* env, jclass) {
    const char* v = NDIlib_version();
    return env->NewStringUTF(v ? v : "?");
}

JNIEXPORT jlong JNICALL Java_com_broadcastpro_app_output_NdiNative_nSenderCreate(JNIEnv* env, jclass, jstring name) {
    std::string n = jstr(env, name);
    NDIlib_send_create_t desc;
    desc.p_ndi_name = n.c_str();
    desc.p_groups = nullptr;
    desc.clock_video = false;  // los fotogramas ya llegan al ritmo real del codificador
    desc.clock_audio = false;
    NDIlib_send_instance_t s = NDIlib_send_create(&desc);
    if (!s) return 0;
    auto* h = new Sender();
    h->send = s;
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT void JNICALL Java_com_broadcastpro_app_output_NdiNative_nSenderDestroy(JNIEnv*, jclass, jlong handle) {
    auto* h = reinterpret_cast<Sender*>(handle);
    if (!h) return;
    {
        std::lock_guard<std::mutex> gv(h->videoLock);
        std::lock_guard<std::mutex> ga(h->audioLock);
        if (h->send) {
            // Espera a que NDI termine con el último búfer asíncrono antes de liberarlo.
            if (h->inFlight) NDIlib_send_send_video_async_v2(h->send, nullptr);
            NDIlib_send_destroy(h->send);
        }
        h->send = nullptr;
    }
    delete h;
}

JNIEXPORT jstring JNICALL Java_com_broadcastpro_app_output_NdiNative_nSourceName(JNIEnv* env, jclass, jlong handle) {
    auto* h = reinterpret_cast<Sender*>(handle);
    if (!h || !h->send) return env->NewStringUTF("");
    const NDIlib_source_t* src = NDIlib_send_get_source_name(h->send);
    return env->NewStringUTF(src && src->p_ndi_name ? src->p_ndi_name : "");
}

JNIEXPORT jint JNICALL Java_com_broadcastpro_app_output_NdiNative_nConnections(JNIEnv*, jclass, jlong handle) {
    auto* h = reinterpret_cast<Sender*>(handle);
    if (!h || !h->send) return 0;
    return NDIlib_send_get_no_connections(h->send, 0);
}

/**
 * Envía un fotograma YUV 4:2:0 (planos Y, U, V de android.media.Image). timecode en unidades de 100 ns.
 * - Semiplanar NV12 (uvPixelStride = 2 y V = U + 1, lo habitual en decodificadores por hardware): copia fila a fila.
 * - Planar (uvPixelStride = 1): se envía como I420, también con copias de filas.
 * - Otros (NV21, etc.): intercalado píxel a píxel a NV12.
 * El envío es asíncrono: la compresión NDI de este fotograma se solapa con la decodificación del siguiente.
 */
JNIEXPORT jboolean JNICALL Java_com_broadcastpro_app_output_NdiNative_nSendVideo(
        JNIEnv* env, jclass, jlong handle, jint w, jint hgt,
        jobject yBuf, jint yStride, jobject uBuf, jobject vBuf, jint uvStride, jint uvPixelStride,
        jint frN, jint frD, jlong timecode) {
    auto* h = reinterpret_cast<Sender*>(handle);
    uint8_t* y = addr(env, yBuf);
    uint8_t* u = addr(env, uBuf);
    uint8_t* v = addr(env, vBuf);
    if (!h || !y || !u || !v || w <= 0 || hgt <= 0) return JNI_FALSE;
    std::lock_guard<std::mutex> g(h->videoLock);
    if (!h->send) return JNI_FALSE;
    const size_t ySize = static_cast<size_t>(w) * hgt;
    // Se escribe en el búfer que NO está en manos de NDI (el otro puede seguir comprimiéndose).
    const int next = h->inFlight ? 1 - h->cur : h->cur;
    std::vector<uint8_t>& b = h->buf[next];
    if (b.size() != ySize + ySize / 2) b.resize(ySize + ySize / 2);
    uint8_t* dst = b.data();
    if (yStride == w) std::memcpy(dst, y, ySize);
    else for (int r = 0; r < hgt; ++r) std::memcpy(dst + static_cast<size_t>(r) * w, y + static_cast<size_t>(r) * yStride, w);
    uint8_t* chroma = dst + ySize;
    const int cw = w / 2, ch = hgt / 2;
    NDIlib_FourCC_video_type_e fourcc = NDIlib_FourCC_video_type_NV12;
    if (uvPixelStride == 2 && v == u + 1) {
        for (int r = 0; r < ch; ++r) std::memcpy(chroma + static_cast<size_t>(r) * w, u + static_cast<size_t>(r) * uvStride, w);
    } else if (uvPixelStride == 1) {
        fourcc = NDIlib_FourCC_video_type_I420;
        uint8_t* du = chroma;
        uint8_t* dv = chroma + static_cast<size_t>(cw) * ch;
        for (int r = 0; r < ch; ++r) {
            std::memcpy(du + static_cast<size_t>(r) * cw, u + static_cast<size_t>(r) * uvStride, cw);
            std::memcpy(dv + static_cast<size_t>(r) * cw, v + static_cast<size_t>(r) * uvStride, cw);
        }
    } else {
        for (int r = 0; r < ch; ++r) {
            const uint8_t* ur = u + static_cast<size_t>(r) * uvStride;
            const uint8_t* vr = v + static_cast<size_t>(r) * uvStride;
            uint8_t* o = chroma + static_cast<size_t>(r) * w;
            for (int c = 0; c < cw; ++c) {
                o[2 * c] = ur[c * uvPixelStride];
                o[2 * c + 1] = vr[c * uvPixelStride];
            }
        }
    }
    NDIlib_video_frame_v2_t f;
    f.xres = w;
    f.yres = hgt;
    f.FourCC = fourcc;
    f.frame_rate_N = frN;
    f.frame_rate_D = frD;
    f.picture_aspect_ratio = static_cast<float>(w) / static_cast<float>(hgt);
    f.frame_format_type = NDIlib_frame_format_type_progressive;
    f.timecode = timecode;
    f.p_data = dst;
    f.line_stride_in_bytes = w;
    f.p_metadata = nullptr;
    // Asíncrono: vuelve en cuanto NDI acepta el búfer; solo se bloquea si el fotograma anterior aún se comprime.
    // El búfer debe seguir válido hasta la siguiente llamada (por eso el doble búfer).
    NDIlib_send_send_video_async_v2(h->send, &f);
    h->cur = next;
    h->inFlight = true;
    return JNI_TRUE;
}

/** Envía audio PCM 16 bits intercalado (salida del decodificador AAC). */
JNIEXPORT jboolean JNICALL Java_com_broadcastpro_app_output_NdiNative_nSendAudio(
        JNIEnv* env, jclass, jlong handle, jobject buf, jint offset, jint bytes,
        jint sampleRate, jint channels, jlong timecode) {
    auto* h = reinterpret_cast<Sender*>(handle);
    uint8_t* p = addr(env, buf);
    if (!h || !p || channels <= 0 || bytes <= 0) return JNI_FALSE;
    std::lock_guard<std::mutex> g(h->audioLock);
    if (!h->send) return JNI_FALSE;
    NDIlib_audio_frame_interleaved_16s_t a;
    a.sample_rate = sampleRate;
    a.no_channels = channels;
    a.no_samples = bytes / (2 * channels);
    a.timecode = timecode;
    a.reference_level = 0;  // 0 dB = nivel digital de referencia de NDI
    a.p_data = reinterpret_cast<int16_t*>(p + offset);
    NDIlib_util_send_send_audio_interleaved_16s(h->send, &a);
    return JNI_TRUE;
}

/** Busca fuentes NDI en la red durante timeoutMs. Devuelve «nombre|dirección» por fuente. */
JNIEXPORT jobjectArray JNICALL Java_com_broadcastpro_app_output_NdiNative_nFind(JNIEnv* env, jclass, jint timeoutMs) {
    NDIlib_find_create_t fc;
    fc.show_local_sources = true;
    fc.p_groups = nullptr;
    fc.p_extra_ips = nullptr;
    NDIlib_find_instance_t f = NDIlib_find_create_v2(&fc);
    std::vector<std::string> out;
    if (f) {
        const int64_t end = nowMs() + timeoutMs;
        while (nowMs() < end) NDIlib_find_wait_for_sources(f, 500);
        uint32_t n = 0;
        const NDIlib_source_t* s = NDIlib_find_get_current_sources(f, &n);
        for (uint32_t i = 0; i < n; ++i) {
            std::string e = s[i].p_ndi_name ? s[i].p_ndi_name : "";
            e += "|";
            if (s[i].p_url_address) e += s[i].p_url_address;
            out.push_back(e);
        }
        NDIlib_find_destroy(f);
    }
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(out.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < out.size(); ++i) {
        jstring js = env->NewStringUTF(out[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

/**
 * Receptor NDI real: busca una fuente cuyo nombre contenga `nameContains`, se conecta y cuenta los fotogramas
 * de vídeo y audio recibidos durante `captureMs`. Sirve para la autoprueba en el propio teléfono.
 */
JNIEXPORT jstring JNICALL Java_com_broadcastpro_app_output_NdiNative_nReceiveProbe(
        JNIEnv* env, jclass, jstring nameContains, jint findTimeoutMs, jint captureMs) {
    const std::string want = jstr(env, nameContains);
    NDIlib_find_create_t fc;
    fc.show_local_sources = true;
    fc.p_groups = nullptr;
    fc.p_extra_ips = nullptr;
    NDIlib_find_instance_t f = NDIlib_find_create_v2(&fc);
    if (!f) return env->NewStringUTF("FALLO: no se pudo crear el buscador NDI");
    std::string found, foundUrl, all;
    NDIlib_source_t src;
    const int64_t end = nowMs() + findTimeoutMs;
    while (found.empty() && nowMs() < end) {
        NDIlib_find_wait_for_sources(f, 500);
        uint32_t n = 0;
        const NDIlib_source_t* s = NDIlib_find_get_current_sources(f, &n);
        all.clear();
        for (uint32_t i = 0; i < n; ++i) {
            const char* nm = s[i].p_ndi_name ? s[i].p_ndi_name : "";
            all += std::string(nm) + "; ";
            if (found.empty() && std::string(nm).find(want) != std::string::npos) {
                found = nm;
                // Se conserva la dirección que da el buscador: sin ella el receptor tiene que volver a descubrir la
                // fuente por su cuenta y, en redes con mDNS lento, no llega a conectarse.
                foundUrl = s[i].p_url_address ? s[i].p_url_address : "";
            }
        }
    }
    if (found.empty()) {
        NDIlib_find_destroy(f);
        return env->NewStringUTF(("FALLO: no se encontró la fuente «" + want + "». Vistas: " + (all.empty() ? "ninguna" : all)).c_str());
    }
    src.p_ndi_name = found.c_str();
    src.p_url_address = foundUrl.empty() ? nullptr : foundUrl.c_str();
    NDIlib_recv_create_v3_t rc;
    rc.source_to_connect_to = src;
    rc.color_format = NDIlib_recv_color_format_UYVY_BGRA;
    rc.bandwidth = NDIlib_recv_bandwidth_highest;
    rc.allow_video_fields = false;
    rc.p_ndi_recv_name = "Android Broadcast Pro (autoprueba)";
    NDIlib_recv_instance_t r = NDIlib_recv_create_v3(&rc);
    NDIlib_find_destroy(f);
    if (!r) return env->NewStringUTF("FALLO: no se pudo crear el receptor NDI");
    int video = 0, audio = 0, xres = 0, yres = 0, sr = 0, ch = 0;
    float fps = 0;
    int64_t first = 0;
    const int64_t hardEnd = nowMs() + 10000 + captureMs;
    while (nowMs() < hardEnd && (first == 0 || nowMs() - first < captureMs)) {
        NDIlib_video_frame_v2_t vf;
        NDIlib_audio_frame_v2_t af;
        switch (NDIlib_recv_capture_v2(r, &vf, &af, nullptr, 200)) {
            case NDIlib_frame_type_video:
                if (!first) first = nowMs();
                ++video; xres = vf.xres; yres = vf.yres;
                if (vf.frame_rate_D) fps = static_cast<float>(vf.frame_rate_N) / vf.frame_rate_D;
                NDIlib_recv_free_video_v2(r, &vf);
                break;
            case NDIlib_frame_type_audio:
                if (!first) first = nowMs();
                ++audio; sr = af.sample_rate; ch = af.no_channels;
                NDIlib_recv_free_audio_v2(r, &af);
                break;
            default: break;
        }
    }
    const int conns = NDIlib_recv_get_no_connections(r);
    NDIlib_recv_destroy(r);
    char msg[640];
    snprintf(msg, sizeof msg, "%s: fuente «%s» (%s, conexiones %d); vídeo %d fotogramas %dx%d a %.2f fps; audio %d bloques %d Hz %d canales",
             video > 0 ? "OK" : "FALLO", found.c_str(), foundUrl.empty() ? "sin dirección" : foundUrl.c_str(), conns,
             video, xres, yres, fps, audio, sr, ch);
    LOGI("%s", msg);
    return env->NewStringUTF(msg);
}

}  // extern "C"
