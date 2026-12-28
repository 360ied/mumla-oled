#!/usr/bin/env bash
#
# scripts/hunt_call_audio.sh [sessions] [first-seed]
#
# Looks for unknown call-audio bugs with random sessions on the simulated
# phone (CallAudioHuntTest) and prints each new defect with its smallest
# repro. Not run by check.sh, which plays a fixed set of sessions instead.
# 1000 sessions take about a minute. Fresh seeds each time unless given.
#
set -eo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
export CALL_AUDIO_HUNT_RUNS="${1:-1000}"
export CALL_AUDIO_HUNT_SEED="${2:-$((RANDOM * 32768 + RANDOM + 1))}"
REPORT=libraries/humla/build/call-audio-hunt.txt
rm -f "$REPORT"
nix develop --command ./gradlew -q :libraries:humla:testDebugUnitTest \
  --tests '*CallAudioHuntTest.findsNoUnknownDefect' --rerun
cat "$REPORT"
