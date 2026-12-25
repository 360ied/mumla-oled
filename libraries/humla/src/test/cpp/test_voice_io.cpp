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

// Host tests for the playback side and the receive path: VoiceIo mixes
// queued voice and reports talk levels on change; VoiceReceive decrypts,
// parses, filters, and queues.

#include "TestHarness.h"
#include "CryptStateOCB2.h"
#include "VoiceCodec.h"
#include "VoiceControls.h"
#include "VoiceIo.h"
#include "VoiceReceive.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

namespace {

using mumla::audio::AudioOutputEngine;
using mumla::audio::InboundPacket;
using mumla::audio::IOutputDecoder;
using mumla::audio::OutputTalkState;
using humla::crypto::CryptStateOCB2;
using mumla::voice_io::SenderFilter;
using mumla::voice_io::VoiceIo;
using mumla::voice_io::VoiceReceive;

constexpr int kFrame = AudioOutputEngine::FRAME_SIZE;

/** Fake decoder without libopus: every packet is one 10 ms frame of level. */
class FakeDecoder : public IOutputDecoder {
public:
    explicit FakeDecoder(float level = 0.5f) : m_level(level) {}

    int decodeFloat(const uint8_t* /*data*/, size_t /*len*/, float* out,
                    int maxSamples) override {
        const int n = std::min<int>(kFrame, maxSamples);
        for (int i = 0; i < n; ++i) {
            out[i] = m_level;
        }
        return n;
    }

    int decodeConcealment(float* out, int frameSize) override {
        for (int i = 0; i < frameSize; ++i) {
            out[i] = m_level;
        }
        return frameSize;
    }

    int packetSampleCount(const uint8_t* /*data*/, size_t /*len*/) const override {
        return kFrame;
    }

    bool isValid() const override { return true; }

    void reset() override {}

private:
    float m_level;
};

AudioOutputEngine::DecoderFactory fakeFactory(float level = 0.5f) {
    return [level] { return std::make_unique<FakeDecoder>(level); };
}

InboundPacket makePacket(int32_t session, uint32_t sequence, int flags = 0,
                         bool terminator = false) {
    InboundPacket packet;
    packet.session = session;
    packet.sequence = sequence;
    packet.flags = flags;
    packet.isTerminator = terminator;
    // Non-empty payload (except terminators): the engine drops empty
    // non-terminators rather than giving jitter timing a fabricated span.
    static const uint8_t kPayload[8] = {0xF8, 1, 2, 3, 4, 5, 6, 7};
    if (!terminator) {
        packet.length = sizeof(kPayload);
        std::memcpy(packet.data, kPayload, sizeof(kPayload));
    } else {
        packet.length = 0;
    }
    return packet;
}

/** Queues enough frames (margin + 1) to open the engine startup gate. */
void queueBurst(VoiceIo& io, int32_t session, uint32_t firstSeq, int frames,
                int flags = 0) {
    for (int i = 0; i < frames; ++i) {
        io.queue(makePacket(session, firstSeq + static_cast<uint32_t>(i), flags));
    }
}

bool tableHas(const VoiceIo::TalkTable& table, int32_t session, OutputTalkState state) {
    for (size_t i = 0; i < table.count; ++i) {
        if (table.entries[i].session == session && table.entries[i].state == state) {
            return true;
        }
    }
    return false;
}

/** Records what the talk sink receives. */
struct TalkRecorder {
    VoiceIo::TalkTable last;
    int calls = 0;
    explicit TalkRecorder(VoiceIo& io) {
        io.setTalkSink([this](const VoiceIo::TalkTable& table) {
            last = table;
            calls++;
        });
    }
};

bool renderTwoFrames(VoiceIo& io) {
    std::vector<int16_t> pcm(kFrame * 2);
    return io.render(pcm.data(), pcm.size());
}

void testSilentRenderWritesZeros() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    std::vector<int16_t> pcm(kFrame * 2, 123);
    TEST_ASSERT_FALSE(io.render(pcm.data(), pcm.size()));
    TEST_ASSERT_TRUE(std::all_of(pcm.begin(), pcm.end(), [](int16_t s) { return s == 0; }));
    // Nothing changed, so nothing was reported.
    TEST_ASSERT_EQ(talk.calls, 0);
    std::cout << "  [PASS] testSilentRenderWritesZeros" << std::endl;
}

