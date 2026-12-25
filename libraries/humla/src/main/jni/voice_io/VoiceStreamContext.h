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

#ifndef MUMLA_VOICE_STREAM_CONTEXT_H_
#define MUMLA_VOICE_STREAM_CONTEXT_H_

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>

#include "AudioOutputEngine.h"

namespace mumla {
namespace voice_io {

class VoiceIo;
class VoiceSend;
struct VoiceStreamContext;

// One 10 ms frame at 48 kHz: render feeds the mixer whole frames.
constexpr size_t kStreamFrameSamples =
    static_cast<size_t>(mumla::audio::AudioOutputEngine::FRAME_SIZE);

// AAudio callback user data. The generation belongs to the stream pair
// that was open when the callback was registered, so a late error from an
// old pair cannot be mistaken for the live one.
struct VoiceStreamCallbackData {
    VoiceStreamContext* context = nullptr;
    uint64_t generation = 0;
};

/** What the AAudio callbacks reach. Fields are set while no stream runs. */
struct VoiceStreamContext {
    // Called from AAudio's error callback with the pair's generation.
    using DisconnectSink = std::function<void(uint64_t generation, int32_t error)>;

    VoiceStreamContext(VoiceIo* ioPtr, VoiceSend* sendPtr) : io(ioPtr), send(sendPtr) {}

    VoiceIo* io;
    VoiceSend* send;
    DisconnectSink onDisconnect;
    // One-frame carry: render mixes 10 ms at a time and copies it out in
    // whatever burst sizes AAudio asks for.
    int16_t renderCarry[kStreamFrameSamples] = {};
    size_t renderCarryOffset = 0;
    size_t renderCarryRemaining = 0;
    // Bumped on every open attempt, never rolled back.
    uint64_t streamGeneration = 0;
    // Opaque AAudioStream* handles; the host build never sees AAudio.
    void* inputStream = nullptr;
    void* outputStream = nullptr;
    VoiceStreamCallbackData inputCallback;
    VoiceStreamCallbackData outputCallback;
};

// Defined in NativeVoiceEngineJni.cpp.
std::shared_ptr<VoiceStreamContext> streamContextFromHandle(int64_t handle);
// Android-only in AAudioStreams.cpp: stops and closes any open streams.
void stopAndCloseVoiceStreams(VoiceStreamContext* ctx);

// Callback bodies, host-compiled so the native tests run them. Render
// writes exactly `samples` PCM values.
void renderStreamFrames(VoiceStreamContext* ctx, int16_t* out, size_t samples);
void captureStreamFrames(VoiceStreamContext* ctx, const int16_t* pcm, size_t samples);
// Call thread, at open while no callback can run.
void resetRenderCarry(VoiceStreamContext* ctx);

} // namespace voice_io
} // namespace mumla

#endif // MUMLA_VOICE_STREAM_CONTEXT_H_
