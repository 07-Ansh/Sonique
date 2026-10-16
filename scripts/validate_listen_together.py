"""Validate a room containing only the explicitly selected, already joined test clients.

Create/approve the temporary room in Sonique first. This runner never discovers or joins rooms.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import sys
import time
from device_validation import Device, error_details, utc_now, write_report


def positions(host, guest, package):
    with ThreadPoolExecutor(max_workers=2) as pool:
        samples = list(pool.map(lambda d: d.probe(package), [host, guest]))
    assert samples[0]["mediaId"] == samples[1]["mediaId"], samples
    assert all(s["error"] is None for s in samples), samples
    common = max(s["hostReceivedMs"] for s in samples)
    projected = [s["positionMs"] + (common-s["hostReceivedMs"])*s["speed"] if s["isPlaying"]
                 else s["positionMs"] for s in samples]
    return {"samples": samples, "commonHostEpochMs": common, "projectedPositionsMs": projected,
            "driftMs": abs(projected[0]-projected[1])}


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
              "networkReconnectionRequested": args.reconnect, "checks": {}}
    checks = report["checks"]
    package = args.package
    def checkpoint():
        report["updated"] = utc_now()
        write_report(args.output / "result.json", report)
    def synchronized(label):
        time.sleep(8)
        results = []
        for _ in range(3):
            result = positions(host, guest, package)
            results.append(result)
            checks[label] = results
            checkpoint()
            assert all(s["isPlaying"] for s in result["samples"]), result
            assert result["driftMs"] <= 750, result
            time.sleep(2)
        print(f"{label}: max drift {max(r['driftMs'] for r in results):.0f} ms", flush=True)
    try:
        checkpoint()
        report["devices"] = {"host": host.identity(package), "guest": guest.identity(package)}
        checkpoint()
        host.probe(package, "pause")
        time.sleep(2)
        checks["host_pause"] = positions(host, guest, package)
        checkpoint()
        assert not any(s["isPlaying"] for s in checks["host_pause"]["samples"])
        host.probe(package, "seek", positionMs=30_000)
        time.sleep(2)
        checks["paused_seek"] = positions(host, guest, package)
        checkpoint()
        assert all(abs(s["positionMs"]-30_000) <= 750 for s in checks["paused_seek"]["samples"])
        host.probe(package, "play")
        synchronized("host_play")
        guest.probe(package, "pause")
        time.sleep(3)
        checks["guest_local_pause"] = positions(host, guest, package)
        checkpoint()
        assert checks["guest_local_pause"]["samples"][0]["isPlaying"]
        assert not checks["guest_local_pause"]["samples"][1]["isPlaying"]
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
