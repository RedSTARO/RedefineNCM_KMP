"""Make two original 4/4 MP3s for offline transition QA; requires numpy and ffmpeg.

    python synth_transition_fixtures.py OUTPUT_DIRECTORY [--ffmpeg PATH]

The output can be used by both SmartTransitionHarnessTest on JVM and the optional
Android local-track test. No recordings, model predictions or beat grids are inputs.
"""
import argparse
import math
from pathlib import Path
import subprocess
import tempfile
import wave

import numpy as np


def write_track(path: Path, bpm: int, ffmpeg: str) -> None:
    rate = 22050
    beat = 60 / bpm
    beats = 192  # long enough to exercise the Android tail seek, not just a short clip
    audio = np.zeros(math.ceil((beats * beat + 0.6) * rate))
    rng = np.random.default_rng(bpm)

    def add(at, samples):
        i = round(at * rate)
        n = min(len(samples), len(audio) - i)
        audio[i:i + n] += samples[:n]

    def time(seconds):
        return np.arange(round(seconds * rate)) / rate

    for i in range(beats):
        at = 0.1 + i * beat
        t = time(0.3)
        kick = np.sin(2 * np.pi * (48 * t + 3 * (1 - np.exp(-40 * t)))) * np.exp(-16 * t)
        add(at, kick * (0.68 if i % 4 == 0 else 0.47))
        if i % 2 == 1:
            t = time(0.19)
            add(at, (0.42 * rng.uniform(-1, 1, len(t)) + 0.16 * np.sin(180 * 2 * np.pi * t)) * np.exp(-21 * t))
        for eighth in (0, 1):
            t = time(0.081)
            hat = np.diff(rng.uniform(-1, 1, len(t) + 1)) * np.exp(-55 * t)
            add(at + eighth * beat / 2, hat * (0.12 if eighth else 0.08))
        root = (130.8128, 103.8262, 155.5635, 116.5409)[(i // 8) % 4]
        t = time(0.85 * beat)
        add(at, 0.32 * np.sin(root * np.pi * t) * np.minimum(1, t * 100) * np.exp(-8 * t))
        if i % 2 == 0:
            t = time(1.6 * beat)
            chord = sum(np.sin(2 * np.pi * root * f * t) for f in (2, 2.52, 3))
            add(at, 0.075 * chord * np.minimum(1, t * 60) * np.exp(-4 * t))

    with tempfile.TemporaryDirectory() as temp:
        wav = Path(temp) / 'fixture.wav'
        with wave.open(str(wav), 'wb') as output:
            output.setparams((1, 2, rate, 0, 'NONE', 'not compressed'))
            output.writeframes(np.int16(audio * (26000 / np.max(np.abs(audio)))).astype('<i2').tobytes())
        subprocess.run([ffmpeg, '-v', 'error', '-n', '-i', str(wav), '-c:a', 'libmp3lame',
                        '-b:a', '96k', str(path)], check=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('out', type=Path)
    parser.add_argument('--ffmpeg', default='ffmpeg')
    args = parser.parse_args()
    args.out.mkdir(exist_ok=True, parents=True)
    for bpm in (120, 122):
        write_track(args.out / f'beat-{bpm}.mp3', bpm, args.ffmpeg)
