# Stabilization implementation and validation

Validated on 2026-10-16. The code stages are implemented. Device acceptance remains open for API 26, Android Auto, and two-client Listen Together synchronization.

## Implemented changes

- First-party KMP `commonTest` sources run through Android host-test compilations. `verifySonique` runs those tests, app/media unit tests, and debug APK assembly, without the vendored live-service tests. CI provisions JDK 17 and 21 and uploads reports even on failure. Test JVMs use JDK 21 to load the existing library bytecode; app compilation still targets JDK 17.
- Local diagnostics are configured before dependency initialization. Debug builds emit sanitized diagnostics; release builds emit errors only. Full HTTP logging and authentication-value output are disabled. Exception messages/causes and structured payloads are omitted; URL credentials, paths, queries, and fragments are removed. Playback HTTP diagnostics contain method, host, status, and elapsed time. An injectable sink covers redaction, filtering, and sink failure.
- Playback settings come from one DataStore emission and are maintained asynchronously with explicit loading, ready, and failure states. Saved speed, pitch, silence, effects, modes, and crossfade settings apply before preparation. Settings failures surface recoverable errors and retry without substituting defaults.
- Playback cache and HTTP factories are deferred behind a shared suspending provider. Track loading, crossfade, precache, downloads, and cache management use it. Configured proxy failures cannot silently create a direct connection. Media sessions retain an idle player during initialization; actual players are created on their application looper. The remaining Media3 synchronous data-source bridges enforce worker-thread use.
- Playback persistence captures immutable state on the player dispatcher and sends it to a serialized IO writer. Newer pending saves replace older pending saves. Explicit playback cancels delayed restoration, teardown does not wait for disk, and the writer/listener lifecycle supports service recreation.
- Lyrics provider ordering, fallback, translation, cancellation, and stale-result checks live in `LyricsCoordinator`. Persistence lives in `PlaybackPersistenceCoordinator`. Playlist indexing, shuffle mappings, and repeat navigation live in `QueueOrder`, with injected randomness for deterministic tests. Player ownership, audio focus, and crossfade execution remain in the adapter.

No database schema, preference key, cache directory, extractor order, or screen layout was intentionally changed. Unrelated synchronous bridges in backup/import and other legacy utilities remain outside this startup/playback change.

## Automated verification

Final command on Windows:

```powershell
.\gradlew.bat verifySonique :composeApp:assembleRelease --no-daemon '-Pkotlin.compiler.execution.strategy=in-process' --console=plain
```

Result: **BUILD SUCCESSFUL**, including debug APKs and the minified release variant. The in-process compiler option avoided a Windows Kotlin compiler daemon holding generated JAR files open; it is not required by the CI task.

| Suite | Tests | Failures / errors / skips |
| --- | ---: | --- |
| App | 25 | 0 / 0 / 0 |
| Common logging | 7 | 0 / 0 / 0 |
| Domain | 10 | 0 / 0 / 0 |
| Data | 8 | 0 / 0 / 0 |
| Lyrics parser | 5 | 0 / 0 / 0 |
| Media3 | 8 | 0 / 0 / 0 |
| Media3 UI | 1 | 0 / 0 / 0 |
| **Total** | **64** | **0 / 0 / 0** |

The total includes all 31 original substantive tests, 31 added regression tests, and two pre-existing media placeholder tests. First-party modules without tests report `NO-SOURCE`; domain and lyrics tests are connected and execute.

New regression coverage includes delayed/failed settings reads and recovery, defaults and saved preference mapping, suspending writes, restoration versus early commands, serialized/latest state saving, service recreation, provider fallback and cancellation, stale lyrics/translation, shuffled queue mutations and navigation, and credential/exception redaction in both build modes.

The release build still emits R8 warnings about Kotlin metadata in existing dependencies, and Gradle deprecation warnings. Dependency/toolchain modernization was deliberately deferred. A successful release build does not substitute for release-device testing.

Local evidence is in ignored build outputs: `build/stabilization-verified.log`, `build/stabilization-test-summary.json`, the module `build/test-results` directories, and `build/smoke-final-session.txt`. CI archives the test XML and HTML reports.

## API 36 emulator checks

Used a headless, read-only Pixel 9 Pro AVD session, preserving the base AVD data. Installed the debug APK as an update without clearing the library. Also installed a copy of the minified release APK signed locally with the standard debug certificate for a fresh-install cold-start check; the release build output itself was unchanged. These checks establish playback/session behavior, not audible quality or startup performance under normal hardware conditions.

| Check | Result and limits |
| --- | --- |
| Cold start | Passed, including a final-APK repeat; MainActivity opened with no app crash. A lyrics coordinator initialization-order crash found during testing was corrected. |
| Minified release cold start | Passed; the home screen loaded and an idle media session registered with no error. This was a test-signed local copy, not a production-signed install. |
| Media-session startup | Passed; idle/restored session was registered without a playback error. |
| Online playback and download | Passed; a track played and its download reached `Downloaded`. |
| Offline playback and restoration | Passed with Wi-Fi/mobile data disabled: cold start restored the downloaded track and saved position, then playback progressed without an error. Networking was restored afterward. |
| Notification/media transport | Passed with the final APK: external media-session play/pause and direct notification play/pause controls changed playback correctly. The notification repeat action also changed repeat mode. Hardware-controller coverage remains open. |
| Crossfade | A downloaded single-track repeat transition completed, swapped players, and continued playing without an error, including a final-APK repeat. An earlier transition to a live radio track hit a source error; live multi-track crossfade and audible quality are still open. |
| Listen Together | Screen opened, server connection/handshake and clock calibration succeeded, then disconnected. No shared room was joined. Two-client synchronization is still open. |
| Android Auto | Idle Media3 session availability verified only. No Android Auto host was connected. |

## Remaining acceptance gates

1. Run the full smoke matrix on API 26; no API 26 system image/device was available in this environment.
2. Complete API 36 real Android Auto browsing/playback while settings load, two-client Listen Together synchronization/reconnection, and live multi-track/audible crossfade checks.
3. Extend minified release checks beyond cold start, including configured proxy success/failure and delayed initialization under real service lifecycle changes.

The stabilization plan is not fully accepted until these device gates pass. Keep library contents, download files, queue/position, shuffle/repeat, and configured proxy behavior in the device assertions.
