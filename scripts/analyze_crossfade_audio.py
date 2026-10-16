"""Assert continuity, overlap, and no clipping for the 330/660 Hz device-test fixtures."""
import argparse
import json
from pathlib import Path
import wave
import numpy as np


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("recording", type=Path)
    args = parser.parse_args()
    with wave.open(str(args.recording), "rb") as source:
        assert source.getsampwidth() == 2, "Expected PCM16"
        rate, channels = source.getframerate(), source.getnchannels()
        samples = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2").reshape(-1, channels) / 32768.0
    mono = samples.mean(axis=1)
    active = np.flatnonzero(np.abs(mono) > 0.001)
    assert active.size, "Recording contains no fixture audio"
    # Exclude intentional silence before playback and after the test pauses.
    mono = mono[active[0]:active[-1]+1]
    window = rate // 100  # 10 ms; ten adjacent silent windows is the 100 ms limit.
    rms = np.sqrt(np.mean(mono[:len(mono)//window*window].reshape(-1, window) ** 2, axis=1))
    longest = current = 0
    for silent in rms < 0.0005:
        current = current + 1 if silent else 0
        longest = max(longest, current)
    spectral_window = rate // 10
    blocks = mono[:len(mono)//spectral_window*spectral_window].reshape(-1, spectral_window)
    spectrum = np.abs(np.fft.rfft(blocks, axis=1)) / spectral_window
    first = spectrum[:, 33]  # 330 Hz, 10 Hz bin width
    second = spectrum[:, 66]  # 660 Hz
    overlap = int(np.sum((first > 0.003) & (second > 0.003))) * 100
    report = {"active_seconds": len(mono)/rate, "peak": float(np.max(np.abs(samples))),
              "longest_silence_ms": longest * 10, "overlap_ms": overlap,
              "first_tone_present": bool(np.max(first) > 0.01), "second_tone_present": bool(np.max(second) > 0.01)}
    args.recording.with_suffix(".analysis.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))
    assert report["first_tone_present"] and report["second_tone_present"], "Both tracks must be audible"
    assert report["peak"] < 0.999, "PCM clipped"
    assert longest <= 10, "Unintended silence exceeds 100 ms"
    assert overlap >= 500, "No sustained crossfade overlap"


if __name__ == "__main__":
    main()
