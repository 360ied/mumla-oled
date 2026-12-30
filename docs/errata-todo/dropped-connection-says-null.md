# A dropped connection says "null"

**Status:** open. Found 2026-12-29 while testing spoken status lines against
a local Mumble server.

## Symptom

When the server closes the connection, for example because it restarts, the
app speaks "Disconnected: TCP read failed: null". The chat log, the
notification and the reconnect dialog use the same text.

## Cause

`Connection` builds the message as `"TCP read failed: ${e.message}"`. The
exception for a closed stream has no message, so Kotlin prints the word
"null". The other connection errors in `Connection` and `Call` are built the
same way.

## Fix

When the exception has no message, leave that part out, in one helper that
all of these errors use. A closed stream could also get its own wording,
such as "Connection closed by the server".

## Code

- [`Connection.kt`](../../libraries/humla/src/main/java/se/lublin/humla/net/Connection.kt)
- [`Call.kt`](../../libraries/humla/src/main/java/se/lublin/humla/client/Call.kt)
- [`ConnectionLines.kt`](../../app/src/main/java/se/lublin/mumla/feature/ConnectionLines.kt)
