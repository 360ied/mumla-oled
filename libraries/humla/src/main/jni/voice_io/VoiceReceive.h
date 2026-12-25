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

#ifndef MUMLA_VOICE_RECEIVE_H_
#define MUMLA_VOICE_RECEIVE_H_

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <mutex>
#include <thread>

#include "CryptStateOCB2.h"
#include "VoiceCodec.h"
#include "VoiceControls.h"

namespace mumla {
namespace voice_io {

class VoiceIo;

/**
 * The UDP socket and its receive thread: recv, OCB2 decrypt, parse, drop
 * filtered senders, and queue voice straight into the mixer. Pings,
 * resync requests and socket failure go to their sinks, which call Kotlin.
 * Tunnelled datagrams from TCP take the same parse-and-queue path.
 */
class VoiceReceive {
public:
    struct PingReport {
        uint64_t timestampMicros = 0;
        uint64_t serverVersionV2 = 0;
        uint32_t maxBandwidth = 0;
    };
    using PingSink = std::function<void(const PingReport&)>;
    using ResyncSink = std::function<void()>;
    using UnavailableSink = std::function<void()>;

    VoiceReceive(VoiceIo* io, const SenderFilter* filter);
    ~VoiceReceive();

    VoiceReceive(const VoiceReceive&) = delete;
    VoiceReceive& operator=(const VoiceReceive&) = delete;

    // Call thread. Format fixed per session by the server's Version.
    void setFormat(voice_codec::UdpFormat format);
    // Keys from CryptSetup. OCB2 locks internally.
    bool setKeys(const uint8_t key[16], const uint8_t eiv[16], const uint8_t div[16]);
    bool setDecryptIv(const uint8_t div[16]);
    // Session end: zero the keys; stats restart at zero.
    void clearKeys();
    void getEncryptIv(uint8_t out[16]) const;
    void getStats(int32_t* good, int32_t* late, int32_t* lost, int32_t* resync) const;

    /**
     * Parses one plaintext datagram (decrypted UDP, or tunnelled over TCP)
     * and queues the surviving voice. Returns true when understood.
     */
    bool handlePlaintext(const uint8_t* data, size_t length);
    // Decrypt then handle; on failure applies the rate-limited resync.
    bool handleCrypted(const uint8_t* data, size_t length);

    // Pure resync gate (5 s since last good, 5 s between requests).
    static bool shouldRequestResync(uint64_t nowUs, int64_t lastGoodElapsedUs,
                                    uint64_t lastRequestUs);

    // Test-only clock seams. Never on live paths.
    void backdateLastGoodForTest(uint64_t micros) { m_crypt.backdateLastGoodForTest(micros); }
    void setLastRequestUsForTest(uint64_t v) { m_lastRequestUs.store(v); }

    // Socket lifetime (call thread). start binds an ephemeral UDP socket
    // connected to host:port and starts the receive thread; false when the
    // socket cannot be opened (UDP unavailable).
    bool start(const char* host, uint16_t port);
    void stop();
    bool running() const { return m_running.load(std::memory_order_acquire); }
    int socketFd() const { return m_sock.load(std::memory_order_acquire); }

    void setPingSink(PingSink sink) { m_pingSink = std::move(sink); }
    void setResyncSink(ResyncSink sink) { m_resyncSink = std::move(sink); }
    void setUnavailableSink(UnavailableSink sink) { m_unavailableSink = std::move(sink); }

    // Encrypt and send on the shared socket (capture and the call thread).
    // False when down or the packet cannot be encrypted.
    bool sendDatagram(const uint8_t* plain, size_t length);

private:
    // The fd arrives by value: thread start orders the handoff.
    void loop(int sock);

    VoiceIo* m_io;
    const SenderFilter* m_filter;
    humla::crypto::CryptStateOCB2 m_crypt;
    voice_codec::UdpFormat m_format = voice_codec::UdpFormat::LEGACY;
    std::atomic<bool> m_running{false};
    // Control owns the fd's lifetime; capture reads it to send under
    // m_sockMutex so close()/replacement cannot race an in-flight send.
    mutable std::mutex m_sockMutex;
    std::atomic<int> m_sock{-1};
    std::thread m_thread;
    PingSink m_pingSink;
    ResyncSink m_resyncSink;
    UnavailableSink m_unavailableSink;
    std::atomic<uint64_t> m_lastRequestUs{0};
};

} // namespace voice_io
} // namespace mumla

#endif // MUMLA_VOICE_RECEIVE_H_
