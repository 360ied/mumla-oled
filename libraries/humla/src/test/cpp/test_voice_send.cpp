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

// Host tests for the capture side (any block size, gate, routing, self
// talk, no allocation) and the AAudio callback bodies.

#include "TestHarness.h"
#include "AudioInputEngine.h"
#include "VoiceControls.h"
#include "VoiceIo.h"
#include "VoiceSend.h"
#include "VoiceStreamContext.h"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <new>
#include <vector>

namespace {
size_t g_allocations = 0;
} // namespace

extern "C" {
void* __real_malloc(size_t size);
void* __real_calloc(size_t count, size_t size);
void* __real_realloc(void* ptr, size_t size);
void __real_free(void* ptr);

void* __wrap_malloc(size_t size) {
    ++g_allocations;
    return __real_malloc(size);
}

void* __wrap_calloc(size_t count, size_t size) {
    ++g_allocations;
    return __real_calloc(count, size);
}

void* __wrap_realloc(void* ptr, size_t size) {
    ++g_allocations;
    return __real_realloc(ptr, size);
}

void __wrap_free(void* ptr) { __real_free(ptr); }
} // extern "C"

void* operator new(size_t size) {
    ++g_allocations;
    void* ptr = __real_malloc(size == 0 ? 1 : size);
    if (ptr == nullptr) throw std::bad_alloc();
    return ptr;
}

void* operator new[](size_t size) {
    ++g_allocations;
    void* ptr = __real_malloc(size == 0 ? 1 : size);
    if (ptr == nullptr) throw std::bad_alloc();
    return ptr;
}

void operator delete(void* ptr) noexcept { __real_free(ptr); }
void operator delete[](void* ptr) noexcept { __real_free(ptr); }
void operator delete(void* ptr, size_t) noexcept { __real_free(ptr); }
void operator delete[](void* ptr, size_t) noexcept { __real_free(ptr); }

namespace {

using mumla::audio::AudioOutputEngine;
using mumla::audio::IOutputDecoder;
using mumla::audio::IVoiceEncoder;
using mumla::audio::InboundPacket;
using mumla::voice_io::VoiceControls;
using mumla::voice_io::VoiceIo;
using mumla::voice_io::VoiceSend;
using mumla::voice_io::VoiceStreamContext;
using mumla::voice_io::kStreamFrameSamples;
using mumla::voice_io::renderStreamFrames;

/** Deterministic fake encoder: 32 bytes per encode, no allocation. */
class FakeVoiceEncoder : public IVoiceEncoder {
public:
    explicit FakeVoiceEncoder(int bitrate = 40000) : m_bitrate(bitrate) {}

    int encode(const int16_t* pcm, size_t sampleCount, uint8_t* outBuffer,
               size_t maxBytes) override {
        if (pcm == nullptr || outBuffer == nullptr || maxBytes == 0) return -1;
        if (sampleCount != 480 && sampleCount != 960 && sampleCount != 1920 &&
            sampleCount != 2880) {
            return -1;
        }
        m_encodeCount++;
        const size_t n = std::min(maxBytes, static_cast<size_t>(32));
        for (size_t i = 0; i < n; ++i) {
            outBuffer[i] = static_cast<uint8_t>((m_encodeCount + i) & 0xFF);
        }
        return static_cast<int>(n);
    }

    void setBitrate(int bitrate) override { m_bitrate = bitrate; }
    int getBitrate() const override { return m_bitrate; }
    void reset() override {}

private:
    int m_bitrate;
    int m_encodeCount = 0;
};

VoiceSend::EncoderFactory fakeEncoderFactory() {
    return [] { return std::make_unique<FakeVoiceEncoder>(); };
}

/** Continuous mode with an open gate: every frame transmits. */
void openGate(VoiceControls& controls, int32_t fpp) {
    controls.inputMode.store(2);
    controls.transmitAllowed.store(true);
    controls.framesPerPacket.store(fpp);
}

/** A capture side on the tunnel route, counting what it hands to TCP. */
struct SendFixture {
    explicit SendFixture(int32_t fpp) : send(&controls, nullptr, fakeEncoderFactory(), nullptr) {
        openGate(controls, fpp);
        send.setFormat(mumla::voice_codec::UdpFormat::LEGACY);
        send.setTunnelSink([this](const uint8_t*, size_t) { tunnelled++; });
        send.setTalkingSink([this](bool talking) { talkReports.push_back(talking); });
    }

