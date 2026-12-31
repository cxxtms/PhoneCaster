"""Send a short clip with sound (H.264 and Opus) to a Cast device's mirroring receiver.

It refuses to start while something is playing on the device.
"""

import argparse
import json
import select
import socket
import sys
import time

import av

from castv2 import CastChannel, PLATFORM_RECEIVER, RECEIVER_NAMESPACE, WEBRTC_NAMESPACE
from streaming import OutgoingStream

# ---- settings ---- #
MIRRORING_APP_ID = "0F5096E8"
MEDIA_NAMESPACE = "urn:x-cast:com.google.cast.media"
OPUS_FRAME_SAMPLES = 960

# ---- arguments ---- #
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("host", help="IP address of the Cast device")
parser.add_argument("video", help="raw H.264 (Annex B) file without B-frames, 30 frames per second")
parser.add_argument("audio", help="Ogg Opus file, 48 kHz stereo, 20 ms packets")
args = parser.parse_args()


# ---- helpers ---- #
def wait_for(channel, wanted, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        message = channel.receive(max(0.01, deadline - time.monotonic()))
        if message is None:
            return None
        payload = json.loads(message["payload"])
        if wanted(payload):
            return payload
    return None


def of_type(name):
    return lambda payload: payload.get("type") == name


def mirroring_application(payload):
    if payload.get("type") != "RECEIVER_STATUS":
        return None
    for application in payload["status"].get("applications", []):
        if application.get("appId") == MIRRORING_APP_ID:
            return application
    return None


# ---- input: clips ---- #
video_file = av.open(args.video, format="h264")
video_frames = [(bytes(packet), bool(packet.is_keyframe)) for packet in video_file.demux(video=0) if packet.size]
context = video_file.streams.video[0].codec_context
size = {"width": context.width, "height": context.height}
audio_file = av.open(args.audio)
audio_frames = [bytes(packet) for packet in audio_file.demux(audio=0) if packet.size]
print(f"clip: {len(video_frames)} video frames, {len(audio_frames)} audio frames")

# ---- device check ---- #
channel = CastChannel(args.host)
channel.connect(PLATFORM_RECEIVER)
channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "GET_STATUS"})
status = wait_for(channel, of_type("RECEIVER_STATUS"), 5)
for running in (status or {}).get("status", {}).get("applications", []):
    print(f"running now: {running.get('displayName')}")
    if any(entry["name"] == MEDIA_NAMESPACE for entry in running.get("namespaces", [])):
        channel.connect(running["transportId"])
        channel.request(running["transportId"], MEDIA_NAMESPACE, {"type": "GET_STATUS"})
        media = wait_for(channel, of_type("MEDIA_STATUS"), 5) or {}
        if any(entry.get("playerState") in ("PLAYING", "BUFFERING") for entry in media.get("status", [])):
            sys.exit("something is playing on the device; not starting")

# ---- launch ---- #
channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "LAUNCH", "appId": MIRRORING_APP_ID})
launched = wait_for(channel, lambda payload: mirroring_application(payload) is not None, 20)
if launched is None:
    sys.exit("the mirroring receiver did not start")
application = mirroring_application(launched)

try:
    # ---- offer and answer ---- #
    media_socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    audio = OutgoingStream(127, 48000, media_socket.send)
    video = OutgoingStream(96, 90000, media_socket.send)
    offers = [
        audio.offer(0, {"type": "audio_source", "codecName": "opus", "bitRate": 128000, "channels": 2}),
        video.offer(1, {
            "type": "video_source", "codecName": "h264", "maxFrameRate": "30", "maxBitRate": 5000000,
            "profile": "main", "level": "4", "protection": "", "errorRecoveryMode": "castv2",
            "channels": 1, "resolutions": [size],
        }),
    ]
    channel.connect(application["transportId"])
    channel.send(application["transportId"], WEBRTC_NAMESPACE, {
        "type": "OFFER", "seqNum": 1, "offer": {"castMode": "mirroring", "supportedStreams": offers},
    })
    answer = wait_for(channel, of_type("ANSWER"), 10)
    if answer is None or answer.get("result") != "ok":
        sys.exit(f"OFFER refused: {answer}")
    print(f"ANSWER ok: streams {answer['answer']['sendIndexes']}, ssrcs {answer['answer']['ssrcs']}")

    # ---- stream both clips ---- #
    media_socket.connect((args.host, answer["answer"]["udpPort"]))
    duration = len(video_frames) / 30
    start = time.monotonic()
    next_report = 0.0
    while time.monotonic() - start < duration + 1:
        elapsed = time.monotonic() - start
        if elapsed >= next_report:
            audio.send_report(int(elapsed * 48000))
            video.send_report(int(elapsed * 90000))
            next_report += 0.5
        while video.next_frame < len(video_frames) and elapsed >= video.next_frame / 30:
            data, is_key = video_frames[video.next_frame]
            video.send_frame(data, is_key, video.next_frame * 3000)
        while audio.next_frame < len(audio_frames) and elapsed >= audio.next_frame / 50:
            audio.send_frame(audio_frames[audio.next_frame], True, audio.next_frame * OPUS_FRAME_SAMPLES)
        if select.select([media_socket], [], [], 0.002)[0]:
            packet = media_socket.recv(4096)
            audio.handle_feedback(packet)
            video.handle_feedback(packet)

    # ---- output: result ---- #
    for name, stream in (("audio", audio), ("video", video)):
        print(
            f"{name}: sent {stream.next_frame}, acknowledged {stream.checkpoint + 1}, "
            f"resent packets {stream.resent_count}, feedback from {sorted(stream.feedback_ssrcs)}"
        )
finally:
    # ---- stop only the session this script started ---- #
    channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "STOP", "sessionId": application["sessionId"]})
    wait_for(channel, of_type("RECEIVER_STATUS"), 5)
    channel.close()
    print("mirroring session stopped")
