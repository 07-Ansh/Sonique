# Device validation

Run from the repository root with Python 3 and the Android SDK in `ANDROID_HOME`
(the Windows default SDK path is also detected). Results go under ignored `build/device-validation`.
Use only AVDs created for validation. Preserve personal devices and AVDs; reuse the isolated
test AVDs without wiping their data.

## Isolated emulators

Use the official SDK Manager to install `system-images;android-26;google_apis;x86_64`,
`system-images;android-36;google_apis_playstore;x86_64`, and `extras;google;auto`.
Set `ANDROID_AVD_HOME` to the absolute repository `build/device-validation/avd` path before
using `avdmanager create avd`. Give each AVD its own name/path; do not overwrite existing AVDs.
Start the test AVDs with distinct `-port` and `-grpc` values, `-no-snapshot`, and
`-gpu swiftshader_indirect`. The recorded run used serials `emulator-5554` (API 36, gRPC 8554)
and `emulator-5556` (API 26, gRPC 8556). All scripts require explicit serials.

Reports include UTC start/end times, elapsed duration, API/fingerprint, installed package
version, and an APK SHA-256 when an APK is supplied. The runners checkpoint failures before
collecting optional diagnostics. A disconnected device or logcat timeout is recorded as a
diagnostic error and cannot replace the original scenario failure. Both Wi-Fi and mobile
data restoration are attempted independently after offline/reconnection checks.

Cold starts retain baseline/post-launch `am_anr` events and `lastanr` output. Only new ANR
records matching the launched package and process PID fail the check. Use
`cold-start --observe-seconds 30 --package PACKAGE` for delayed service-start ANRs; the
bounded option accepts 3..120 seconds. The API 36 WorkManager ANR seen during system-wide
startup pressure is inconclusive for attributing a regression until quiet sequential runs
reproduce it. Retain that failure as evidence and repeat with no Gradle build, other device
scenario, or emulator boot running concurrently. A pressured run does not count as a pass.

```powershell
.\gradlew.bat verifySonique :media3:assembleDebugAndroidTest :composeApp:assembleRelease --no-daemon '-Pkotlin.compiler.execution.strategy=in-process'
python scripts/device_validation.py --serial emulator-5554 --api 36 cold-start --apk composeApp/build/outputs/apk/debug/Sonique-x86_64-debug.apk --package com.sonique.app.dev
python scripts/device_validation.py --serial emulator-5554 --api 36 instrumentation --apk core/media/media3/build/outputs/apk/androidTest/debug/media3-debug-androidTest.apk
```

Repeat for API 26 using its serial/API. The test APK includes an external controller probe,
so install the debug app before running the complete instrumentation suite. The controlled
tests use existing constructors, isolated cache directories, local HTTP/SOCKS peers, and real
players/loopers; they never modify the installed app's settings. `AppSessionProbe` is the
only test that connects to the installed app, through its ordinary media-session interface.

## Installed app smoke checks

Select a live track through the app, play it, and download it. Confirm `Downloaded` before
running the offline check. This preserves the app data and restores networking in `finally`.
The runner captures a paused READY external-controller sample before restart, then waits at
most 30 seconds for READY on the same track with playback and play intent false and no error.
It asserts the restored position only after readiness; readiness never waits for a particular
position. All readiness samples remain in `offline-restore-readiness.json`, including failures.
API 26 network toggling requires `adb root` on the isolated official userdebug image.

```powershell
python scripts/device_validation.py --serial emulator-5556 --api 26 --output build/device-validation/api26-debug-offline offline-restore --package com.sonique.app.dev
python scripts/device_validation.py --serial emulator-5554 --api 36 transport --package com.sonique.app.dev
python scripts/device_validation.py --serial emulator-5554 --api 36 probe --package com.sonique.app.dev --command seek --position-ms 30000
python scripts/device_validation.py --serial emulator-5554 --api 36 recreate-service --package com.sonique.app.dev
```

For minified builds, sign a **copy** of the unsigned release APK with the local Android debug
keystore using SDK `apksigner --out build/device-validation/release-smoke.apk`. Install/run
that copy with package `com.sonique.app`. Never alter production signing or the release output.

### Preference recovery fixtures

`validate_preferences.py` deliberately damages the primary preferences of a stopped test
app. It accepts only `com.sonique.app` or `com.sonique.app.dev` on the explicitly named
`SoniqueValidation26` / `SoniqueValidation36` AVD, verifies the emulator property, API,
userdebug build and root UID, and preserves a complete private-data tar before each case.
The Google Play API 36 user image cannot run this rooted fixture; use the isolated API 26
userdebug target. Install the fixed app and test APK first, then allow one ordinary paused
session to seed `settings.preferences_pb.lastgood` before stopping the app.

