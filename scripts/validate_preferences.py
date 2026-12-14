"""Validate preference recovery on an explicitly named, rooted Sonique test AVD.

This deliberately damages only the force-stopped test package's primary preferences.
Every run preserves a complete private-data tar first. Failure never restores or clears
app data automatically; inspect the retained evidence before deciding how to recover.
"""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import sqlite3
import struct
import subprocess
import sys
import tarfile
import time
import uuid

from device_validation import Device, ROOT, error_details, utc_now, write_report


MAGIC = b"SQPB\x01"
HEADER_BYTES = 41
INVALID_WIRE = b"\x0f"  # Field one, invalid protobuf wire type seven.
TEST_AVDS = {26: "SoniqueValidation26", 36: "SoniqueValidation36"}
POSITION_KEY = "recent_song_position"
STARTUP_EXPIRY_KEYS = {"spotify_client_token_expires", "spotify_personal_token_expires"}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_digest(path):
    value = hashlib.sha256()
    with path.open("rb") as source:
        while block := source.read(1024 * 1024):
            value.update(block)
    return value.hexdigest()


def read_varint(data, offset):
    value = 0
    for index in range(10):
        if offset >= len(data):
            raise ValueError("Truncated protobuf varint")
        byte = data[offset]
        offset += 1
        if index == 9 and byte > 1:
            raise ValueError("Protobuf varint exceeds 64 bits")
        value |= (byte & 127) << (index * 7)
        if byte < 128:
            return value, offset
    raise ValueError("Invalid protobuf varint")


def proto_fields(data):
    offset = 0
    while offset < len(data):
        tag, offset = read_varint(data, offset)
        number, wire = tag >> 3, tag & 7
        if not 1 <= number <= 536870911:
            raise ValueError("Invalid protobuf field number")
        if wire == 0:
            value, offset = read_varint(data, offset)
            yield number, wire, value
            continue
        if wire == 2:
            length, offset = read_varint(data, offset)
        elif wire in (1, 5):
            length = 8 if wire == 1 else 4
        else:
            raise ValueError(f"Unsupported protobuf wire type {wire}")
        end = offset + length
        if end > len(data):
            raise ValueError("Truncated protobuf field")
        yield number, wire, data[offset:end]
        offset = end


def signed(value, bits):
    value &= (1 << bits) - 1
    return value - (1 << bits) if value & (1 << (bits - 1)) else value


def preference_value(data):
    selected = None
    expected = {1: 0, 2: 5, 3: 0, 4: 0, 5: 2, 6: 2, 7: 1, 8: 2}
    for number, wire, value in proto_fields(data):
        if number not in expected:
            continue
        if wire != expected[number]:
            raise ValueError("Preference value has the wrong wire type")
        if number == 1:
            selected = ("boolean", bool(value))
        elif number in (2, 7):
            # Preserve IEEE bits, including NaN and signed zero, without JSON NaN issues.
            selected = ("float" if number == 2 else "double", value.hex())
        elif number in (3, 4):
            selected = ("integer" if number == 3 else "long", signed(value, 32 if number == 3 else 64))
        elif number == 5:
            selected = ("string", value.decode("utf-8"))
        elif number == 6:
            strings = []
            for n, w, item in proto_fields(value):
                if n == 1:
                    if w != 2:
                        raise ValueError("Preference string-set item has the wrong wire type")
                    strings.append(item.decode("utf-8"))
            selected = ("stringSet", sorted(set(strings)))
        else:
            selected = ("bytes", value.hex())
    if selected is None:
        raise ValueError("Preference has no supported value")
    return selected


def preferences(data):
    result = {}
    for number, wire, entry in proto_fields(data):
        if number != 1:
            continue
        if wire != 2:
            raise ValueError("Preferences map entry has the wrong wire type")
        key, value = None, None
        for n, w, payload in proto_fields(entry):
            if n in (1, 2) and w != 2:
                raise ValueError("Preferences map key/value has the wrong wire type")
            if n == 1:
                key = payload.decode("utf-8")
            elif n == 2:
                value = preference_value(payload)
        if key is None or value is None:
            raise ValueError("Incomplete preferences map entry")
        result[key] = value
    return result


