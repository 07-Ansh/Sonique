# Stabilization implementation and validation

Validation record updated on 2026-10-16 (Asia/Calcutta). The preferences-crash follow-up passes **100 host tests, all 28 API 26 device tests, debug/minified assembly, and all targeted API 26 minified recovery, backup, lifecycle, live-playback, and notification checks**. All 20 preference keys, library, and downloads are preserved; final aggregate verification and data/device/tooling cleanup pass. The previous explicit-seek build passed 27 device tests per API, all eight PCM scenarios, and the Listen Together matrix. The original invalid bytes were not captured, so their exact historical cause remains unproven; the observed corruption class and concrete storage risks now have verified prevention/recovery coverage. Android Auto remains blocked by account/setup access.

## Implemented changes

- First-party KMP `commonTest` sources run through Android host-test compilations. `verifySonique` runs those tests, app/media unit tests, and debug APK assembly, without the vendored live-service tests. CI provisions JDK 17 and 21 and uploads reports even on failure. Test JVMs use JDK 21 to load the existing library bytecode; app compilation still targets JDK 17.
- Local diagnostics are configured before dependency initialization. Debug builds emit sanitized diagnostics; release builds emit errors only. Full HTTP logging and authentication-value output are disabled. Exception messages/causes and structured payloads are omitted; URL credentials, paths, queries, and fragments are removed. Playback HTTP diagnostics contain method, host, status, and elapsed time. An injectable sink covers redaction, filtering, and sink failure.
- Playback settings come from one DataStore emission and are maintained asynchronously with explicit loading, ready, and failure states. Saved speed, pitch, silence, effects, modes, and crossfade settings apply before preparation. Settings failures surface recoverable errors and retry without substituting defaults.
- Playback cache and HTTP factories are deferred behind a shared suspending provider. Track loading, crossfade, precache, downloads, and cache management use it. Configured proxy failures cannot silently create a direct connection. Media sessions retain an idle player during initialization; actual players are created on their application looper. The remaining Media3 synchronous data-source bridges enforce worker-thread use.
- Playback persistence captures immutable state on the player dispatcher and sends it to a serialized IO writer. Newer pending saves replace older pending saves. Explicit playback cancels delayed restoration, teardown does not wait for disk, and the writer/listener lifecycle supports service recreation.
- Lyrics provider ordering, fallback, translation, cancellation, and stale-result checks live in `LyricsCoordinator`. Persistence lives in `PlaybackPersistenceCoordinator`. Playlist indexing, shuffle mappings, and repeat navigation live in `QueueOrder`, with injected randomness for deterministic tests. Player ownership, audio focus, and crossfade execution remain in the adapter.
- Explicit player seek events now reach room synchronization while paused. The normal player-listener contract carries the seek position, and progress state marks an explicit seek with a default-false flag. First/small seeks bypass the fallback jump threshold; older platform progress detection remains supported. No test-only production setting/API was introduced.
- Application services initialize only in the package's main process. API 26 resolves the current PID through ActivityManager; API 28+ uses the platform process-name API. The separate error activity and unidentified processes do not start Koin, DataStore, playback restoration, players, or WorkManager.
- Android preferences keep one verified, complete recovery snapshot. A healthy read seeds it without rewriting the primary; every update commits the snapshot before publishing primary data. Corrupt, unexpectedly empty, or missing primary data can recover only from a checksum- and protobuf-validated snapshot. Exact failing bytes are preserved privately; a missing or invalid snapshot never triggers an empty-preferences reset.
- Settings restore stages and validates the complete ZIP, entry CRCs, directory consistency, entry paths, and settings protobuf before changing saved data. Imported preferences use the existing DataStore transaction; export serializes a complete DataStore emission. Archives rejected during validation leave saved preferences, databases, and downloads unchanged.

No database schema, preference key, cache directory, extractor order, or screen layout was intentionally changed. The settings backup/import bridges touched by this follow-up now suspend; unrelated legacy utilities remain outside this change.

## Automated verification

Aggregate command on Windows:

```powershell
.\gradlew.bat verifySonique :composeApp:assembleRelease :media3:assembleDebugAndroidTest --no-daemon '-Pkotlin.compiler.execution.strategy=in-process' --console=plain
```

Current preferences-fix result: **BUILD SUCCESSFUL**, including `verifySonique`, debug compilation/assembly, the instrumentation APK, and minified release assembly. The first complete aggregate passed all **100 host tests** in **29 seconds**, with 625 tasks (16 executed, 609 up-to-date). After the device scenarios and emulator shutdown, the final aggregate passed again in **21 seconds**, with 625 tasks (12 executed, 613 up-to-date); unchanged host-test tasks reused their passing results. Evidence: `build/preferences-verify-final.log`, `build/preferences-final-verification.log`, and current task-scoped module `build/test-results` XML. The in-process compiler option avoids Windows Kotlin compiler daemon locks on generated JARs; CI does not require this local workaround.

The first follow-up aggregate failed one archive test because Android's host framework stub reports SDK 0, selecting upstream DataStore's pre-26 `File.renameTo` path, which cannot replace existing files on Windows. A test-only SDK 26 fixture selects the same NIO replacement branch used by Sonique's actual minimum-supported Android API. Production storage code and all filesystem/data-preservation assertions are retained. Minified assembly completed in that first run; the corrected complete aggregate above passes. Evidence: `build/preferences-verify-release.log`.

The preceding explicit-seek aggregate completed in 6m 50s with 74 host tests; the stream-fixed aggregate passed 70. The table below contains the current 100-test result.

After the earlier paused-session fixture-only correction, `verifySonique` plus instrumentation APK assembly passed again in **1m 5s**, with 336 tasks (14 executed, 322 up-to-date). That test setup edit did not change its production app APKs. Evidence: `build/device-validation-paused-fixture-build.log`.

| Suite | Tests | Failures / errors / skips |
| --- | ---: | --- |
| App | 39 | 0 / 0 / 0 |
| Common logging | 7 | 0 / 0 / 0 |
| Domain | 10 | 0 / 0 / 0 |
| Data | 24 | 0 / 0 / 0 |
| Lyrics parser | 5 | 0 / 0 / 0 |
| Listen Together | 6 | 0 / 0 / 0 |
| Media3 | 8 | 0 / 0 / 0 |
| Media3 UI | 1 | 0 / 0 / 0 |
| **Total** | **100** | **0 / 0 / 0** |

The total preserves all 74 previously passing tests, including all 64 from the earlier stabilization baseline. The 26 new tests cover complete preference recovery (12), application process ownership (six), and validated backup/import (eight). Earlier additions cover authoritative room snapshots, command ordering, cancellation, first/small explicit seeks, ordinary progress, and fallback jump detection. First-party modules without tests report `NO-SOURCE`; domain and lyrics tests are connected and execute. Stale results from former `jvmTest` tasks are excluded from this count.

New regression coverage includes delayed/failed settings reads and recovery, defaults and saved preference mapping, suspending writes, restoration versus early commands, serialized/latest state saving, service recreation, provider fallback and cancellation, stale lyrics/translation, shuffled queue mutations and navigation, and credential/exception redaction in both build modes.

The release build still emits R8 warnings about Kotlin metadata in existing dependencies, and Gradle deprecation warnings. Dependency/toolchain modernization was deliberately deferred. A successful release build does not substitute for release-device testing.

Current build evidence is in ignored `build/preferences-verify-final.log`, `build/preferences-final-verification.log`, `build/preferences-verify-release.log`, and module `build/test-results` directories. Earlier runs remain in `build/device-validation-final-seek-build.log`, `build/device-validation/final-seek-host-summary.json`, `build/device-validation-stream-fixed-build.log`, `build/device-validation-resumed-build.log`, and `build/device-validation-final-build.log`. CI archives XML and HTML test reports.

