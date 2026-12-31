"""Send a short H.264 test clip to a Cast device through its built-in mirroring receiver.

This answers one question: does the device accept a mirroring session from a sender
that is not made by Google? It refuses to start while something is playing.
"""

import argparse
import collections
import json
import secrets
import select
import socket
import struct
import sys
import time

import av
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from castv2 import CastChannel, PLATFORM_RECEIVER, RECEIVER_NAMESPACE, WEBRTC_NAMESPACE

# ---- settings ---- #
MIRRORING_APP_ID = "0F5096E8"
MEDIA_NAMESPACE = "urn:x-cast:com.google.cast.media"
VIDEO_PAYLOAD_TYPE = 96
VIDEO_CLOCK_RATE = 90000
MAX_PACKET_PAYLOAD = 1400
MAX_UNACKED_FRAMES = 60
SENDER_REPORT_INTERVAL = 0.5
NTP_EPOCH_OFFSET = 2208988800
VIDEO_FRAME_DECODED = 6
VIDEO_FRAME_RENDERED = 7

# ---- arguments ---- #
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("host", help="IP address of the Cast device")
parser.add_argument("clip", help="raw H.264 (Annex B) file without B-frames")
parser.add_argument("--fps", type=int, default=30)
parser.add_argument("--target-delay", type=int, default=400, help="playout delay in ms")
parser.add_argument("--handshake-only", action="store_true", help="stop after the ANSWER")
args = parser.parse_args()


# ---- helpers: control channel ---- #
def wait_for(channel, message_types, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        message = channel.receive(max(0.01, deadline - time.monotonic()))
        if message is None:
            return None
        payload = json.loads(message["payload"])
        if payload.get("type") in message_types:
            return payload
    return None


def running_applications(channel):
    channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "GET_STATUS"})
    payload = wait_for(channel, {"RECEIVER_STATUS"}, 5)
    if payload is None:
        sys.exit("the device did not report its status")
    return payload["status"].get("applications", [])


def is_playing(channel, application):
    names = [entry["name"] for entry in application.get("namespaces", [])]
    if MEDIA_NAMESPACE not in names:
        return False
    channel.connect(application["transportId"])
    channel.request(application["transportId"], MEDIA_NAMESPACE, {"type": "GET_STATUS"})
    payload = wait_for(channel, {"MEDIA_STATUS"}, 5) or {}
    states = [session.get("playerState") for session in payload.get("status", [])]
    return any(state in ("PLAYING", "BUFFERING") for state in states)


# ---- helpers: streaming ---- #
def ntp_now():
    now = time.time() + NTP_EPOCH_OFFSET
    seconds = int(now)
    return seconds, int((now - seconds) * (1 << 32))


def encrypt_frame(frame_id, data, aes_key, iv_mask):
    nonce = bytearray(16)
    struct.pack_into(">I", nonce, 8, frame_id & 0xFFFFFFFF)
    counter = bytes(left ^ right for left, right in zip(nonce, iv_mask))
    encryptor = Cipher(algorithms.AES(aes_key), modes.CTR(counter)).encryptor()
    return encryptor.update(data) + encryptor.finalize()


def packetize(frame_id, is_key, rtp_timestamp, encrypted, ssrc):
    """Return the packets of one frame, without sequence numbers (filled in when sent)."""
    chunks = [
        encrypted[start:start + MAX_PACKET_PAYLOAD]
        for start in range(0, len(encrypted), MAX_PACKET_PAYLOAD)
    ] or [b""]
    referenced = frame_id if is_key else frame_id - 1
    packets = []
    for packet_id, chunk in enumerate(chunks):
        marker = 0x80 if packet_id == len(chunks) - 1 else 0
        rtp_tail = struct.pack(">II", rtp_timestamp & 0xFFFFFFFF, ssrc)
        cast_header = struct.pack(
            ">BBHHB",
            (0x80 if is_key else 0) | 0x40,
            frame_id & 0xFF,
            packet_id,
            len(chunks) - 1,
            referenced & 0xFF,
        )
        packets.append((marker | VIDEO_PAYLOAD_TYPE, rtp_tail + cast_header + chunk))
    return packets