def snapshot_payload(envelope):
    if len(envelope) < HEADER_BYTES or envelope[:5] != MAGIC:
        raise ValueError("Invalid last-good snapshot header")
    length = struct.unpack(">i", envelope[5:9])[0]
    if length < 0 or len(envelope) != HEADER_BYTES + length:
        raise ValueError("Incomplete last-good snapshot")
    payload = envelope[HEADER_BYTES:]
    if hashlib.sha256(payload).digest() != envelope[9:41]:
        raise ValueError("Last-good snapshot checksum mismatch")
    preferences(payload)  # Includes every nested Value and StringSet message.
    return payload


def compare_preferences(expected, actual, startup_window=None):
    if set(expected) != set(actual):
        raise AssertionError({"missingKeys": sorted(set(expected) - set(actual)),
                              "addedKeys": sorted(set(actual) - set(expected))})
    differences = []
    position_delta = None
    operational_updates = []
    for key in expected:
        if expected[key] == actual[key]:
            continue
        if (key in STARTUP_EXPIRY_KEYS and expected[key][0] == actual[key][0] == "long" and
                startup_window is not None and startup_window[0] <= actual[key][1] <= startup_window[1]):
            operational_updates.append({"key": key, "type": "long", "withinMeasuredStartupWindow": True})
            continue
        if key == POSITION_KEY and expected[key][0] == actual[key][0] == "string":
            try:
                position_delta = abs(int(actual[key][1]) - int(expected[key][1]))
                if position_delta <= 750:
                    continue
            except ValueError:
                pass
        # Do not expose authentication values or cached response bodies in reports.
        differences.append({"key": key, "expectedType": expected[key][0], "actualType": actual[key][0]})
    if differences:
        raise AssertionError({"changedKeys": differences})
    return {"allKeysAndValuesRetained": True, "keyCount": len(expected),
            "positionDeltaMs": position_delta or 0, "positionToleranceMs": 750,
            "expectedOperationalUpdates": operational_updates}


def app_processes(text, package):
    return [line for line in text.splitlines()
            if line.split() and (line.split()[-1] == package or line.split()[-1].startswith(package + ":"))]


def sqlite_value(value):
    if isinstance(value, bytes):
        return ["bytes", value.hex()]
    if isinstance(value, float):
        return ["float", value.hex()]
    return [type(value).__name__, value]


def database_summary(path):
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as connection:
        if connection.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise AssertionError("User database integrity check failed")
        schema = connection.execute("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name").fetchall()
        tables = {}
        for kind, name, _, _ in schema:
            if kind != "table":
                continue
            quoted = '"' + name.replace('"', '""') + '"'
            rows = connection.execute("SELECT * FROM " + quoted).fetchall()
            encoded = sorted(json.dumps([sqlite_value(value) for value in row], separators=(",", ":")) for row in rows)
            tables[name] = {"rows": len(rows), "sha256": digest("\n".join(encoded).encode())}
        return {"schemaSha256": digest(json.dumps(schema, separators=(",", ":")).encode()), "tables": tables}


def compare_restored_song(before_path, after_path, media_id, startup_ms_window):
    with closing(sqlite3.connect(before_path.resolve().as_uri() + "?mode=ro", uri=True)) as old:
        with closing(sqlite3.connect(after_path.resolve().as_uri() + "?mode=ro", uri=True)) as new:
            columns = old.execute('PRAGMA table_info("song")').fetchall()
            if columns != new.execute('PRAGMA table_info("song")').fetchall():
                raise AssertionError("Restored-song schema changed")
            names = [column[1] for column in columns]
            if [column[1] for column in columns if column[5]] != ["videoId"]:
                raise AssertionError("Unexpected restored-song primary key")
            index = names.index("videoId")
            before = {row[index]: row for row in old.execute('SELECT * FROM "song"')}
            after = {row[index]: row for row in new.execute('SELECT * FROM "song"')}
    if set(before) != set(after):
        raise AssertionError("Song primary-key set changed")
    changes = []
    for key, row in before.items():
        if row == after[key]:
            continue
        if key != media_id:
            raise AssertionError("An unrelated song row changed")
        for column, previous, current in zip(names, row, after[key]):
            if previous == current:
                continue
            if column == "totalPlayTime":
                if type(previous) is not int or type(current) is not int or current - previous != 1:
                    raise AssertionError("Restored-song listen count did not increase by exactly one")
                validation = "exactlyOneRestoredTransition"
            elif column in {"inLibrary", "downloadedAt"}:
                if (type(previous) is not int or type(current) is not int or current < previous or
                        not startup_ms_window[0] <= current <= startup_ms_window[1]):
                    raise AssertionError("Restored-song timestamp is not monotonic within the measured startup window")
                validation = "monotonicWithinMeasuredStartupWindow"
            else:
                raise AssertionError({"unexpectedRestoredSongColumn": column})
            changes.append({"column": column, "type": "integer", "validation": validation})
    if changes and not any(change["column"] == "totalPlayTime" for change in changes):
        raise AssertionError("Timestamp-only song edits are not a verified restored transition")
    return changes