void testQueuedVoicePlaysAndReportsTalking() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    queueBurst(io, 11, 0, 8);
    queueBurst(io, 22, 0, 8);
    TEST_ASSERT_TRUE(renderTwoFrames(io));
    TEST_ASSERT_TRUE(tableHas(talk.last, 11, OutputTalkState::TALKING));
    TEST_ASSERT_TRUE(tableHas(talk.last, 22, OutputTalkState::TALKING));
    TEST_ASSERT_EQ(talk.last.count, 2u);
    // A steady table is reported once, not every render.
    const int calls = talk.calls;
    renderTwoFrames(io);
    TEST_ASSERT_EQ(talk.calls, calls);
    std::cout << "  [PASS] testQueuedVoicePlaysAndReportsTalking" << std::endl;
}

void testRemoveUserClearsTalkLevel() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    queueBurst(io, 44, 0, 8);
    renderTwoFrames(io);
    TEST_ASSERT_TRUE(tableHas(talk.last, 44, OutputTalkState::TALKING));
    io.removeUser(44);
    renderTwoFrames(io);
    TEST_ASSERT_EQ(talk.last.count, 0u);
    std::cout << "  [PASS] testRemoveUserClearsTalkLevel" << std::endl;
}

void testRenderSplitsLargeRequest() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    queueBurst(io, 55, 0, 25);
    // 200 ms exceeds the 60 ms engine quantum, so render splits it; the
    // voice stays talking across every quantum.
    std::vector<int16_t> pcm(static_cast<size_t>(kFrame) * 20);
    TEST_ASSERT_TRUE(io.render(pcm.data(), pcm.size()));
    TEST_ASSERT_TRUE(pcm.back() != 0);
    TEST_ASSERT_TRUE(tableHas(talk.last, 55, OutputTalkState::TALKING));
    std::cout << "  [PASS] testRenderSplitsLargeRequest" << std::endl;
}

void testFlagsMapToShoutingAndWhispering() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    queueBurst(io, 66, 0, 8, /*flags=*/1);
    queueBurst(io, 67, 0, 8, /*flags=*/2);
    renderTwoFrames(io);
    TEST_ASSERT_TRUE(tableHas(talk.last, 66, OutputTalkState::SHOUTING));
    TEST_ASSERT_TRUE(tableHas(talk.last, 67, OutputTalkState::WHISPERING));
    std::cout << "  [PASS] testFlagsMapToShoutingAndWhispering" << std::endl;
}

void testClearReportsEmptyAndEngineSurvives() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    queueBurst(io, 77, 0, 8);
    renderTwoFrames(io);
    TEST_ASSERT_EQ(talk.last.count, 1u);
    io.clear();
    TEST_ASSERT_EQ(talk.last.count, 0u);
    TEST_ASSERT_FALSE(renderTwoFrames(io));
    // The engine still plays the next session.
    queueBurst(io, 78, 0, 8);
    TEST_ASSERT_TRUE(renderTwoFrames(io));
    TEST_ASSERT_TRUE(tableHas(talk.last, 78, OutputTalkState::TALKING));
    std::cout << "  [PASS] testClearReportsEmptyAndEngineSurvives" << std::endl;
}

void testHalfDuplexSilencesWhileSelfTalking() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    std::atomic<bool> halfDuplex{true};
    std::atomic<bool> selfTalking{true};
    io.setHalfDuplex(&halfDuplex, &selfTalking);
    queueBurst(io, 12, 0, 20);
    std::vector<int16_t> pcm(kFrame * 2);
    // Audible but silenced: talk levels still move underneath.
    TEST_ASSERT_TRUE(io.render(pcm.data(), pcm.size()));
    TEST_ASSERT_TRUE(std::all_of(pcm.begin(), pcm.end(), [](int16_t s) { return s == 0; }));
    TEST_ASSERT_TRUE(tableHas(talk.last, 12, OutputTalkState::TALKING));
    selfTalking.store(false);
    TEST_ASSERT_TRUE(io.render(pcm.data(), pcm.size()));
    TEST_ASSERT_TRUE(pcm[0] != 0);
    std::cout << "  [PASS] testHalfDuplexSilencesWhileSelfTalking" << std::endl;
}

