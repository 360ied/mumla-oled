# Local settings are lost when a user registers mid-call

**Status:** open. Found 2026-12-22 while reviewing Local Volume.

## Symptom

Set Local Volume, Local Mute or Ignore Messages on an unregistered user.
They then register while still connected. The setting holds for the
moment, but is gone once they rejoin or we reconnect, even though they
now have a registration to remember it by.

People do register in the middle of a call, so expect this in normal use.

## Cause

These settings are stored by registered user ID. `Call.setLocalVolume`,
`setLocalMute` and `setLocalIgnore` store nothing for a user without one.

On registration the server broadcasts a `UserState` with the new
`user_id`. `applyUserState` then only copies stored settings onto the
user. Nothing goes the other way, so the settings already in effect are
never stored under the new ID.

## Fix

When a `UserState` takes a user from no ID (null or negative) to an ID of
0 or more, have `Call` store that user's non-default volume, mute and
ignore under the new ID, both in the link's maps and through
`LocalFactsStore`. If the ID already has a stored setting, decide which
one wins.

Cover all three settings together, with a `CallTest` that registers a
user, removes them, and rejoins them under a new session.

## Code

- [`Call.kt`](../../libraries/humla/src/main/java/se/lublin/humla/client/Call.kt)
- [`UserTransitions.kt`](../../libraries/humla/src/main/java/se/lublin/humla/state/UserTransitions.kt)
