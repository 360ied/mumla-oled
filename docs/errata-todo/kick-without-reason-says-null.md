# A kick without a reason says "null"

**Status:** open. Found 2026-12-26 while reviewing spoken join and leave
announcements.

## Symptom

Someone is kicked or banned and the server sends no reason. The chat log
shows "Alice was kicked from the server by Bob: null." With "Announce
joins and leaves" on, the line is also spoken that way.

## Cause

`applyUserRemove` leaves `SessionEvent.UserLeft.reason` null when the
message has no reason. `ChatEventFormatter.userLeft` passes it straight to
`getString`, which formats null as the word "null".

## Fix

In `userLeft`, use an empty string when the reason is null, or add wording
without a reason. Add a golden case for a kick with no reason.

## Code

- [`ChatEventFormatter.kt`](../../app/src/main/java/se/lublin/mumla/feature/ChatEventFormatter.kt)
- [`UserTransitions.kt`](../../libraries/humla/src/main/java/se/lublin/humla/state/UserTransitions.kt)