def compare_user_data(before, after, before_directory, after_directory, media_id, startup_ms_window):
    if before["downloads"] != after["downloads"]:
        raise AssertionError("Downloaded-file names or bytes changed")
    if set(before["databases"]) != set(after["databases"]):
        raise AssertionError("User database file set changed")
    allowed = []
    for name, previous in before["databases"].items():
        current = after["databases"][name]
        if previous["schemaSha256"] != current["schemaSha256"] or set(previous["tables"]) != set(current["tables"]):
            raise AssertionError("User database schema/table set changed")
        for table, rows in previous["tables"].items():
            actual = current["tables"][table]
            if rows == actual:
                continue
            if rows["rows"] != actual["rows"]:
                raise AssertionError("User database table row count changed")
            if name != "databases/Music Database" or table != "song" or not media_id:
                raise AssertionError({"unexpectedDatabaseTableChange": name + "/" + table})
            changes = compare_restored_song(before_directory / name, after_directory / name, media_id, startup_ms_window)
            allowed.extend({"database": name, "table": table, "restoredMediaId": media_id, **change} for change in changes)
    return {"schemasPrimaryKeysAndOtherRowsUnchanged": True, "downloadedFilesUnchanged": True,
            "expectedOperationalUpdates": allowed}


def timezone_offset_ms(text):
    match = re.fullmatch(r"([+-])(\d{2})(\d{2})", text)
    if not match or int(match[2]) > 23 or int(match[3]) > 59:
        raise ValueError("Unable to read the device's numeric timezone offset")
    minutes = int(match[2]) * 60 + int(match[3])
    return (1 if match[1] == "+" else -1) * minutes * 60_000


def user_data_summary(archive, output):
    """Compare logical user DB rows despite WAL checkpointing; hash actual download bytes."""
    databases, downloads = {}, {}
    output.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive) as tar:
        db_files = []
        for member in tar.getmembers():
            if not member.isfile():
                continue
            relative = PurePosixPath(member.name)
            if relative.is_absolute() or ".." in relative.parts:
                raise ValueError("Unsafe path in private-data backup")
            name = relative.as_posix()
            source = tar.extractfile(member)
            if name.startswith("files/download/"):
                value = hashlib.sha256()
                while block := source.read(1024 * 1024):
                    value.update(block)
                downloads[name] = {"bytes": member.size, "sha256": value.hexdigest()}
            elif name.startswith("databases/"):
                # WorkManager's scheduler DB is operational state, not the library/download DB.
                if relative.name.startswith("androidx.work.workdb"):
                    continue
                local = output.joinpath(*relative.parts)
                local.parent.mkdir(parents=True, exist_ok=True)
                data = source.read()
                local.write_bytes(data)
                if data.startswith(b"SQLite format 3\x00") and not relative.name.endswith(("-wal", "-shm", "-journal")):
                    db_files.append((name, local))
        for name, local in db_files:
            databases[name] = database_summary(local.resolve())
    if not databases:
        raise AssertionError("No user databases found in the private-data backup")
    return {"databases": databases, "downloads": downloads}