void testQueueFromAnotherThreadWhileRendering() {
    g_testCount++;
    // The receive thread queues while the render callback mixes.
    VoiceIo io(fakeFactory());
    std::atomic<bool> done{false};
    std::thread producer([&] {
        for (uint32_t seq = 0; seq < 2000; ++seq) {
            io.queue(makePacket(5, seq));
        }
        done.store(true);
    });
    std::vector<int16_t> pcm(kFrame);
    bool audible = false;
    while (!done.load()) {
        audible = io.render(pcm.data(), pcm.size()) || audible;
    }
    producer.join();
    for (int i = 0; i < 10; ++i) {
        audible = io.render(pcm.data(), pcm.size()) || audible;
    }
    TEST_ASSERT_TRUE(audible);
    std::cout << "  [PASS] testQueueFromAnotherThreadWhileRendering" << std::endl;
}

void testSenderFilterDropsMutedAndUnknown() {
    g_testCount++;
    SenderFilter filter;
    // Before the first policy nobody is known.
    TEST_ASSERT_TRUE(filter.gain(8) == 0.0f);
    const int32_t muted[] = {7};
    const int32_t known[] = {7, 8};
    const float gains[] = {1.0f, 0.5f};
    filter.set(muted, 1, known, gains, 2);
    TEST_ASSERT_TRUE(filter.gain(7) == 0.0f);
    TEST_ASSERT_TRUE(filter.gain(8) == 0.5f);
    TEST_ASSERT_TRUE(filter.gain(99) == 0.0f);
    // No list cap: a large server keeps every known session.
    std::vector<int32_t> many(1000);
    for (int i = 0; i < 1000; ++i) many[i] = 1000 + i;
    const std::vector<float> manyGains(1000, 2.0f);
    filter.set(nullptr, 0, many.data(), manyGains.data(), many.size());
    TEST_ASSERT_TRUE(filter.gain(1999) == 2.0f);
    TEST_ASSERT_TRUE(filter.gain(7) == 0.0f);
    std::cout << "  [PASS] testSenderFilterDropsMutedAndUnknown" << std::endl;
}

// Minimal legacy voice datagram: header, varint session, varint sequence,
// varint size, 4-byte Opus payload.
size_t putVarint(uint64_t u, uint8_t* out) {
    if (u <= 0x7FULL) {
        out[0] = static_cast<uint8_t>(u);
        return 1;
    }
    if (u <= 0x3FFFULL) {
        out[0] = static_cast<uint8_t>((u >> 8) | 0x80);
        out[1] = static_cast<uint8_t>(u & 0xFF);
        return 2;
    }
    out[0] = 0xF0;
    out[1] = static_cast<uint8_t>((u >> 24) & 0xFF);
    out[2] = static_cast<uint8_t>((u >> 16) & 0xFF);
    out[3] = static_cast<uint8_t>((u >> 8) & 0xFF);
    out[4] = static_cast<uint8_t>(u & 0xFF);
    return 5;
}

size_t buildLegacy(int32_t session, uint32_t seq, uint8_t* out) {
    size_t pos = 0;
    out[pos++] = static_cast<uint8_t>((mumla::voice_codec::kLegacyVoiceOpus << 5) & 0xFF);
    pos += putVarint(static_cast<uint64_t>(session), out + pos);
    pos += putVarint(seq, out + pos);
    pos += putVarint(4, out + pos);
    out[pos++] = 0xF8;
    out[pos++] = 1;
    out[pos++] = 2;
    out[pos++] = 3;
    return pos;
}

