/*
 * Copyright (C) 2026 Brian Zhu
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <memory>
#include <new>
#include <vector>

#include "Aes128.h"
#include "OpusVoiceDecoder.h"
#include "OpusVoiceEncoder.h"
#include "RnnoiseProcessor.h"
#include "VoiceControls.h"
#include "VoiceIo.h"
#include "VoiceReceive.h"
#include "VoiceSend.h"
#include "VoiceStreamContext.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "NativeVoiceEngine", __VA_ARGS__)
#else
#define LOGE(...)                                     \
    do {                                              \
        std::fprintf(stderr, "[NativeVoiceEngine] "); \
        std::fprintf(stderr, __VA_ARGS__);            \
        std::fputc('\n', stderr);                     \
    } while (0)
#endif

using mumla::audio::AudioOutputEngine;
using mumla::voice_io::SenderFilter;
using mumla::voice_io::VoiceControls;
using mumla::voice_io::VoiceIo;
using mumla::voice_io::VoiceReceive;
using mumla::voice_io::VoiceSend;
using mumla::voice_io::VoiceStreamContext;

namespace {

/**
 * The JNIEnv for the calling thread. Threads the JVM does not know (the
 * receive thread, AAudio's callback threads) are attached on first use
 * and detached when they exit.
 */
JNIEnv* attachedEnv(JavaVM* vm) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    struct Detacher {
        JavaVM* vm = nullptr;
        ~Detacher() {
            if (vm != nullptr) vm->DetachCurrentThread();
        }
    };
    thread_local Detacher detacher;
#ifdef __ANDROID__
    const jint attached = vm->AttachCurrentThreadAsDaemon(&env, nullptr);
#else
    const jint attached =
        vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), nullptr);
#endif
    if (attached != JNI_OK) {
        return nullptr;
    }
    detacher.vm = vm;
    return env;
}

void clearException(JNIEnv* env, const char* what) {
    if (env->ExceptionCheck()) {
        LOGE("%s threw; clearing", what);
        env->ExceptionClear();
    }
}

} // namespace

/**
 * One native voice engine for the service lifetime: the controls, the
 * mixer, the UDP socket with its receive thread, and the capture side.
 * Every callback into Kotlin happens on the thread where the event
 * occurred; Kotlin posts anything stateful to the call thread.
 */
struct VoiceEngineContext {
    VoiceControls controls;
    SenderFilter filter;
    VoiceIo io;
    VoiceReceive receive;
    VoiceSend send;
    VoiceStreamContext streams;
    JavaVM* vm;
    jobject listener;
    jmethodID onPing;
    jmethodID onResync;
    jmethodID onUnavailable;
    jmethodID onTalk;
    jmethodID onSelfTalking;
    jmethodID onTunnel;
    jmethodID onDisconnect;

    VoiceEngineContext(JavaVM* javaVm, jobject listenerRef, JNIEnv* env, jclass cls)
        : io(mumla::audio::makeOpusOutputDecoder),
          receive(&io, &filter),
          send(&controls, &receive,
               [] { return mumla::audio::makeOpusVoiceEncoder(); },
               [] { return mumla::audio::makeRnnoiseProcessor(true, nullptr, 0); }),
          streams(&io, &send),
          vm(javaVm),
          listener(listenerRef),
          onPing(env->GetMethodID(cls, "onUdpPing", "(JJI)V")),
          onResync(env->GetMethodID(cls, "onCryptResync", "()V")),
          onUnavailable(env->GetMethodID(cls, "onUdpUnavailable", "()V")),
          onTalk(env->GetMethodID(cls, "onTalk", "([I[I)V")),
          onSelfTalking(env->GetMethodID(cls, "onSelfTalking", "(Z)V")),
          onTunnel(env->GetMethodID(cls, "onTunnelPacket", "([B)V")),
          onDisconnect(env->GetMethodID(cls, "onStreamDisconnect", "(JI)V")) {
        io.setHalfDuplex(&controls.halfDuplex, send.selfTalkingAtomic());
        io.setTalkSink([this](const VoiceIo::TalkTable& table) { deliverTalk(table); });
        send.setTalkingSink([this](bool talking) {
            call(onSelfTalking, "onSelfTalking", talking ? JNI_TRUE : JNI_FALSE);
        });
        send.setTunnelSink([this](const uint8_t* data, size_t length) {
            deliverTunnel(data, length);
        });
        receive.setPingSink([this](const VoiceReceive::PingReport& report) {
            call(onPing, "onUdpPing", static_cast<jlong>(report.timestampMicros),
                 static_cast<jlong>(report.serverVersionV2),
                 static_cast<jint>(report.maxBandwidth));
        });
        receive.setResyncSink([this] { call(onResync, "onCryptResync"); });
        receive.setUnavailableSink([this] { call(onUnavailable, "onUdpUnavailable"); });
        streams.onDisconnect = [this](uint64_t generation, int32_t error) {
            call(onDisconnect, "onStreamDisconnect", static_cast<jlong>(generation),
                 static_cast<jint>(error));
        };
    }

