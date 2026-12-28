# A speech backlog delays "Muted" and "Disconnected"

**Status:** open. Found 2026-12-28 while reviewing spoken join and leave
announcements.

## Symptom

With "Announce joins and leaves" on, many users join a server at once and
each queues a spoken line. Until those lines finish:

- "Muted" and "Unmuted" from a media key are spoken late, so the last line
  heard may not match the microphone.
- If the network drops, "Disconnected" is spoken only after the old joins.
- Deafening, disconnecting or turning the announcements off does not stop
  the lines already queued.

## Cause

`TextToSpeechFeature.speak` adds every line to one unlimited queue
(`QUEUE_ADD`), and nothing clears it.

## Fix

Limit how many join and leave lines can wait, and skip new ones past the
limit. That keeps every delay short without dropping unread chat messages.

## Code

- [`TextToSpeechFeature.kt`](../../app/src/main/java/se/lublin/mumla/feature/TextToSpeechFeature.kt)
