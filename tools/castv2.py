"""Minimal CASTV2 control channel: TLS on port 8009 with length-prefixed protobuf messages."""

import json
import socket
import ssl
import struct
import time

# ---- settings ---- #
CONNECTION_NAMESPACE = "urn:x-cast:com.google.cast.tp.connection"
HEARTBEAT_NAMESPACE = "urn:x-cast:com.google.cast.tp.heartbeat"
RECEIVER_NAMESPACE = "urn:x-cast:com.google.cast.receiver"
WEBRTC_NAMESPACE = "urn:x-cast:com.google.cast.webrtc"
PLATFORM_RECEIVER = "receiver-0"


# ---- helpers: protobuf wire format ---- #
def encode_varint(value):
    encoded = bytearray()
    while True:
        low_bits = value & 0x7F
        value >>= 7
        if value:
            encoded.append(low_bits | 0x80)
        else:
            encoded.append(low_bits)
            return bytes(encoded)


def decode_varint(buffer, offset):
    value = 0
    shift = 0
    while True:
        current = buffer[offset]
        offset += 1
        value |= (current & 0x7F) << shift
        if not current & 0x80:
            return value, offset
        shift += 7


def encode_text_field(field_number, text):
    raw = text.encode("utf-8")
    return encode_varint(field_number << 3 | 2) + encode_varint(len(raw)) + raw


def encode_cast_message(source, destination, namespace, payload):
    return b"".join(
        [
            encode_varint(1 << 3) + encode_varint(0),
            encode_text_field(2, source),
            encode_text_field(3, destination),
            encode_text_field(4, namespace),
            encode_varint(5 << 3) + encode_varint(0),
            encode_text_field(6, payload),
        ]
    )


def decode_cast_message(buffer):
    fields = {}
    offset = 0
    while offset < len(buffer):
        key, offset = decode_varint(buffer, offset)
        if key & 7 == 0:
            fields[key >> 3], offset = decode_varint(buffer, offset)
        elif key & 7 == 2:
            length, offset = decode_varint(buffer, offset)
            fields[key >> 3] = buffer[offset:offset + length]
            offset += length
        else:
            raise ValueError(f"unexpected protobuf wire type {key & 7}")
    return {
        "source": fields.get(2, b"").decode("utf-8"),
        "destination": fields.get(3, b"").decode("utf-8"),
        "namespace": fields.get(4, b"").decode("utf-8"),
        "payload": fields.get(6, b"").decode("utf-8", "replace"),
    }


# ---- control channel ---- #
class CastChannel:
    def __init__(self, host, port=8009, sender_id="sender-probe", timeout=5.0):
        # Cast devices use self-signed certificates, so there is no CA to check against.
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        raw_socket = socket.create_connection((host, port), timeout=timeout)
        self.local_address = raw_socket.getsockname()[0]
        self.socket = context.wrap_socket(raw_socket)
        self.sender_id = sender_id
        self.request_id = 0
        self.buffer = b""

    def send(self, destination, namespace, message):
        body = encode_cast_message(self.sender_id, destination, namespace, json.dumps(message))
        self.socket.sendall(struct.pack(">I", len(body)) + body)

    def connect(self, destination):
        self.send(destination, CONNECTION_NAMESPACE, {"type": "CONNECT"})

    def request(self, destination, namespace, message):
        self.request_id += 1
        self.send(destination, namespace, dict(message, requestId=self.request_id))
        return self.request_id

    def receive(self, timeout):
        """Return the next message, or None on timeout. Heartbeats are answered here."""
        deadline = time.monotonic() + timeout
        while True:
            if len(self.buffer) >= 4:
                length = struct.unpack(">I", self.buffer[:4])[0]
                if len(self.buffer) >= 4 + length:
                    message = decode_cast_message(self.buffer[4:4 + length])
                    self.buffer = self.buffer[4 + length:]
                    if message["namespace"] == HEARTBEAT_NAMESPACE:
                        if json.loads(message["payload"]).get("type") == "PING":
                            self.send(message["source"], HEARTBEAT_NAMESPACE, {"type": "PONG"})
                        continue
                    return message
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            self.socket.settimeout(remaining)
            try:
                chunk = self.socket.recv(65536)
            except (socket.timeout, ssl.SSLWantReadError):
                return None
            if not chunk:
                raise ConnectionError("the Cast device closed the connection")
            self.buffer += chunk

    def close(self):
        self.socket.close()
