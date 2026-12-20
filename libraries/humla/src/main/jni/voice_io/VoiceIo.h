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

#ifndef MUMLA_VOICE_IO_H_
#define MUMLA_VOICE_IO_H_

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>

#include "AudioOutputEngine.h"

namespace mumla {
namespace voice_io {

/**
 * The playback side: per-user jitter buffers and the mixer, as in upstream
 * Mumble's AudioOutput. The receive thread and the tunnel path queue
 * packets straight in; the render callback mixes. One mutex guards the
 * engine; nobody holds it for longer than one mix.
 *
 * Talk levels travel as a whole table (absent means passive). Render calls
 * the talk sink, outside the lock, whenever the table changed; clear
 * reports the empty table.
 */
class VoiceIo {
public:
    struct TalkEntry {
        int32_t session = 0;
        mumla::audio::OutputTalkState state = mumla::audio::OutputTalkState::PASSIVE;
    };
    struct TalkTable {
        static constexpr size_t kMaxEntries = mumla::audio::AudioOutputEngine::MAX_VOICES;
        TalkEntry entries[kMaxEntries] = {};
        size_t count = 0;
    };
    using TalkSink = std::function<void(const TalkTable&)>;

    explicit VoiceIo(mumla::audio::AudioOutputEngine::DecoderFactory factory = nullptr);
    ~VoiceIo();

    VoiceIo(const VoiceIo&) = delete;
    VoiceIo& operator=(const VoiceIo&) = delete;

    // Set once, before any stream runs.
    void setTalkSink(TalkSink sink) { m_talkSink = std::move(sink); }
    // Half duplex: render plays silence while both are set.
    void setHalfDuplex(const std::atomic<bool>* halfDuplex,
                       const std::atomic<bool>* selfTalking) {
        m_halfDuplex = halfDuplex;
        m_selfTalking = selfTalking;
    }

    void queue(const mumla::audio::InboundPacket& packet);
    void removeUser(int32_t session);

    /**
     * Mixes `samples` PCM into `out` (zeros when nobody talks). Returns
     * true when the mixer produced audio, even if half duplex silenced it.
     */
    bool render(int16_t* out, size_t samples);

    // Drops every voice and reports an empty talk table. Call thread.
    void clear();

private:
    void applyTalkEvents(const mumla::audio::RenderResult& result);
    void publishIfChanged(const TalkTable& table);

    std::mutex m_mutex;
    std::unique_ptr<mumla::audio::AudioOutputEngine> m_engine;
    TalkTable m_levels; // guarded by m_mutex
    TalkSink m_talkSink;
    // Last table handed to the sink. Only render and clear publish, and
    // clear runs only while no stream is open, so they never overlap.
    TalkTable m_published;
    const std::atomic<bool>* m_halfDuplex = nullptr;
    const std::atomic<bool>* m_selfTalking = nullptr;
};

} // namespace voice_io
} // namespace mumla

#endif // MUMLA_VOICE_IO_H_
