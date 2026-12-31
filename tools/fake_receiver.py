"""A stand-in Chromecast for tests, reachable only from this Mac (and its emulators).

It accepts mirroring sessions, drops some packets on purpose to test resending, decrypts
picture and sound, and saves each session as session-N.h264, session-N.wav and session-N.json.
"""

import argparse
import datetime
import json
import pathlib
import random
import socket
import ssl
import struct
import tempfile
import threading
import time
import wave

import av
import numpy
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

from castv2 import (
    CONNECTION_NAMESPACE,
    RECEIVER_NAMESPACE,
    WEBRTC_NAMESPACE,
    decode_cast_message,
    encode_cast_message,
)
from streaming import crypt_frame

# ---- settings ---- #
LISTEN_ADDRESS = "127.0.0.1"
CONTROL_PORT = 8009
MIRRORING_APP_ID = "0F5096E8"
FEEDBACK_INTERVAL = 0.03
OPUS_HEADER = b"OpusHead" + struct.pack("<BBHIhB", 1, 2, 0, 48000, 0, 0)

# ---- arguments ---- #
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("output", type=pathlib.Path, help="folder for the received sessions")
parser.add_argument("--sessions", type=int, default=1, help="how many sessions to accept")
parser.add_argument("--drop-rate", type=float, default=0.03, help="share of packets to drop")
parser.add_argument("--launch-delay", type=float, default=0, help="seconds the receiver takes to start")
parser.add_argument("--timeout", type=float, default=600, help="seconds to wait for a session")
args = parser.parse_args()
args.output.mkdir(parents=True, exist_ok=True)


# ---- helpers: certificate ---- #
def self_signed_context():
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "fake-chromecast")])
    now = datetime.datetime.utcnow()
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=2))
        .sign(key, hashes.SHA256())
    )
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    with tempfile.NamedTemporaryFile(suffix=".pem") as pem_file:
        pem_file.write(
            key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.TraditionalOpenSSL,
                serialization.NoEncryption(),
            )
        )
        pem_file.write(certificate.public_bytes(serialization.Encoding.PEM))
        pem_file.flush()
        context.load_cert_chain(pem_file.name)
    return context


