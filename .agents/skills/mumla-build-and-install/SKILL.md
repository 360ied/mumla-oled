---
name: mumla-build-and-install
description: >-
  From the latest worktree,
  builds a debug apk and installs it on a connected real Android device.
  Only to be ran with user's explicit direction for every single invocation.
---

# Step 1: Discover the Latest Worktree

The latest worktree here is defined as
the worktree with the most recent commit.

# Step 2: Assemble a Debug Apk

Do not use an already existing apk because it "looks fresh",
always start a build.

# Step 3: Install It

Install it onto the connected real Android device using adb.