## Device targets and build identifiers

Validation uses two dedicated headless x86_64 AVDs under ignored `build/device-validation/avd`. Existing personal AVDs and their data are preserved. Both ran concurrently for Listen Together. API 26 uses the officially distributed Google APIs image; API 36 uses the Google Play image. The prior run stopped both emulators and retained their isolated data; the preferences follow-up reuses those installations.

Earlier 20-test suites and PCM matrices used API 36 with 2,048 MB RAM / two cores and API 26 with 3,072 MB RAM / two cores. After the contended-start investigation, API 36 was restarted with 3,072 MB RAM / four cores and API 26 with 2,048 MB RAM / two cores. The final 27-test suites and PCM matrices use these adjusted resources. The first quiet-start checks ran API 36 alone. A native QEMU fail-fast during API 36 shutdown was a tooling failure, not a Sonique process crash; the emulator exited and its AVD data was preserved. These resource adjustments do not invalidate the earlier passing evidence.

| Target | Serial / gRPC | Fingerprint |
| --- | --- | --- |
| `SoniqueValidation26`, Android 8.0 / API 26 | `emulator-5556` / `8556` | `Android/sdk_gphone_x86_64/generic_x86_64:8.0.0/OSR1.180418.026/6741039:userdebug/dev-keys` |
| `SoniqueValidation36`, Android 16 / API 36 | `emulator-5554` / `8554` | `google/sdk_gphone64_x86_64/emu64xa:16/BE2A.250530.026.D1/13818094:user/release-keys` |

App version: **4.3.0 (430)**. Debug package: `com.sonique.app.dev`; minified release package: `com.sonique.app`. The minified APK is exercised through a copy signed with the local Android debug certificate. Production signing configuration is unchanged; test signing does not modify the unsigned release output.

Final preferences-fix SHA-256 identifiers from `build/device-validation/preferences-crash-investigation/final-artifact-hashes.json`; the initial unsigned source of the device-tested signed copy is retained in `build-hashes.json`:

| Artifact | SHA-256 |
| --- | --- |
| Debug x86_64 APK | `3EAB8C60341801D315EEDE068983B4F8B6D9D5B5C5D2D232C60469911FB7378C` |
| Final minified unsigned x86_64 release APK | `3ED0E9545C9A03FDC86526E351FFD3FAED66A06CFE055869E6840F44346A22BB` |
| Initial unsigned source of the device-tested signed copy | `5C70D6C5E4344688C1315B88F7D2F239FBE3A70D1264A9D27BD25A750C0C0EE4` |
| Locally test-signed minified copy (`Sonique-release-preferences-fixed.apk`) | `3E876A0FD21FD1B5C44C4A6EF5BCBE7B5AE12BBC0E6911968389CBF2917FDEF6` |
| Final Media3 instrumentation APK | `F03C1A6B1DA5686672CF25D99178D712608F47978A4D3F54966D9DEF608F597D` |

These APKs contain the production code committed through local commit `185e9deb9`; guard, recovery, and import changes are separate focused commits listed below. The initial instrumentation APK was `751FF30109BE6D5D3475B2EF4F25C187C0A28561F640C927E1DF0ED9ED9DAA2A`; the intermediate diagnostic-only rebuild was `1A47AAB56E3A70A56A006788572DC358D6A0503C3549A4637ECBD9877EB4E72C`. The final fixture correction changes only the test APK. Debug and the device-tested signed-copy hashes remain unchanged.

The final aggregate repackages the unsigned release after the source commits, updating only AGP's non-executable `META-INF/version-control-info.textproto` provenance. Its SHA-256 therefore changes; it is **not byte-identical** to the earlier unsigned source. `preferences-fixed-api26/cleanup/release-payload-equivalence.json` verifies all runtime/resource payloads across **1,985 entries** match the device-tested signed copy, apart from that provenance entry and the normal v1 signing entries. Production signing configuration is unchanged, and no Git push has been performed.

Previous explicit-seek validation SHA-256 identifiers from `build/device-validation/final-seek-apk-identifiers.json` (including stream-range, HTTP timeout, and paused-room-seek corrections):

| Artifact | SHA-256 |
| --- | --- |
| Debug x86_64 APK | `31E83001103E6F473D5A3E51347E872BD41039F4D70939D9854E9090EC3D7C3B` |
| Minified unsigned x86_64 release APK | `B99DB73A50A1C9BB67E61E11423EFA92E9E17AC71CEB6DEBC7668F6542EF9E89` |
| Locally test-signed minified copy (`Sonique-release-final-seek.apk`) | `2FCEC5DA9C91EF0C8A2B9E90D91DE30AA69291A59F38CEA5065501FAF65E7C09` |
| Media3 instrumentation APK | `3DD1F003D2ED3DC44136AC74ADC0273FB8D2FDC3461C8250EBCB243A0336F4AE` |

The prior stream-fixed signed copy remains `build/device-validation/Sonique-release-smoke.apk`, SHA-256 `2D710C090C11320EB935850B17ACEE380A4FA4E97EB6D7AB56BED211BB142A78`; the older pre-IO copy remains `Sonique-release-before-stream-fixes.apk`, SHA-256 `C1B15DD09D98D96B2D9ECFC444550AC9B9F01F18C3B1A9B8FE8AFEC7CCDF10E4`. Installed-app proxy checks used the stream-fixed copy before the explicit-seek event change; that change leaves IO/proxy algorithms unchanged. At the end of the explicit-seek run, both 27-test suites, room checks, eight PCM repeats, and its minified offline/service/live checks passed. Its four hashes remained stable within that earlier run. These earlier artifacts are separate from the current preferences-fix identifiers above.

## Preferences-crash follow-up

The original API 26 minified crash remains a recorded failure: DataStore reported an invalid protobuf wire type, and the later small valid file retained only five of the preceding 20 preference keys. The original malformed bytes were not captured. Clean repetitions and manual byte-exact recovery did not establish a production fix or identify that historical trigger.

Source investigation found two concrete corruption exposures. The error-activity process started the same eager services as the main process, creating independent single-process DataStore owners of one path. DataStore 1.2.0 uses a fixed scratch filename and process-local coordination: competing writers can publish a scratch inode while the other writer still holds and modifies it. Separately, settings restore truncated the live preferences file before parsing an imported entry while DataStore remained active. Neither exposure is asserted to be the uncaptured first crash's trigger.

The focused changes prevent auxiliary-process ownership, replace direct preferences-file import/export with validated DataStore operations, and recover the observed corruption class from a complete verified snapshot without substituting defaults. Recovery preserves every saved key and supported value type, including unknown keys. If this version has never read healthy data and no verified snapshot exists, it cannot reconstruct already-lost preferences; it retains the failing data and reports failure rather than clearing settings. Private recovery and quarantine files may contain credentials and remain outside exports, logs, and Git.

Archive validation covers ZIP structure, paths, CRCs, and the settings protobuf. Full database/file restoration retains its legacy writing path after staging/preflight; this change does not add SQLite-payload validation or transactional rollback for later disk failures. The DataStore transaction applies to preferences.