void testReceiveAppliesTheLocalVolume() {
    g_testCount++;
    const int32_t known[] = {8};
    uint8_t dg[16];
    int peaks[2] = {};
    const float factors[] = {1.0f, 0.5f};
    for (int run = 0; run < 2; ++run) {
        VoiceIo io(fakeFactory(0.4f)); // below the mixer's soft knee
        SenderFilter filter;
        VoiceReceive rx(&io, &filter);
        filter.set(nullptr, 0, known, &factors[run], 1);
        for (uint32_t seq = 0; seq < 8; ++seq) {
            TEST_ASSERT_TRUE(rx.handlePlaintext(dg, buildLegacy(8, seq, dg)));
        }
        std::vector<int16_t> pcm(kFrame * 2);
        TEST_ASSERT_TRUE(io.render(pcm.data(), pcm.size()));
        peaks[run] = *std::max_element(pcm.begin(), pcm.end());
    }
    TEST_ASSERT_TRUE(peaks[0] > 13000);
    TEST_ASSERT_TRUE(std::abs(peaks[0] - 2 * peaks[1]) <= 2);
    std::cout << "  [PASS] testReceiveAppliesTheLocalVolume" << std::endl;
}

void testReceiveQueuesOnlyAllowedSenders() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    const int32_t muted[] = {7};
    const int32_t known[] = {7, 8};
    const float gains[] = {1.0f, 0.5f};
    filter.set(muted, 1, known, gains, 2);
    uint8_t dg[16];
    for (uint32_t seq = 0; seq < 8; ++seq) {
        for (int32_t session : {7, 8, 9999}) {
            TEST_ASSERT_TRUE(rx.handlePlaintext(dg, buildLegacy(session, seq, dg)));
        }
    }
    renderTwoFrames(io);
    // Muted (7) and unknown (9999) never reach the mixer.
    TEST_ASSERT_EQ(talk.last.count, 1u);
    TEST_ASSERT_TRUE(tableHas(talk.last, 8, OutputTalkState::TALKING));
    std::cout << "  [PASS] testReceiveQueuesOnlyAllowedSenders" << std::endl;
}

void testReceiveResyncGateRateLimited() {
    g_testCount++;
    // Exactly one rate-limited request: long-good then failure fires once,
    // an immediate second failure is suppressed, a failure after the gap
    // fires again. Times in microseconds.
    TEST_ASSERT_TRUE(VoiceReceive::shouldRequestResync(6000000, 6000000, 0));
    TEST_ASSERT_FALSE(VoiceReceive::shouldRequestResync(6000001, 6000000, 6000000));
    TEST_ASSERT_TRUE(VoiceReceive::shouldRequestResync(11000001, 9000000, 6000000));
    // Recent good never fires, and no last-good never fires.
    TEST_ASSERT_FALSE(VoiceReceive::shouldRequestResync(9000000, 1000000, 0));
    TEST_ASSERT_FALSE(VoiceReceive::shouldRequestResync(9000000, -1, 0));
    std::cout << "  [PASS] testReceiveResyncGateRateLimited" << std::endl;
}

