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

#include "VoiceSend.h"

#include <algorithm>
#include <cstring>

#include "VoiceReceive.h"

namespace mumla {
namespace voice_io {

using mumla::audio::AudioInputEngine;
using mumla::audio::InputConfig;
using mumla::audio::InputMode;

namespace {

InputMode mapInputMode(int32_t mode) {
    switch (mode) {
        case 1:
            return InputMode::PUSH_TO_TALK;
        case 2:
            return InputMode::CONTINUOUS;
        default:
            return InputMode::VOICE_ACTIVITY;
    }
}

bool validFpp(int32_t fpp) {
    return fpp == 1 || fpp == 2 || fpp == 4 || fpp == 6;
}

} // namespace

VoiceSend::VoiceSend(const VoiceControls* controls, VoiceReceive* receive,
                     EncoderFactory encoderFactory, DenoiserFactory denoiserFactory)
    : m_controls(controls), m_receive(receive) {
    std::unique_ptr<mumla::audio::IVoiceEncoder> encoder;
    if (encoderFactory) {
        encoder = encoderFactory();
    }
    std::unique_ptr<mumla::audio::IDenoiser> denoiser;
    if (denoiserFactory) {
        denoiser = denoiserFactory();
    }
    m_engine = std::make_unique<AudioInputEngine>(std::move(encoder), std::move(denoiser));
}

VoiceSend::~VoiceSend() = default;

void VoiceSend::setFormat(voice_codec::UdpFormat format) {
    m_format.store(format == voice_codec::UdpFormat::PROTOBUF ? 1 : 0,
                   std::memory_order_relaxed);
}

void VoiceSend::setDenoiserModel(const uint8_t* data, size_t size) {
    m_engine->setRnnoiseModel(data, size);
}

void VoiceSend::clear() {
    m_carryCount = 0;
    m_engine->reset();
    setTalking(false);
}

void VoiceSend::setTalking(bool talking) {
    if (m_selfTalking.exchange(talking, std::memory_order_relaxed) == talking) {
        return;
    }
    if (m_talkingSink) {
        m_talkingSink(talking);
    }
}

void VoiceSend::send(const uint8_t* data, size_t length) {
    if (m_useUdp.load(std::memory_order_relaxed)) {
        if (m_receive != nullptr) {
            m_receive->sendDatagram(data, length);
        }
    } else if (m_tunnelSink) {
        m_tunnelSink(data, length);
    }
}

void VoiceSend::processFrame(const int16_t* frame, const InputConfig& config,
                             voice_codec::UdpFormat format, int32_t voiceTarget) {
    m_engine->processFrame(frame, AudioInputEngine::SAMPLES_PER_10MS, config, &m_result);
    if (m_result.talkingChanged) {
        setTalking(m_result.talking);
    }
    for (size_t i = 0; i < m_result.packetCount; ++i) {
        const size_t written = voice_codec::frameVoice(
            format, m_result.packets[i], static_cast<uint32_t>(voiceTarget & 0xFF),
            m_framed, sizeof(m_framed));
        if (written > 0) {
            send(m_framed, written);
        }
    }
}

void VoiceSend::captureFrame(const int16_t* pcm, size_t samples) {
    if (pcm == nullptr || samples == 0) {
        return;
    }
    InputConfig config;
    int32_t voiceTarget = 0;
    if (m_controls != nullptr) {
        const VoiceControls& c = *m_controls;
        config.mode = mapInputMode(c.inputMode.load(std::memory_order_relaxed));
        config.transmitAllowed = c.transmitAllowed.load(std::memory_order_relaxed);
        config.pttPressed = c.pttPressed.load(std::memory_order_relaxed);
        config.bitrate = c.bitrate.load(std::memory_order_relaxed);
        const int32_t fpp = c.framesPerPacket.load(std::memory_order_relaxed);
        config.framesPerPacket = validFpp(fpp) ? fpp : 2;
        config.amplitudeBoost = c.amplitudeBoost.load(std::memory_order_relaxed);
        config.adaptiveLevelerEnabled = c.adaptiveLeveler.load(std::memory_order_relaxed);
        config.vadMax = c.vadMax.load(std::memory_order_relaxed);
        config.vadMin = c.vadMin.load(std::memory_order_relaxed);
        voiceTarget = c.voiceTarget.load(std::memory_order_relaxed);
    }
    const voice_codec::UdpFormat format = m_format.load(std::memory_order_relaxed) == 1
                                              ? voice_codec::UdpFormat::PROTOBUF
                                              : voice_codec::UdpFormat::LEGACY;
    const size_t kFrame = AudioInputEngine::SAMPLES_PER_10MS;
    size_t offset = 0;
    if (m_carryCount > 0) {
        const size_t take = std::min(samples, kFrame - m_carryCount);
        std::memcpy(m_carry + m_carryCount, pcm, take * sizeof(int16_t));
        m_carryCount += take;
        offset = take;
        if (m_carryCount < kFrame) {
            return;
        }
        processFrame(m_carry, config, format, voiceTarget);
        m_carryCount = 0;
    }
    while (offset + kFrame <= samples) {
        processFrame(pcm + offset, config, format, voiceTarget);
        offset += kFrame;
    }
    m_carryCount = samples - offset;
    std::memcpy(m_carry, pcm + offset, m_carryCount * sizeof(int16_t));
}

bool VoiceSend::sendPing(uint64_t timestampMicros) {
    if (!m_useUdp.load(std::memory_order_relaxed) || m_receive == nullptr) {
        return false;
    }
    const voice_codec::UdpFormat format = m_format.load(std::memory_order_relaxed) == 1
                                              ? voice_codec::UdpFormat::PROTOBUF
                                              : voice_codec::UdpFormat::LEGACY;
    uint8_t framed[32];
    const size_t length = voice_codec::framePing(format, timestampMicros, framed, sizeof(framed));
    return length > 0 && m_receive->sendDatagram(framed, length);
}

} // namespace voice_io
} // namespace mumla