The repeatable [preferences device validator](../scripts/validate_preferences.py) requires explicit serial, API, package, and isolated AVD identity, verifies the installed APK, preserves a complete private-data backup, and uses bounded session/readiness checks. It modifies only stopped test-app preferences; failure preserves the damaged primary and evidence instead of clearing data or automatically restoring it. The [runner instructions](../scripts/README.md#preference-recovery-fixtures) describe the narrowly bounded existing startup updates and strict library/download comparisons. Private backups and generated results stay under ignored `build/`.

Regression coverage adds 12 real-filesystem DataStore tests, six process-policy tests, and eight archive tests. These cover all eight preference value types, 20-key snapshots, corrupt/missing/empty primaries, invalid recovery copies, failed writes, interrupted input, malformed ZIPs, CRC and path validation, and settings-only/no-settings archives. All 26 new tests pass in the 100-test aggregate, and minified release assembly passes. A test-only two-process FileStorage fixture reproduces invalid-wire corruption on isolated synthetic data, without touching actual Sonique preferences. The complete 28-test API 26 suite and all targeted minified app checks below pass.

Current affected-device results:

| Check | API 26 | API 36 | Evidence and limits |
| --- | --- | --- | --- |
| Final debug cold start / idle session | Passed, 30-second fresh-ANR observation | Outside this API 26 follow-up | `preferences-fixed-api26/cold-debug-final/cold-start-result.json`; no fresh app ANR. |
| Minified cold start / idle session | Passed, 30-second fresh-ANR observation | Outside this API 26 follow-up | `preferences-fixed-api26/cold-release-retry/cold-start-result.json`; existing installation/data retained by replacement install. |
| Corrupt primary recovery and saved-data preservation | Passed on minified app: all 20 keys, exact quarantine, library and downloads preserved | Outside this API 26 follow-up | `preferences-fixed-api26/invalid-wire-final/result.json`; only strictly bounded existing startup bookkeeping updates are allowed, as detailed below. |
| Missing primary recovery | Passed on minified app | Outside this API 26 follow-up | `preferences-fixed-api26/missing-primary-final/result.json`; the same complete settings/library/download preservation assertions pass after the primary is removed while the app is stopped. The API 36 Google Play user image cannot run this rooted fixture. |
| Malformed archive rejection through ordinary settings UI | Passed on minified app | Outside this API 26 follow-up | `preferences-fixed-api26/import-ui/result.json`; database entry precedes malformed settings, restore fails visibly, same PID and byte-exact preferences/database/download state retained. |
| Ordinary settings export | Passed on minified app | Outside this API 26 follow-up | `preferences-fixed-api26/import-ui/export-result.json`; complete exported ZIP passes CRC checks and its 20 settings match the current DataStore snapshot. |
| Valid settings-only import from actual export | Passed on minified app | Outside this API 26 follow-up | `preferences-fixed-api26/import-ui/valid-import-result.json`; normal restart, all 20 key/types retained, unchanged saved position, strict values except bounded existing launch bookkeeping. Library/download comparisons pass. |
| Actual error-activity / main-service process isolation | Passed on minified app after an intentionally induced foreground crash | Outside this API 26 follow-up | `preferences-fixed-api26/error-process-foreground/result.json`; actual auxiliary error activity coexists with the restarted main service, without eager playback/storage/worker resources in the auxiliary process. All 20 settings remain. |
| Offline restart, service recreation, modes, live transition, notification controls | Passed on minified app, full original sequence | Outside this API 26 follow-up | `preferences-fixed-api26/full-prelude-final/result.json`; 19 snapshots retain all 20 keys, stable main PID after offline restart, actual SystemUI controls and distinct-track advancement. |
| Isolated two-process invalid-wire regression | Passed, one test | Outside this API 26 follow-up | `preferences-fixed-api26/race-fixture-final/instrumentation-result.json`; synthetic original settings restored by one storage owner. |
| Complete instrumentation suite including two-process storage fixture | Passed, all 28 tests | Outside this API 26 follow-up | `preferences-fixed-api26/instrumentation-final/instrumentation-result.json`; 103.381 seconds including runner overhead. Two prior failed fixture attempts retained. |

The current follow-up targets the API 26 failure. API 36 results below remain evidence from their earlier explicitly identified builds; no current-APK API 36 rerun is claimed.

The first current API 26 cold-start attempt failed in the boot/fingerprint query before app launch because the ADB server could not start (`preferences-fixed-api26/cold-release/cold-start-result.json`). The emulator remained running and was online afterward. This is a bounded tooling failure, not an app pass or observed app regression; the separate retry above passed.

The first controlled API 26 invalid-wire injection restored a paused READY player and retained all 20 preference keys without a fresh app FATAL, but the validation run **FAILED** its strict value comparison (`preferences-fixed-api26/invalid-wire/result.json`). Two existing token-expiry timestamps are refreshed by normal startup; the comparison did not account for that existing behavior. Remaining recovery/quarantine checks were not completed in that attempt, so it is not counted as a pass. The next attempt uses narrow startup-time bounds for those two values; all other saved-value assertions remain strict.

The second controlled attempt (`preferences-fixed-api26/invalid-wire-rerun/`) verified all 20 keys with that bounded timestamp exception, exact quarantine of the injected invalid byte, and matching primary/recovery snapshot. It **FAILED** the unchanged-database comparison because normal restored-track startup updates playback bookkeeping. A primary-key audit (`preferences-fixed-api26/invalid-wire/database-preservation-review.json`) confirmed all 21 library-table schemas, row counts and key sets unchanged; only the restored track's `totalPlayTime` increment of one and startup timestamps changed. Every other column/row and all nine ExoPlayer tables matched, as did downloaded-file hashes. The corrected comparator allows only that restored row's exact increment and monotonic timestamps within the measured startup window; schemas, keys, all other rows/columns, and downloaded files remain strict. Both retained backup pairs pass that comparison, and 28 local validator checks pass (`preferences-validator-selfchecks/result.json`). Those are offline harness checks, not a new device run. Both original failed validation reports remain unchanged; neither is counted as a complete preservation pass or evidence of an app data-loss regression.

The subsequent fresh minified run **PASSES** in `preferences-fixed-api26/invalid-wire-final/result.json`. The app recovered its complete verified preferences, restored the paused READY track, retained all 20 typed keys, preserved the exact injected invalid bytes in quarantine, and produced a matching valid primary/recovery snapshot. Library schemas, key sets, all other rows/columns, ExoPlayer tables, and downloaded-file hashes passed the strict comparison, with only the audited and bounded existing startup updates described above. No saved data was cleared or replaced by defaults.

The separate minified **missing-primary** run also **PASSES** (`preferences-fixed-api26/missing-primary-final/result.json`). It retains the original primary privately, removes it only while the isolated test app is stopped, then verifies recovery from the existing complete snapshot with the same strict saved-value, library, and download comparisons. A missing primary is recovered rather than treated as an empty fresh installation.

Actual minified error-process isolation **PASSES** in `preferences-fixed-api26/error-process-foreground/result.json`. An intentionally induced foreground crash changes main PID 8786 to 9016 while the genuine error activity remains in auxiliary PID 8926. During that overlap, the auxiliary process has no ExoPlayer/WorkManager threads or open app database, DataStore, or download files. The normal restarted main session works; all 20 preference keys remain, with zero saved-position delta and only bounded existing expiry refreshes. The induced crash is the test input, not an unexpected app failure.

The preceding service-only/background attempt (`preferences-fixed-api26/error-process/result.json`) **FAILED** its expectation that an auxiliary activity would open. The existing crash handler is configured with `BACKGROUND_MODE_SILENT`; that attempt did not meet the foreground precondition. It remains a failed fixture attempt, not an app regression or an error-activity coverage pass. The separate foreground case above uses the actual crash-handler configuration and activity.

Malformed import rejection through the ordinary minified settings UI **PASSES** (`preferences-fixed-api26/import-ui/result.json`). The selected complete ZIP contains a database sentinel entry before an invalid settings protobuf. The app displays `Restore failed`, remains in the same PID, and preserves byte-exact 20-key preferences, databases, and download files. No bookkeeping exceptions are needed for this comparison, and no fresh app FATAL occurs. The visible rejection is retained in `import-ui/rejection.xml`.

Ordinary minified settings export also **PASSES** (`preferences-fixed-api26/import-ui/export-result.json`). The actual exported archive passes CRC validation, and its complete 20-key settings payload matches the current DataStore snapshot. The archive remains private under `import-ui/exported.backup`.

The valid settings-only archive derived from that actual export **PASSES** ordinary minified UI import (`preferences-fixed-api26/import-ui/valid-import-result.json`). The app restarts normally, retains all 20 keys and types with unchanged saved position, and passes the library/download comparison. Only the two bounded startup expiry refreshes and the existing UI launch counters (`open_app_time` and `github_popup_shown_count`, each exactly one increment) may change; every other preference remains strict. The settings-only device case preserves database/download files instead of reimporting them; the eight host archive tests cover full-archive validation.

Initial full-prelude accessibility/navigation attempts did not reach the playback scenario (`preferences-fixed-api26/full-prelude/result.json` and setup evidence). A previously hardcoded downloaded-track title no longer matched the visible row. No fresh app FATAL or saved-data loss was observed; these remain failed harness preconditions rather than app regressions or scenario passes. The separate final attempt selects the already-restored completed download by its known media ID through the ordinary controller and verifies READY before playback.

The complete minified prelude **PASSES** in `preferences-fixed-api26/full-prelude-final/result.json` (163.855 seconds). Offline restart restores the actual paused READY player at exactly **30,000 ms**, then offline playback advances to a paused **34,018 ms**. Service-only destruction/recreation preserves main PID **11733**, replaces service record **`407f714` → `9c3e1e0`**, and retains exactly **34,018 ms**. Saved modes are exercised OFF, then TRUE/REPEAT_ALL with crossfade still enabled.

Live playback transitions from `LQzByGZHiQ8` to a distinct track, which advances **16,209 → 23,182 ms** while actually playing without error. Actual SystemUI notification Pause stops activity and play intent at **31,623 ms**; Play resumes to **33,978 ms**; Next selects a different track that advances **2,816 → 7,985 ms** while playing. All **19** captured preference snapshots retain **20 keys**, including saved shuffle TRUE, repeat REPEAT_ALL, and crossfade TRUE at completion. No fresh unexpected app crash or ANR occurs. This closes the targeted API 26 preservation/runtime gate; it does not retrospectively identify the original missing invalid bytes.

The first current API 26 full instrumentation run completed in 97.527 seconds with **27 passed, one failed** (`preferences-fixed-api26/instrumentation/`). All prior tests passed. The new two-process fixture verified distinct writer PIDs, the shared scratch rename, a published 4,096-byte final file, and a protobuf corruption exception; it failed the direct-cause invalid-wire-message assertion. A diagnostic-only update traverses exception causes while retaining the invalid-wire requirement.

The updated complete suite again finished with **27 passed, one failed**, in 96.084 seconds (`preferences-fixed-api26/instrumentation-rerun/instrumentation-result.json`, `instrumentation.txt`). It identifies the actual nested parser failure as **invalid tag (zero)** rather than the required invalid wire type. Review established a fixture-construction issue: writer A's 16-byte encoded prefix did not overwrite writer B's entire 21-byte header, leaving a field-zero tag ahead of the intended invalid-wire bytes. Increasing only A's synthetic string to 64 characters overwrites that header; the exact invalid-wire assertion is retained. This was not caused by coroutine exception wrapping.

The corrected isolated regression **PASSES** in `preferences-fixed-api26/race-fixture-final/instrumentation-result.json` (one test, 7.04 seconds including runner overhead). It verifies the intended invalid-wire corruption from two independent writers, successful competing writes, and restoration of the untouched synthetic original through a single owner. Both earlier failed suites remain recorded; they do not become full-suite passes. Their synthetic published bytes remain in `preferences-fixed-api26/race-fixture-second/`.

The subsequent complete API 26 instrumentation suite **PASSES all 28 tests** in `preferences-fixed-api26/instrumentation-final/instrumentation-result.json` using the final test APK hash above. It preserves all 27 prior regressions and adds the corrected two-process test. This is a fresh full-suite run, separate from the earlier failed attempts and isolated fixture pass.

All results in the API, minified, PCM, and room sections below retain their explicit-seek or earlier artifact boundaries unless this follow-up explicitly supersedes them. Generated evidence is kept under ignored `build/device-validation/preferences-crash-investigation/` and `build/device-validation/preferences-fixed-api26/`; the current build identifiers are recorded above. Device evidence paths in the table are relative to `build/device-validation/`.

## Failures found and focused fixes

| Commit / change | Reproducible failure and correction |
| --- | --- |
| `91e437149` | Listen Together transmitted an empty queue because the bridge cast the queue wrapper rather than reading its data. Room commands could overtake each other, and stale transport timestamps produced jumps on resume. Queue access, serialized sending, authoritative snapshot handling, and player-thread collection were corrected; six host regressions pass. |
| `0f7ff872b` | Buffering was reported as playing; pausing during preparation could lose the pause; outgoing-player events could advance twice; cancellation could release the promoted player; controllers retained an ended state after a delegate swap. Player ownership, preparation intent, and controller event propagation were corrected and verified on both APIs. |
| `f6a27fb6e` | The service's own bound controller prevented actual destruction; session ownership was not reliably released when destruction occurred. The unused self-binding was removed, destruction releases the session, and notification/foreground ownership is managed across recreation. Service-only recreation passes on both APIs. |
| `8cb1f69b3` | A stabilized late join measured 865 ms drift, above the 750 ms limit. Room timestamps were paired with a position cache up to 200 ms old. On the player looper, position reads now use the live playhead; other threads retain cached reads. The real-session immediate-seek regression passes on both APIs, and final post-readiness late joining passes three calibrated samples. |
| `bca531ff1` | Three controlled device regressions failed against the existing 5 MB range cap. The fix removes the artificial cap while preserving requested range headers, offsets, and partially cached requests. All five regressions pass in both final 27-test suites; distinct live-track transitions also pass on both latest minified builds. Before/after evidence remains in `stream-range-before/` and `stream-range-after/`. |
| `99f7cb986` | A continuously arriving media response was terminated by the 15-second whole-call timeout. The focused device regression fails before the fix and completes its approximately 17-second response afterward (`stream-timeout-before/`, `stream-timeout-after/`). Whole-call timeout is disabled for media streams; 15-second connect/read/write inactivity limits remain in place. |
| `5868ba745` | An actual room command left the paused guest at 123,338 ms after the host sought to 30,000 ms. Explicit player seek discontinuities now propagate through handler progress state to the host's room command, including paused first/small seeks; guest/remote guards prevent republishing. All four host regressions, app assembly, and both complete 27-test device suites pass. The final room paused-seek check passes with both clients at 30,000 ms; full transport/reconnection also passes. |
| `0eae031e9` | The separate error-activity process could initialize another single-process DataStore owner for the main process's preference file. Main-process startup ownership is enforced; six policy tests pass. A test-only two-process FileStorage fixture covers the concrete competing-scratch-file mechanism independently of the original uncaptured bytes. |
| `fde095342` | A malformed or missing primary previously had no data-preserving automatic recovery. Complete verified snapshots now precede primary writes; recovery validates the snapshot, preserves exact bad bytes, and never substitutes empty defaults. Twelve real-filesystem DataStore tests pass. |
| `185e9deb9` | Backup restore truncated the live settings file before validation, and export copied raw live bytes. Complete archive validation now precedes restoration, preferences commit through DataStore, and exports serialize a complete emission. Eight archive/data-preservation tests pass. |
| `08f93c161` | The new storage-race fixture produced a field-zero tag before its intended invalid-wire bytes. Correcting the synthetic prefix length retains the exact invalid-wire assertion; the isolated test and complete 28-test API 26 suite pass. Production code is unchanged. |
| `adefcc54a` | A repeatable isolated-AVD validator captures full private backups, verifies complete preference recovery, compares all saved library/download data, and bounds only audited existing startup updates. Its 28 local checks and the actual minified corrupt/missing-primary scenarios pass. |

## Earlier API 26/36 results

This section records the earlier explicit-seek build's results. Its API 26 preservation gate was still open at that time; the current targeted preferences follow-up above now passes.

| Check | API 26 | API 36 | Evidence and limits |
| --- | --- | --- | --- |
| Debug cold start, idle session, live playback | Final-copy cold start passed; earlier live playback passed | Final-copy cold start passed; earlier live playback passed | API 26: `api26-final-seek-instrumentation/result.json` records successful cold-start checks before the separate suite failure. API 36: `api36-final-seek-app/result.json`. Both latest debug APKs had 30-second fresh-ANR observations. The contended startup ANR remains inconclusive as described below. |
| Download completion | Passed | Passed | The selected live track reached `Downloaded`; the local download database recorded completed state, 2,058,074 bytes, and no failure. Downloads and database copies remain under ignored per-device evidence directories. |
| Offline restart and position restoration | Passed | Passed | `api26-debug-offline/offline-restore-result.json`, `api36-debug-offline/offline-restore-result.json`. API 26 restored 18,559 → 18,554 ms and progressed offline to 22,572 ms; API 36 restored 20,907 → 20,825 ms and progressed to 24,590 ms. Both networks were restored afterward. |
| Saved shuffle/repeat modes | Passed | Passed | API 26: `api26-saved-modes/result.json`, `api26-modes-after.png`; API 36: `api36-modes-before.png`, `api36-modes-after.png`. Modes were checked through the existing custom controls and visible app state, then reset for room tests. |
| Service-only recreation | Passed after fix | Passed after fix | `api26-service-verified/`, `api36-service-verified/`. The service was destroyed/recreated while the application PID stayed unchanged; track and paused position were retained (1,544 ms / 25,155 ms respectively). |
| Media-session / direct notification transport | Two recovery repeats passed; preservation gate was open in that earlier run | **Final notification Pause/Play/Next passed** | API 26 original failure: `api26-final-seek-release/notification-controls-result.json`, `notification-crash-logcat.txt`; clean repeats: `notification-recheck/result.json`. Current API 26 follow-up now passes above. API 36: `api36-final-seek-release-notification/result.json` and screenshots. |
| Real-player instrumentation, explicit-seek build | **27 passed** | **27 passed** | `api26-final-paused-instrumentation/result.json`, `api36-final-paused-instrumentation/result.json`. Both complete suites use the corrected test APK hash recorded above. |
| Minified cold start | **Final explicit-seek copy passed** | **Final explicit-seek copy passed** | API 26: successful `release-cold` check and empty fresh-ANR events in `api26-final-seek-instrumentation/`. API 36: `api36-final-seek-app/result.json`. Both observed the latest copies for 30 seconds. |

The device suite holds settings behind a controlled suspension, checks responsive idle session connection, applies saved settings before preparation, tests recoverable resource failure/retry, verifies the worker-only data-source bridge, and uses real players on their required looper. It covers buffering/pause intent, reconnecting sessions, automatic player swaps, normal/DJ transitions, cached playback with the origin offline, HTTP playback, pause/seek during transitions, and prevention of double advancement. HTTP and SOCKS5 tests use local peers through the production data-source factory: requests traverse the configured proxy, an unavailable endpoint fails without reaching the direct origin, and replacing the failed resource succeeds. No production test preference or public testing API was added.

Both first 27-test runs failed only the new paused-session test's `assertFalse(playWhenReady)` (`api26-final-seek-instrumentation/`, `api36-final-seek-instrumentation/`). The fixture's `setMediaItem` automatically started playback, and the test never paused it before asserting paused semantics. Commit `b0d51ed55` calls `pause()` and awaits both paused flags before seeking; all seek-position and paused-state assertions are retained. This fixture-only correction rebuilt successfully, and both complete 27-test suite reruns now **PASS**. Production app hashes are unchanged, and the instrumentation hash above is refreshed.

Repeatable device, room, and audio runners are committed in `cf6867b6d` and `a698cf05c`. Commit `653e45f3f` adds ordinary prepare/retry controller-probe commands and a proxy-fixture helper that uses the existing settings backup/import flow. Original settings are preserved locally; settings-only fixture imports preserve database/download entries. Minified API 36 HTTP-proxy playback/failure/recovery and SOCKS playback/recovery pass, as do API 26 installed-app HTTP/SOCKS routing, reported failure, and recovery. Commit `eeb56fe6d` bounds room drift using calibrated device capture times and includes measurement uncertainty in the unchanged 750 ms acceptance limit.

An API 36 startup under heavy concurrent emulator load reported a WorkManager `SystemJobService` timeout: `No response to onStartJob`. The captured main thread was `Runnable`, not waiting in a synchronous preference/disk bridge. The system recorded load 39.37, CPU pressure `some avg10=92.03`, memory pressure `some avg10=39.65`, and multiple system-app ANRs. This run is **INCONCLUSIVE**, not a successful startup and not proof of an app-independent cause. Subsequent quiet checks passed as recorded below. Evidence is retained in `build/device-validation/api36-startup-investigation/`, including `anr_2026-10-16-12-11-53-190` and `bugreport-sdk_gphone64_x86_64-BE2A.250530.026.D1-2026-10-16-12-14-00.zip`, with surrounding system events in `build/device-validation/api36-startup-system.log`.

A second quiet API 36 debug launch returned an ActivityManager launch-wait timeout without a fresh app ANR event. That attempt remains **INCONCLUSIVE**; a launch timeout is not automatically an ANR. The runner now compares fresh ANR events for the launched package/PID and preserves launch output and system diagnostics. Subsequent standalone API 36 runs with 3,072 MB RAM / four cores passed **six cold starts**: three debug and three minified, each with a 30-second fresh-ANR observation (`quiet-api36-final/result.json`). The stream-fixed API 26 minified copy subsequently passed **three quiet cold starts**, each with a 30-second observation (`api26-stream-fixed-app/quiet-cold-starts.json`). These passes do not erase the earlier inconclusive attempts.

## Earlier minified release checks

These results predate the preferences fix. Their earlier open API 26 gate is retained as historical evidence; the current targeted gate passes above.

The latest API 26 and API 36 debug/minified copies **PASS cold start**, each with a 30-second fresh-ANR observation (`api26-final-seek-instrumentation/` cold-start checks; `api36-final-seek-app/result.json`). Both complete 27-test suites and all final room checks pass. Latest-copy minified results:

| Latest minified check | API 26 | API 36 |
| --- | --- | --- |
| Paused seek / offline restart | Passed again after recovery with hardened readiness: actual READY player restored exactly at 30,000 ms and progressed offline to 33,876 ms; saved position snapshot was 33,872 ms; `api26-final-seek-release/offline-ready-rerun2/result.json`. | Passed twice with hardened readiness: restored exactly at 30,000 / 45,000 ms, then advanced offline to 33,834 / 48,839 ms; `api36-final-seek-release-ready/result.json`. |
| Actual service recreation | Passed: PID 11541 stayed unchanged, old service record disappeared, and `84a49e1` → `759a45c`; track and paused 33,963 ms position retained; `api26-final-seek-release/service-recreation-result.json`. | Passed after the second hardened repeat: PID 14035 stayed unchanged, record `92740f5` → `57708cb`; track and paused 48,844 ms position retained; `api36-final-seek-release-ready/result.json`. |
| Saved modes/settings | Passed: shuffle `TRUE`, repeat `REPEAT_ALL`, and crossfade `TRUE` before/after restart; preference assertions in `api26-final-seek-release/paused-seek-offline-result.json`. | Passed: normal UI settings export retained shuffle `TRUE`, repeat `REPEAT_ALL`, crossfade `TRUE`, and test proxy disabled; `api36-final-seek-release-export/saved-settings.json`. |
| Distinct live-track transition | Passed: live playback transitioned to a different track and continued at 19,744 ms without error; `api26-final-seek-release/live-transition-result.json`. Saved shuffle/repeat modes were restored afterward. | Passed without a proxy: first track advanced 3,845 → 24,854 ms, then a different track advanced 14,343 → 35,147 ms; both remained playing without error for more than 15 seconds; `api36-final-seek-release-live-repeat/result.json`. |
| Final direct notification controls | Two post-recovery loops passed, but the preservation gate was still open as of that earlier run. The current targeted follow-up passes above. | **Passed:** actual notification Pause, Play, and Next changed playback; Next selected a distinct track that played without error; `api36-final-seek-release-notification/result.json`. |

The API 26 failure is an **actual minified Sonique app crash**, not an emulator/probe failure: PID **11541** reported `Unable to parse preferences proto`, caused by an invalid protobuf wire type (`api26-final-seek-release/notification-crash-logcat.txt`, `notification-crash.png`). The snapshot collected afterward is valid wire syntax but contains only **five playback keys in 152 bytes**, compared with the last valid **20-key, 151,727-byte** snapshot (`notification-crash-preferences-analysis.json`, `notification-crash-snapshot-comparison.json`). The originally invalid bytes are no longer available, so **the corruption's cause is undetermined**. The subsequent small valid file does not establish a cause or make the failed run a pass.

Controlled recovery restored the last valid preference snapshot byte-for-byte (`controlled-recovery-result.json`). Both subsequent actual notification Pause/Play/Next loops **PASS** (`notification-recheck/result.json`): PID **14178** stayed constant, every captured preference snapshot retained **all 20 keys** with valid wire syntax at approximately 151 KB, and no fresh app crash was observed. The hardened READY offline repeat also **PASSES** (`offline-ready-rerun2/result.json`), preserving 20 keys in 151,727 bytes, shuffle `TRUE`, and repeat `REPEAT_ALL`; Wi-Fi/mobile data were restored and no fresh crash/ANR was observed. No production fix was included in that earlier recovery run, and those clean repetitions alone do **not** resolve the original crash or close API 26 settings-preservation acceptance. The subsequent production changes and their verification are recorded in the preferences-crash follow-up above.

A separate **post-crash recovery risk** is established: the error-activity process (PID 12985) and auto-restarted service process (PID 13036) overlapped, each running eager application initialization and a single-process DataStore for the shared preference path. Android requires a multiprocess DataStore when a file is accessed across processes. [Official DataStore guidance](https://developer.android.com/topic/libraries/architecture/datastore#use-datastore-correctly). This observed recovery configuration is not proof of the original corruption's cause; the invalid bytes preceding the first crash were not retained. The follow-up enforces one main-process storage owner instead of sharing the single-process factory across processes.

The initial latest-copy API 36 offline attempt observed paused 30,000 → paused 0 ms (`api36-final-seek-release/result.json`). Its helper waited only for a paused media-session state, which can appear before actual player preparation; it did not prove READY state. This remains **readiness-inconclusive**, not accepted restoration or a proven saved-data regression. A settled repeat passed, followed by both short-wait repeats above without an artificial 12-second hold.

Harness-only commit `7b54e8355` requires external controller READY, the same media ID, paused activity and intent, and no error **before asserting position once**. It waits for preparation, not for the desired position: a READY player at zero would fail the restoration assertion. All seven synthetic readiness checks pass (`offline-readiness-selfcheck.log`), and raw readiness samples are preserved. Production source and APKs are unchanged; no additional persistence/seek defect has been established from the initial observation.

An initial API 26 precheck asserted READY only 500 ms after seek while the player was still buffering, before any offline scenario ran. It remains a harness readiness failure; the subsequent bounded READY repeat above passes. This is separate from the genuine preferences crash.

A fresh final-copy API 36 shared-video attempt timed out in metadata loading before playback (`api36-final-seek-release-live/result.json`, `app-errors.log`). The generic/obfuscated `getFullMetadata` error and cancellation do not establish a provider outage or app regression. This attempt remains **INCONCLUSIVE** and unclassified; it is not counted as a pass. The separate ordinary warm music-track retry and distinct transition passed as recorded above, with `using_proxy=FALSE`, no test proxy servers, and unchanged APK hashes. That success does not establish the cause of the earlier metadata timeout.

The preceding locally signed candidates passed the additional checks below. These retain their original build boundaries; all evidence is under ignored `build/device-validation/`.

| API 26 check | Result and evidence |
| --- | --- |
| Fresh cold start and live playback | Passed: idle session and subsequent live playback without error; `api26-release-final/initial.json`. |
| Completed download | Passed: `api26-release-final/downloads.db` records `ExoPlayerDownloads` state 3 (completed), 2,058,074 bytes, failure 0 for the selected track. |
| Offline restart / position | Passed: position restored exactly at 30,000 ms and progressed offline to 34,117 ms; `api26-release-offline-final/offline-restore-result.json`. Networking was restored. |
| Saved modes | Passed: `shuffle_key=TRUE`, `repeat_key=REPEAT_ALL` remained stored after offline restart and service recreation; `api26-release-final/persisted-modes.json`. |
| Service-only recreation | Passed: PID 7171 stayed unchanged, the original service record disappeared, and a different record was created (`84d4937` → `145219b`), preserving the track and 34,117 ms position; `api26-release-service-final/recreate-service-result.json`. The runner checks Android service records rather than debug-only INFO logs, so this assertion also works in minified release builds. |
| Direct notification Play/Pause | Passed: actual notification buttons changed playback as observed by the external controller; `api26-release-final/notification.json`. |
| Cached repeat transition with crossfade enabled | Passed: playback crossed the track boundary and continued at 12,494 ms with no error; `api26-release-final/cached-transition.json`. This same-track smoke check does not replace the distinct-track PCM tests or live-provider transition gate. |

| API 36 check | Result and evidence |
| --- | --- |
| Cold start | Passed, including three standalone minified starts with 30-second ANR observation; `quiet-api36-final/result.json`. |
| Completed download | Passed: selected track visibly reached `Downloaded`; `api36-release-final/download.json` and `download-screen.png`. |
| Offline restart / position | Passed: position restored exactly at 30,000 ms and progressed offline to 33,849 ms; `api36-release-final/offline.json`. Networking was restored. |
| Service-only recreation | Passed: PID 7003 stayed unchanged; the original service record disappeared, then changed from `b265f44` to `4f1a49b`, preserving the track and 33,849 ms position; `api36-release-service-final/recreate-service-result.json`. |
| Direct notification Play/Pause | Passed: actual notification controls changed playback; `api36-release-final/notification-pause.json`, `notification-play.json`, and accompanying screenshots. |
| Cached repeat transition with crossfade enabled | Passed: the one-track cached queue crossed the boundary and continued at 13,902 ms without error; `api36-release-final/cached-transition.json`. The later distinct live-track check is recorded below. |

After both IO corrections, the API 36 minified app passed actual HTTP-proxy playback and recovery checks:

| Stream-fixed API 36 minified check | Result and evidence |
| --- | --- |
| Configured HTTP proxy / continuous live playback | Passed: the test proxy recorded actual `CONNECT` traffic to the media host, and playback progressed from 82,960 to 102,333 ms across more than 15 seconds; `proxy/app36-http/success.json`, `proxy/http-live-final.jsonl`. |
| Two distinct live-track transition | Passed: Pee Loon transitioned to a different live track and continued playing at 19,375 ms without error; `proxy/app36-http/live-transition.json`. |
| Unavailable configured proxy | Passed: playback reached recoverable `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`; `proxy/app36-http/unavailable.json`. The deterministic device proxy tests separately assert no direct-origin fallback. |
| Recovery through ordinary retry | Passed after the proxy recovered: playback reached 10,689 ms and continued to 30,864 ms without error; `proxy/app36-http/recovery.json`, `proxy/http-recovery-final.jsonl`. |
| Configured SOCKS proxy / continuous live playback | Passed: actual `SOCKS_CONNECT` traffic reached the media host, and live playback advanced from 2,876 to 23,438 ms without error; `proxy/app36-socks/success.json`, `proxy/socks-live-final.jsonl`. |
| SOCKS playback after recovery | Passed: playback resumed and progressed from 24,061 to 51,213 ms without error across more than 15 seconds; `proxy/app36-socks/recovery.json`. This is a successful recovery observation, not a claim that the extra negative attempts below passed. |

These are app-level checks against the stream-fixed minified copy. Combined proxy coverage includes HTTP and SOCKS success, unavailable-endpoint/no-direct-origin assertions, and recovery through the production factory on **both APIs** in the complete 26-test suites, plus installed minified-app scenarios. The matrix uses complementary deterministic and installed-app evidence; it does not require every negative case repeated for every API/build/proxy combination.

Extra API 36 minified SOCKS negative attempts through an ADB relay and denying gateway are **INCONCLUSIVE**, not passed. The shared ADB server stalled; later, the instrumentation probe process `com.sonique.media3.test` ANRed during startup while the bounded test proxy expired. This was a probe-process failure, not an observed ANR in the installed Sonique app. Evidence remains in `proxy/app36-socks/unavailable*.json` and `proxy/app36-socks-gateway/`. These attempts add no successful-negative coverage; the deterministic unavailable/no-direct/recovery assertions and successful installed-app HTTP negative case remain the accepted evidence.

A recoverable preparation failure may be reported through the domain/UI path (for example error 2000/403) while an external controller still reports buffering with `error=null`. Such a controller snapshot alone is neither a failure assertion nor a pass. App-level acceptance requires the reported domain/UI error and successful ordinary UI retry after recovery; direct-fallback prevention is established by the controlled origin counters. The new paused-room-seek source change is not included in these APKs.

API 26 minified installed-app proxy checks **PASS** in `api26-stream-fixed-app/proxy-final3/installed-proxy-result.json`. Actual media-host proxy rows accompany each successful playback phase:

| API 26 installed-app check | Result |
| --- | --- |
| HTTP routing / sustained playback | Passed: actual media `CONNECT` traffic and 21,963 ms playback advancement. |
| HTTP unavailable / recovery | Passed: `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED`, then ordinary prepare/play retry advanced playback by 21,986 ms through the recovered proxy. |
| SOCKS routing / sustained playback | Passed: actual media `SOCKS_CONNECT` traffic and 21,463 ms playback advancement through the test gateway. |
| SOCKS reported domain failure / recovery | Passed: fresh `StreamRepository` `SocketException` and player error 2000/403 while the controller remained buffering with `error=null`; the app stayed alive with no ANR. Ordinary UI reselect after gateway recovery advanced playback by 21,269 ms through the configured proxy. |

After the API 26 proxy checks, the original settings file was restored byte-for-byte: original/restored SHA-256 **`b9a2e4ef48d615d3b3458c1957c8c1adfbec7e640c6659ab394ec942f478a3d5`**. The download listing was unchanged and test reverse tunnels/proxies stopped. Temporary shutdown/restart preserved the test emulator's data. Final live checks ran without proxy fixtures; final emulator/tooling shutdown is complete.

An earlier live transition attempt logged EOF during H.264 extraction (`api36-release-final/live-failure.log`). It is not established that this individual failure has the same cause as the independently reproduced range-cap bug; it is also not justified to classify it as a provider outage. Controlled regressions and latest minified live transitions now pass, while the individual earlier failure remains unclassified.

## PCM audio and Listen Together

Both explicit-seek gRPC matrices pass all four controlled-fixture scenarios: **eight of eight**. Each recording contains distinct continuous 330/660 Hz tracks; analysis requires both tones, at least 500 ms overlap, no clipping, and no internal silence longer than 100 ms. Intentional leading/trailing silence is trimmed. Every row below is from the explicit-seek build's final repeat, before the preferences-crash follow-up.

| API | Fixture | Internal silence | Overlap | PCM peak | Evidence subdirectory |
| --- | --- | ---: | ---: | ---: | --- |
| 26 | Normal, cached / origin offline | 0 ms | 2,500 ms | 0.1116 | `audio-final-seek-api26/normal-cached/` |
| 26 | DJ, cached / origin offline | 0 ms | 1,800 ms | 0.1208 | `audio-final-seek-api26/dj-cached/` |
| 26 | Normal, HTTP | 0 ms | 2,600 ms | 0.1164 | `audio-final-seek-api26/normal-http/` |
| 26 | DJ, HTTP | 0 ms | 2,000 ms | 0.1221 | `audio-final-seek-api26/dj-http/` |
| 36 | Normal, cached / origin offline | 0 ms | 2,700 ms | 0.2626 | `audio-final-seek-api36/normal-cached/` |
| 36 | DJ, cached / origin offline | 0 ms | 2,300 ms | 0.2806 | `audio-final-seek-api36/dj-cached/` |
| 36 | Normal, HTTP | 0 ms | 2,900 ms | 0.2762 | `audio-final-seek-api36/normal-http/` |
| 36 | DJ, HTTP | 0 ms | 2,300 ms | 0.3103 | `audio-final-seek-api36/dj-http/` |

Both latest aggregates (`audio-final-seek-api26/result.json`, `audio-final-seek-api36/result.json`) report `passed`. WAVs, packet metadata, analysis, and fixture instrumentation output remain in the indicated directories under `build/device-validation/`. Separate distinct live-provider transitions also pass on both latest minified copies; controlled HTTP fixtures are not used as substitutes for those checks.

Two test clients were connected to temporary rooms containing no other participants. Earlier fixed-build checks passed host pause/seek/play, guest-local pause/resume, full-queue synchronization, and a real network reconnection; the reconnect sample measured 232 ms drift. Host-next later measured 771 ms, and a separate late join measured 865 ms, so those runs do **not** pass the complete room gate. Buffering ownership and live-position fixes address the identified causes.

Debug late joining now **PASSES all three stabilized samples** in `room-final-setup/late-join.json`. Device capture times are calibrated to a common host-monotonic timestamp, and acceptance includes calibration uncertainty. Maximum measured drift was **282.96 ms**; maximum conservative upper bound was **563.48 ms**, below 750 ms.

The subsequent `room-final/result.json` run failed on a **tooling clock-calibration stall**. That failed run remains recorded; calibration is corrected in `eeb56fe6d`. Separately, paused-seek positions (host 30,000 ms, guest 123,338 ms) established the genuine app failure fixed in `5868ba745`.

The final explicit-seek build's transport/reconnection matrix now **PASSES** in **234.569 seconds** (`room-final-seek/result.json`). It covers host pause, paused seek, host play, guest-local pause/resume, host next, and real network disconnection/reconnection. During guest-local pause the host continued, as intended; that deliberate divergence is not a stabilized-playback drift sample.

| Final room phase | Maximum measured drift | Maximum upper bound including uncertainty |
| --- | ---: | ---: |
| Host pause | 746 ms | 746 ms |
| Paused host seek | 0 ms | 0 ms |
| Stabilized host play, three samples | 397.82 ms | 511.64 ms |
| Guest resume, three samples | 24.77 ms | 125.33 ms |
| Host next, three samples | 201.96 ms | 300.74 ms |
| Network reconnection, three samples | 200.28 ms | 313.38 ms |
| Post-readiness late join, three samples | 100.09 ms | 209.65 ms |
| Queue mutation, three samples | 93.88 ms | 218.72 ms |

The final late-join evidence is `room-final-seek-ready/late-join.json`. An earlier sample around 19 seconds after joining found the guest still buffering (`room-final-seek-setup/late-join.json`); playback began around the 20-second warm-up. It is retained as **pre-readiness/inconclusive**, not a post-stabilization failure or passing drift sample. Commit `e435dccf5` waits for both clients to report the same track, actual playing state, and no error before drift collection. Eighteen synthetic readiness/clock/paused-intent checks now pass (`listen-clock-selfcheck.log`). The 750 ms tolerance is unchanged; stabilized comparisons include measurement uncertainty.

Harness-only commit `23046c76f` strengthens paused-state checks to require both `isPlaying=false` and `playWhenReady=false`; during guest-local pause, the host must retain actual playing state and play intent. The saved final-room samples pass these stronger assertions (`room-paused-intent-check.json`). This re-evaluates captured evidence and does not claim another live run or any production APK change.

Queue mutation now **PASSES** (`room-final-seek-queue-confirmed/result.json`): removing Sanu Ek Pal through the ordinary upcoming-track options changed the guest's upcoming queue from **49 to 48** entries, kept the current track unchanged, and retained actual playback on both clients in all three calibrated samples. An earlier queue attempt (`room-final-seek-queue/`) crossed the natural track end into guest buffering; that evidence remains **pre-readiness/inconclusive**, not a stabilized drift regression or pass.

Crossfade suppression/restoration now **PASSES** (`room-final-seek-crossfade/result.json`). Logs filtered to the actual debug app PIDs (host 4081, guest 4590) show suppression on both clients, **zero crossfade starts in-room**, and natural track endings (seven host / six guest). Both clients retain `crossfade_enabled=TRUE` before and after the room, confirming that the override preserves the saved preference.

Both clients left the room and disconnected through ordinary UI controls. After restoration, the host sought near a live track's end; its app-process log records crossfade start and completion, followed by a **different live track playing at 18,490 ms without error**. Evidence: `room-final-seek-crossfade/host/after-leave.log` and the before/after session snapshots in `result.json`. The apps were stopped afterward. This completes the final Listen Together gate; earlier failed/inconclusive evidence is retained without replacing final results. Raw room identifiers and connection details remain in ignored local evidence.

## Android Auto blocker

**BLOCKED for both debug and minified builds.** Official Google DHU **2.0-windows**, build `2022-03-30-438482292`, is installed. The API 36 image contains Android Auto package `com.google.android.projection.gearhead` version **`1.2.551000-stub`**. Opening its setup redirects to Google Play **Sign in**. No test Google account is available, so the full Android Auto app cannot be obtained/configured and its developer head-unit server cannot be started.

The documented ADB tunnel (`tcp:5277`) and a bounded DHU launch connected at TCP level but established no Android Auto projection session. This is **not** an Android Auto pass. No browsing, playback selection, transport, metadata, audio-focus interruption, or initialization-reconnect acceptance is claimed for either build. Generic idle Media3 session checks do not replace DHU coverage.

Evidence: `build/device-validation/auto-setup.xml` records the sign-in screen; `build/device-validation/dhu-tunnel-attempt.log` records the DHU version and tunnel connection. The test DHU process was stopped and its ADB forward removed. Resume this gate with an authorized test account and fully installed Android Auto, following [Google's DHU workflow](https://developer.android.com/training/cars/testing/dhu).

## Remaining acceptance gates

1. **BLOCKED:** API 36 DHU matrix for debug and minified builds, requiring Android Auto account/setup access as described above.

The targeted API 26 preferences-preservation follow-up **PASSES**: prevention/recovery regressions, corrupt/missing-primary recovery, actual error-process isolation, ordinary UI rejection/export/import, and the complete offline/service/live/notification prelude. The exact historical trigger remains unproven because the original bad bytes were not captured; retain that historical failure separately from the verified fixes. Current-APK API 36 reruns are outside this API 26 follow-up and are not claimed. The final aggregate, artifact payload-equivalence check, and current data/device/tooling cleanup pass.

Extra API 36 SOCKS negative attempts and the fresh shared-video metadata timeout remain inconclusive and are not counted as passes. They do not add a new Cartesian proxy matrix requirement. Their individual causes remain unclassified; no provider-outage or app-regression attribution is asserted without evidence.

The stabilization plan is **not fully accepted** while Android Auto remains blocked. Passing API 26 preservation, earlier PCM/room evidence, and generic media-session checks do not substitute for Android Auto projection.

## Cleanup and version control

Current preferences-fix data and device cleanup **PASS** (`preferences-fixed-api26/cleanup/`: `data-preservation.json`, `queue-restored.json`, `device-cleanup.json`). Ordinary UI/controller operations restore the original completed track and paused **33,892 ms** position. All 20 keys match a verified snapshot; shuffle TRUE, repeat REPEAT_ALL, and crossfade TRUE remain saved. The download remains completed (state 3), **2,058,074** content/download bytes, failure 0, with exact file bytes. No initial library primary keys are lost, and database integrity checks pass.

Sonique debug/release/test packages are stopped, Wi-Fi/mobile data are enabled, ADB forward/reverse tunnels are empty, and the isolated AVD is preserved. Final tooling cleanup **PASSES** (`preferences-fixed-api26/cleanup/tooling-cleanup.json`): owned API 26 launcher PID 28464 and QEMU PID 23972 exited gracefully, ADB device/forward inventories are empty, test proxies/DHU/capture tools are not running, and the isolated AVD/evidence remains preserved under ignored `build/`. The following cleanup results belong to the preceding explicit-seek run.

Final API 26 device cleanup checks pass (`api26-final-seek-release/final-device-cleanup.json`): the download database still records the selected track completed with content length/bytes **2,058,074**, failure 0; preferences retain 20 keys, all target package processes are stopped, no reverse tunnels remain, and Wi-Fi/mobile data are enabled.

Final tooling cleanup **PASSES** (`build/device-validation/final-cleanup/result.json`): both owned emulator launcher/QEMU pairs exited, ADB device/forward inventories are empty, both room clients disconnected, and test proxies/DHU stopped. Both isolated AVD directories and all evidence remain under ignored `build/`; personal AVDs are untouched.

Commit the fixes, reusable validation scripts, and this report. Local `.agents` research remains ignored. Generated APKs, recordings, screenshots, JSON results, logs, AVDs, downloaded tooling, and Python caches stay ignored. Raw room/session diagnostics and preference snapshots must remain local. No Git push has been performed.