```powershell
python scripts/device_validation.py --serial emulator-5556 --api 26 probe --package com.sonique.app --command pause
python scripts/validate_preferences.py --serial emulator-5556 --api 26 --avd SoniqueValidation26 --package com.sonique.app --apk build/device-validation/Sonique-release-preferences.apk --case invalid-wire --output build/device-validation/preferences-invalid-wire
python scripts/validate_preferences.py --serial emulator-5556 --api 26 --avd SoniqueValidation26 --package com.sonique.app --apk build/device-validation/Sonique-release-preferences.apk --case missing-primary --output build/device-validation/preferences-missing-primary
```

Use a fresh output directory for every run. The validator checks the last-good envelope's
magic, length, SHA-256, and complete nested protobuf, and requires all typed key/value pairs
to match the primary before injection. It cold-starts through the ordinary media session,
waits for paused READY restoration (or an idle player when no track was saved), and compares
every preference afterward. Saved playback-position movement of at most 750 ms is allowed.
The existing startup repository resets only `spotify_client_token_expires` and
`spotify_personal_token_expires` to the current epoch second on every process start; these
two keys must retain their long type and fall within the measured device startup window.
Token values and every other key remain strict. Reports name the validated operational
updates without outputting expiry or authentication values. The validator also checks exact
quarantine bytes, matching recovered snapshot contents,
unchanged database schemas, primary-key sets, other rows/columns, and download-file hashes.
Only the restored song may gain exactly one listen count (`totalPlayTime`); its `inLibrary`
and `downloadedAt` may advance monotonically within the measured device startup window.
The window accounts for the existing converter's local-wall-time-as-UTC encoding using
the device's measured numeric timezone offset. Raw before/after table hashes remain in
the report, alongside the names and validated bounds of these specific startup updates.
WorkManager's operational scheduler database is excluded from the user-data comparison.

A fresh target crash stops further controller connections. Failures retain the damaged
primary, snapshot, quarantine and backups for inspection; the script never clears app data
or automatically restores it. Missing-primary testing renames and retains the original
until successful verification. Raw backups can contain credentials and remain local under
ignored `build/`; reports include key names/types and hashes, never authentication values.

### Installed app proxy checks

The loopback fixture below forwards HTTP (including CONNECT tunnels) or SOCKS5 with a bounded
600 second lifetime and 30 second idle timeout. The current Settings UI has no proxy controls;
configure the existing proxy preferences through the normal backup/import flow described
below, using host `10.0.2.2` and the explicit port. Select a fresh uncached live track and
verify a destination/status row appears in the JSONL evidence. Rows contain only method,
host, port, status, and duration; payloads, full URLs, and credentials are never recorded.

```powershell
python scripts/local_test_proxy.py --mode http --port 8890 --output build/device-validation/proxy/http.jsonl
python scripts/local_test_proxy.py --mode socks --port 8891 --output build/device-validation/proxy/socks.jsonl
```

Run one mode at a time. Stop it with Ctrl+C, restart the same mode/port with `--deny`, and
retry a fresh uncached track: expect a recoverable playback error and a `denied` evidence
row. Restart without `--deny` and retry successfully. An unused port also tests an unavailable
endpoint. Restore the emulator's original proxy settings and stop the fixture afterward.
The installed-app check complements the instrumentation origin counter assertion that
failures never bypass the configured proxy.

On the isolated test AVD, pause playback, allow the transition save to finish, then open
Settings → Backup → Backup and save the `.backup` file into Downloads. Pull that export into
`build/` and preserve the original. It is a ZIP containing `settings.preferences_pb` and the
library database, plus optional downloaded data. The helper creates a new ZIP containing
only the settings entry; every other preference map entry is preserved byte-for-byte.

```powershell
python scripts/create_proxy_backup.py --backup build/device-validation/release-baseline.backup --mode http --host 10.0.2.2 --port 8890 --output build/device-validation/release-http.backup
python scripts/create_proxy_backup.py --backup build/device-validation/release-baseline.backup --mode socks --host 10.0.2.2 --port 8891 --output build/device-validation/release-socks.backup
python scripts/create_proxy_backup.py --backup build/device-validation/release-baseline.backup --mode disabled --output build/device-validation/release-proxy-disabled.backup
```

Push the generated file to the same AVD's Downloads, then select it through Settings → Backup
→ Restore Your Data. The existing restore implementation processes ZIP entries independently:
it replaces settings, while database and download files are touched only when their entries
are present. It restarts and exits the process, discarding DataStore's loaded settings cache.
Export once after restart to verify the intended proxy keys persisted; an in-flight save
before process exit could otherwise overwrite the imported settings. Enabled modes set the
existing `using_proxy` string to `TRUE`, `proxy_type` to `http`/`socks`, `proxy_host` to the
host string, and `proxy_port` to an integer. Disabled mode changes only `using_proxy` to
`FALSE`. Keep these test exports local under `build/`; never use another user's backup.