# ---- one incoming stream ---- #
class IncomingStream:
    def __init__(self, offer):
        self.offer = offer
        self.is_audio = offer["type"] == "audio_source"
        self.clock_rate = int(offer["timeBase"].split("/")[1])
        self.aes_key = bytes.fromhex(offer["aesKey"])
        self.iv_mask = bytes.fromhex(offer["aesIvMask"])
        self.receiver_ssrc = 4242 + offer["index"]
        self.checkpoint = -1
        self.highest_frame = -1
        self.partial = {}
        self.frames = []
        self.clock = None
        self.dropped = 0

    def handle(self, data):
        if data[1] == 200:
            seconds, fraction, rtp_time = struct.unpack_from(">III", data, 8)
            self.clock = (seconds + fraction / (1 << 32), rtp_time)
            return
        if random.random() < args.drop_rate:
            self.dropped += 1
            return
        rtp_time = struct.unpack_from(">I", data, 4)[0]
        flags, frame_low, packet_id, last_packet, _ = struct.unpack_from(">BBHHB", data, 12)
        frame_id = self.checkpoint + ((frame_low - self.checkpoint) & 0xFF)
        if frame_id == self.checkpoint or frame_id - self.checkpoint > 200:
            return
        self.highest_frame = max(self.highest_frame, frame_id)
        frame = self.partial.setdefault(
            frame_id, {"packets": {}, "count": last_packet + 1, "key": bool(flags & 0x80), "rtp": rtp_time}
        )
        frame["packets"][packet_id] = data[19:]
        while self.is_complete(self.checkpoint + 1):
            self.checkpoint += 1
            self.finish(self.checkpoint, self.partial.pop(self.checkpoint))

    def is_complete(self, frame_id):
        frame = self.partial.get(frame_id)
        return frame is not None and len(frame["packets"]) == frame["count"]

    def finish(self, frame_id, frame):
        encrypted = b"".join(frame["packets"][index] for index in range(frame["count"]))
        self.frames.append({
            "data": crypt_frame(frame_id, encrypted, self.aes_key, self.iv_mask),
            "key": frame["key"],
            "rtp": frame["rtp"],
            "arrived": time.time(),
            "clock": self.clock,
        })

    def feedback(self):
        losses = []
        for frame_id in range(self.checkpoint + 1, self.highest_frame + 1):
            frame = self.partial.get(frame_id)
            if frame is None:
                losses.append(struct.pack(">BHB", frame_id & 0xFF, 0xFFFF, 0))
                continue
            missing = [index for index in range(frame["count"]) if index not in frame["packets"]]
            losses.extend(struct.pack(">BHB", frame_id & 0xFF, index, 0) for index in missing)
        losses = losses[:200]
        body = struct.pack(">II4sBBH", self.receiver_ssrc, self.offer["ssrc"], b"CAST",
                           self.checkpoint & 0xFF, len(losses), 400) + b"".join(losses)
        return struct.pack(">BBH", 0x80 | 15, 206, len(body) // 4) + body

    def capture_time(self, frame):
        """Wall-clock time at which the sender captured a frame, from its sender reports."""
        clock = frame["clock"] or self.clock
        if clock is None:
            return None
        difference = (frame["rtp"] - clock[1] + (1 << 31)) % (1 << 32) - (1 << 31)
        return clock[0] - 2208988800 + difference / self.clock_rate


# ---- media receiver ---- #
class MediaReceiver(threading.Thread):
    def __init__(self, offers):
        super().__init__(daemon=True)
        self.streams = {offer["ssrc"]: IncomingStream(offer) for offer in offers}
        self.socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.socket.bind((LISTEN_ADDRESS, 0))
        self.socket.settimeout(0.01)
        self.port = self.socket.getsockname()[1]
        self.running = True
        self.problems = []

    def run(self):
        sender = None
        next_feedback = 0.0
        while self.running:
            try:
                data, sender = self.socket.recvfrom(4096)
                ssrc = struct.unpack_from(">I", data, 4 if data[1] == 200 else 8)[0]
                stream = self.streams.get(ssrc)
                if stream is None or (data[1] != 200 and data[1] & 0x7F != stream.offer["rtpPayloadType"]):
                    self.problems.append(f"unexpected packet {data[:12].hex()}")
                else:
                    stream.handle(data)
            except socket.timeout:
                pass
            if sender and time.monotonic() >= next_feedback:
                for stream in self.streams.values():
                    self.socket.sendto(stream.feedback(), sender)
                next_feedback = time.monotonic() + FEEDBACK_INTERVAL


# ---- control channel ---- #
def read_exactly(connection, size):
    data = b""
    while len(data) < size:
        chunk = connection.recv(size - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def reply(connection, message, namespace, payload):
    body = encode_cast_message(message["destination"], message["source"], namespace, json.dumps(payload))
    connection.sendall(struct.pack(">I", len(body)) + body)


def serve(connection):
    media = None
    application = {
        "appId": MIRRORING_APP_ID,
        "displayName": "Fake Mirroring",
        "sessionId": "session-1",
        "transportId": "transport-1",
        "namespaces": [{"name": WEBRTC_NAMESPACE}],
    }
    try:
        while True:
            size = struct.unpack(">I", read_exactly(connection, 4))[0]
            message = decode_cast_message(read_exactly(connection, size))
            payload = json.loads(message["payload"])
            kind = payload.get("type")
            if kind == "LAUNCH" and payload.get("appId") == MIRRORING_APP_ID:
                time.sleep(args.launch_delay)
                # Real devices first send this, with a text status.
                reply(connection, message, RECEIVER_NAMESPACE,
                      {"type": "LAUNCH_STATUS", "launchRequestId": payload["requestId"], "status": "USER_ALLOWED"})
                reply(connection, message, RECEIVER_NAMESPACE,
                      {"type": "RECEIVER_STATUS", "requestId": payload["requestId"],
                       "status": {"applications": [application]}})
            elif kind == "OFFER":
                offers = payload["offer"]["supportedStreams"]
                media = MediaReceiver(offers)
                media.start()
                answer = {
                    "udpPort": media.port,
                    "sendIndexes": [offer["index"] for offer in offers],
                    "ssrcs": [media.streams[offer["ssrc"]].receiver_ssrc for offer in offers],
                }
                reply(connection, message, WEBRTC_NAMESPACE,
                      {"type": "ANSWER", "seqNum": payload["seqNum"], "result": "ok", "answer": answer})
            elif kind == "STOP":
                return media, payload.get("sessionId") == application["sessionId"]
    except (ConnectionError, ssl.SSLError, socket.timeout):
        return media, False


# ---- output helpers ---- #
def save_sound(stream, path):
    decoder = av.CodecContext.create("opus", "r")
    decoder.extradata = OPUS_HEADER
    blocks = []
    for frame in stream.frames:
        for decoded in decoder.decode(av.Packet(frame["data"])):
            samples = decoded.to_ndarray()
            blocks.append(samples if samples.shape[0] == 2 else samples.reshape(-1, 2).T)
    if not blocks:
        return
    sound = numpy.concatenate(blocks, axis=1)
    if sound.dtype.kind == "f":
        sound = (numpy.clip(sound, -1, 1) * 32767).astype("<i2")
    with wave.open(str(path), "wb") as wave_file:
        wave_file.setnchannels(2)
        wave_file.setsampwidth(2)
        wave_file.setframerate(48000)
        wave_file.writeframes(sound.T.tobytes())


def save_session(number, media, stopped_cleanly):
    summary = {"stopped_cleanly": stopped_cleanly, "problems": media.problems[:3]}
    for stream in media.streams.values():
        name = "audio" if stream.is_audio else "video"
        if stream.is_audio:
            save_sound(stream, args.output / f"session-{number}.wav")
        else:
            (args.output / f"session-{number}.h264").write_bytes(b"".join(frame["data"] for frame in stream.frames))
        summary[name] = {
            "captured": [stream.capture_time(frame) for frame in stream.frames],
            "arrived": [frame["arrived"] for frame in stream.frames],
            "rtp": [frame["rtp"] for frame in stream.frames],
        }
        arrivals = summary[name]["arrived"]
        duration = arrivals[-1] - arrivals[0] if len(arrivals) > 1 else 0
        print(f"session {number} {name}: {len(arrivals)} frames in {duration:.1f} s, "
              f"{stream.dropped} packets dropped on purpose", flush=True)
    print(f"session {number}: stopped cleanly {stopped_cleanly}, problems {summary['problems'] or 'none'}", flush=True)
    (args.output / f"session-{number}.json").write_text(json.dumps(summary))


# ---- sessions ---- #
tls_context = self_signed_context()
listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
listener.bind((LISTEN_ADDRESS, CONTROL_PORT))
listener.listen(1)
listener.settimeout(args.timeout)
print("fake receiver ready", flush=True)
for session_number in range(1, args.sessions + 1):
    raw_connection, _ = listener.accept()
    raw_connection.settimeout(args.timeout)
    media_receiver, clean = serve(tls_context.wrap_socket(raw_connection, server_side=True))
    if media_receiver is None:
        print(f"session {session_number}: no stream was offered, stopped cleanly {clean}", flush=True)
        continue
    media_receiver.running = False
    media_receiver.join()
    save_session(session_number, media_receiver, clean)
