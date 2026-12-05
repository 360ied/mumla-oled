# Bluetooth Headset Stuck on SCO Retrospective

Snapshot: 2026-12-05, branch `hfp-media-sink` at `f1613417` (fix
commit), after the fix was confirmed on device.

During a session on the phone speaker or earpiece, connecting a
Bluetooth headset did not reliably move Mumla OLED off call mode
(`MODE_IN_COMMUNICATION`). When it failed, the system brought up
Bluetooth SCO and kept it up. Voice and any media the user played went
over the headset's mono call link at 8 or 16 kHz instead of A2DP. The
report first described it while deafened, where media playback is the
point of staying connected, but it reproduced without deafen too.
Deafen had no part in it: no route or stream decision reads it.

## Timeline

- **2026-10-11**: `1107b197` landed the
  [echo-cancellation](../../../echo-cancellation/README.md) design,
  which holds `MODE_IN_COMMUNICATION` on the phone speaker and earpiece.
  `0a49bc4e` added media sinks: the route goes to media, and gives the
  mode back, only once an A2DP, BLE, hearing-aid, wired, or USB output
  is present. HFP (`TYPE_BLUETOOTH_SCO`) was not on that list, so a
  headset counted as a media sink only through its A2DP side. The same
  day, two follow-ups treated symptoms of this bug, according to their
  commit messages:
  - `039c3257` added the settle recheck for headsets whose HFP side
    arrives before A2DP.
  - `c217af41` added `counterUnrequestedSystemSco` after logs showed the
    platform starting SCO "when HFP attaches during our transient
    voice-by-absence IN_COMM hold". It also extended the recheck to two
    follow-ups to cover six-second delays between the two profiles.

  All four first shipped in `v0.25.0`. In `v0.24.1`, the last
  unaffected release, only `BluetoothScoManager` set the mode, and only
  for SCO the user had asked for.
- **2026-11-27**: `4735e523` moved speaker playback to
  `USAGE_VOICE_COMMUNICATION` (see
  [speaker-call-volume](../speaker-call-volume/README.md)). It did not
  touch the logic that decides between voice and media.
- **2026-12-05**: Reported and reproduced at `master` (`41280e9b`).
  Fixed in `f1613417` and confirmed on device.

## Root cause

Three components each waited on another, and the order in which a
headset's two profiles connected decided the outcome. This account comes
from reading the AOSP Bluetooth and audio service source, not from
device logs of the failure; the fix working on device is consistent
with it.

1. **The route** held `MODE_IN_COMMUNICATION` while no media sink was
   present ("voice by absence"). Because HFP was not a media sink, the
   headset's first profile changed nothing when it was HFP.
2. **Bluetooth's `ActiveDeviceManager`**
   ([source](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/android/app/src/com/android/bluetooth/btservice/ActiveDeviceManager.java))
   chooses which profile to make active using the audio mode. In
   `handleHfpConnected`, if the mode is not `MODE_NORMAL`, it makes HFP
   active at once instead of waiting up to
   `A2DP_HFP_SYNC_CONNECTION_TIMEOUT_MS` to make both active together.
   In `handleA2dpConnected`, in the same mode, it holds A2DP back until
   HFP connects. So the mode the route held decided that HFP went first.
3. **The audio policy**, in communication mode with an HFP device
   active, routes communication audio to SCO, and the link comes up.
   Many headsets then hold off A2DP while SCO is running.

If A2DP made it through, its device callback flipped the route to
media and `counterUnrequestedSystemSco` tore the link down, which is the
case the 2026-10-11 follow-ups handled. If the headset held A2DP off,
the route stayed in voice mode, the mode kept SCO up, and SCO kept A2DP
away. No device event was left to come, and the settle rechecks ran out
after six seconds with nothing new to find. Whether a given connection
got stuck depended on the headset and on timing, which is why it was
intermittent.

## The fix

`f1613417` counts `TYPE_BLUETOOTH_SCO` as a media sink in
`RouteControl.queryMediaDevicesPresent`. The HFP arrival now flips the
route to `MEDIA` and gives the mode back right away, so the stack sees
`MODE_NORMAL` and lets A2DP become active. If system SCO came up anyway,
the existing counter clears it on that same flip. `route.md` records the
rule, and `RouteControlTest.hfpArrivalReleasesVoiceMode` pins it.

Effects on other cases:

- **HFP-only headsets** (no A2DP) now take the media route: phone
  speaker, media volume, no echo cancellation, unless the SCO preference
  is on. Before, they ended up on system SCO by accident. SCO is opt-in
  by design, and this follows it.
- **SCO requested:** bring-up runs on the media route, as it already did
  for headsets with A2DP, and `VOICE_SCO` still wins once the link is
  up.
- **Watches** are never made HFP-active (`Utils.isWatch` in
  `ActiveDeviceManager`), so they do not appear as SCO devices and still
  leave the speaker route on voice.

## Why it slipped through

- **The symptom was treated twice, and the cause stayed.** Both
  follow-ups on 2026-10-11 accepted the voice-mode hold during a headset
  connection as transient and cleaned up after it: rechecking for a late
  A2DP, and tearing down a system SCO link. Each assumed A2DP eventually
  arrives. Neither asked why SCO came up in the first place, and the
  answer was the hold itself.
- **A platform side effect of the audio mode was not in any design
  record.** The echo-cancellation README covers what the mode does to
  capture, playback, and echo cancellation. It does not say that the
  mode also steers Bluetooth's profile activation, so "hold the mode
  until we know better" looked free.
- **Sinks were classified by profile, not by device.** The media-sink
  list asked "is an A2DP output present?" when the question was "is a
  Bluetooth headset present?". HFP and A2DP are one physical device that
  arrives as two profiles at different times.
- **Unit tests cannot show it.** The route tests use a fake platform
  with no Bluetooth stack, so the loop between mode, profile
  activation, and SCO only exists on a device with a real headset. That
  depends on timing, and it reproduced only some of the time.
- **The first report pointed at the wrong condition.** It mentioned
  deafen, which is when media quality matters most, not when the bug
  happens.

## Takeaways for future refactors

- When a fix cleans up after a platform reaction (tearing down a link,
  rechecking later), find what caused the reaction. Here the app's own
  mode hold caused it, and ending the hold when HFP arrives stops the
  reaction instead of cleaning up after it. The earlier cleanups stay as
  a backstop.
- `MODE_IN_COMMUNICATION` is an input to other system components, not
  only to the streams. Holding it is a decision, even "temporarily while
  we wait".
- Decide routes by device, not by profile: a Bluetooth headset is one
  device whose profiles arrive separately, and a decision that watches
  only one profile is open to races over arrival order.
