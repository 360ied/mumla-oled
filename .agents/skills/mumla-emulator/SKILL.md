---
name: mumla-emulator
description: >-
  Run Mumla OLED in the repository's Android emulator with scripts/emulator.py:
  start and stop it, install the current worktree's build, connect to a local
  Mumble server with scripted users, read and tap the screen, and take
  screenshots. Use when a change should be seen working in the real app, not
  only in unit tests. Never touches a real phone.
---

# Mumla OLED: Test in the Emulator

`./scripts/emulator.py` runs from any terminal; do not enter a Nix shell for it.
It uses its own Android SDK, adb server and virtual device, so it cannot reach a
phone or another emulator. Never use a plain `adb`; use `emulator.py adb`.

It needs x86_64 Linux with KVM. The first `start` downloads a few GB.

## Steps

Run these from the worktree under test:

```sh
./scripts/emulator.py status      # may already be in use, see below
./scripts/emulator.py start       # about a minute; --wipe erases its data
./scripts/emulator.py install     # builds this worktree, then installs it
./scripts/emulator.py adb shell am start -a android.intent.action.VIEW \
  -d "mumble://Tester@10.0.2.2:64999" se.lublin.mumla.oled15
./scripts/emulator.py ui          # what is on the screen, with coordinates
./scripts/emulator.py tap Cancel  # first run only: no certificate
./scripts/emulator.py tap Connect
./scripts/emulator.py tap Allow   # first run only: trust the server
./scripts/mumble_bot.py Alice "hello" --stay 10   # joins, writes, leaves
./scripts/emulator.py restart-server              # drops the connection
./scripts/emulator.py screenshot  # prints the path of the PNG
./scripts/emulator.py adb logcat -d -b crash
./scripts/emulator.py stop
```

- **Shared**: all worktrees use the same emulator, and `install` replaces the app
  of the previous one. If it was already running, another session may be using
  it: ask the user before you install, wipe or stop.
- **Stop it when done** if you started it. It takes about 3 GB of memory. If
  `start` warns about memory, "isn't responding" dialogs are likely; they come
  from the machine, not from the app.
- **Tap only what is fully visible**: `ui` also lists elements that are partly
  under the top bar, and a tap there hits the bar. Scroll first, for example with
  `emulator.py adb shell input swipe 360 500 360 800 600`.
- **Media keys**: `emulator.py adb shell input keyevent 85` is the pause key. It
  reaches the app only with the media notification style.
- **Sound** is off, but the Google speech engine works and logs what it does.
  `start --window` shows a window and plays sound, for the user to try things by
  hand. Judge sound quality, Bluetooth and calls on a real phone.
- **Temporary logging** is often the easiest way to see timing. Remove it before
  you commit.

## Scenarios

For several users or exact timing, write a Python script outside the repository:

```python
import sys, time
sys.path.insert(0, "scripts")  # run it from the worktree
from mumble_bot import Bot

users = [Bot(name) for name in ("Alice", "Bob")]
users[0].say("hello")
time.sleep(3)
users[1].close()
```

## Maintenance

- The Android version is set in `flake.nix` (`emulator-sdk`). Each version gets
  its own virtual device.
- Everything is in `.emulator/` of the root repository, including the server's log
  (`murmur.log`). To free the space, stop the emulator, delete that directory,
  and run `nix-collect-garbage`.
