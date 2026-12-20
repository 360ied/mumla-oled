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

#ifndef MUMLA_VOICE_SEND_H_
#define MUMLA_VOICE_SEND_H_

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>

#include "AudioInputEngine.h"
#include "VoiceCodec.h"
#include "VoiceControls.h"

namespace mumla {
namespace voice_io {

class VoiceReceive;

// One full Opus payload plus the type byte and headers.
inline constexpr size_t kMaxFramedBytes = 1100;

/**
 * The capture side, as in upstream Mumble's AudioInput: the capture
 * callback processes each 10 ms frame, encodes, frames, and sends at once,
 * over UDP or through the TCP tunnel sink. No queue, no send thread.
 */
class VoiceSend {
public:
    using EncoderFactory = std::function<std::unique_ptr<mumla::audio::IVoiceEncoder>()>;
    using DenoiserFactory = std::function<std::unique_ptr<mumla::audio::IDenoiser>()>;
    // Hands a framed packet to the TCP connection (tunnel route).
    using TunnelSink = std::function<void(const uint8_t* data, size_t length)>;
    // Reports the user's own talk state when it flips.
    using TalkingSink = std::function<void(bool talking)>;

    VoiceSend(const VoiceControls* controls, VoiceReceive* receive,
              EncoderFactory encoderFactory = nullptr,
              DenoiserFactory denoiserFactory = nullptr);
    ~VoiceSend();

    VoiceSend(const VoiceSend&) = delete;
    VoiceSend& operator=(const VoiceSend&) = delete;

    // Call thread. The format is fixed per session; the route follows the
    // call's UDP/TCP decision. Sinks are set once before any capture.
    void setFormat(voice_codec::UdpFormat format);
    void setUseUdp(bool udp) { m_useUdp.store(udp, std::memory_order_relaxed); }
    void setTunnelSink(TunnelSink sink) { m_tunnelSink = std::move(sink); }
    void setTalkingSink(TalkingSink sink) { m_talkingSink = std::move(sink); }

    // Denoiser setup may allocate: call thread, capture stopped.
    void setDenoiserModel(const uint8_t* data, size_t size);

    // Session reset, capture stopped: drops the carry, resets the engine,
    // and reports not talking.
    void clear();

    /**
     * Capture entry (the capture callback). Accepts any block size, feeds
     * the engine whole 10 ms frames, and sends every packet it produces.
     */
    void captureFrame(const int16_t* pcm, size_t samples);

    // UDP keepalive ping, call thread. False when not on UDP or not sent.
    bool sendPing(uint64_t timestampMicros);

    bool selfTalking() const { return m_selfTalking.load(std::memory_order_relaxed); }
    const std::atomic<bool>* selfTalkingAtomic() const { return &m_selfTalking; }

private:
    void processFrame(const int16_t* frame, const mumla::audio::InputConfig& config,
                      voice_codec::UdpFormat format, int32_t voiceTarget);
    void send(const uint8_t* data, size_t length);
    void setTalking(bool talking);

    const VoiceControls* m_controls;
    VoiceReceive* m_receive;
    std::unique_ptr<mumla::audio::AudioInputEngine> m_engine;
    TunnelSink m_tunnelSink;
    TalkingSink m_talkingSink;
    std::atomic<int> m_format{0}; // 0 legacy, 1 protobuf
    std::atomic<bool> m_useUdp{false};
    // Capture writes; render reads it for half duplex.
    std::atomic<bool> m_selfTalking{false};
    // Whole 10 ms frames go to the engine; the tail waits here.
    int16_t m_carry[mumla::audio::AudioInputEngine::SAMPLES_PER_10MS] = {};
    size_t m_carryCount = 0;
    mumla::audio::InputFrameResult m_result;
    uint8_t m_framed[kMaxFramedBytes] = {};
};

} // namespace voice_io
} // namespace mumla

#endif // MUMLA_VOICE_SEND_H_