    bool valid() const {
        return onPing && onResync && onUnavailable && onTalk && onSelfTalking && onTunnel &&
               onDisconnect;
    }

    template <typename... Args>
    void call(jmethodID method, const char* name, Args... args) {
        JNIEnv* env = attachedEnv(vm);
        if (env == nullptr) return;
        env->CallVoidMethod(listener, method, args...);
        clearException(env, name);
    }

    void deliverTalk(const VoiceIo::TalkTable& table) {
        JNIEnv* env = attachedEnv(vm);
        if (env == nullptr) return;
        const jsize n = static_cast<jsize>(table.count);
        jint sessions[VoiceIo::TalkTable::kMaxEntries];
        jint states[VoiceIo::TalkTable::kMaxEntries];
        for (jsize i = 0; i < n; ++i) {
            sessions[i] = table.entries[i].session;
            states[i] = static_cast<jint>(table.entries[i].state);
        }
        jintArray jsessions = env->NewIntArray(n);
        jintArray jstates = env->NewIntArray(n);
        if (jsessions != nullptr && jstates != nullptr) {
            env->SetIntArrayRegion(jsessions, 0, n, sessions);
            env->SetIntArrayRegion(jstates, 0, n, states);
            env->CallVoidMethod(listener, onTalk, jsessions, jstates);
        }
        clearException(env, "onTalk");
        if (jsessions != nullptr) env->DeleteLocalRef(jsessions);
        if (jstates != nullptr) env->DeleteLocalRef(jstates);
    }

    void deliverTunnel(const uint8_t* data, size_t length) {
        JNIEnv* env = attachedEnv(vm);
        if (env == nullptr) return;
        jbyteArray packet = env->NewByteArray(static_cast<jsize>(length));
        if (packet != nullptr) {
            env->SetByteArrayRegion(packet, 0, static_cast<jsize>(length),
                                    reinterpret_cast<const jbyte*>(data));
            env->CallVoidMethod(listener, onTunnel, packet);
            env->DeleteLocalRef(packet);
        }
        clearException(env, "onTunnelPacket");
    }
};

static VoiceEngineContext* getContext(jlong handle) {
    return reinterpret_cast<VoiceEngineContext*>(handle);
}

namespace mumla {
namespace voice_io {

VoiceStreamContext* streamContextFromHandle(int64_t handle) {
    VoiceEngineContext* ctx = getContext(static_cast<jlong>(handle));
    return ctx == nullptr ? nullptr : &ctx->streams;
}

} // namespace voice_io
} // namespace mumla

