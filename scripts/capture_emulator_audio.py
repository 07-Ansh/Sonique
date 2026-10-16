"""Capture only emulator output, using the SDK's EmulatorController streamAudio RPC.
Install grpcio/grpcio-tools into build/device-tools; generated bindings remain in build/.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import wave

ROOT = Path(__file__).resolve().parents[1]
LOCAL_TOOLS = ROOT / "build/device-tools"
sys.path.insert(0, str(LOCAL_TOOLS))
import grpc
import grpc_tools


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--seconds", type=float, default=45)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "AppData/Local/Android/Sdk"))
    generated = ROOT / "build/device-validation/proto"
    generated.mkdir(parents=True, exist_ok=True)
    proto = sdk / "emulator/lib/emulator_controller.proto"
    env = dict(os.environ, PYTHONPATH=str(LOCAL_TOOLS))
    subprocess.run([sys.executable, "-m", "grpc_tools.protoc", f"-I{proto.parent}",
                    f"-I{Path(grpc_tools.__file__).parent / '_proto'}", f"--python_out={generated}",
                    f"--grpc_python_out={generated}", str(proto)], env=env, check=True)
    sys.path.insert(0, str(generated))
    import emulator_controller_pb2 as messages
    import emulator_controller_pb2_grpc as service
    args.output.parent.mkdir(parents=True, exist_ok=True)
    frames = []
    started = time.time()
    with grpc.insecure_channel(f"localhost:{args.port}") as channel, wave.open(str(args.output), "wb") as output:
        output.setnchannels(2)
        output.setsampwidth(2)
        output.setframerate(44100)
        client = service.EmulatorControllerStub(channel)
        try:
            for packet in client.streamAudio(messages.AudioFormat(samplingRate=44100, channels=messages.AudioFormat.Stereo,
                                             format=messages.AudioFormat.AUD_FMT_S16), timeout=args.seconds):
                output.writeframesraw(packet.audio)
                frames.append({"timestamp_us": packet.timestamp, "bytes": len(packet.audio)})
        except grpc.RpcError as error:
            if error.code() != grpc.StatusCode.DEADLINE_EXCEEDED:
                raise
    result = {"started_epoch": started, "duration_seconds": args.seconds, "packets": frames}
    args.output.with_suffix(".json").write_text(json.dumps(result), encoding="utf-8")
    if not frames:
        raise RuntimeError("No emulator audio frames received")
    print(f"Captured {len(frames)} packets to {args.output}")


if __name__ == "__main__":
    main()
