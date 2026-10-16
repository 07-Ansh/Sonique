"""Validate a room containing only the explicitly selected, already joined test clients.

Create/approve the temporary room in Sonique first. This runner never discovers or joins rooms.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import sys
import time
from device_validation import Device, error_details, utc_now, write_report


class ClockCalibrationError(RuntimeError):
    pass


class RoomReadinessError(RuntimeError):
    def __init__(self, message, evidence):
        super().__init__(message)
        self.readiness = evidence


def assert_paused(samples):
    assert samples and all(not sample["isPlaying"] and not sample["playWhenReady"] for sample in samples), samples


def assert_guest_local_pause(samples):
    assert len(samples) == 2, samples
    assert samples[0]["isPlaying"] and samples[0]["playWhenReady"], samples
    assert_paused([samples[1]])


def room_playback_ready(samples):
    media_id = samples[0].get("mediaId") if len(samples) == 2 else None
    return (isinstance(media_id, str) and bool(media_id.strip()) and
            media_id == samples[1].get("mediaId") and
            all(sample.get("isPlaying") and sample.get("error") is None for sample in samples))


def readiness_probe(device, package, timeout):
    raw = device.adb("shell", "am", "instrument", "-w", "-r", "-e", "class",
                     "com.sonique.media3.AppSessionProbe", "-e", "targetPackage", package,
                     "-e", "command", "inspect",
                     "com.sonique.media3.test/androidx.test.runner.AndroidJUnitRunner", timeout=timeout)
    match = re.search(r"SONIQUE_SESSION_PROBE=(\{[^\n]+\})", raw)
    if match is None or not re.search(r"OK \(1 test\)", raw):
        raise RuntimeError(f"Readiness probe did not complete successfully: {raw}")
    return {**json.loads(match[1]), "rawOutput": raw}


def wait_for_room_playback(host, guest, package, seconds=60, on_sample=None):
    if not 1 <= seconds <= 120:
        raise ValueError("Room readiness wait must be between one and 120 seconds")
    started = time.monotonic()
    deadline = started+seconds
    evidence = {"status": "waiting", "timeoutSeconds": seconds, "attempts": []}
    while time.monotonic() < deadline:
        timeout = min(15, deadline-time.monotonic())
        if timeout <= 0:
            break
        try:
            with ThreadPoolExecutor(max_workers=2) as pool:
                samples = list(pool.map(lambda device: readiness_probe(device, package, timeout), [host, guest]))
            attempt = {"elapsedSeconds": round(time.monotonic()-started, 3), "samples": samples}
        except Exception as error:
            evidence.update(status="failed", elapsedSeconds=round(time.monotonic()-started, 3), **error_details(error))
            if on_sample:
                on_sample(evidence)
            raise RoomReadinessError("Room readiness session probe failed", evidence) from error
        evidence["attempts"].append(attempt)
        evidence["elapsedSeconds"] = attempt["elapsedSeconds"]
        if any(sample.get("error") is not None for sample in samples):
            evidence["status"] = "failed"
            if on_sample:
                on_sample(evidence)
            raise RoomReadinessError("A room client reported a playback error before readiness", evidence)
        if room_playback_ready(samples):
            evidence["status"] = "ready"
            if on_sample:
                on_sample(evidence)
            return evidence
        if on_sample:
            on_sample(evidence)
        remaining = deadline-time.monotonic()
        if remaining > 0:
            time.sleep(min(1, remaining))
    evidence.update(status="timed_out", elapsedSeconds=round(time.monotonic()-started, 3))
    if on_sample:
        on_sample(evidence)
    raise RoomReadinessError("Room clients did not play the same track within the readiness deadline", evidence)


def clock_read(device, format, timeout=2):
    sent = time.monotonic() * 1000
    raw = device.adb("exec-out", "date", format, timeout=timeout).strip()
    received = time.monotonic() * 1000
    return {"raw": raw, "sentHostMonotonicMs": sent, "receivedHostMonotonicMs": received}


def calibration_sample(device_epoch_ms, sent, received):
    assert received >= sent
    return {"deviceEpochMs": device_epoch_ms, "sentHostMonotonicMs": sent,
            "receivedHostMonotonicMs": received, "roundTripMs": received-sent,
            "offsetToHostMonotonicMs": (sent+received)/2-device_epoch_ms,
            "uncertaintyMs": (received-sent)/2+1}


def select_calibration(samples, method):
    lower = max(sample["offsetToHostMonotonicMs"]-sample["uncertaintyMs"] for sample in samples)
    upper = min(sample["offsetToHostMonotonicMs"]+sample["uncertaintyMs"] for sample in samples)
    if lower > upper:
        raise ClockCalibrationError("Device clock changed during calibration")
    best = min(samples, key=lambda sample: sample["uncertaintyMs"])
    return {**best, "method": method, "samples": samples}


def calibrate_clock(device):
    first = clock_read(device, "+%s%3N")
    if re.fullmatch(r"\d{13}", first["raw"]):
        samples = [calibration_sample(int(first["raw"]), first["sentHostMonotonicMs"], first["receivedHostMonotonicMs"])]
        for _ in range(4):
            sample = clock_read(device, "+%s%3N")
            if not re.fullmatch(r"\d{13}", sample["raw"]):
                raise ClockCalibrationError(f"Device date stopped returning milliseconds: {sample['raw']!r}")
            samples.append(calibration_sample(int(sample["raw"]), sample["sentHostMonotonicMs"], sample["receivedHostMonotonicMs"]))
        return select_calibration(samples, "millisecond-midpoint")

    # API 26's toybox date has no %N. A second boundary is known exactly on the device
    # clock and lies between the preceding command's start and the following command's end.
    deadline = first["sentHostMonotonicMs"]/1000+8
    previous = None
    samples = []
    while len(samples) < 5 and time.monotonic() < deadline:
        remaining = deadline-time.monotonic()
        if remaining <= 0:
            break
        sample = clock_read(device, "+%s", timeout=min(2, remaining))
        if not re.fullmatch(r"\d{10,11}", sample["raw"]):
            raise ClockCalibrationError(f"Device date supports neither milliseconds nor seconds: {sample['raw']!r}")
        second = int(sample["raw"])
        if previous is not None:
            delta = second-int(previous["raw"])
            if delta < 0:
                raise ClockCalibrationError("Device clock moved backwards during calibration")
            if delta == 1:
                samples.append(calibration_sample(second*1000, previous["sentHostMonotonicMs"], sample["receivedHostMonotonicMs"]))
            # A busy emulator can skip multiple seconds between command captures. That
            # interval cannot identify one boundary; discard it and resume from this sample.
        previous = sample
    if len(samples) < 3:
        raise ClockCalibrationError(f"Only {len(samples)} second boundaries observed within eight seconds")
    return select_calibration(samples, "second-rollover")


def calibrate_clocks(host, guest):
    with ThreadPoolExecutor(max_workers=2) as pool:
        return list(pool.map(calibrate_clock, [host, guest]))


def measured_positions(samples, calibrations):
    assert len(samples) == len(calibrations) == 2
    assert samples[0]["mediaId"] == samples[1]["mediaId"], samples
    assert all(sample["error"] is None for sample in samples), samples
    captured = [sample["epochMs"]+clock["offsetToHostMonotonicMs"]
                for sample, clock in zip(samples, calibrations)]
    common = max(captured)
    projected = [sample["positionMs"]+(common-at)*sample["speed"] if sample["isPlaying"]
                 else sample["positionMs"] for sample, at in zip(samples, captured)]
    drift = abs(projected[0]-projected[1])
    maximum_speed = max(abs(sample["speed"]) if sample["isPlaying"] else 0 for sample in samples)
    uncertainty = maximum_speed*sum(clock["uncertaintyMs"] for clock in calibrations)
    return {"samples": samples, "clockCalibrations": calibrations,
            "capturedHostMonotonicMs": captured, "commonHostMonotonicMs": common,
            "projectedPositionsMs": projected, "driftMs": drift,
            "measurementUncertaintyMs": uncertainty, "driftUpperBoundMs": drift+uncertainty}


def positions(host, guest, package, calibrations=None):
    if calibrations is None or any(time.monotonic()*1000-clock["receivedHostMonotonicMs"] > 30_000 for clock in calibrations):
        calibrations = calibrate_clocks(host, guest)
    def probe(device):
        sent = time.monotonic()*1000
        sample = device.probe(package)
        sample["probeWindowHostMonotonicMs"] = [sent, time.monotonic()*1000]
        return sample
    for attempt in range(2):
        with ThreadPoolExecutor(max_workers=2) as pool:
            samples = list(pool.map(probe, [host, guest]))
        result = measured_positions(samples, calibrations)
        valid = all(sample["probeWindowHostMonotonicMs"][0]-clock["uncertaintyMs"] <= captured <=
                    sample["probeWindowHostMonotonicMs"][1]+clock["uncertaintyMs"]
                    for sample, clock, captured in zip(samples, calibrations, result["capturedHostMonotonicMs"]))
        if valid:
            return result
        if attempt == 0:
            calibrations = calibrate_clocks(host, guest)
    raise ClockCalibrationError("Position capture time falls outside its probe window after recalibration")


def collect_room_diagnostics(output, devices):
    errors = []
    for role, device in devices:
        try:
            log = device.adb("logcat", "-d", "-v", "brief", "-s", "ListenTogetherBridge",
                             "ListenTogetherClient", "ListenTogetherSession", timeout=15)
            (output / f"{role}-room.log").write_text(log, encoding="utf-8")
        except Exception as error:
            errors.append({"role": role, **error_details(error)})
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host-serial", required=True)
    parser.add_argument("--guest-serial", required=True)
    parser.add_argument("--package", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--reconnect", action="store_true", help="Toggle networking on the isolated guest emulator")
    args = parser.parse_args()
    assert args.host_serial != args.guest_serial
    args.output.mkdir(parents=True, exist_ok=True)
    host, guest = [Device(s, args.output / role) for s, role in
                   [(args.host_serial, "host"), (args.guest_serial, "guest")]]
    started = time.monotonic()
    report = {"host": args.host_serial, "guest": args.guest_serial, "package": args.package,
              "started": utc_now(), "status": "running", "toleranceMs": 750,
              "measurement": "Device capture times calibrated to host monotonic; acceptance includes uncertainty",
              "networkReconnectionRequested": args.reconnect, "checks": {}}
    checks = report["checks"]
    package = args.package
    def checkpoint():
        report["updated"] = utc_now()
        write_report(args.output / "result.json", report)
    def synchronized(label):
        def readiness_checkpoint(evidence):
            checks[f"{label}_readiness"] = evidence
            checkpoint()
        wait_for_room_playback(host, guest, package, on_sample=readiness_checkpoint)
        time.sleep(8)
        calibrations = calibrate_clocks(host, guest)
        results = []
        for _ in range(3):
            result = positions(host, guest, package, calibrations)
            results.append(result)
            checks[label] = results
            checkpoint()
            assert all(s["isPlaying"] for s in result["samples"]), result
            assert result["driftUpperBoundMs"] <= 750, result
            time.sleep(2)
        print(f"{label}: max drift {max(r['driftMs'] for r in results):.0f} ms; "
              f"upper bound {max(r['driftUpperBoundMs'] for r in results):.0f} ms", flush=True)
    try:
        checkpoint()
        report["devices"] = {"host": host.identity(package), "guest": guest.identity(package)}
        checkpoint()
        host.probe(package, "pause")
        time.sleep(2)
        checks["host_pause"] = positions(host, guest, package)
        checkpoint()
        assert_paused(checks["host_pause"]["samples"])
        host.probe(package, "seek", positionMs=30_000)
        time.sleep(2)
        checks["paused_seek"] = positions(host, guest, package)
        checkpoint()
        assert_paused(checks["paused_seek"]["samples"])
        assert all(abs(s["positionMs"]-30_000) <= 750 for s in checks["paused_seek"]["samples"])
        host.probe(package, "play")
        synchronized("host_play")
        guest.probe(package, "pause")
        time.sleep(3)
        checks["guest_local_pause"] = positions(host, guest, package)
        checkpoint()
        assert_guest_local_pause(checks["guest_local_pause"]["samples"])
        guest.probe(package, "play")
        synchronized("guest_resume")
        previous = host.probe(package)["mediaId"]
        host.probe(package, "next")
        synchronized("host_next")
        assert checks["host_next"][-1]["samples"][0]["mediaId"] != previous
        if args.reconnect:
            assert args.guest_serial.startswith("emulator-"), "Network toggles are limited to isolated emulators"
            if guest.shell("getprop", "ro.build.version.sdk").strip() == "26":
                guest.adb("root")
                guest.adb("wait-for-device")
            handshakes = guest.adb("logcat", "-d", "-s", "ListenTogetherClient").count("Handshake complete")
            try:
                guest.shell("svc", "wifi", "disable")
                guest.shell("svc", "data", "disable")
                # Longer than a ping interval, so this exercises socket recovery.
                time.sleep(20)
            finally:
                original_error = sys.exc_info()[1]
                restore_errors = []
                for network in ["wifi", "data"]:
                    try:
                        guest.shell("svc", network, "enable")
                    except Exception as error:
                        restore_errors.append({"network": network, **error_details(error)})
                if restore_errors:
                    report["networkRestoreErrors"] = restore_errors
                    checkpoint()
                    if original_error is None:
                        raise RuntimeError(f"Guest network restoration failed: {restore_errors}")
            guest.wait(lambda: guest.adb("logcat", "-d", "-s", "ListenTogetherClient").count("Handshake complete") > handshakes,
                       60, "new room socket handshake")
            host.probe(package, "seek", positionMs=45_000)
            synchronized("network_reconnection")
        report["status"] = "passed"
    except Exception as error:
        report.update(status="failed", **error_details(error))
        raise
    finally:
        report.update(finished=utc_now(), elapsedSeconds=round(time.monotonic()-started, 3))
        # A failed/timeout adb diagnostic must not hide the scenario result or its exception.
        checkpoint()
        errors = collect_room_diagnostics(args.output, [("host", host), ("guest", guest)])
        if errors:
            report["diagnosticErrors"] = errors
        checkpoint()
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