extern "C" {

JNIEXPORT jlong JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeCreate(JNIEnv* env, jclass, jobject listener) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr || listener == nullptr) {
        return 0;
    }
    jobject ref = env->NewGlobalRef(listener);
    jclass cls = env->GetObjectClass(listener);
    if (ref == nullptr || cls == nullptr) {
        env->ExceptionClear();
        if (ref != nullptr) env->DeleteGlobalRef(ref);
        return 0;
    }
    auto* ctx = new (std::nothrow) VoiceEngineContext(vm, ref, env, cls);
    env->DeleteLocalRef(cls);
    if (ctx == nullptr || !ctx->valid()) {
        env->ExceptionClear();
        delete ctx;
        env->DeleteGlobalRef(ref);
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeDestroy(JNIEnv* env, jclass, jlong handle) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return;
    // Kotlin closes the streams first; closing here too keeps AAudio from
    // calling into freed memory if it did not.
#ifdef __ANDROID__
    mumla::voice_io::stopAndCloseVoiceStreams(&ctx->streams);
#endif
    ctx->receive.stop();
    env->DeleteGlobalRef(ctx->listener);
    delete ctx;
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetFormat(JNIEnv*, jclass, jlong handle,
                                                             jint udpFormat) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return;
    const auto format = udpFormat == 1 ? mumla::voice_codec::UdpFormat::PROTOBUF
                                       : mumla::voice_codec::UdpFormat::LEGACY;
    ctx->receive.setFormat(format);
    ctx->send.setFormat(format);
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetSettings(
    JNIEnv*, jclass, jlong handle, jint inputMode, jfloat vadMax, jfloat vadMin,
    jfloat amplitudeBoost, jboolean adaptiveLeveler, jboolean halfDuplex) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return;
    VoiceControls& c = ctx->controls;
    c.inputMode.store(inputMode);
    c.vadMax.store(vadMax);
    c.vadMin.store(vadMin);
    c.amplitudeBoost.store(amplitudeBoost);
    c.adaptiveLeveler.store(adaptiveLeveler == JNI_TRUE);
    c.halfDuplex.store(halfDuplex == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetPolicy(
    JNIEnv* env, jclass, jlong handle, jintArray muted, jintArray known, jfloatArray gains,
    jboolean transmitAllowed, jboolean pttPressed, jint voiceTarget, jint bitrate,
    jint framesPerPacket) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return;
    std::vector<jint> mutedIds(muted != nullptr ? env->GetArrayLength(muted) : 0);
    std::vector<jint> knownIds(known != nullptr ? env->GetArrayLength(known) : 0);
    std::vector<jfloat> knownGains(knownIds.size());
    if (!mutedIds.empty()) {
        env->GetIntArrayRegion(muted, 0, static_cast<jsize>(mutedIds.size()), mutedIds.data());
    }
    if (!knownIds.empty()) {
        env->GetIntArrayRegion(known, 0, static_cast<jsize>(knownIds.size()), knownIds.data());
        env->GetFloatArrayRegion(gains, 0, static_cast<jsize>(knownGains.size()), knownGains.data());
    }
    ctx->filter.set(mutedIds.data(), mutedIds.size(), knownIds.data(), knownGains.data(),
                    knownIds.size());
    VoiceControls& c = ctx->controls;
    c.transmitAllowed.store(transmitAllowed == JNI_TRUE);
    c.pttPressed.store(pttPressed == JNI_TRUE);
    c.voiceTarget.store(voiceTarget);
    c.bitrate.store(bitrate);
    c.framesPerPacket.store(framesPerPacket);
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetVoiceRoute(JNIEnv*, jclass, jlong handle,
                                                                 jboolean udp) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx != nullptr) ctx->send.setUseUdp(udp == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetRnnoiseModel(JNIEnv* env, jclass,
                                                                  jlong handle,
                                                                  jbyteArray model) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return JNI_FALSE;
    // Call thread, while capture is stopped: the input engine is not shared.
    const jsize len = model != nullptr ? env->GetArrayLength(model) : 0;
    if (len <= 0) {
        ctx->send.setDenoiserModel(nullptr, 0);
        return JNI_TRUE;
    }
    jbyte* bytes = env->GetByteArrayElements(model, nullptr);
    if (bytes == nullptr) return JNI_FALSE;
    ctx->send.setDenoiserModel(reinterpret_cast<uint8_t*>(bytes), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(model, bytes, JNI_ABORT);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSendPing(JNIEnv*, jclass, jlong handle,
                                                           jlong timestampMicros) {
    VoiceEngineContext* ctx = getContext(handle);
    return ctx != nullptr && ctx->send.sendPing(static_cast<uint64_t>(timestampMicros))
               ? JNI_TRUE
               : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetKeys(JNIEnv* env, jclass, jlong handle,
                                                           jbyteArray key, jbyteArray eiv,
                                                           jbyteArray div) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr || key == nullptr || eiv == nullptr || div == nullptr ||
        env->GetArrayLength(key) != 16 || env->GetArrayLength(eiv) != 16 ||
        env->GetArrayLength(div) != 16) {
        return JNI_FALSE;
    }
    uint8_t k[16], e[16], d[16];
    env->GetByteArrayRegion(key, 0, 16, reinterpret_cast<jbyte*>(k));
    env->GetByteArrayRegion(eiv, 0, 16, reinterpret_cast<jbyte*>(e));
    env->GetByteArrayRegion(div, 0, 16, reinterpret_cast<jbyte*>(d));
    const bool ok = ctx->receive.setKeys(k, e, d);
    humla::crypto::secure_zero(k, sizeof(k));
    humla::crypto::secure_zero(e, sizeof(e));
    humla::crypto::secure_zero(d, sizeof(d));
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeSetDecryptIv(JNIEnv* env, jclass,
                                                                jlong handle, jbyteArray div) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr || div == nullptr || env->GetArrayLength(div) != 16) {
        return JNI_FALSE;
    }
    uint8_t d[16];
    env->GetByteArrayRegion(div, 0, 16, reinterpret_cast<jbyte*>(d));
    const bool ok = ctx->receive.setDecryptIv(d);
    humla::crypto::secure_zero(d, sizeof(d));
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeGetEncryptIv(JNIEnv* env, jclass,
                                                                jlong handle) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return nullptr;
    uint8_t out[16];
    ctx->receive.getEncryptIv(out);
    jbyteArray arr = env->NewByteArray(16);
    if (arr != nullptr) {
        env->SetByteArrayRegion(arr, 0, 16, reinterpret_cast<jbyte*>(out));
    }
    humla::crypto::secure_zero(out, sizeof(out));
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeStart(JNIEnv* env, jclass, jlong handle,
                                                         jstring host, jint port) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr || host == nullptr || port <= 0 || port > 65535) {
        return JNI_FALSE;
    }
    const char* chars = env->GetStringUTFChars(host, nullptr);
    if (chars == nullptr) return JNI_FALSE;
    const bool ok = ctx->receive.start(chars, static_cast<uint16_t>(port));
    env->ReleaseStringUTFChars(host, chars);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeStop(JNIEnv*, jclass, jlong handle) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return;
    // Session end, after Kotlin closed the streams: close the socket, drop
    // queued voice (reporting nobody talking), and forget the keys.
    ctx->receive.stop();
    ctx->send.setUseUdp(false);
    ctx->send.clear();
    ctx->io.clear();
    ctx->receive.clearKeys();
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeReset(JNIEnv*, jclass, jlong handle) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return;
    // Session start, before any stream opens.
    ctx->io.clear();
    ctx->send.clear();
}

