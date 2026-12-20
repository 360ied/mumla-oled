# Vision: Stupid Simple

Mumla OLED is a VoIP client. Mute, transmit, route, session, and audio
devices all depend on each other; that coupling is the subject, not a
defect. The goal is code that shows the coupling plainly, so one person
can hold the whole app in their head.

## What went wrong

The target architecture separated a coupled domain into many owners
joined by asynchronous state: dozens of flows, a dozen threads, and four
representations of "am I muted". The coupling did not go away; it moved
into timing between threads, where nobody can see it. Every regression it
recorded was a seam bug, and the code needed some 24,000 lines of prose
to explain connections it no longer showed.

The app is not much more featureful than at the fork point, yet it went
from about 22k lines to about 41k shipped plus 31k of tests and 24k of
docs. The target is roughly a third of today's shipped code, with
nothing a user would miss.

## The shape

**One thread owns the call.** All session state lives as plain mutable
objects on a single session thread. Server messages, UI taps, audio
device callbacks, and timers are posted to it. Handlers act directly:
write the socket, set a native atomic, call `AudioManager`, update the
notification. After each event the thread publishes one snapshot for the
UI. A dependency is a line of code you can read, as in upstream Mumble.

**Only the outside world gets a boundary.** Threads exist where something
forces them: the main thread, the session thread, the socket reader, and
the native audio path. Nothing else is asynchronous.

**Native voice is Mumble's design.** The capture callback reads a few
atomics, processes, encodes, and sends. A receive thread decrypts and
decodes into per-user jitter buffers. The render callback mixes. The DSP
stays; the plumbing between threads goes.

**Lean on the platform.** `setCommunicationDevice` (minSdk 31) instead
of hand-driven SCO. The platform hostname verifier plus trust-on-first-use
pinning. `ApplicationExitInfo` for crash reasons. Compose for the UI.

**Match upstream, not beyond it.** Chat renders `data:` images only, as
Mumble does. When a feature costs far more than upstream pays for it, the
upstream cost is the budget.

**One module.** Humla has one consumer; it becomes part of the app.

## How we get there

Delete first, then reshape. Small deletions that stand alone land early;
the session loop is built beside the old core and replaces it in one cut;
native voice and the UI follow behind the same seams. Docs, tests, and
the architecture gate shrink along with the code they describe, not
after.

Checks that matter: the murmur interop suite, the native DSP tests, tests
that feed events into the session loop and look at what comes out, and a
device in daily use. Tests pin behavior a user would notice, not the
wiring between internal parts.

## What this replaces

The [target architecture](../target-architecture/README.md) and its step
plans, issues, and gate rules describe the structure being taken apart.
They stay in history; they are not a guide for new work.
