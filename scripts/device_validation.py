"""Bounded Android smoke runner. Every adb operation requires an explicit serial.

Examples:
  python scripts/device_validation.py --serial emulator-5554 --api 36 cold-start --apk path.apk --package com.sonique.app.dev
  python scripts/device_validation.py --serial emulator-5554 --api 36 transport --package com.sonique.app.dev
  python scripts/device_validation.py --serial emulator-5556 --api 26 instrumentation --apk tests.apk
"""
import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import threading
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.environ.get("ANDROID_HOME", Path.home() / "AppData/Local/Android/Sdk"))


def utc_now():
    return dt.datetime.now(dt.timezone.utc).isoformat()


def error_details(error):
    return {"error": str(error), "errorType": type(error).__name__}


def observation_seconds(value):
    seconds = int(value)
    if not 3 <= seconds <= 120:
        raise argparse.ArgumentTypeError("Observation must be between 3 and 120 seconds")
    return seconds


def write_report(path, report):
    """Preserve the scenario's original failure if writing diagnostics also fails."""
    try:
        Path(path).write_text(json.dumps(report, indent=2), encoding="utf-8")
    except OSError as error:
        print(f"Unable to write validation report {path}: {error}", file=sys.stderr)
        return False
    return True


def fresh_anr_events(before, after, package, process_ids):
    previous = set(before.splitlines())
    current_ids = {str(pid) for pid in process_ids}
    events = []
    for line in after.splitlines():
        if line in previous:
            continue
        # am_anr payload: [userId,pid,processName,flags,reason]. Match the
        # launched process rather than system_server's PID in logcat's prefix.
        match = re.search(r"\bam_anr\s*:\s*\[\s*\d+\s*,\s*(\d+)\s*,\s*([^,\]]+)\s*,", line)
        if match and match[1] in current_ids and match[2].strip() == package:
            events.append(line)
    return events


def paused_player_ready(sample, media_id):
    return (isinstance(media_id, str) and bool(media_id.strip()) and
            sample.get("mediaId") == media_id and sample.get("state") == 3 and
            sample.get("isPlaying") is False and sample.get("playWhenReady") is False and
            sample.get("error") is None)


def assert_restored_position(before, restored):
    assert before["mediaId"] == restored["mediaId"], {"before": before, "restored": restored}
    assert abs(restored["positionMs"]-before["positionMs"]) <= 2500, {"before": before, "restored": restored}