    VoiceControls controls;
    VoiceSend send;
    int tunnelled = 0;
    std::vector<bool> talkReports;
};

void testCaptureAcceptsAnyBlockSize() {
    g_testCount++;
    // 100 + 380 (one frame across two calls) + 960 (two frames) + 20 (tail
    // carried) + 460: four frames at two frames per packet.
    SendFixture f(2);
    std::vector<int16_t> block(960, 1000);
    f.send.captureFrame(block.data(), 100);
    f.send.captureFrame(block.data(), 380);
    TEST_ASSERT_EQ(f.tunnelled, 0);
    f.send.captureFrame(block.data(), 960);
    TEST_ASSERT_EQ(f.tunnelled, 1);
    f.send.captureFrame(block.data(), 20);
    TEST_ASSERT_EQ(f.tunnelled, 1);
    f.send.captureFrame(block.data(), 460);
    TEST_ASSERT_EQ(f.tunnelled, 2);
    std::cout << "  [PASS] testCaptureAcceptsAnyBlockSize" << std::endl;
}

void testCaptureGateClosesOnMute() {
    g_testCount++;
    // Closing the gate mid-utterance sends one terminator, then nothing,
    // and self talk follows the same edge.
    SendFixture f(1);
    std::vector<int16_t> pcm(480, 2000);
    for (int i = 0; i < 4; ++i) {
        f.send.captureFrame(pcm.data(), pcm.size());
    }
    TEST_ASSERT_TRUE(f.send.selfTalking());
    TEST_ASSERT_EQ(f.talkReports.size(), 1u);
    TEST_ASSERT_TRUE(f.talkReports[0]);
    const int talking = f.tunnelled;
    TEST_ASSERT_TRUE(talking > 0);
    f.controls.transmitAllowed.store(false);
    f.send.captureFrame(pcm.data(), pcm.size());
    TEST_ASSERT_FALSE(f.send.selfTalking());
    TEST_ASSERT_EQ(f.tunnelled, talking + 1);
    f.send.captureFrame(pcm.data(), pcm.size());
    TEST_ASSERT_EQ(f.tunnelled, talking + 1);
    TEST_ASSERT_EQ(f.talkReports.size(), 2u);
    TEST_ASSERT_FALSE(f.talkReports[1]);
    std::cout << "  [PASS] testCaptureGateClosesOnMute" << std::endl;
}

void testUdpRouteNeverTunnels() {
    g_testCount++;
    // On the UDP route packets go to the socket; with none open they are
    // dropped, never tunnelled. Pings are UDP-only.
    SendFixture f(1);
    f.send.setUseUdp(true);
    std::vector<int16_t> pcm(480, 2000);
    for (int i = 0; i < 4; ++i) {
        f.send.captureFrame(pcm.data(), pcm.size());
    }
    TEST_ASSERT_EQ(f.tunnelled, 0);
    TEST_ASSERT_FALSE(f.send.sendPing(1234));
    f.send.setUseUdp(false);
    TEST_ASSERT_FALSE(f.send.sendPing(1234));
    f.send.captureFrame(pcm.data(), pcm.size());
    TEST_ASSERT_EQ(f.tunnelled, 1);
    std::cout << "  [PASS] testUdpRouteNeverTunnels" << std::endl;
}

void testClearReportsNotTalking() {
    g_testCount++;
    SendFixture f(1);
    std::vector<int16_t> pcm(480, 2000);
    f.send.captureFrame(pcm.data(), pcm.size());
    TEST_ASSERT_TRUE(f.send.selfTalking());
    f.send.clear();
    TEST_ASSERT_FALSE(f.send.selfTalking());
    TEST_ASSERT_EQ(f.talkReports.size(), 2u);
    TEST_ASSERT_FALSE(f.talkReports[1]);
    // Clearing again reports nothing new.
    f.send.clear();
    TEST_ASSERT_EQ(f.talkReports.size(), 2u);
    std::cout << "  [PASS] testClearReportsNotTalking" << std::endl;
}

void testAllocationFreeSteadyState() {
    g_testCount++;
    // The capture callback allocates nothing after warmup: the binary
    // counts every malloc and operator new (see the top of the file).
    SendFixture f(2);
    int16_t pcm[480];
    for (int i = 0; i < 480; ++i) pcm[i] = 1000;
    for (int i = 0; i < 5; ++i) f.send.captureFrame(pcm, 480);
    const size_t before = g_allocations;
    for (int i = 0; i < 20; ++i) f.send.captureFrame(pcm, 480);
    TEST_ASSERT_EQ(g_allocations, before);
    TEST_ASSERT_TRUE(f.tunnelled > 10);
    std::cout << "  [PASS] testAllocationFreeSteadyState" << std::endl;
}

/** Constant-level decoder; counts concealment frames. */
class CallbackDecoder : public IOutputDecoder {
public:
    explicit CallbackDecoder(int* concealedFrames) : m_concealedFrames(concealedFrames) {}