## PCM crossfade checks

Install Python `grpcio` and `grpcio-tools` into `build/device-tools`, and make NumPy available
to Python. The capture script generates bindings from the installed emulator's own proto.
Set and verify the emulator music volume with volume-key events before recording; some API 36
images accept `cmd media_session volume --set` without applying it. Pause other audio sources.

Start capture in one terminal, then a single fixture test in another:

```powershell
python scripts/capture_emulator_audio.py --port 8554 --seconds 30 --output build/device-validation/audio/normal-cached.wav
python scripts/device_validation.py --serial emulator-5554 --api 36 instrumentation --class 'com.sonique.media3.PlaybackDeviceTest#normalCachedCrossfadeWithOriginOffline'
python scripts/analyze_crossfade_audio.py build/device-validation/audio/normal-cached.wav
```

Repeat for `djCachedCrossfadeWithOriginOffline`, `normalLiveCrossfade`, and `djLiveCrossfade`.
The two continuous 330/660 Hz fixtures start near their transition before audio preparation.
The analyzer trims only leading/trailing silence, requires both tones and at least 500 ms
overlap, rejects clipping, and rejects internal silence over 100 ms at 10 ms resolution.
The separate pause/seek test permits deliberate transport interruptions. A controlled HTTP
fixture is not a live-provider check; record both separately in the validation document.

The wrapper below captures and checks all four fixture transitions sequentially. It requires
the explicit emulator/API/gRPC mapping, waits for capture to open before starting the test,
and stops its own capture subprocess on failure. Use a fresh output directory for each run
to preserve previous recordings. Run one audio matrix at a time so other audio or emulator
load does not interfere with the measurements.

```powershell
python scripts/validate_crossfade_audio.py --serial emulator-5554 --api 36 --grpc-port 8554 --output build/device-validation/audio-final-api36
python scripts/validate_crossfade_audio.py --serial emulator-5556 --api 26 --grpc-port 8556 --output build/device-validation/audio-final-api26
```

Use `--scenario normal-cached` (or `dj-cached`, `normal-http`, `dj-http`) to repeat only an
affected case. Each scenario retains its WAV, capture/analysis logs, instrumentation output,
packet metadata, and JSON measurements. The wrapper accepts evidence paths only under `build/`.

## Listen Together

In the two test apps, create a temporary room and approve only the other test client. Start
with a queue containing at least two live tracks. The runner controls no other room/client.
Position capture timestamps are calibrated to the host's monotonic clock. API 36 uses five
millisecond clock samples; API 26 uses three to five second rollovers because its date command
lacks millisecond support. Each playing check projects both captured positions to one common
timestamp and requires measured drift plus calibration uncertainty to stay within 750 ms.
Raw packet receipt timestamps remain in the evidence. The runner refreshes stale calibration
and rejects inconsistent clocks instead of treating transport delay as playback drift.

On API 26, Gboard can cover a room-code field whose accessibility bounds still appear in the
UI dump. Hide the keyboard before tapping another field, then inspect a fresh screenshot to
verify that the target bounds are visible.

```powershell
python scripts/validate_listen_together.py --host-serial emulator-5554 --guest-serial emulator-5556 --package com.sonique.app.dev --reconnect --output build/device-validation/room
```

Verify late joining, queue changes, and crossfade suppression/restoration in the app and
captured logs as well. Disconnect both clients afterward.

Before each playing-state measurement, the runner waits up to 60 seconds for both clients
to play the same track, then allows eight seconds for stabilization. Buffering samples are
retained as readiness evidence and never counted as stabilized drift measurements.
Paused checks require both actual playback and play intent to be false, so buffering cannot
satisfy a pause assertion. Guest-local pause also requires the host to keep playing.

## Android Auto and cleanup

Follow [Google's DHU workflow](https://developer.android.com/training/cars/testing/dhu): a
fully installed Android Auto app, developer mode/head-unit server, `adb -s SERIAL forward
tcp:5277 tcp:5277`, then DHU `--adb=127.0.0.1:5277`. A TCP tunnel or generic media controller
connection is not a DHU pass. Record any account/setup blocker precisely.

Disconnect rooms, close DHU, remove the specific ADB forward, and stop only the test emulators
with `adb -s SERIAL emu kill`. Fixture proxies close themselves in test teardown. Keep the
WAVs, JSON reports, logs, screenshots, and locally signed APK under `build/` for review.
