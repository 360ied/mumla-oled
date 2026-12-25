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

#ifndef MUMLA_VOICE_CONTROLS_H_
#define MUMLA_VOICE_CONTROLS_H_

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

namespace mumla {
namespace voice_io {

/**
 * What the call thread tells the audio threads, one atomic per value.
 * Capture reads them every 10 ms frame and render reads halfDuplex; a
 * frame that mixes an old and a new value is harmless, as in upstream
 * Mumble, which reads its settings without any synchronization.
 */
struct VoiceControls {
    std::atomic<bool> transmitAllowed{false};
    std::atomic<bool> pttPressed{false};
    std::atomic<int32_t> voiceTarget{0};
    std::atomic<int32_t> bitrate{40000};
    std::atomic<int32_t> framesPerPacket{2};
    std::atomic<int32_t> inputMode{0}; // 0 VAD, 1 PTT, 2 continuous
    std::atomic<float> vadMax{1.0f};
    std::atomic<float> vadMin{0.7f};
    std::atomic<float> amplitudeBoost{1.0f};
    std::atomic<bool> adaptiveLeveler{true};
    // Effective value (raw && PTT), gated in Kotlin.
    std::atomic<bool> halfDuplex{false};
};

/**
 * Drops voice from locally muted senders and from sessions the call does
 * not know, and holds the listener's volume for the rest. Written by the
 * call thread, read by the receive thread and the tunnel path; never
 * touched by a realtime callback, so a mutex is fine.
 */
class SenderFilter {
public:
    void set(const int32_t* muted, size_t mutedCount, const int32_t* known,
             const float* gains, size_t knownCount) {
        std::lock_guard<std::mutex> lock(m_mutex);
        if (muted != nullptr && mutedCount > 0) {
            m_muted.assign(muted, muted + mutedCount);
        } else {
            m_muted.clear();
        }
        if (known != nullptr && gains != nullptr && knownCount > 0) {
            m_known.assign(known, known + knownCount);
            m_gains.assign(gains, gains + knownCount);
        } else {
            m_known.clear();
            m_gains.clear();
        }
    }

    // The sender's local volume factor, or 0 when its voice is dropped.
    float gain(int32_t session) const {
        std::lock_guard<std::mutex> lock(m_mutex);
        for (int32_t s : m_muted) {
            if (s == session) return 0.0f;
        }
        for (size_t i = 0; i < m_known.size(); ++i) {
            if (m_known[i] == session) return m_gains[i];
        }
        return 0.0f;
    }

private:
    mutable std::mutex m_mutex;
    std::vector<int32_t> m_muted;
    std::vector<int32_t> m_known;
    std::vector<float> m_gains; // parallel to m_known
};

} // namespace voice_io
} // namespace mumla

#endif // MUMLA_VOICE_CONTROLS_H_