void testReceiveCryptCountsMatchKotlin() {
    g_testCount++;
    // Done-when crypt-count parity, recorded in
    // test/fixtures/crypt-counts/5a.3b-kotlin-parity.txt: the Kotlin path
    // reports good/late/lost/resync for this scripted sequence through the
    // same OCB2 engine, so the native path must reproduce the tuple or the
    // transport's health check mis-falls-back. The fixture file is the
    // record; the expectations below are asserted against both the live
    // counters and the file so the two cannot drift apart.
    VoiceIo io(fakeFactory());
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    const uint8_t key[16] = {16, 32, 48, 64, 80, 96, 112, 128,
                             144, 160, 176, 192, 208, 224, 240, 0};
    TEST_ASSERT_TRUE(rx.setKeys(key, key, key));
    CryptStateOCB2 sender;
    TEST_ASSERT_TRUE(sender.setKey(key, key, key));
    const uint8_t secret[10] = {'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j'};
    // Six sender packets s1..s6; delivered out of order below.
    uint8_t sent[6][14];
    for (int i = 0; i < 6; ++i) {
        TEST_ASSERT_TRUE(sender.encrypt(secret, sent[i], 10));
    }
    int32_t good = 0, late = 0, lost = 0, resync = 0;
    // 1. In order: good=1.
    rx.handleCrypted(sent[0], 14);
    rx.getStats(&good, &late, &lost, &resync);
    TEST_ASSERT_EQ(good, 1);
    TEST_ASSERT_EQ(late, 0);
    TEST_ASSERT_EQ(lost, 0);
    TEST_ASSERT_EQ(resync, 0);
    // 2. Replay rejected: counters hold.
    rx.handleCrypted(sent[0], 14);
    rx.getStats(&good, &late, &lost, &resync);
    TEST_ASSERT_EQ(good, 1);
    TEST_ASSERT_EQ(late, 0);
    TEST_ASSERT_EQ(lost, 0);
    // 3. Skip s2..s5, deliver s6: lost 4 on the next good.
    rx.handleCrypted(sent[5], 14);
    rx.getStats(&good, &late, &lost, &resync);
    TEST_ASSERT_EQ(good, 2);
    TEST_ASSERT_EQ(lost, 4);
    // 4. Late s4 after s6: the fixture tuple (good=3, late=1, lost=3).
    rx.handleCrypted(sent[3], 14);
    rx.getStats(&good, &late, &lost, &resync);
    TEST_ASSERT_EQ(good, 3);
    TEST_ASSERT_EQ(late, 1);
    TEST_ASSERT_EQ(lost, 3);
    TEST_ASSERT_EQ(resync, 0);
#ifdef MUMLA_CRYPT_COUNT_FIXTURE_DIR
    // The file is authoritative: live counters must equal the record.
    {
        std::filesystem::path file =
            std::filesystem::path(MUMLA_CRYPT_COUNT_FIXTURE_DIR) /
            "5a.3b-kotlin-parity.txt";
        std::ifstream in(file);
        TEST_ASSERT_TRUE(in.good());
        int expGood = -1, expLate = -1, expLost = -1, expResync = -1;
        std::string line;
        while (std::getline(in, line)) {
            if (line.rfind("good=", 0) == 0) expGood = std::stoi(line.substr(5));
            else if (line.rfind("late=", 0) == 0) expLate = std::stoi(line.substr(5));
            else if (line.rfind("lost=", 0) == 0) expLost = std::stoi(line.substr(5));
            else if (line.rfind("resync=", 0) == 0) expResync = std::stoi(line.substr(7));
        }
        TEST_ASSERT_EQ(expGood, 3);
        TEST_ASSERT_EQ(expLate, 1);
        TEST_ASSERT_EQ(expLost, 3);
        TEST_ASSERT_EQ(expResync, 0);
        TEST_ASSERT_EQ(good, expGood);
        TEST_ASSERT_EQ(late, expLate);
        TEST_ASSERT_EQ(lost, expLost);
        TEST_ASSERT_EQ(resync, expResync);
    }
#endif
    // 5. Forced decrypt failure with a recent good decrypt: the rate
    // limiter suppresses the resync request (the 5 s gate is pinned pure
    // in testReceiveResyncGateRateLimited; firing is pinned next).
    int resyncs = 0;
    rx.setResyncSink([&] { resyncs++; });
    uint8_t tampered[14];
    memcpy(tampered, sent[5], 14);
    tampered[5] ^= 0xFF;
    TEST_ASSERT_FALSE(rx.handleCrypted(tampered, 14));
    TEST_ASSERT_EQ(resyncs, 0);
    rx.getStats(&good, &late, &lost, &resync);
    TEST_ASSERT_EQ(good, 3);
    // 6. Rekey (new IV after the resync round trip): voice resumes. Rekey
    // resets the counters on both sides (as Kotlin setKeys does), so good
    // restarts at 1 with the first post-rekey decrypt.
    const uint8_t key2[16] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    TEST_ASSERT_TRUE(rx.setKeys(key2, key2, key2));
    TEST_ASSERT_TRUE(sender.setKey(key2, key2, key2));
    uint8_t fresh[14];
    TEST_ASSERT_TRUE(sender.encrypt(secret, fresh, 10));
    TEST_ASSERT_TRUE(rx.handleCrypted(fresh, 14));
    rx.getStats(&good, &late, &lost, &resync);
    TEST_ASSERT_EQ(good, 1);
    TEST_ASSERT_EQ(lost, 0);
    TEST_ASSERT_EQ(late, 0);
    std::cout << "  [PASS] testReceiveCryptCountsMatchKotlin" << std::endl;
}