class ReceiverFeedback:
    def __init__(self):
        self.checkpoint = -1
        self.feedback_count = 0
        self.picture_loss_count = 0
        self.log_events = collections.Counter()
        self.lost = []

    def parse(self, data):
        self.lost = []
        offset = 0
        while offset + 4 <= len(data):
            first, packet_type, words = struct.unpack_from(">BBH", data, offset)
            body = data[offset + 4:offset + 4 + words * 4]
            subtype = first & 0x1F
            if packet_type == 206 and subtype == 15 and body[8:12] == b"CAST":
                self.parse_cast_feedback(body)
            elif packet_type == 206 and subtype == 1:
                self.picture_loss_count += 1
            elif packet_type == 204 and subtype == 2:
                self.parse_event_log(body)
            offset += 4 + words * 4

    def parse_cast_feedback(self, body):
        self.feedback_count += 1
        truncated, loss_count = body[12], body[13]
        advance = (truncated - self.checkpoint) & 0xFF
        if advance < 128:
            self.checkpoint += advance
        for index in range(loss_count):
            frame_low, packet_id, bit_vector = struct.unpack_from(">BHB", body, 16 + index * 4)
            frame_id = self.checkpoint + ((frame_low - self.checkpoint) & 0xFF)
            self.lost.append((frame_id, packet_id, bit_vector))

    def parse_event_log(self, body):
        # Body: SSRC, the name "CAST", then frame entries of 8 bytes plus 4 bytes per event.
        offset = 8
        while offset + 8 <= len(body):
            event_count = body[offset + 4] + 1
            offset += 8
            for _ in range(event_count):
                if offset + 4 > len(body):
                    return
                packed = struct.unpack_from(">H", body, offset + 2)[0]
                self.log_events[packed >> 12] += 1
                offset += 4


# ---- input: test clip ---- #
container = av.open(args.clip, format="h264")
frames = [
    (bytes(packet), bool(packet.is_keyframe))
    for packet in container.demux(video=0)
    if packet.size
]
width = container.streams.video[0].codec_context.width
height = container.streams.video[0].codec_context.height
container.close()
print(f"clip: {len(frames)} frames, {width}x{height}, key frames: {sum(key for _, key in frames)}")

# ---- device check ---- #
channel = CastChannel(args.host)
channel.connect(PLATFORM_RECEIVER)
for application in running_applications(channel):
    print(f"running now: {application.get('displayName')}")
    if is_playing(channel, application):
        channel.close()
        sys.exit("something is playing on the device; not starting")

# ---- launch the mirroring receiver ---- #
channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "LAUNCH", "appId": MIRRORING_APP_ID})
mirroring_session = None
launch_deadline = time.monotonic() + 20
while mirroring_session is None and time.monotonic() < launch_deadline:
    reply = wait_for(channel, {"RECEIVER_STATUS", "LAUNCH_ERROR"}, 5)
    if reply is None:
        continue
    if reply["type"] == "LAUNCH_ERROR":
        channel.close()
        sys.exit(f"LAUNCH refused: {reply}")
    for application in reply["status"].get("applications", []):
        if application.get("appId") == MIRRORING_APP_ID:
            mirroring_session = application
if mirroring_session is None:
    channel.close()
    sys.exit("the mirroring receiver did not start within 20 s")
print(f"LAUNCH accepted: {mirroring_session.get('displayName')}")

