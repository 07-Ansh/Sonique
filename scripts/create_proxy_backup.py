"""Create a settings-only proxy backup from an isolated test app's normal export."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SETTINGS_ENTRY = "settings.preferences_pb"


def varint(value):
    encoded = bytearray()
    while value > 127:
        encoded.append((value & 127) | 128)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def read_varint(data, offset):
    value = 0
    for shift in range(0, 70, 7):
        if offset >= len(data):
            raise ValueError("Truncated protobuf varint")
        byte = data[offset]
        offset += 1
        value |= (byte & 127) << shift
        if byte < 128:
            return value, offset
    raise ValueError("Invalid protobuf varint")


def fields(data):
    offset = 0
    while offset < len(data):
        start = offset
        tag, offset = read_varint(data, offset)
        number, wire = tag >> 3, tag & 7
        if number == 0:
            raise ValueError("Invalid protobuf field number")
        payload_start = offset
        if wire == 0:
            _, end = read_varint(data, offset)
        elif wire in (1, 5):
            end = offset + (8 if wire == 1 else 4)
        elif wire == 2:
            size, payload_start = read_varint(data, offset)
            end = payload_start + size
        else:
            raise ValueError(f"Unsupported protobuf wire type {wire}")
        if end > len(data):
            raise ValueError("Truncated protobuf field")
        yield number, wire, data[payload_start:end], data[start:end]
        offset = end


def length_field(number, payload):
    return varint((number << 3) | 2) + varint(len(payload)) + payload


def entry_key(entry):
    key = None
    for number, wire, payload, _ in fields(entry):
        if number == 1 and wire == 2:
            key = payload.decode("utf-8")
    return key


def preference_entry(key, value):
    # PreferencesProto.PreferenceMap.preferences=1, map key=1/value=2;
    # PreferencesProto.Value.string=5 and integer=3 (int32).
    encoded_value = (varint(3 << 3) + varint(value) if isinstance(value, int)
                     else length_field(5, value.encode("utf-8")))
    return length_field(1, length_field(1, key.encode("utf-8")) + length_field(2, encoded_value))


def rewrite_preferences(data, updates):
    output, written = [], set()
    for number, wire, payload, raw in fields(data):
        key = entry_key(payload) if number == 1 and wire == 2 else None
        if key in updates:
            if key not in written:
                output.append(preference_entry(key, updates[key]))
                written.add(key)
        else:
            output.append(raw)
    for key, value in updates.items():
        if key not in written:
            output.append(preference_entry(key, value))
    return b"".join(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backup", type=Path, required=True, help="Unmodified export from this test app")
    parser.add_argument("--mode", choices=["http", "socks", "disabled"], required=True)
    parser.add_argument("--host")
    parser.add_argument("--port", type=int)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.mode != "disabled" and (not args.host or args.port is None or not 1 <= args.port <= 65535):
        parser.error("HTTP/SOCKS mode requires --host and --port 1..65535")
    if args.mode == "disabled" and (args.host is not None or args.port is not None):
        parser.error("Disabled mode changes only using_proxy; omit --host/--port")
    output = args.output.resolve()
    if not output.is_relative_to(ROOT / "build"):
        parser.error("Keep generated test backups under the repository's ignored build directory")
    if output == args.backup.resolve() or output.exists():
        parser.error("Preserve the original and previous backups; choose a fresh output path")
    with zipfile.ZipFile(args.backup) as source:
        if source.namelist().count(SETTINGS_ENTRY) != 1:
            raise ValueError("Expected exactly one settings.preferences_pb entry in the app export")
        original = source.read(SETTINGS_ENTRY)
    updates = {"using_proxy": "FALSE" if args.mode == "disabled" else "TRUE"}
    if args.mode != "disabled":
        updates.update(proxy_type=args.mode, proxy_host=args.host, proxy_port=args.port)
    modified = rewrite_preferences(original, updates)
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output, "x", compression=zipfile.ZIP_DEFLATED) as destination:
        destination.writestr(SETTINGS_ENTRY, modified)
    report = {"source": str(args.backup.resolve()), "output": str(output), "entries": [SETTINGS_ENTRY],
              "updatedKeys": list(updates), "originalSettingsSha256": hashlib.sha256(original).hexdigest(),
              "modifiedSettingsSha256": hashlib.sha256(modified).hexdigest()}
    output.with_suffix(output.suffix + ".json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
