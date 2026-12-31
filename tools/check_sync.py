"""Measure how far sound and picture of a received test page are apart.

The test page shows a white flash (bottom right quarter) and plays a tone at the same moment.
"""

import argparse
import json
import pathlib
import wave

import av
import numpy

# ---- arguments ---- #
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("session", type=pathlib.Path, help="path to session-N, without extension")
args = parser.parse_args()
summary = json.loads(args.session.with_suffix(".json").read_text())

# ---- picture: when each flash starts ---- #
captured = summary["video"]["captured"]
container = av.open(str(args.session.with_suffix(".h264")), format="h264")
brightness = []
for frame in container.decode(video=0):
    luma = frame.to_ndarray(format="gray")
    brightness.append(float(luma[luma.shape[0] * 5 // 8:luma.shape[0] * 7 // 8, luma.shape[1] * 5 // 8:luma.shape[1] * 7 // 8].mean()))
flashes = [
    captured[index]
    for index in range(1, min(len(brightness), len(captured)))
    if brightness[index] > 150 >= brightness[index - 1] and captured[index] is not None
]

# ---- sound: when each tone starts ---- #
with wave.open(str(args.session.with_suffix(".wav"))) as wave_file:
    sound = numpy.frombuffer(wave_file.readframes(wave_file.getnframes()), dtype="<i2").reshape(-1, 2)[:, 0]
packet_times = summary["audio"]["captured"]
block = 240
levels = numpy.abs(sound[:len(sound) // block * block].reshape(-1, block).astype(float)).max(axis=1)
threshold = max(300.0, levels.max() * 0.3)
tones = []
quiet_blocks = 100
for index, level in enumerate(levels):
    if level > threshold:
        if quiet_blocks >= 60:
            packet = index * block // 960
            if packet < len(packet_times) and packet_times[packet] is not None:
                tones.append(packet_times[packet] + (index * block % 960) / 48000)
        quiet_blocks = 0
    else:
        quiet_blocks += 1

# ---- output ---- #
print(f"loudest sample {numpy.abs(sound.astype(int)).max() if len(sound) else 0} of 32767, {len(tones)} tones, {len(flashes)} flashes")
offsets = [min((tone - flash for tone in tones), key=abs) * 1000 for flash in flashes] if tones else []
offsets = [offset for offset in offsets if abs(offset) < 450]
if offsets:
    print(f"sound after picture: median {numpy.median(offsets):.0f} ms, range {min(offsets):.0f} to {max(offsets):.0f} ms, {len(offsets)} pairs")
print(f"each pair in ms: {[round(offset) for offset in offsets]}")
rtp_steps = set(numpy.diff(summary["audio"]["rtp"]).tolist())
print(f"audio clock steps: {sorted(rtp_steps)[:6]}")