try:
    # ---- offer and answer ---- #
    transport_id = mirroring_session["transportId"]
    sender_ssrc = secrets.randbelow(500000) + 500001
    aes_key = secrets.token_bytes(16)
    iv_mask = secrets.token_bytes(16)
    video_stream = {
        "index": 0,
        "type": "video_source",
        "codecName": "h264",
        "rtpProfile": "cast",
        "rtpPayloadType": VIDEO_PAYLOAD_TYPE,
        "ssrc": sender_ssrc,
        "targetDelay": args.target_delay,
        "aesKey": aes_key.hex(),
        "aesIvMask": iv_mask.hex(),
        "timeBase": f"1/{VIDEO_CLOCK_RATE}",
        "channels": 1,
        "receiverRtcpEventLog": True,
        "maxFrameRate": str(args.fps),
        "maxBitRate": 5000000,
        "profile": "main",
        "level": "4",
        "protection": "",
        "errorRecoveryMode": "castv2",
        "resolutions": [{"width": width, "height": height}],
    }
    channel.connect(transport_id)
    channel.send(
        transport_id,
        WEBRTC_NAMESPACE,
        {
            "type": "OFFER",
            "seqNum": 1,
            "offer": {"castMode": "mirroring", "supportedStreams": [video_stream]},
        },
    )
    answer = wait_for(channel, {"ANSWER"}, 10)
    if answer is None:
        sys.exit("no ANSWER within 10 s")
    if answer.get("result") != "ok":
        sys.exit(f"OFFER refused: {answer.get('error')}")
    accepted = answer["answer"]
    print(f"ANSWER ok: udp port {accepted['udpPort']}, streams {accepted['sendIndexes']}")
    print(f"constraints: {json.dumps(accepted.get('constraints'))}")
    print(f"display: {json.dumps(accepted.get('display'))}")
    if args.handshake_only:
        sys.exit(0)

    # ---- stream the clip ---- #
    media_socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    media_socket.connect((args.host, accepted["udpPort"]))
    media_socket.setblocking(False)
    feedback = ReceiverFeedback()
    sent_packets = {}
    sequence = secrets.randbelow(65536)
    packet_count = 0
    octet_count = 0
    resent_count = 0
    next_frame = 0
    next_report = 0.0
    rtp_base = secrets.randbelow(1 << 31)
    stream_start = time.monotonic()

    def send_packet(second_byte, rest):
        global sequence, packet_count, octet_count
        media_socket.send(struct.pack(">BBH", 0x80, second_byte, sequence) + rest)
        sequence = (sequence + 1) & 0xFFFF
        packet_count += 1
        octet_count += len(rest) - 15

    last_frame_due = len(frames) / args.fps
    while time.monotonic() - stream_start < last_frame_due + 3:
        now = time.monotonic()
        elapsed = now - stream_start

        # Sender reports tie the RTP clock to wall-clock time.
        if now >= next_report:
            ntp_seconds, ntp_fraction = ntp_now()
            rtp_now = (rtp_base + int(elapsed * VIDEO_CLOCK_RATE)) & 0xFFFFFFFF
            media_socket.send(
                struct.pack(
                    ">BBHIIIIII", 0x80, 200, 6, sender_ssrc, ntp_seconds, ntp_fraction,
                    rtp_now, packet_count, octet_count & 0xFFFFFFFF,
                )
            )
            next_report = now + SENDER_REPORT_INTERVAL

        # New frames, held back when too many are unacknowledged.
        if (
            next_frame < len(frames)
            and elapsed >= next_frame / args.fps
            and next_frame - feedback.checkpoint <= MAX_UNACKED_FRAMES
        ):
            data, is_key = frames[next_frame]
            rtp_timestamp = rtp_base + int(next_frame * VIDEO_CLOCK_RATE / args.fps)
            encrypted = encrypt_frame(next_frame, data, aes_key, iv_mask)
            packets = packetize(next_frame, is_key, rtp_timestamp, encrypted, sender_ssrc)
            sent_packets[next_frame] = packets
            for second_byte, rest in packets:
                send_packet(second_byte, rest)
            next_frame += 1

        # Receiver feedback: acknowledgements and lost packets.
        readable, _, _ = select.select([media_socket], [], [], 0.002)
        if readable:
            try:
                feedback.parse(media_socket.recv(4096))
            except ConnectionRefusedError:
                sys.exit("the device closed its media port")
            for frame_id, packet_id, bit_vector in feedback.lost:
                packets = sent_packets.get(frame_id, [])
                if packet_id == 0xFFFF:
                    wanted = range(len(packets))
                else:
                    wanted = [packet_id] + [
                        packet_id + 1 + bit for bit in range(8) if bit_vector >> bit & 1
                    ]
                for index in wanted:
                    if index < len(packets):
                        send_packet(*packets[index])
                        resent_count += 1
            for frame_id in [key for key in sent_packets if key <= feedback.checkpoint]:
                del sent_packets[frame_id]
        if feedback.checkpoint >= len(frames) - 1 and elapsed > last_frame_due + 1:
            break

    # ---- output: result ---- #
    print(f"frames sent: {next_frame}/{len(frames)}, packets: {packet_count}, resent: {resent_count}")
    print(f"frames acknowledged by the device: {feedback.checkpoint + 1}")
    print(f"feedback messages: {feedback.feedback_count}, picture loss: {feedback.picture_loss_count}")
    print(
        f"device log: decoded {feedback.log_events[VIDEO_FRAME_DECODED]}, "
        f"rendered {feedback.log_events[VIDEO_FRAME_RENDERED]}, all {dict(feedback.log_events)}"
    )
finally:
    # ---- stop only the session this script started ---- #
    channel.request(
        PLATFORM_RECEIVER,
        RECEIVER_NAMESPACE,
        {"type": "STOP", "sessionId": mirroring_session["sessionId"]},
    )
    wait_for(channel, {"RECEIVER_STATUS"}, 5)
    channel.close()
    print("mirroring session stopped")
