# Fork Change Magnitude

Assessment of how much Mumla OLED changed between the fork point
`340e0f9c` (2026-07-25) and `38e57a72` (2026-12-21). The numbers below
come from diffing the git trees and counting the source inventory, not
from commit messages or design docs.

## Headline

This is not a fork with a pile of patches. Both the app and the
protocol/audio engine were effectively rewritten, with the same package
name and roughly the same hand-written source volume, but almost every
file replaced. The project also gained a native C++ engine, a test and
agent-tooling stack that did not exist before, and more documentation
than app code.

## Snapshot

- Fork base `340e0f9c` (2026-07-25); first Mumla OLED commit `c5e41504`
  (2026-08-07); measured tip `38e57a72` (2026-12-21).
- **1,606 new commits by 360ied** in about 4.5 months: 618 first-parent
  commits and 151 merges. `git rev-list` reports 2,068 commits for the
  range because an unrelated-history merge pulls in roughly 462
  pre-2015 upstream commits.
- **1,239 files changed**, **+123,585 / −26,785 lines** overall.
- Excluding docs, fastlane metadata, and generated protobuf:
  **+58,928 / −22,197 lines** of code, build files, and scripts.
- Diff by area:

| Area | Added | Deleted | Notes |
| --- | ---: | ---: | --- |
| `app/` | 20,173 | 22,180 | full Java-to-Kotlin/Compose replacement |
| `libraries/humla/` | 71,475 | 0 | submodule absorbed into monorepo |
| `docs/` | 23,112 | 0 | 112 tracked Markdown files |
| `scripts/` | 5,687 | 0 | worktree, commit, architecture, and test tooling |
| `libraries/humla-testing/` | 374 | 0 | new shared test-fakes module |
| fastlane metadata | 0 | 4,365 | metadata churn/removal |

- Commits touching each area: `libraries/humla` 567, `docs` 511, `app`
  450, `scripts` 117.

## The app was replaced

- **Zero of the 79 original Java files survive.** `app/src/main` went
  from 79 Java files (~11.3k lines) to 57 Kotlin files (~11.1k lines),
  with no Java left.
- Layouts went from **32 XML layouts to 2**; the 21 fragments are
  effectively gone and the UI is Jetpack Compose (65 `@Composable`
  functions across 7 files, `MumlaActivity.setContent { ... }`).
- The largest legacy files were deleted, not patched: `MumlaActivity.java`
  (37 KB), `MumlaService.java` (26 KB), `MumlaSQLiteDatabase.java`
  (18 KB), the preference fragments, adapters, and the four product
  flavors. They were replaced by Compose screens plus ViewModels, Room
  with suspended DAOs, Preferences DataStore, and a split `feature/`
  layer (overlay, chat log, notifications, talk keys, text-to-speech,
  and so on).
- Dependency injection is a manual `AppContainer`; Hilt is gone even
  though the top-level README still mentions it.
- App tests went from **0 files to 39 files / 7.5k lines**; the repo now
  has about 448 test functions across JVM and C++ suites.

## Humla and the native engine

- The humla submodule was **absorbed into the monorepo** on 2026-08-27
  (`868749ee`), then reworked in place.
- At absorb time humla main was **74 Java files / 61.7k lines**, of which
  50.6k lines were generated protobuf and about 11.1k were hand-written.
  Now humla main is **47 Kotlin files / 6.7k lines**, two generated Java
  protobuf files (38.9k lines), and **7.9k lines of hand-written native
  C/C++ and headers** under `jni/` (submodules and generated files
  excluded).
- The native layer is new: `audio_engine/` (AAudio callback pipeline,
  Opus encoder/decoder, RNNoise, adaptive leveler, biquad high-pass
  filter, hysteresis VAD, pre-speech ring buffer, jitter buffer, soft
  limiter), `crypto/` (OCB2-AES128 over JNI), `voice_io/` (AAudio
  streams, send/receive, callbacks), and `voice_codec/` (Opus plus
  nanopb UDP protobuf).
- Native tests: **17 C++ files / 7.4k lines** covering the DSP
  components and crypto, plus the new `libraries/humla-testing` module.
- Protocol work: Mumble 1.5 dual-mode UDP/protobuf audio, channel
  listening, TLS hostname verification with trust-on-first-use pins,
  asynchronous SRV resolution, and a state-transition session core.
- Legacy CELT/Speex codecs, SpongyCastle/BouncyCastle, Orbot plumbing,
  the Bluetooth toggle, and the public server browser were deleted.

## Build, tooling, and docs

- **Build**: AGP 8.13 to 9.1.1, Gradle 9.1, Kotlin 2.4.21, Compose BOM
  2026.09, Room, DataStore, coroutines, and a version catalog. `minSdk`
  moved from 21 to 31, `compileSdk` is 37, only the `foss` flavor
  remains, the x86 ABI was dropped, and the NDK/CMake build is pinned
  with ccache support and a Nix dev shell.
- Modules are now `app`, `libraries/humla`, and
  `libraries/humla-testing`; only opus, rnnoise, and nanopb remain as
  submodules.
- **Tooling from zero to ~5.7k lines**: `worktree.py`, `commit.py`, the
  1,062-line `check_architecture.py` (eight tripwires including a
  four-file concurrency boundary allowlist), their Python tests, and
  native/interop check scripts.
- **Docs**: 112 tracked Markdown files / 23.1k lines under `docs/`,
  including a 68-file `target-architecture` history. The local `plans/`
  directory is gitignored and not part of history.

## Counting notes

Numbers above are raw line counts from the working trees. Generated
protobuf, generated nanopb, and the opus/rnnoise submodules are excluded
from hand-written source totals; `tests`, `docs`, and fastlane metadata
are reported separately. Definitions of "shipped code" vary across docs
(see `docs/vision/README.md`), so per-directory counts are the
reproducible figures.

## Verdict

Hand-written production source went from roughly **22–23k lines** (app
Java plus hand-written humla Java) to roughly **26k lines** (11.1k app
Kotlin + 6.7k humla Kotlin + 7.9k native). The total shrank only
slightly in place, but the app is a 100% file turnover and humla's Java
logic was replaced by Kotlin plus C++. Add roughly 15k lines of tests,
5.7k lines of agent/CI tooling, and 23k lines of docs and the change is
best described as building a new codebase behind the same package name.