void testReceiveResyncFiresExactlyOnce() {
    g_testCount++;
    // Done-when resync recovery (firing half): a forced decrypt failure
    // with an old good decrypt raises exactly one rate-limited request;
    // an immediate second failure is suppressed; after the gap it fires
    // again; voice resumes after the new IV. Backdates the clocks instead
    // of sleeping out the 5 s windows (test-only setters, never live).
    VoiceIo io(fakeFactory());
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    const uint8_t key[16] = {21, 22, 23, 24, 25, 26, 27, 28,
                             29, 30, 31, 32, 33, 34, 35, 36};
    TEST_ASSERT_TRUE(rx.setKeys(key, key, key));
    CryptStateOCB2 sender;
    TEST_ASSERT_TRUE(sender.setKey(key, key, key));
    const uint8_t secret[10] = {'q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p'};
    uint8_t packet[14];
    TEST_ASSERT_TRUE(sender.encrypt(secret, packet, 10));
    rx.handleCrypted(packet, 14);
    int32_t good = 0;
    rx.getStats(&good, nullptr, nullptr, nullptr);
    TEST_ASSERT_EQ(good, 1);
    // Age the good decrypt past the 5 s window; the request clock starts
    // at zero (long ago), so the next failure must fire exactly once.
    rx.backdateLastGoodForTest(6000000);
    int resyncs = 0;
    rx.setResyncSink([&] { resyncs++; });
    uint8_t tampered[14];
    memcpy(tampered, packet, 14);
    tampered[5] ^= 0xFF;
    TEST_ASSERT_FALSE(rx.handleCrypted(tampered, 14));
    TEST_ASSERT_EQ(resyncs, 1);
    // Immediate second failure: suppressed by the 5 s request gap.
    TEST_ASSERT_FALSE(rx.handleCrypted(tampered, 14));
    TEST_ASSERT_EQ(resyncs, 1);
    // After the gap (clocks rewound for determinism): fires again.
    rx.setLastRequestUsForTest(0);
    rx.backdateLastGoodForTest(6000000);
    TEST_ASSERT_FALSE(rx.handleCrypted(tampered, 14));
    TEST_ASSERT_EQ(resyncs, 2);
    // New IV after the round trip: voice resumes at good=1.
    const uint8_t key2[16] = {41, 42, 43, 44, 45, 46, 47, 48,
                              49, 50, 51, 52, 53, 54, 55, 56};
    TEST_ASSERT_TRUE(rx.setKeys(key2, key2, key2));
    TEST_ASSERT_TRUE(sender.setKey(key2, key2, key2));
    uint8_t fresh[14];
    TEST_ASSERT_TRUE(sender.encrypt(secret, fresh, 10));
    rx.handleCrypted(fresh, 14);
    rx.getStats(&good, nullptr, nullptr, nullptr);
    TEST_ASSERT_EQ(good, 1);
    std::cout << "  [PASS] testReceiveResyncFiresExactlyOnce" << std::endl;
}

void testReceiveLoopbackPingFiresSink() {
    g_testCount++;
    // Full native loopback without a socket: frame a legacy ping, encrypt
    // it the way the send seam does, decrypt + parse + dispatch it the way
    // the receive loop does. Voice-data loopback with real Opus is pinned
    // by the UDP interop scenario instead.
    VoiceIo io(fakeFactory());
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    const uint8_t key[16] = {9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 9, 8, 7, 6, 5, 4};
    TEST_ASSERT_TRUE(rx.setKeys(key, key, key));
    CryptStateOCB2 sender;
    TEST_ASSERT_TRUE(sender.setKey(key, key, key));
    uint8_t framed[64];
    const size_t framedLen =
        mumla::voice_codec::framePing(mumla::voice_codec::UdpFormat::LEGACY,
                                      12345678, framed, sizeof(framed));
    TEST_ASSERT_TRUE(framedLen > 0);
    uint64_t gotTimestamp = 0;
    rx.setPingSink([&](const VoiceReceive::PingReport& report) {
        gotTimestamp = report.timestampMicros;
    });
    uint8_t crypted[68];
    TEST_ASSERT_TRUE(sender.encrypt(framed, crypted, static_cast<uint32_t>(framedLen)));
    TEST_ASSERT_TRUE(rx.handleCrypted(crypted, framedLen + 4));
    TEST_ASSERT_EQ(gotTimestamp, 12345678u);
    int32_t good = 0;
    rx.getStats(&good, nullptr, nullptr, nullptr);
    TEST_ASSERT_EQ(good, 1);
    std::cout << "  [PASS] testReceiveLoopbackPingFiresSink" << std::endl;
}