JNIEXPORT jboolean JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeQueueTunnelled(JNIEnv* env, jclass,
                                                                  jlong handle,
                                                                  jbyteArray packet) {
    VoiceEngineContext* ctx = getContext(handle);
    const jsize len = packet != nullptr ? env->GetArrayLength(packet) : 0;
    if (ctx == nullptr || len <= 0) return JNI_FALSE;
    jbyte* bytes = env->GetByteArrayElements(packet, nullptr);
    if (bytes == nullptr) return JNI_FALSE;
    const bool ok = ctx->receive.handlePlaintext(reinterpret_cast<uint8_t*>(bytes),
                                                 static_cast<size_t>(len));
    env->ReleaseByteArrayElements(packet, bytes, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeRemoveUser(JNIEnv*, jclass, jlong handle,
                                                             jint session) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx != nullptr) ctx->io.removeUser(session);
}

// Test entry: runs the capture callback body on the calling thread.
JNIEXPORT void JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeCaptureFrame(JNIEnv* env, jclass,
                                                              jlong handle, jshortArray pcm,
                                                              jint offset, jint length) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr || pcm == nullptr || offset < 0 || length <= 0 ||
        static_cast<int64_t>(offset) + length > env->GetArrayLength(pcm)) {
        return;
    }
    std::vector<jshort> samples(static_cast<size_t>(length));
    env->GetShortArrayRegion(pcm, offset, length, samples.data());
    mumla::voice_io::captureStreamFrames(&ctx->streams,
                                         reinterpret_cast<int16_t*>(samples.data()),
                                         samples.size());
}

// Test entry: mixes whole 10 ms frames; returns the sample count, or 0
// when nobody was audible.
JNIEXPORT jint JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeRender(JNIEnv* env, jclass, jlong handle,
                                                          jshortArray out, jint offset,
                                                          jint length) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr || out == nullptr || offset < 0 || length <= 0 ||
        length % AudioOutputEngine::FRAME_SIZE != 0 ||
        static_cast<int64_t>(offset) + length > env->GetArrayLength(out)) {
        return 0;
    }
    std::vector<jshort> samples(static_cast<size_t>(length));
    if (!ctx->io.render(reinterpret_cast<int16_t*>(samples.data()), samples.size())) {
        return 0;
    }
    env->SetShortArrayRegion(out, offset, length, samples.data());
    return length;
}

JNIEXPORT jintArray JNICALL
Java_se_lublin_humla_voice_NativeVoiceEngine_nativeGetStats(JNIEnv* env, jclass, jlong handle) {
    VoiceEngineContext* ctx = getContext(handle);
    if (ctx == nullptr) return nullptr;
    jint values[4] = {0, 0, 0, 0};
    ctx->receive.getStats(&values[0], &values[1], &values[2], &values[3]);
    jintArray arr = env->NewIntArray(4);
    if (arr != nullptr) {
        env->SetIntArrayRegion(arr, 0, 4, values);
    }
    return arr;
}

} // extern "C"
