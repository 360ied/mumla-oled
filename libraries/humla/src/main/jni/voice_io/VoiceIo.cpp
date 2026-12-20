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

#include "VoiceIo.h"

#include <algorithm>

namespace mumla {
namespace voice_io {

using mumla::audio::AudioOutputEngine;
using mumla::audio::InboundPacket;
using mumla::audio::OutputTalkState;
using mumla::audio::RenderResult;

namespace {

bool sameTable(const VoiceIo::TalkTable& a, const VoiceIo::TalkTable& b) {
    if (a.count != b.count) return false;
    for (size_t i = 0; i < a.count; ++i) {
        if (a.entries[i].session != b.entries[i].session ||
            a.entries[i].state != b.entries[i].state) {
            return false;
        }
    }
    return true;
}

} // namespace

VoiceIo::VoiceIo(AudioOutputEngine::DecoderFactory factory)
    : m_engine(std::make_unique<AudioOutputEngine>(
          std::move(factory), AudioOutputEngine::DEFAULT_JITTER_MARGIN_FRAMES)) {}

VoiceIo::~VoiceIo() = default;

void VoiceIo::queue(const InboundPacket& packet) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_engine->queuePacket(packet);
}

void VoiceIo::removeUser(int32_t session) {
    // The next render reports the shorter table.
    std::lock_guard<std::mutex> lock(m_mutex);
    m_engine->removeUser(session);
    for (size_t i = 0; i < m_levels.count; ++i) {
        if (m_levels.entries[i].session == session) {
            m_levels.entries[i] = m_levels.entries[m_levels.count - 1];
            m_levels.count--;
            break;
        }
    }
}

void VoiceIo::applyTalkEvents(const RenderResult& result) {
    for (size_t e = 0; e < result.talkEventCount; ++e) {
        const int32_t session = result.talkEvents[e].session;
        const OutputTalkState state = result.talkEvents[e].state;
        bool found = false;
        for (size_t i = 0; i < m_levels.count; ++i) {
            if (m_levels.entries[i].session != session) continue;
            found = true;
            if (state == OutputTalkState::PASSIVE) {
                m_levels.entries[i] = m_levels.entries[m_levels.count - 1];
                m_levels.count--;
            } else {
                m_levels.entries[i].state = state;
            }
            break;
        }
        if (!found && state != OutputTalkState::PASSIVE &&
            m_levels.count < TalkTable::kMaxEntries) {
            m_levels.entries[m_levels.count].session = session;
            m_levels.entries[m_levels.count].state = state;
            m_levels.count++;
        }
    }
}

bool VoiceIo::render(int16_t* out, size_t samples) {
    const bool duplexMuted =
        m_halfDuplex != nullptr && m_selfTalking != nullptr &&
        m_halfDuplex->load(std::memory_order_relaxed) &&
        m_selfTalking->load(std::memory_order_relaxed);
    bool audible = false;
    TalkTable table;
    {
        std::lock_guard<std::mutex> lock(m_mutex);
        size_t written = 0;
        while (written < samples) {
            const size_t want =
                std::min(samples - written, AudioOutputEngine::MAX_QUANTUM_SAMPLES);
            RenderResult result;
            m_engine->render(out + written, want, &result);
            applyTalkEvents(result);
            if (result.samples > 0) {
                audible = true;
            }
            // The engine leaves a silent quantum untouched; half duplex
            // silences the mix but keeps talk levels moving underneath.
            if (result.samples == 0 || duplexMuted) {
                std::fill(out + written, out + written + want, 0);
            }
            written += want;
        }
        table = m_levels;
    }
    publishIfChanged(table);
    return audible;
}

void VoiceIo::clear() {
    {
        std::lock_guard<std::mutex> lock(m_mutex);
        m_engine->clear();
        m_levels.count = 0;
    }
    publishIfChanged(TalkTable());
}

void VoiceIo::publishIfChanged(const TalkTable& table) {
    if (sameTable(table, m_published)) return;
    m_published = table;
    if (m_talkSink) m_talkSink(table);
}

} // namespace voice_io
} // namespace mumla