void testReceiveSocketErrorClearsRunning() {
    g_testCount++;
    // Mid-session UDP death (ICMP refused on a connected socket): the
    // loop must report once and mark the receiver dead so a later start()
    // recreates it. A stranded running flag would make start() a no-op
    // success on a dead socket, leaving UDP silently dead until Stop.
    VoiceIo io(fakeFactory());
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    const uint8_t key[16] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    TEST_ASSERT_TRUE(rx.setKeys(key, key, key));
    // Port 9 (discard) is closed on the test host; connecting succeeds
    // (UDP), and the first send provokes ICMP refused, which surfaces as
    // a recv error on the connected socket.
    TEST_ASSERT_TRUE(rx.start("127.0.0.1", 9));
    TEST_ASSERT_TRUE(rx.running());
    bool unavailableFired = false;
    rx.setUnavailableSink([&]() { unavailableFired = true; });
    const uint8_t plain[4] = {'p', 'i', 'n', 'g'};
    for (int i = 0; i < 50 && rx.running(); ++i) {
        rx.sendDatagram(plain, sizeof(plain));
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    for (int i = 0; i < 50 && !unavailableFired; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    TEST_ASSERT_TRUE(unavailableFired);
    TEST_ASSERT_FALSE(rx.running());
    // The loop never closes: start/stop own the close, and start closes
    // the stale fd before rebinding so the error-restart path cannot leak it.
    TEST_ASSERT_TRUE(rx.socketFd() >= 0);
    // Recreate after the error: Start-after-error rebinds fresh (the
    // switchback path depends on exactly this).
    TEST_ASSERT_TRUE(rx.start("127.0.0.1", 9));
    TEST_ASSERT_TRUE(rx.running());
    TEST_ASSERT_TRUE(rx.socketFd() >= 0);
    rx.stop();
    TEST_ASSERT_FALSE(rx.running());
    TEST_ASSERT_EQ(rx.socketFd(), -1);
    std::cout << "  [PASS] testReceiveSocketErrorClearsRunning" << std::endl;
}

void testReceiveZeroLengthDatagramIsNotAnError() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    const uint8_t key[16] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    TEST_ASSERT_TRUE(rx.setKeys(key, key, key));

    // Bind a loopback UDP server so the receiver's connected socket accepts
    // datagrams from a known source address and port.
    const int server = socket(AF_INET, SOCK_DGRAM, 0);
    TEST_ASSERT_TRUE(server >= 0);
    sockaddr_in serverAddr{};
    serverAddr.sin_family = AF_INET;
    serverAddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    serverAddr.sin_port = 0;
    TEST_ASSERT_TRUE(bind(server, reinterpret_cast<sockaddr*>(&serverAddr),
                          sizeof(serverAddr)) == 0);
    socklen_t serverLen = sizeof(serverAddr);
    TEST_ASSERT_TRUE(getsockname(server, reinterpret_cast<sockaddr*>(&serverAddr),
                                 &serverLen) == 0);
    const uint16_t port = ntohs(serverAddr.sin_port);

    bool unavailableFired = false;
    rx.setUnavailableSink([&]() { unavailableFired = true; });
    TEST_ASSERT_TRUE(rx.start("127.0.0.1", port));

    sockaddr_in localAddr{};
    socklen_t localLen = sizeof(localAddr);
    TEST_ASSERT_TRUE(getsockname(rx.socketFd(), reinterpret_cast<sockaddr*>(&localAddr),
                                 &localLen) == 0);
    char empty = 0;
    for (int i = 0; i < 5 && rx.running(); ++i) {
        const ssize_t sent = sendto(server, &empty, 0, 0,
                                    reinterpret_cast<sockaddr*>(&localAddr),
                                    sizeof(localAddr));
        TEST_ASSERT_TRUE(sent == 0);
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    TEST_ASSERT_TRUE(rx.running());
    TEST_ASSERT_FALSE(unavailableFired);
    rx.stop();
    TEST_ASSERT_FALSE(rx.running());
    close(server);
    std::cout << "  [PASS] testReceiveZeroLengthDatagramIsNotAnError" << std::endl;
}

void testReceiveStopLeavesNothing() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    TEST_ASSERT_TRUE(rx.start("127.0.0.1", 9));
    TEST_ASSERT_TRUE(rx.running());
    TEST_ASSERT_TRUE(rx.socketFd() >= 0);
    rx.stop();
    TEST_ASSERT_FALSE(rx.running());
    TEST_ASSERT_EQ(rx.socketFd(), -1);
    // A second stop is safe, and a restart binds fresh.
    rx.stop();
    TEST_ASSERT_FALSE(rx.sendDatagram(nullptr, 0));
    TEST_ASSERT_TRUE(rx.start("127.0.0.1", 9));
    TEST_ASSERT_TRUE(rx.running());
    rx.stop();
    TEST_ASSERT_EQ(rx.socketFd(), -1);
    std::cout << "  [PASS] testReceiveStopLeavesNothing" << std::endl;
}

void testEmptyProtobufTerminatorQueuesNothing() {
    g_testCount++;
    VoiceIo io(fakeFactory());
    TalkRecorder talk(io);
    SenderFilter filter;
    VoiceReceive rx(&io, &filter);
    rx.setFormat(mumla::voice_codec::UdpFormat::PROTOBUF);
    const int32_t known[] = {42};
    const float gains[] = {1.0f};
    filter.set(nullptr, 0, known, gains, 1);
    // MumbleUDP.Audio { sender_session = 42, frame_number = 999,
    // is_terminator = true } with no opus_data. Upstream rejects it.
    const uint8_t empty[] = {0x00, 0x18, 0x2A, 0x20, 0xE7, 0x07, 0x80, 0x01, 0x01};
    TEST_ASSERT_TRUE(rx.handlePlaintext(empty, sizeof(empty)));
    TEST_ASSERT_FALSE(renderTwoFrames(io));
    TEST_ASSERT_EQ(talk.calls, 0);
    std::cout << "  [PASS] testEmptyProtobufTerminatorQueuesNothing" << std::endl;
}

} // namespace