class Device:
    def __init__(self, serial, output=None):
        if not serial:
            raise ValueError("An explicit adb serial is required")
        self.serial = serial
        self.output = Path(output or ROOT / "build/device-validation" / serial)
        self.output.mkdir(parents=True, exist_ok=True)
        self.adb_path = SDK / "platform-tools/adb.exe"

    def adb(self, *args, timeout=30):
        result = subprocess.run([str(self.adb_path), "-s", self.serial, *map(str, args)],
                                capture_output=True, timeout=timeout)
        output = result.stdout.decode("utf-8", errors="replace").replace("\r", "")
        if result.returncode:
            raise RuntimeError(f"adb {args[0]} failed ({result.returncode}): "
                               f"{output}{result.stderr.decode(errors='replace')}")
        return output

    def shell(self, *args, timeout=30):
        return self.adb("shell", *args, timeout=timeout)

    def wait(self, predicate, seconds=30, description="condition"):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            result = predicate()
            if result:
                return result
            time.sleep(0.5)
        raise TimeoutError(f"{self.serial}: timed out waiting for {description}")

    def boot(self, api):
        deadline = time.monotonic() + 180
        self.adb("wait-for-device", timeout=90)
        def ready():
            try:
                return self.shell("getprop", "sys.boot_completed").strip() == "1"
            except RuntimeError:
                return False  # ADB may reconnect while the explicitly selected AVD boots.
        self.wait(ready, max(1, deadline - time.monotonic()), "boot")
        actual = int(self.shell("getprop", "ro.build.version.sdk").strip())
        if actual != api:
            raise AssertionError(f"Expected API {api}, found {actual}")
        return {"api": actual, "fingerprint": self.shell("getprop", "ro.build.fingerprint").strip()}

    def install(self, apk):
        result = self.adb("install", "-r", "-t", str(Path(apk).resolve()), timeout=180)
        if "Success" not in result:
            raise AssertionError(result)

    def identity(self, package=None):
        result = {"serial": self.serial,
                  "api": int(self.shell("getprop", "ro.build.version.sdk", timeout=10).strip()),
                  "fingerprint": self.shell("getprop", "ro.build.fingerprint", timeout=10).strip()}
        if package:
            text = self.shell("dumpsys", "package", package, timeout=15)
            version_code = re.search(r"\bversionCode=(\d+)", text)
            version_name = re.search(r"\bversionName=([^\s]+)", text)
            code_path = re.search(r"\bcodePath=([^\n]+)", text)
            result["package"] = {"name": package,
                                 "versionCode": int(version_code[1]) if version_code else None,
                                 "versionName": version_name[1] if version_name else None,
                                 "codePath": code_path[1].strip() if code_path else None}
        return result

    def diagnostic(self, name, *args, timeout=15):
        """Return a warning instead of replacing an earlier scenario failure."""
        try:
            text = self.adb(*args, timeout=timeout)
            (self.output / name).write_text(text, encoding="utf-8")
        except Exception as error:
            return {"file": name, **error_details(error)}
        return None

    def ui(self):
        result = self.shell("uiautomator", "dump", "/sdcard/sonique-validation.xml", timeout=45)
        if "dumped to" not in result:
            raise RuntimeError(f"Fresh UI dump failed: {result}")
        text = self.adb("exec-out", "cat", "/sdcard/sonique-validation.xml")
        (self.output / "ui.xml").write_text(text, encoding="utf-8")
        return ET.fromstring(text)

    def tap_text(self, text):
        tree = self.ui()
        nodes = [n for n in tree.iter("node") if n.get("text") == text]
        if not nodes:
            nodes = [n for n in tree.iter("node") if n.get("content-desc") == text]
        if len(nodes) != 1:
            raise AssertionError(f"Expected one visible node {text!r}, found {len(nodes)}")
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", nodes[0].get("bounds")))
        self.shell("input", "tap", (x1+x2)//2, (y1+y2)//2)

    def session(self, package):
        try:
            raw = self.shell("dumpsys", "media_session")
        except RuntimeError as error:
            (self.output / "session-pending.log").write_text(str(error), encoding="utf-8")
            return None
        (self.output / "media-session.txt").write_text(raw, encoding="utf-8")
        marker = f"package={package}\n"
        start = raw.find(marker)
        if start < 0:
            return None
        text = raw[start:]
        next_package = text.find("package=", len(marker))
        if next_package >= 0:
            text = text[:next_package]
        match = re.search(r"state=PlaybackState \{state=(?:([A-Z_]+)\()?(\d+)\)?, position=(\d+).*?updated=(\d+).*?error=([^}]+)", text, re.S)
        if not match:
            return None
        name = match[1] or {0: "NONE", 1: "STOPPED", 2: "PAUSED", 3: "PLAYING", 6: "BUFFERING", 7: "ERROR"}.get(int(match[2]), "UNKNOWN")
        metadata = re.search(r"metadata.*description=([^\n]+)", text)
        return dict(state=name, position=int(match[3]), updated=int(match[4]), error=match[5].strip(),
                    description=metadata[1] if metadata else None)

    def cold_start(self, package, observation_seconds=3):
        if not 3 <= observation_seconds <= 120:
            raise ValueError("Cold-start observation must be between 3 and 120 seconds")
        events_before = self.adb("logcat", "-b", "events", "-d", "-v", "epoch", "-s", "am_anr", timeout=15)
        (self.output / "anr-events-before.log").write_text(events_before, encoding="utf-8")
        last_anr_before = self.shell("dumpsys", "activity", "lastanr", timeout=15)
        (self.output / "last-anr-before.txt").write_text(last_anr_before, encoding="utf-8")
        process_ids = set()
        self.shell("am", "force-stop", package)
        try:
            self.adb("logcat", "-c")
        except RuntimeError as error:
            # Some API 26 images refuse buffer clearing. Keep the diagnostic and
            # inspect only the newly launched process rather than treating this as an app failure.
            (self.output / "logcat-clear-warning.log").write_text(str(error), encoding="utf-8")
        try:
            start = self.shell("am", "start", "-W", "-n", f"{package}/com.sonique.app.MainActivity", timeout=60)
            (self.output / "launch.txt").write_text(start, encoding="utf-8")
            process_ids.update(self.shell("pidof", package).split())
            if "Status: ok" not in start:
                raise AssertionError(start)
            session = self.wait(lambda: self.session(package), 45, "media session")
            time.sleep(observation_seconds)
            pid = self.shell("pidof", package).strip()
            process_ids.update(pid.split())
            if not pid:
                raise AssertionError("App exited during cold start")
            log = self.adb("logcat", "-d", "--pid=" + pid, "-v", "brief", "-s", "AndroidRuntime", "CustomActivityOnCrash")
            (self.output / "cold-start.log").write_text(start + "\n" + log, encoding="utf-8")
            if "FATAL EXCEPTION" in log or "App has crashed" in log:
                raise AssertionError("App crash during cold start; see cold-start.log")
            anr = self.shell("dumpsys", "activity", "lastanr")
            (self.output / "last-anr.txt").write_text(anr, encoding="utf-8")
            current_anr = (anr != last_anr_before and
                           re.search(rf"\bANR in {re.escape(package)}(?:\s|\(|$)", anr) and
                           any(re.search(rf"\bPID:\s*{process_id}(?:\D|$)", anr) for process_id in process_ids))
            if current_anr:
                raise AssertionError("App ANR recorded for this launch; see last-anr.txt")
            if session["error"] != "null":
                raise AssertionError(session)
            return session
        finally:
            original_error = sys.exc_info()[1]
            if original_error is not None:
                warnings = []
                for name, args in [
                    ("failed-launch-system.log", ("logcat", "-d", "-v", "threadtime", "-s", "ActivityManager", "ActivityTaskManager", "AndroidRuntime")),
                    ("failed-launch-activities.txt", ("shell", "dumpsys", "activity", "activities")),
                ]:
                    warning = self.diagnostic(name, *args)
                    if warning:
                        warnings.append(warning)
                if warnings:
                    write_report(self.output / "launch-diagnostic-errors.json", warnings)
            try:
                # Keep collecting on a launch/session timeout, without hiding its original error.
                pid_warning = None
                try:
                    process_ids.update(self.shell("pidof", package, timeout=10).split())
                except Exception as error:
                    pid_warning = error_details(error)
                events_after = self.adb("logcat", "-b", "events", "-d", "-v", "epoch", "-s", "am_anr", timeout=15)
                (self.output / "anr-events-after.log").write_text(events_after, encoding="utf-8")
                events = fresh_anr_events(events_before, events_after, package, process_ids)
                write_report(self.output / "cold-start-anr.json",
                             {"package": package, "processIds": sorted(process_ids), "freshEvents": events,
                              "observationSeconds": observation_seconds, "pidDiagnosticError": pid_warning})
                if events:
                    message = "App ANR recorded for this launch; see anr-events-after.log and cold-start-anr.json"
                    if original_error is None:
                        raise AssertionError(message)
                    print(message, file=sys.stderr)
            except Exception as error:
                if original_error is None:
                    raise
                write_report(self.output / "anr-diagnostic-error.json", error_details(error))

    def transport(self, package):
        states = []
        for action, expected in [("play", "PLAYING"), ("pause", "PAUSED")]:
            # Media key events also work on API 26, whose media_session has no cmd implementation.
            self.shell("input", "keyevent", {"play": 126, "pause": 127}[action])
            state = self.wait(lambda: (s if (s := self.session(package)) and s["state"] == expected else None),
                              20, expected)
            if state["error"] != "null":
                raise AssertionError(state)
            states.append(state)
        return states

    def recreate_service(self, package):
        component = f"{package}/com.sonique.media3.service.SimpleMediaService"
        pattern = rf"ServiceRecord\{{([0-9a-f]+)\s+u\d+\s+{re.escape(component)}(?:\s[^}}]*)?\}}"
        def service_record(phase):
            raw = self.shell("dumpsys", "activity", "services", package)
            (self.output / f"service-{phase}.txt").write_text(raw, encoding="utf-8")
            match = re.search(pattern, raw)
            return match[1] if match else None
        self.shell("am", "start", "-n", f"{package}/com.sonique.app.MainActivity")
        self.probe(package, "pause")
        before = self.probe(package)
        pid = self.shell("pidof", package).strip()
        before_record = self.wait(lambda: service_record("before"), 10, "activity-bound service")
        self.shell("input", "keyevent", 3)  # Activity.onStop unbinds the activity's service connection.
        time.sleep(2)
        try:
            self.shell("am", "stopservice", "-n", component)
        except RuntimeError as error:
            # am can return 1 for a successful stop request.
            if "Service stopped" not in str(error):
                raise
        self.wait(lambda: service_record("stopped") is None, 10, "service destruction")
        after = self.probe(package)
        assert self.shell("pidof", package).strip() == pid, "Process died; this was not service-only recreation"
        assert after["mediaId"] == before["mediaId"] and abs(after["positionMs"]-before["positionMs"]) < 2500
        assert after["error"] is None
        self.shell("am", "start", "-n", f"{package}/com.sonique.app.MainActivity")
        after_record = self.wait(lambda: service_record("after"), 10, "recreated activity-bound service")
        assert after_record != before_record, "Original service instance survived the stop request"
        self.diagnostic("service-lifecycle.log", "logcat", "-d", "-s", "Service")
        return {"before": before, "after": after, "pid": pid,
                "beforeServiceRecord": before_record, "afterServiceRecord": after_record}

    def probe(self, package, command="inspect", timeout=60, **values):
        if not 0 < timeout <= 60:
            raise ValueError("Session probe timeout must be positive and at most sixty seconds")
        args = ["am", "instrument", "-w", "-r", "-e", "class", "com.sonique.media3.AppSessionProbe",
                "-e", "targetPackage", package, "-e", "command", command]
        for key, value in values.items():
            args += ["-e", key, str(value)]
        args += ["com.sonique.media3.test/androidx.test.runner.AndroidJUnitRunner"]
        # Timestamp the status as it arrives, not after instrumentation teardown. The two
        # emulators need not have matching wall clocks for common-time drift comparisons.
        process = subprocess.Popen([str(self.adb_path), "-s", self.serial, "shell", *args],
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8")
        lines, samples, reader_errors = [], [], []
        def read():
            try:
                for line in process.stdout:
                    received = time.time() * 1000
                    lines.append(line)
                    match = re.search(r"SONIQUE_SESSION_PROBE=(\{[^\n]+\})", line)
                    if match:
                        sample = json.loads(match[1])
                        sample["hostReceivedMs"] = received
                        samples.append(sample)
            except Exception as error:
                reader_errors.append(error_details(error))
        reader = threading.Thread(target=read, daemon=True)
        reader.start()
        timed_out = False
        try:
            process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
        finally:
            if process.poll() is None:
                try:
                    process.kill()
                    process.wait(timeout=5)
                except Exception as error:
                    reader_errors.append({"phase": "process cleanup", **error_details(error)})
            reader.join(timeout=5)
            try:
                (self.output / "session-probe.txt").write_text("".join(lines), encoding="utf-8")
                if reader_errors:
                    write_report(self.output / "session-probe-errors.json", reader_errors)
            except OSError as error:
                print(f"Unable to write session probe diagnostics: {error}", file=sys.stderr)
        if timed_out:
            raise TimeoutError(f"{self.serial}: session probe exceeded {timeout:g} seconds; see session-probe.txt")
        if reader_errors:
            raise AssertionError(f"Session probe output/cleanup failed: {reader_errors}; see session-probe.txt")
        if process.returncode or not samples or not re.search(r"OK \(1 test\)", "".join(lines)):
            raise AssertionError("Session probe failed; see session-probe.txt")
        return samples[-1]

    def instrumentation(self, test_class=None):
        args = ["am", "instrument", "-w", "-r"]
        if test_class:
            args += ["-e", "class", test_class]
        args += ["com.sonique.media3.test/androidx.test.runner.AndroidJUnitRunner"]
        try:
            text = self.shell(*args, timeout=300)
        except subprocess.TimeoutExpired as error:
            text = error.stdout or b""
            if isinstance(text, bytes):
                text = text.decode("utf-8", errors="replace")
            try:
                (self.output / "instrumentation.txt").write_text(text, encoding="utf-8")
            except OSError as write_error:
                print(f"Unable to write instrumentation output: {write_error}", file=sys.stderr)
            raise TimeoutError(f"{self.serial}: instrumentation exceeded 300 seconds; see instrumentation.txt") from error
        (self.output / "instrumentation.txt").write_text(text, encoding="utf-8")
        if not re.search(r"OK \(\d+ tests?\)", text) or "FAILURES!!!" in text or "Process crashed" in text:
            raise AssertionError("Instrumentation failed; see instrumentation.txt")
        return re.search(r"OK \((\d+) tests?\)", text)[1]

    def offline_restore(self, package):
        readiness = {}
        def wait_for_paused_ready(phase, media_id=None):
            evidence = {"status": "waiting", "expectedMediaId": media_id, "samples": []}
            readiness[phase] = evidence
            deadline = time.monotonic()+30
            try:
                while time.monotonic() < deadline:
                    remaining = deadline-time.monotonic()
                    if remaining <= 0:
                        break
                    sample = self.probe(package, timeout=min(15, remaining))
                    evidence["samples"].append(sample)
                    if media_id is None and isinstance(sample.get("mediaId"), str) and sample["mediaId"].strip():
                        media_id = sample["mediaId"]
                        evidence["expectedMediaId"] = media_id
                    if sample.get("error") is not None:
                        raise AssertionError({"phase": phase, "playerError": sample})
                    if paused_player_ready(sample, media_id):
                        evidence["status"] = "ready"
                        return sample
                    write_report(self.output / "offline-restore-readiness.json", readiness)
                    remaining = deadline-time.monotonic()
                    if remaining > 0:
                        time.sleep(min(0.5, remaining))
                raise TimeoutError(f"{phase}: expected paused READY player did not become available within thirty seconds")
            except Exception as error:
                evidence.update(status="failed", **error_details(error))
                raise
            finally:
                write_report(self.output / "offline-restore-readiness.json", readiness)

        if self.shell("getprop", "ro.build.version.sdk").strip() == "26":
            # This official API 26 userdebug image kills non-root svc commands (137).
            # Limit privileged network control to explicitly selected disposable emulators.
            if not self.serial.startswith("emulator-") or self.shell("getprop", "ro.debuggable").strip() != "1":
                raise RuntimeError("API 26 offline automation requires an isolated userdebug emulator")
            self.adb("root")
            self.adb("wait-for-device", timeout=30)
        self.shell("input", "keyevent", 127)
        before = self.wait(lambda: (s if (s := self.session(package)) and s["state"] == "PAUSED" else None), 20, "pause before restart")
        before_probe = wait_for_paused_ready("beforeRestart")
        time.sleep(2)  # Allow the ordinary asynchronous transition save to finish.
        try:
            self.shell("svc", "wifi", "disable")
            self.shell("svc", "data", "disable")
            self.cold_start(package)
            restored_probe = wait_for_paused_ready("afterRestart", before_probe["mediaId"])
            restored = self.wait(lambda: (s if (s := self.session(package)) and s["state"] == "PAUSED" else None), 30, "saved queue restoration")
            if restored["description"] != before["description"]:
                raise AssertionError({"before": before, "restored": restored})
            # Readiness never depends on the expected position: a READY player at the
            # wrong position must fail this assertion rather than be waited past.
            assert_restored_position(before_probe, restored_probe)
            # A restored paused session has not acquired the global media-key target yet.
            # Address the service explicitly, just like an external media controller.
            self.probe(package, "play")
            playing = self.wait(lambda: (s if (s := self.session(package)) and s["state"] == "PLAYING" else None), 25, "offline playback")
            time.sleep(3)
            self.shell("input", "keyevent", 127)
            after = self.wait(lambda: (s if (s := self.session(package)) and s["state"] == "PAUSED" else None), 20, "offline pause")
            assert after["error"] == "null" and after["position"] > restored_probe["positionMs"] + 1000, after
            return {"before": before, "restored": restored, "beforeProbe": before_probe,
                    "restoredProbe": restored_probe, "readiness": readiness, "playing": playing, "after": after}
        finally:
            original_error = sys.exc_info()[1]
            restore_errors = []
            for network in ["wifi", "data"]:
                try:
                    self.shell("svc", network, "enable")
                except Exception as error:
                    restore_errors.append({"network": network, **error_details(error)})
            if restore_errors:
                write_report(self.output / "network-restore-errors.json", restore_errors)
                print(f"Network restoration failed: {restore_errors}", file=sys.stderr)
                if original_error is None:
                    raise RuntimeError(f"Network restoration failed: {restore_errors}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--api", required=True, type=int, choices=[26, 36])
    parser.add_argument("--output")
    sub = parser.add_subparsers(dest="mode", required=True)
    cold = sub.add_parser("cold-start")
    cold.add_argument("--apk")
    cold.add_argument("--package", required=True)
    cold.add_argument("--observe-seconds", type=observation_seconds, default=3,
                      help="Observe after session creation for 3..120 seconds (default: 3)")
    transport = sub.add_parser("transport")
    transport.add_argument("--package", required=True)
    offline = sub.add_parser("offline-restore", help="Requires a downloaded, already prepared track; uses isolated test devices")
    offline.add_argument("--package", required=True)
    lifecycle = sub.add_parser("recreate-service")
    lifecycle.add_argument("--package", required=True)
    tests = sub.add_parser("instrumentation")
    tests.add_argument("--apk")
    tests.add_argument("--class", dest="test_class")
    probe = sub.add_parser("probe")
    probe.add_argument("--package", required=True)
    probe.add_argument("--command", default="inspect")
    probe.add_argument("--position-ms", type=int)
    args = parser.parse_args()
    device = Device(args.serial, args.output)
    started = time.monotonic()
    package = getattr(args, "package", None)
    report = {"serial": args.serial, "mode": args.mode, "started": utc_now(),
              "package": package, "status": "running"}
    try:
        report.update(device.boot(args.api))
        if getattr(args, "apk", None):
            apk = Path(args.apk).resolve()
            report["apk"] = {"path": str(apk), "sha256": hashlib.sha256(apk.read_bytes()).hexdigest()}
            device.install(args.apk)
        report["identity"] = device.identity(package)
        if args.mode == "cold-start":
            report["observationSeconds"] = args.observe_seconds
            report["result"] = device.cold_start(args.package, args.observe_seconds)
        elif args.mode == "transport":
            report["result"] = device.transport(args.package)
        elif args.mode == "offline-restore":
            report["result"] = device.offline_restore(args.package)
        elif args.mode == "recreate-service":
            report["result"] = device.recreate_service(args.package)
        elif args.mode == "probe":
            report["result"] = device.probe(args.package, args.command,
                **({"positionMs": args.position_ms} if args.position_ms is not None else {}))
        else:
            report["result"] = device.instrumentation(args.test_class)
        report["status"] = "passed"
    except Exception as error:
        report.update(status="failed", **error_details(error))
        raise
    finally:
        report.update(finished=utc_now(), elapsedSeconds=round(time.monotonic()-started, 3))
        # Write the outcome before optional diagnostics, then append any diagnostic failures.
        report_path = device.output / f"{args.mode}-result.json"
        write_report(report_path, report)
        if report["status"] == "failed":
            warning = device.diagnostic("failure-logcat.txt", "logcat", "-d", "-v", "brief", "-t", "1000")
            if warning:
                report.setdefault("diagnosticErrors", []).append(warning)
            write_report(report_path, report)
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