    int decodeFloat(const uint8_t*, size_t, float* out, int maxSamples) override {
        const int n = std::min<int>(480, maxSamples);
        for (int i = 0; i < n; ++i) out[i] = 0.2f;
        return n;
    }

    int decodeConcealment(float* out, int frameSize) override {
        if (m_concealedFrames != nullptr) {
            ++(*m_concealedFrames);
        }
        for (int i = 0; i < frameSize; ++i) out[i] = 0.0f;
        return frameSize;
    }

    int packetSampleCount(const uint8_t*, size_t) const override { return 480; }
    bool isValid() const override { return true; }
    void reset() override {}

private:
    int* m_concealedFrames;
};

AudioOutputEngine::DecoderFactory callbackDecoderFactory(int* concealedFrames = nullptr) {
    return [concealedFrames] { return std::make_unique<CallbackDecoder>(concealedFrames); };
}

InboundPacket makeInboundPacket(int32_t session, uint32_t sequence) {
    InboundPacket packet;
    packet.session = session;
    packet.sequence = sequence;
    static const uint8_t kPayload[8] = {0xF8, 1, 2, 3, 4, 5, 6, 7};
    packet.length = sizeof(kPayload);
    std::memcpy(packet.data, kPayload, sizeof(kPayload));
    return packet;
}

/** The real objects behind one VoiceStreamContext, as in JNI. */
struct StreamFixture {
    explicit StreamFixture(int* concealedFrames = nullptr)
        : io(callbackDecoderFactory(concealedFrames)),
          send(&controls, nullptr, fakeEncoderFactory(), nullptr),
          streams(&io, &send) {}

