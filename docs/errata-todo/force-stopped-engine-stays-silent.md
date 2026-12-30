# Speech stays off after the speech engine is force-stopped

**Status:** open. Found 2026-12-29 while testing spoken status lines in an
Android 15 emulator with the Google speech engine.

## Symptom

Force-stopping the speech engine app (for example from Android's app
settings) while Mumla OLED is running silences all speech, with no message.
Reconnecting to the server does not help. Turning "Text-to-speech" off and
on again does.

An engine that merely crashes is not affected: Android restarts it, and a
line about three seconds later was spoken.

## Cause

After the force-stop, every call to `TextToSpeech.speak` returned `ERROR`.
`TextToSpeechFeature.say` drops the line on that result and keeps the same
`TextToSpeech` object. `buildEngine` makes a new one only when the
text-to-speech switch or the chosen engine changes.

## Fix

When `speak` returns `ERROR` on an engine that had finished starting, build
a new engine. Try again only when there is another line to speak, so that a
missing engine is not retried in a loop.

## Code

- [`TextToSpeechFeature.kt`](../../app/src/main/java/se/lublin/mumla/feature/TextToSpeechFeature.kt)