void run_voice_send_tests();

void run_voice_io_tests() {
    testSilentRenderWritesZeros();
    testQueuedVoicePlaysAndReportsTalking();
    testRemoveUserClearsTalkLevel();
    testRenderSplitsLargeRequest();
    testFlagsMapToShoutingAndWhispering();
    testClearReportsEmptyAndEngineSurvives();
    testHalfDuplexSilencesWhileSelfTalking();
    testQueueFromAnotherThreadWhileRendering();
    testSenderFilterDropsMutedAndUnknown();
    testReceiveQueuesOnlyAllowedSenders();
    testReceiveAppliesTheLocalVolume();
    testReceiveResyncGateRateLimited();
    testReceiveCryptCountsMatchKotlin();
    testReceiveResyncFiresExactlyOnce();
    testReceiveLoopbackPingFiresSink();
    testReceiveSocketErrorClearsRunning();
    testReceiveZeroLengthDatagramIsNotAnError();
    testReceiveStopLeavesNothing();
    testEmptyProtobufTerminatorQueuesNothing();
}

int main() {
    std::cout << "========================================" << std::endl;
    std::cout << " Mumla Voice I/O Tests" << std::endl;
    std::cout << "========================================" << std::endl;
    run_voice_io_tests();
    run_voice_send_tests();
    std::cout << "========================================" << std::endl;
    if (g_testFailures == 0) {
        std::cout << " ALL " << g_testCount << " VOICE I/O TESTS PASSED!" << std::endl;
        std::cout << "========================================" << std::endl;
        return 0;
    }
    std::cerr << " FAILURE: " << g_testFailures << " of " << g_testCount
              << " tests failed!" << std::endl;
    std::cout << "========================================" << std::endl;
    return 1;
}