    VoiceControls controls;
    VoiceIo io;
    VoiceSend send;
    VoiceStreamContext streams;
};

void testRenderCallbackBurstsWriteExactly() {
    g_testCount++;
    // AAudio picks the burst size. The body mixes one 10 ms frame at a time
    // and copies out exactly what was asked, keeping the rest.
    StreamFixture fixture;
    std::vector<int16_t> out(960, 0x1234);
    renderStreamFrames(&fixture.streams, out.data(), 960);
    TEST_ASSERT_EQ(fixture.streams.renderCarryRemaining, 0u);
    const size_t before = g_allocations;
    const size_t bursts[] = {96, 192, 441, 960};
    for (size_t burst : bursts) {
        std::fill(out.begin(), out.begin() + static_cast<long>(burst), 0x1234);
        renderStreamFrames(&fixture.streams, out.data(), burst);
        for (size_t i = 0; i < burst; ++i) {
            TEST_ASSERT_EQ(out[i], 0);
        }
    }
    TEST_ASSERT_EQ(g_allocations, before);
    // Five 96-sample bursts use exactly one frame; a sixth starts the next.
    mumla::voice_io::resetRenderCarry(&fixture.streams);
    for (int i = 0; i < 5; ++i) {
        renderStreamFrames(&fixture.streams, out.data(), 96);
    }
    TEST_ASSERT_EQ(fixture.streams.renderCarryRemaining, 0u);
    renderStreamFrames(&fixture.streams, out.data(), 96);
    TEST_ASSERT_EQ(fixture.streams.renderCarryRemaining, kStreamFrameSamples - 96u);
    std::cout << "  [PASS] testRenderCallbackBurstsWriteExactly" << std::endl;
}

void testRenderCallbackChunksGateAndConceal() {
    g_testCount++;
    // A chunk is one whole 10 ms frame: the startup gate counts
    // samples / FRAME_SIZE (so one per chunk) and times out after
    // GATE_TIMEOUT_FRAMES chunks for a lone packet.
    constexpr int kCallsPerChunk =
        static_cast<int>(kStreamFrameSamples) / 96;
    {
        StreamFixture fixture;
        fixture.io.queue(makeInboundPacket(9, 0));
        std::vector<int16_t> out(96);
        int audioChunk = -1;
        constexpr int kChunks = AudioOutputEngine::GATE_TIMEOUT_FRAMES + 2;
        for (int i = 0; i < kCallsPerChunk * kChunks; ++i) {
            renderStreamFrames(&fixture.streams, out.data(), 96);
            int peak = 0;
            for (int16_t sample : out) {
                peak = std::max<int>(peak, std::abs(static_cast<int>(sample)));
            }
            if (peak > 100 && audioChunk < 0) {
                audioChunk = i / kCallsPerChunk + 1;
            }
        }
        TEST_ASSERT_EQ(audioChunk, AudioOutputEngine::GATE_TIMEOUT_FRAMES);
    }
    // Every single loss is concealed in place, wherever it falls (upstream
    // parity), rather than stalling.
    auto runGap = [](uint32_t gap) {
        int concealedFrames = 0;
        StreamFixture fixture(&concealedFrames);
        for (uint32_t seq = 0; seq <= 12; ++seq) {
            if (seq == gap) continue;
            fixture.io.queue(makeInboundPacket(11, seq));
        }
        std::vector<int16_t> out(96);
        for (int i = 0; i < kCallsPerChunk * 24; ++i) {
            renderStreamFrames(&fixture.streams, out.data(), 96);
        }
        TEST_ASSERT_TRUE(concealedFrames > 0);
    };
    for (uint32_t gap = 2; gap <= 11; ++gap) {
        runGap(gap);
    }
    std::cout << "  [PASS] testRenderCallbackChunksGateAndConceal" << std::endl;
}

void testCaptureCallbackForwardsAnyBlock() {
    g_testCount++;
    StreamFixture fixture;
    openGate(fixture.controls, 1);
    int tunnelled = 0;
    fixture.send.setTunnelSink([&](const uint8_t*, size_t) { tunnelled++; });
    std::vector<int16_t> pcm(343, 1000);
    mumla::voice_io::captureStreamFrames(&fixture.streams, pcm.data(), 137);
    TEST_ASSERT_EQ(tunnelled, 0);
    // 137 + 343 completes one frame; one frame per packet sends one.
    mumla::voice_io::captureStreamFrames(&fixture.streams, pcm.data(), 343);
    TEST_ASSERT_EQ(tunnelled, 1);
    std::cout << "  [PASS] testCaptureCallbackForwardsAnyBlock" << std::endl;
}

} // namespace

void run_voice_send_tests() {
    testCaptureAcceptsAnyBlockSize();
    testCaptureGateClosesOnMute();
    testUdpRouteNeverTunnels();
    testClearReportsNotTalking();
    testAllocationFreeSteadyState();
    testRenderCallbackBurstsWriteExactly();
    testRenderCallbackChunksGateAndConceal();
    testCaptureCallbackForwardsAnyBlock();
}
