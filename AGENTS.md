# PG Audiobook Player

This project is adding pairing and synchronization to both apps (stage 6), with some Android, macOS and PoC tests still open. [README.md](README.md) is the sole source of product requirements. `android/` and `macos/` are the product. `poc/` holds experiments, not product code. The [architecture](architektura/ARCHITEKTURA.md) and [data model](architektura/DANE.md) are approved. Only the server stack remains a proposal. Shared rules are implemented twice, in Kotlin and Swift. Change a product rule by changing `shared-cases/` first, then every product implementation. `poc/shared-cases/` belongs to the PoC only.

Keep all `AGENTS.md` files in English. Preserve the Polish product labels used in the README.

## Before changing the project

1. For each requirement, design or implementation change, identify the [backlog ID](README.md#backlog-priorytetowy), dependencies and [quality gate](README.md#bramki-jakości). Check the [open decisions](README.md#rejestr-decyzji-i-pytań) before assuming a technical choice.
2. Use the [project profile](dev-harness/PROFIL.md) for environment, Git state and risk-based verification. Follow [project routing](dev-harness/routing/AGENTS-ROUTING.md) and [skill selection](dev-harness/routing/SKILL-LEVELS.md) for the applicable workflow.
3. Keep playback offline on both platforms. A missing NAS, network or coordinator must never block local listening.

## Attribution

Never end PR descriptions, commit messages, comments, reports or other output with a "Generated with ..." line, a `Co-Authored-By` trailer for an AI tool or a similar tool credit. Preserve trailers that credit people. This also applies whenever you invoke or follow a skill, and it overrides skill templates and tool defaults.

## Planned surfaces

| Area | Check together | Backlog |
| --- | --- | --- |
| Android | Local library, playback, media session, lock-screen remote for the Mac and Media3 adapter | POC-01 through POC-05, MVP-01, MVP-05 |
| macOS | Local library, playback, remote control, sleep and AVFoundation adapter | POC-01 through POC-05, MVP-01, MVP-05 |
| Shared domain | Book, edition, track, chapter, global position, history and revisions | MVP-01 through MVP-04 |
| DS218+ LAN coordinator | Pairing, devices, queued commands, acknowledgements and durable state | POC-03 through POC-05, MVP-06 |

Keep shared position and conflict rules independent of platform adapters. For cross-device changes, check both directions, the command contract, visible failure states and recovery.

## Media and progress

- A chapter can span files. Respect natural track order and manual corrections. Compute global time in milliseconds by adding the current offset to the durations of all preceding tracks.
- Use decoder timing or a container index and retain the timing source. Never infer VBR MP3 duration from a constant bitrate.
- Require manual pairing for uncertain edition matches, including different hashes, durations, file splits or transcoding. Never transfer progress on title alone.
- Persist progress and speed separately from expiring commands. Detect offline conflicts from the base revision. Preserve history so a deliberate rewind remains recoverable.

## LAN and playback safety

- Before adding the coordinator, verify DSM, Container Manager availability and actual DS218+ resources. Plan for one container with a persistent volume and a verified backup procedure.
- Keep the MVP on the LAN with authenticated communication and short-lived, single-use pairing tokens. Never expose public ports or transmit audio files or raw local paths.
- **Sync** (`Synchronizuj`) sets and saves the receiver's position without starting playback. If the receiver is listening, show a conflict or request confirmation first.
- **Transfer playback** (`Przenieś odtwarzanie`) checks readiness, pauses the source and saves its final position. Start the receiver there at the same speed when the OS permits. Report platform restrictions accurately.
- Give each transfer command a unique ID, expiry, idempotent handling and an acknowledgement (ACK). Reject expired commands even after wake. If the ACK is lost, keep the source paused until the receiver is confirmed not to have started.

## Verification

Check documentation against the README. Keep these commands current:

- Database schema, export and migrations: `architektura/sprawdz-schemat.sh [path to sqlite3]`. Without an argument it uses the system SQLite.
- Product app for macOS, from `macos` with Xcode 27.3: `swift test`. The first build downloads GRDB. `POC_SAMPLES` with an absolute path to the silent samples turns on one more media test. `./build-app.sh` makes the universal app (macOS 14+), which `./install-app.sh` puts in `/Applications`. Both take `PG_VARIANT=proba` for a separate copy with its own data.
- PoC for macOS, from `poc/macos` with Xcode 27.3: `swift test`, and `./build-app.sh` for the universal app (macOS 14+). Intel behavior needs the physical Intel Mac.
- Product app for Android, from `android` with [mise](https://mise.jdx.dev): `mise exec -- ./gradlew :domain:test :library:testDebugUnitTest :link:testDebugUnitTest :media:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug`. Needs SDK platform 37.2 and `sdk.dir` in `local.properties`. One media test reads the silent samples and is skipped without them.
- Pairing and synchronization between both product apps, over real TLS and with real databases: run `swift build --product SyncProbe` in `macos` and set `PG_SYNC_PROBE` to the absolute path of the binary, then `:link:testDebugUnitTest --rerun` in `android`. Without the variable these tests are skipped, not passed.
- PoC for Android, from `poc/android` with [mise](https://mise.jdx.dev): `mise exec -- ./gradlew :domain:test :link:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug`. Needs SDK platform 37.2 and `sdk.dir` in `local.properties`.
- Format measurements: `poc/make-samples.sh` (needs `ffmpeg` with libmp3lame) fills the ignored `samples/`. Set `POC_SAMPLES` to an absolute folder path, then run `swift test -c release -Xswiftc -enable-testing --filter probeFiles` (debug builds take minutes per file), `--filter probePlayback` for playback in real time (about 1 min per file), or `:app:testDebugUnitTest --rerun --tests '*FormatProbe*' -i`. Gradle does not track the variable, so `--rerun` is required.
- Pairing, synchronization and transfer between both implementations (POC-03 to POC-05): run `swift build --product PairProbe` in `poc/macos` and set `POC_PAIR_PROBE` to the absolute path of the binary, then `:link:testDebugUnitTest --rerun`. Without the variable these tests are skipped, not passed.
- PoC Mac app tests: `POC_VARIANT=proba ./build-app.sh`, then `POC_VARIANT=proba ./install-app.sh` for a separate copy with its own data. Copying the app by hand leaves the old widget process running, and macOS then rejects every widget update.
- Mac energy and memory: `swift build -c release --product EnergyProbe`, then `EnergyProbe PID SECONDS LABEL`. It counts one process, without `coreaudiod`.
- Device tests: build `:app:assembleDebug -Pproba` to install a separate copy (`pg.audiobook.player.proba`, or `pg.audiobook.poc.proba` for the PoC) beside the user's app. Check first whether the user listens in that copy. If so, never update, clear or uninstall it, and install another one with `-Pproba=name`. All copies for tests talk to the Mac app built with `PG_VARIANT=proba`.
- Phone reachability and Mac wake (POC-06): `poc/lan-probe.sh` lists its subcommands. It installs two separate test apps, plays only silence and stores logs in the ignored `samples/pomiar-lan`. Its protocol has no authentication, so never send user data through it.
- The Pixel 9 is the user's daily phone. Before device tests, ask them to put it down, back up the app's `files/state.json` and restore it afterwards. Play only silent samples.

- **Media** — On Android and macOS, play M4B or M4A, VBR MP3 and WAV offline. Check track and chapter boundaries, resume after restart and verify the global position in at least the third file.
- **Sync and transfer** — Test both directions, expired pairing codes, disconnects, lost, delayed or duplicate ACKs, coordinator restart, active receivers, mismatched editions, offline rewinds, Android background limits and a sleeping Mac.
- **Evidence** — Follow the [risk scenarios](README.md#plan-poc-i-testów-ryzyka) and [report template](README.md#nadzór-prac-i-raportowanie). Record device models, OS and app versions, evidence, success and failure cases, limitations and backlog impact. Include a negative test result for sync or data changes. Treat format support, performance and OS capabilities as unverified until demonstrated on target devices.
