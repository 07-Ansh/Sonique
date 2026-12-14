"""Run bounded PCM captures and assertions for isolated emulator crossfade fixtures."""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import time

from device_validation import Device, ROOT, error_details, utc_now, write_report


SCENARIOS = {
    "normal-cached": "normalCachedCrossfadeWithOriginOffline",
    "dj-cached": "djCachedCrossfadeWithOriginOffline",
    "normal-http": "normalLiveCrossfade",
    "dj-http": "djLiveCrossfade",
}


def capture_scenario(device, name, method, grpc_port, seconds):
    output = device.output
    output.mkdir(parents=True, exist_ok=True)
    recording = output / f"{name}.wav"
    if recording.exists():
        raise FileExistsError(f"Preserve previous recordings; use a fresh output directory: {recording}")
    started = time.monotonic()
    report = {"scenario": name, "serial": device.serial, "grpcPort": grpc_port,
              "started": utc_now(), "status": "running", "recording": str(recording),
              "testClass": f"com.sonique.media3.PlaybackDeviceTest#{method}"}
    capture = None
    try:
        with (output / f"{name}-capture.log").open("w", encoding="utf-8") as log:
            capture = subprocess.Popen(
                [sys.executable, "-X", "utf8", str(ROOT / "scripts/capture_emulator_audio.py"),
                 "--port", str(grpc_port), "--seconds", str(seconds), "--output", str(recording)],
                stdout=log, stderr=subprocess.STDOUT)
            deadline = time.monotonic() + 25
            while not recording.exists():
                if capture.poll() is not None:
                    raise RuntimeError(f"PCM capture exited before opening the WAV; see {name}-capture.log")
                if time.monotonic() >= deadline:
                    raise TimeoutError("PCM capture did not open its WAV within 25 seconds")
                time.sleep(0.1)
            report["instrumentationTests"] = device.instrumentation(report["testClass"])
            capture.wait(timeout=seconds + 15)
            if capture.returncode:
                raise RuntimeError(f"PCM capture failed ({capture.returncode}); see {name}-capture.log")
        analysis = subprocess.run(
            [sys.executable, "-X", "utf8", str(ROOT / "scripts/analyze_crossfade_audio.py"), str(recording)],
            capture_output=True, timeout=30, text=True, encoding="utf-8")
        (output / f"{name}-analysis.log").write_text(analysis.stdout + analysis.stderr, encoding="utf-8")
        analysis_file = recording.with_suffix(".analysis.json")
        if analysis_file.exists():
            report["analysis"] = json.loads(analysis_file.read_text(encoding="utf-8"))
        if analysis.returncode:
            raise AssertionError(f"PCM assertions failed; see {name}-analysis.log")
        report["status"] = "passed"
        return report
    except Exception as error:
        report.update(status="failed", **error_details(error))
        raise
    finally:
        if capture is not None and capture.poll() is None:
            try:
                capture.kill()
                capture.wait(timeout=5)
            except Exception as error:
                report.setdefault("cleanupErrors", []).append(error_details(error))
        report.update(finished=utc_now(), elapsedSeconds=round(time.monotonic()-started, 3))
        write_report(output / "result.json", report)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--api", type=int, choices=[26, 36], required=True)
    parser.add_argument("--grpc-port", type=int, required=True)
    parser.add_argument("--seconds", type=float, default=30)
    parser.add_argument("--scenario", choices=["all", *SCENARIOS], default="all")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not args.serial.startswith("emulator-"):
        parser.error("PCM validation requires an explicitly selected isolated emulator")
    if not 1024 <= args.grpc_port <= 65535:
        parser.error("--grpc-port must be between 1024 and 65535")
    if not 20 <= args.seconds <= 120:
        parser.error("--seconds must be between 20 and 120")
    args.output = args.output.resolve()
    if not args.output.is_relative_to(ROOT / "build"):
        parser.error("Keep generated PCM evidence under the repository's ignored build directory")
    args.output.mkdir(parents=True, exist_ok=True)
    device = Device(args.serial, args.output)
    started = time.monotonic()
    report = {"serial": args.serial, "expectedApi": args.api, "grpcPort": args.grpc_port,
              "started": utc_now(), "status": "running", "scenarios": {}}
    try:
        report["device"] = device.boot(args.api)
        scenarios = SCENARIOS if args.scenario == "all" else {args.scenario: SCENARIOS[args.scenario]}
        for name, method in scenarios.items():
            target = Device(args.serial, args.output / name)
            try:
                report["scenarios"][name] = capture_scenario(target, name, method, args.grpc_port, args.seconds)
            finally:
                scenario_report = target.output / "result.json"
                if scenario_report.exists():
                    try:
                        report["scenarios"][name] = json.loads(scenario_report.read_text(encoding="utf-8"))
                    except Exception as error:
                        report.setdefault("diagnosticErrors", []).append(
                            {"scenario": name, **error_details(error)})
                write_report(args.output / "result.json", report)
        report["status"] = "passed"
    except Exception as error:
        report.update(status="failed", **error_details(error))
        raise
    finally:
        report.update(finished=utc_now(), elapsedSeconds=round(time.monotonic()-started, 3))
        write_report(args.output / "result.json", report)
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