class RecoveryCheck:
    def __init__(self, args):
        self.args = args
        self.device = Device(args.serial, args.output)
        self.private = "/data/user/0/" + args.package
        self.primary = self.private + "/files/datastore/settings.preferences_pb"
        self.report = {"status": "running", "started": utc_now(), "serial": args.serial,
                       "package": args.package, "expectedApi": args.api, "expectedAvd": args.avd,
                       "case": args.case, "samples": []}
        self.baseline_crashes = set()
        self.mutated = False
        self.staged = None
        self.removed = None

    def checkpoint(self):
        write_report(self.args.output / "result.json", self.report)

    def read(self, path, label):
        result = subprocess.run([str(self.device.adb_path), "-s", self.args.serial, "exec-out", "cat", path],
                                capture_output=True, timeout=15, check=True)
        (self.args.output / label).write_bytes(result.stdout)
        return result.stdout

    def processes(self):
        return app_processes(self.device.shell("ps", "-A", timeout=10), self.args.package)

    def stop(self):
        self.device.shell("am", "force-stop", self.args.package, timeout=15)
        remaining = self.processes()
        if remaining:
            raise AssertionError({"targetProcessesNotStopped": remaining})

    def guard(self):
        log = self.device.adb("logcat", "-d", "-v", "threadtime", "-s", "AndroidRuntime", "CustomActivityOnCrash", timeout=10)
        fresh = "\n".join(line for line in log.splitlines() if line not in self.baseline_crashes)
        processes = self.processes()
        self.report["lastProcesses"] = processes
        if f"Process: {self.args.package}, PID:" in fresh or any(self.args.package + ":error_activity" in line for line in processes):
            (self.args.output / "fresh-crash.log").write_text(log, encoding="utf-8")
            self.report["freshFatalDetected"] = True
            self.checkpoint()
            raise AssertionError("Fresh target crash; refusing further controller connections")

    def probe(self, command="inspect"):
        self.guard()
        try:
            sample = self.device.probe(self.args.package, command, timeout=15)
        except Exception:
            self.guard()
            raise
        self.guard()
        self.report["samples"].append(sample)
        self.checkpoint()
        return sample

    def backup(self, label):
        if self.processes():
            raise AssertionError("Target package must be stopped before a private-data backup")
        path = self.args.output / (label + ".tar")
        with path.open("xb") as destination:
            result = subprocess.run([str(self.device.adb_path), "-s", self.args.serial, "exec-out", "tar", "-C", self.private, "-cf", "-", "."],
                                    stdout=destination, stderr=subprocess.PIPE, timeout=120)
        (self.args.output / (label + "-tar.stderr")).write_bytes(result.stderr)
        if result.returncode:
            raise RuntimeError("Private-data backup failed; see retained tar stderr")
        if self.processes():
            raise AssertionError("Target package restarted during the private-data backup")
        with tarfile.open(path) as tar:
            tar.getmembers()  # Refuse an incomplete archive before any mutation.
        self.report[label + "Backup"] = {"path": str(path), "bytes": path.stat().st_size,
                                          "sha256": file_digest(path)}
        self.checkpoint()
        return path

    def preflight(self):
        d, args = self.device, self.args
        self.report["identity"] = d.identity(args.package)
        if self.report["identity"]["api"] != args.api:
            raise AssertionError("Unexpected API level")
        avd = d.adb("emu", "avd", "name", timeout=10).splitlines()
        if not avd or avd[0].strip() != args.avd:
            raise AssertionError("AVD name does not match the explicitly selected test target")
        for prop in ["ro.kernel.qemu", "ro.debuggable"]:
            if d.shell("getprop", prop, timeout=10).strip() != "1":
                raise AssertionError("Recovery fixtures require an isolated userdebug emulator")
        if d.shell("id", "-u", timeout=10).strip() != "0":
            raise AssertionError("Run adb root on the isolated test AVD before this script")
        paths = d.shell("pm", "path", args.package, timeout=10).splitlines()
        installed = {}
        for line in paths:
            if not line.startswith("package:/data/app/"):
                raise AssertionError("Unexpected installed APK path")
            path = line[len("package:"):]
            installed[path] = d.shell("sha256sum", path, timeout=15).split()[0]
        if not installed:
            raise AssertionError("Target package is not installed")
        self.report["installedApkSha256"] = installed
        if args.apk:
            reference = file_digest(args.apk)
            self.report["referenceApkSha256"] = reference
            if reference not in installed.values():
                raise AssertionError("Installed APK does not match the supplied build")
        self.stop()
        log = d.adb("logcat", "-d", "-v", "threadtime", "-s", "AndroidRuntime", "CustomActivityOnCrash", timeout=10)
        (args.output / "baseline-crash.log").write_text(log, encoding="utf-8")
        self.baseline_crashes = set(log.splitlines())

    def execute(self):
        d, args = self.device, self.args
        self.preflight()
        before_archive = self.backup("before")
        before_data = user_data_summary(before_archive, args.output / "before-db")
        self.report["userDataBefore"] = before_data
        primary = self.read(self.primary, "primary-before.preferences_pb")
        payload = snapshot_payload(self.read(self.primary + ".lastgood", "snapshot-before.lastgood"))
        expected = preferences(primary)
        if not expected or expected != preferences(payload):
            raise AssertionError("Primary and verified complete last-good snapshot must match before injection")
        self.report["verifiedSnapshot"] = {"magic": MAGIC.hex(), "payloadBytes": len(payload),
                                           "payloadSha256": digest(payload), "keyCount": len(expected),
                                           "keyTypes": {key: value[0] for key, value in expected.items()}}
        self.report["metadataBefore"] = d.shell("ls", "-lnZ", self.primary, timeout=10).strip()
        self.checkpoint()
        self.stop()
        if args.case == "invalid-wire":
            fixture = args.output / "injected-invalid-wire.bin"
            fixture.write_bytes(INVALID_WIRE)
            self.staged = "/data/local/tmp/sonique-preferences-" + uuid.uuid4().hex + ".bin"
            d.adb("push", str(fixture), self.staged, timeout=15)
            if self.processes():
                raise AssertionError("Target package restarted before injection")
            self.mutated = True
            d.shell("cp", self.staged, self.primary, timeout=10)
            metadata = d.shell("ls", "-lnZ", self.primary, timeout=10).strip()
            self.report["metadataInjected"] = metadata
            if metadata.split()[:5] != self.report["metadataBefore"].split()[:5]:
                raise AssertionError("Injection changed primary ownership, mode, or SELinux context")
            if self.read(self.primary, "primary-injected.bin") != INVALID_WIRE:
                raise AssertionError("Injected bytes did not match the fixture")
            d.shell("rm", self.staged, timeout=10)
            self.staged = None
        else:
            self.removed = self.primary + ".validation-missing-" + uuid.uuid4().hex
            self.mutated = True
            d.shell("mv", self.primary, self.removed, timeout=10)
        self.report["injectionCompleted"] = True
        self.checkpoint()
        # Ordinary exported session binding cold-starts the real app/service without
        # SharedViewModel's intentional UI launch counter and home-cache writes.
        startup_start = int(d.shell("date", "+%s", timeout=10).strip())
        startup_timezone = timezone_offset_ms(d.shell("date", "+%z", timeout=10).strip())
        self.report["idleSessionConnected"] = self.probe()
        expected_id = expected.get("recent_song_media_id", (None, ""))[1]
        deadline = time.monotonic() + args.ready_seconds
        while True:
            sample = self.probe("pause")
            ready = (sample["state"] == 3 and sample.get("mediaId") == expected_id) if expected_id else sample["state"] == 1
            if ready and not sample["isPlaying"] and not sample["playWhenReady"] and sample["error"] is None:
                self.report["pausedReady"] = sample
                break
            if time.monotonic() >= deadline:
                raise TimeoutError("Recovered session did not reach paused READY/idle state")
            time.sleep(.5)
        time.sleep(2)
        self.guard()
        startup_end = int(d.shell("date", "+%s", timeout=10).strip())
        if timezone_offset_ms(d.shell("date", "+%z", timeout=10).strip()) != startup_timezone:
            raise AssertionError("Device timezone changed during startup observation")
        if not 0 <= startup_end - startup_start <= args.ready_seconds + 45:
            raise AssertionError("Device clock changed outside the bounded startup observation window")
        self.report["startupWindowEpochSeconds"] = {"before": startup_start, "after": startup_end}
        # now() creates a system-local LocalDateTime; the existing Room converter
        # encodes that wall time as UTC. Keep the converter's established behavior.
        database_window = (startup_start * 1000 + startup_timezone,
                           (startup_end + 1) * 1000 - 1 + startup_timezone)
        self.report["databaseStartupWindowMs"] = {"before": database_window[0], "after": database_window[1],
                                                "deviceTimezoneOffsetMs": startup_timezone,
                                                "clockResolutionMs": 1000}
        self.stop()
        after_archive = self.backup("after")
        after = preferences(self.read(self.primary, "primary-after.preferences_pb"))
        self.report["metadataAfter"] = d.shell("ls", "-lnZ", self.primary, timeout=10).strip()
        self.report["preferences"] = compare_preferences(expected, after, (startup_start, startup_end))
        lastgood = preferences(snapshot_payload(self.read(self.primary + ".lastgood", "snapshot-after.lastgood")))
        if lastgood != after:
            raise AssertionError("Recovered primary and verified last-good snapshot differ")
        if args.case == "invalid-wire":
            quarantine = self.read(self.primary + ".corrupt", "quarantined.bin")
            if quarantine != INVALID_WIRE:
                raise AssertionError("Quarantine does not preserve the exact injected bytes")
            self.report["quarantine"] = {"exactInjectedBytes": True, "bytes": len(quarantine), "sha256": digest(quarantine)}
        after_data = user_data_summary(after_archive, args.output / "after-db")
        self.report["userDataAfter"] = after_data
        self.checkpoint()
        self.report["userDataComparison"] = compare_user_data(
            before_data, after_data, args.output / "before-db", args.output / "after-db", expected_id, database_window)
        self.report["databasesAndDownloadsStableExceptVerifiedRestoredTrackUpdates"] = True
        if self.removed:
            d.shell("rm", self.removed, timeout=10)
            self.removed = None
        self.report["status"] = "passed"

    def finish(self, error=None):
        # Preserve the original failure and stop target processes before any more
        # session binding. Never restore snapshots or clear app data automatically.
        if error is not None:
            self.report.update(status="failed", **error_details(error))
        self.checkpoint()
        warnings = []
        if self.mutated:
            try:
                self.stop()
            except Exception as failure:
                warnings.append({"phase": "stop target", **error_details(failure)})
        for name, args in [
            ("final-processes.txt", ("shell", "ps", "-A")),
            ("final-crash.log", ("logcat", "-d", "-v", "threadtime", "-s", "AndroidRuntime", "CustomActivityOnCrash")),
            ("final-datastore.txt", ("shell", "ls", "-laZ", self.private + "/files/datastore")),
            ("final-anr-events.log", ("logcat", "-b", "events", "-d", "-v", "epoch", "-s", "am_anr")),
        ]:
            warning = self.device.diagnostic(name, *args, timeout=10)
            if warning:
                warnings.append(warning)
        if error is not None and self.mutated:
            try:
                self.device.adb("pull", self.private + "/files/datastore", str(self.args.output / "failure-datastore"), timeout=30)
            except Exception as failure:
                warnings.append({"phase": "preserve datastore", **error_details(failure)})
        if warnings:
            self.report["diagnosticErrors"] = warnings
        self.report.update(finished=utc_now(), injectedPrimaryLeftForReview=error is not None and self.mutated)
        self.checkpoint()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", choices=["com.sonique.app", "com.sonique.app.dev"], required=True)
    parser.add_argument("--api", type=int, choices=list(TEST_AVDS), required=True)
    parser.add_argument("--avd", choices=list(TEST_AVDS.values()), required=True)
    parser.add_argument("--case", choices=["invalid-wire", "missing-primary"], default="invalid-wire")
    parser.add_argument("--apk", type=Path, help="Optional exact installed build identity assertion")
    parser.add_argument("--ready-seconds", type=int, default=45)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output = args.output.resolve()
    if not args.serial.startswith("emulator-") or args.avd != TEST_AVDS[args.api]:
        parser.error("Select the explicit isolated Sonique test AVD and matching API")
    if not args.output.is_relative_to(ROOT / "build") or args.output == ROOT / "build":
        parser.error("Keep private evidence under a fresh ignored build subdirectory")
    if args.output.exists() and any(args.output.iterdir()):
        parser.error("Preserve previous evidence; choose a fresh output directory")
    if not 5 <= args.ready_seconds <= 120:
        parser.error("--ready-seconds must be 5..120")
    args.output.mkdir(parents=True, exist_ok=True)
    check, error = RecoveryCheck(args), None
    try:
        check.execute()
    except Exception as failure:
        error = failure
    finally:
        check.finish(error)
    print(json.dumps({"status": check.report["status"], "case": args.case,
                      "report": str(args.output / "result.json")}, indent=2))
    return 1 if error else 0


if __name__ == "__main__":
    sys.exit(main())
