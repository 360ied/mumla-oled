# Target Architecture

Snapshot: claims about today's code verified against `master` at `c988bbfe`, 2026-11-10. Citations name files and
symbols, not line numbers.

Status: migration in progress; steps 1–6 are implemented (see
[`PROGRESS.md`](PROGRESS.md)). Nothing here authorizes work; each migration
step starts only on explicit request, once the [open items](open-items.md)
that gate it are resolved.

## Where to look

| To find | Read |
|---|---|
| The design | The [specification](#specification) files below |
| Which step is done | [`PROGRESS.md`](PROGRESS.md) |
| Open design questions, and what gates each step | [`open-items.md`](open-items.md) |
| Known drift between spec and code, and the queue of fixes | [`issues/`](issues/README.md) (each issue file's `Status` row is authoritative; the index summarizes) |
| Post-mortems and superseded plans | [`history/`](#history) |

## Admission bar

This specification replaced the satisficing
[whales list](history/whales-list.md), which in turn replaced a deleted
grab bag of low-severity items whose individual fixes caused more
regressions than they removed. Any change to the design, and any debt
paydown proposed outside it, meets the same bar ([issues](issues/README.md)
are measured against the spec instead):

1. **Root cause, not symptom.** It explains a *family* of past bugs or
   commits, not one defect.
2. **Structural fix.** It changes ownership, lifetime, or threading
   boundaries, not a guard, null check, or extra lock.
3. **Deletes code on landing.** It removes more defensive machinery than
   it adds.
4. **Has a done-when oracle** that a reviewer can check mechanically.

Things that fail the bar (individual null checks, single missing logs,
naming, doc rot, isolated dead code) are fixed only when a migration step
or a feature is already rewriting that code, never as standalone sweeps.
The same holds for the roughly 180 "literally" / "NPE-exact" markers left
by the Java-to-Kotlin port: retire them in code a step is already
rewriting.

## Design goal

Make the correct path the easy path. Today, staying correct in almost any
part of the app means remembering concurrency rules (lock order, which
thread may call what, whether a session or view is still current). In this
architecture those rules are carried by the structure: ownership, lifetimes,
and thread placement are decided once, and ordinary code cannot get them
wrong without visibly breaking the design.

Implementation is not the bottleneck: the `HumlaService` decomposition took
a day and the Java-to-Kotlin migration three. What makes fast changes safe
is **automated verification**: architecture checks, state and virtual-time
tests, the native suite, and the murmur harness (see
[testing](testing.md)). On-device testing is at the developer's discretion,
with snapshot releases as the field test.

## Specification

| File | Specifies |
|---|---|
| [state.md](state.md) | `SessionState` schema, message and intent transitions, self-mute semantics, events, reading state |
| [client.md](client.md) | `HumlaClient` states and reconnect policy; `Session` lifecycle, intents, teardown |
| [transport.md](transport.md) | TCP control channel, TLS, keepalive and UDP health, crypt setup, tunnel mode |
| [voice.md](voice.md) | Native voice path: engine refactor, packet codec, I/O layer, realtime rules, `VoicePolicy`, Kotlin facade |
| [route.md](route.md) | `RouteControl` states, route thread, session start sequence |
| [app.md](app.md) | `AppContainer`, `ConnectionService`, features, screens and ViewModels, settings |
| [enforcement.md](enforcement.md) | Architecture checks in `check.sh`, immutability test, remaining conventions |
| [testing.md](testing.md) | Test layers, murmur interop harness, native suite additions, on-device testing, `PROGRESS.md` |
| [migration.md](migration.md) | Step order and status, ground rules, kill criteria, decisions reversed |
| [steps/](steps/) | One file per step: commits, done-when lists, spikes, step kill criteria |
| [open-items.md](open-items.md) | Underspecification tracker: open, gating, and resolved items |

## History

Records kept for their reasoning; none of them is current.

| File | What |
|---|---|
| [history/whales-list.md](history/whales-list.md) | The satisficing W1–W6 list this specification replaced, with a map from each whale to the step that addressed it |
| [history/step5a-retrospective/](history/step5a-retrospective/README.md) | Why the first step-5a attempt shipped dead voice and was reset; the spec edits it led to |
| [history/lost-handle-semantics/](history/lost-handle-semantics/README.md) | Why replacing model objects with handles (step 2), then handles with IDs and values (step 7), each lost a property callers relied on; the reading-state rules that came from it |
| [history/speaker-call-volume/](history/speaker-call-volume/README.md) | Why speaker-mode voice followed the media volume under call mode from `v0.27.11`: a hardcoded voice stream lost when `AudioHandler` was deleted, then written into the spec |
| [history/hfp-sco-capture/](history/hfp-sco-capture/README.md) | Why connecting a Bluetooth headset could leave the session stuck on SCO from `v0.25.0`: holding call mode during the connection made Bluetooth activate HFP first, and only A2DP counted as a media sink |

## Overview

```mermaid
flowchart TB
    subgraph App["Application scope"]
        ROOT["AppContainer<br/>(composition root)"]
        CL["HumlaClient"]
        VE["VoiceEngine<br/>(native voice path)"]
        RC["RouteControl"]
        ST["Settings + database"]
        FEAT["Features<br/>(notifications, TTS, chat log,<br/>overlay, PTT sounds, ...)"]
        FG["ConnectionService<br/>(foreground lifetime only)"]
    end

    subgraph Sess["Session scope (one per connection)"]
        SE["Session"]
        TR["Transport<br/>(TLS/TCP control)"]
        SS[("SessionState")]
    end

    subgraph Screen["Screen scope"]
        VM["ViewModels"]
        V["XML views"]
    end

    SRV(["Mumble server"])

    ROOT --> CL & VE & RC & ST & FEAT & FG
    CL -->|creates, cancels| SE
    CL -->|start, stop| VE
    CL -->|session started, ended| RC
    SE --> TR
    SE --> SS
    VM -->|intents| CL
    SS -.->|state| VM
    VM -.-> V
    SS -.->|state, events| FEAT
    CL -.->|client state| FG
    SS -.->|voice policy| VE
    RC -.->|route state| VE
    TR <-->|TCP| SRV
    VE <-->|UDP voice| SRV
```

Solid arrows are calls or ownership; dotted arrows are state or events
that the receiver collects.

There are three lifetimes: the **application**, a **session** per
connection, and a **screen** per visible UI. Everything belongs to exactly
one of them and is cleaned up when its lifetime ends.

There are two languages with a deliberate line between them. **Kotlin owns
decisions** (who is muted, who we whisper to, which route, whether we are
connected). **Native code owns the voice path** (capture, processing,
encoding, packet framing, encryption, UDP, decoding, mixing, playback).
Kotlin tells native code what it may do; native code never asks Kotlin
anything per frame. Inside the native code, a second line separates the
**no-I/O engine** (bytes and PCM in, bytes and PCM out) from the **I/O
layer** (threads, sockets, devices).

## Components in brief

- **`AppContainer`** builds every application-scoped object by hand; no DI
  framework. ([app](app.md#appcontainer))
- **`HumlaClient`** is the single entry point for connecting. It holds
  `ClientState` (`Idle`, `Connecting`, `Connected`, `Reconnecting`,
  `Failed`), owns today's reconnect policy, and sequences session, route,
  and voice lifetimes. ([client](client.md#humlaclient))
- **`Session`** is one connection: a coroutine scope, a transport, an
  immutable `SessionState`, an event stream, statistics, and the user's
  intents. Ending it cancels its scope. ([client](client.md#session))
- **`SessionState`** is one immutable value (persistent collections),
  changed only by pure transitions inside `update {}`. `UserInfo` carries
  every fact about a user, whoever decided it. ([state](state.md))
- **`Transport`** is the TCP control channel: a reader thread, a writer
  coroutine, keepalive, and the UDP-or-tunnel decision.
  ([transport](transport.md))
- **`VoiceEngine`** is the native voice path: a refactored, single-threaded
  no-I/O engine and packet codec, driven by an I/O layer of capture,
  render, send, receive, and notifier threads joined by lock-free queues.
  Kotlin pushes `VoicePolicy` and settings in through sequence locks.
  ([voice](voice.md))
- **`RouteControl`** is today's route controller on its own thread,
  publishing `RouteState`; voice follows it. ([route](route.md))
- **`ConnectionService`** holds the foreground lifetime and nothing else;
  **features** replace each `MumlaService` responsibility; **screens** get
  ViewModels and collect state. ([app](app.md))

## Threads

| Thread | Runs | May block? |
|---|---|---|
| Main | Views, ViewModels, UI-touching features | Never |
| Client dispatcher | Connection lifecycle transitions | No |
| Default dispatcher | Session message handling, state updates, feature logic | No |
| Voice policy | Mapping `SessionState` to `VoicePolicy` and pushing it native | No |
| I/O dispatcher | TCP writer, database, DataStore | On I/O only |
| TCP reader (one per session) | Blocking socket reads and frame parsing | On the socket |
| Voice control | Starting, stopping, and reconfiguring the voice path | Yes, off main |
| Route | Platform audio-route calls and callbacks | Yes, off main |
| Native capture | Microphone read, policy, encode, framing | On the audio device only |
| Native render | Inbound queues, mix, playback | On the audio device only |
| Native send | Encrypt and send voice and pings | On the socket |
| Native receive | Receive, decrypt, parse, drop locally muted senders | On the socket |
| Native notifier | Talk activity and errors to Kotlin, every 20 ms | No |
| Crash reporter | Today's uncaught-exception handling and its background thread, unchanged | Its own |

DNS and SRV lookups run on the I/O dispatcher inside the connection
attempt's scope. There are no binder threads: nothing binds a service.

Nothing on main ever waits for another thread. Threads communicate by
enqueuing commands or by publishing state that others read.

## Walkthroughs

### Connecting

1. `MainViewModel` calls the container's connect path, which calls
   `client.connect(target)` and starts `ConnectionService` once the
   attempt shows in `ClientState`.
2. The client cancels any current session, creates a new `Session`, and
   publishes `Connecting`.
3. The session's `Transport` opens the TLS connection; the session sends
   `Version` and `Authenticate`.
4. Server messages flow into the session. It builds `ServerState`
   privately and publishes it on `ServerSync`. The client publishes
   `Connected(session)`.
5. The client sends `SessionStarted` to `RouteControl` and starts the
   `VoiceEngine` with the session's UDP address and crypt keys. Network
   voice starts at once; capture and playback open when the route is
   `Ready` or `Fallback`.
6. Screens and features, collecting state, show the channel tree.

### The user mutes

```mermaid
sequenceDiagram
    participant UI as Screen (main)
    participant S as Session
    participant SS as SessionState
    participant P as Voice policy
    participant VE as VoiceEngine (native)
    participant TR as Transport
    participant SRV as Server

    UI->>S: setSelfMuteDeaf(true, false)
    S->>SS: update { desired mute, optimistic self UserInfo }
    S->>TR: send(UserState self_mute)
    SS-->>P: new state
    P->>VE: setPolicy(transmit not allowed)
    Note over VE: next frame: stop sending,<br/>emit end-of-transmission marker
    SS-->>UI: new state, mute icon updates
    TR->>SRV: UserState
    SRV->>TR: UserState echo
    TR->>S: inbound message
    S->>SS: update { self UserInfo from echo }
```

The mute is optimistic, preserving the desktop-parity rules recorded in
[optimistic-self-mute](../optimistic-self-mute/README.md): deafen
implies mute, the echo updates the model, and an echoed self-deafen always
closes the mic (see [state](state.md#self-mute-and-deafen)). The server
also enforces mutes: murmur drops voice from any user who is muted,
suppressed, or self-muted, so the client-side gate is about privacy (audio
never leaves the device) rather than about what other users hear.

### Someone else talks

The native receive thread receives, decrypts, and parses the packet, drops
it if the sender is locally muted, and pushes it onto the inbound queue.
The render thread drains the queue into the output engine, which gives a
new sender a slot from its preallocated voice pool, and mixes the result
into the output. Talk-activity changes reach Kotlin through the notifier
as their own flow, kept out of `SessionState`, which would otherwise change
many times per second.

### A Bluetooth headset connects

The platform callback arrives on the route thread. After the 300 ms
debounce, `RouteControl` re-decides: with SCO requested it starts the SCO
link and publishes `Ready` on the media route the headset exposes, then
`Ready(VOICE_SCO)` once the link is up (or `Fallback` if bring-up fails).
The voice control thread, following `RouteState`, reopens its streams on
each change of route or profile. The engines keep their state. Screens
showing the route update from the same state (see
[route](route.md#routestate)).

### The network drops

1. The TCP reader hits an I/O error and fails the session.
2. The client stops the `VoiceEngine` (closing its UDP socket and
   discarding the crypt keys), sends `SessionEnded` to `RouteControl`, and
   cancels the session's scope. The scope's completion handler closes the
   TCP socket.
3. The client publishes `Reconnecting(lastState)`, waits out the backoff,
   and creates a fresh `Session`. `ConnectionService` stays in the
   foreground throughout. The connecting walkthrough repeats from step 2.

### A screen closes or rotates

Its lifecycle stops collection. There is nothing to unregister, and no
update can reach a destroyed view.

## What the structure rules out

| Structure | Rules out |
|---|---|
| Immutable `SessionState`, atomic updates | Half-updated reads, locks on model data, observers holding live objects |
| One `Session` per connection | Late events reaching a newer connection; generation counters and stale-event checks |
| Native voice path with pushed `VoicePolicy` | Transmit state split across two languages; per-frame Kotlin work on the realtime path |
| No-I/O engine under a separate I/O layer | I/O creeping into the engine; engine behavior that only a device can test |
| Single-threaded engine fed through lock-free queues | Locks, allocation, and Kotlin calls on realtime audio threads |
| Command-only voice and route control | Main waiting on audio or route work; lock-order deadlocks between main and audio |
| One-directional route → voice dependency | Route and voice waiting on each other |
| `repeatOnLifecycle` collection | Updates on the wrong thread or after a view is destroyed |
| Composition root, features as collectors | Inheritance coupling between app and library; the service-binding layer |
| Architecture checks with a shrinking allowlist ([enforcement](enforcement.md)) | The old patterns quietly creeping back |

## Rejected alternatives

| Alternative | Why rejected |
|---|---|
| **One control loop** owning all non-realtime state | Forces one order on things that have none; a large join sync would queue ahead of mute taps and route events. |
| **Authorities**: state split by who decides it, with joined views for readers | Split `User` by writer even though every reader needs the joined value, then rebuilt the join with extra machinery. |
| **Rules only**: concurrency rules applied across the code | Discipline written down; does not make the wrong path harder. |
| **Per-frame Kotlin transmit decision** (`canTransmit(state)` on the capture thread, as the final design) | Duplicates or fights the stateful native mechanics (voice activity, pre-speech buffer, end-of-transmission marker). Kept only as the interim before step 5a. |
| **Hand-written protobuf encoding** in the native codec | Error-prone to write and maintain; nanopb generates allocation-free code from the same `.proto` file instead. |
| **Leaving the native engine untouched** under the I/O layer | Its locks, callbacks under locks, and per-packet allocation are unsafe on realtime threads; refactoring it while keeping the no-I/O separation is the better trade. |

## Non-goals

- Compose or any UI toolkit change. The views and their pixels stay; the
  [killed Compose rewrite](../migration/README.md) stays killed.
- Giving the native engine any I/O, or merging the I/O and no-I/O layers.
  Refactoring the engine is in scope.
- Rewriting the native audio or crypt code in Rust or another language.
- Kotlin Multiplatform or an iOS port.
- New features (see the
  [upstream feature gap audit](../upstream-feature-gap-audit/README.md)).
