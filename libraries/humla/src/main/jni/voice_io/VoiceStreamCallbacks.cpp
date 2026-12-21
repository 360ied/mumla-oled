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

// The AAudio data callback bodies, host-compiled so the native tests drive
// exactly the code AAudio runs. No AAudio calls here.

#include "VoiceStreamContext.h"

#include <algorithm>
#include <cstring>

#include "VoiceIo.h"
#include "VoiceSend.h"

namespace mumla {
namespace voice_io {

void renderStreamFrames(VoiceStreamContext* ctx, int16_t* out, size_t samples) {
    if (ctx == nullptr || ctx->io == nullptr || out == nullptr) {
        return;
    }
    size_t written = 0;
    while (written < samples) {
        if (ctx->renderCarryRemaining == 0) {
            ctx->io->render(ctx->renderCarry, kStreamFrameSamples);
            ctx->renderCarryOffset = 0;
            ctx->renderCarryRemaining = kStreamFrameSamples;
        }
        const size_t take = std::min(samples - written, ctx->renderCarryRemaining);
        std::memcpy(out + written, ctx->renderCarry + ctx->renderCarryOffset,
                    take * sizeof(int16_t));
        ctx->renderCarryOffset += take;
        ctx->renderCarryRemaining -= take;
        written += take;
    }
}

void captureStreamFrames(VoiceStreamContext* ctx, const int16_t* pcm, size_t samples) {
    if (ctx != nullptr && ctx->send != nullptr) {
        ctx->send->captureFrame(pcm, samples);
    }
}

void resetRenderCarry(VoiceStreamContext* ctx) {
    if (ctx == nullptr) {
        return;
    }
    std::memset(ctx->renderCarry, 0, sizeof(ctx->renderCarry));
    ctx->renderCarryOffset = 0;
    ctx->renderCarryRemaining = 0;
}

} // namespace voice_io
} // namespace mumla
