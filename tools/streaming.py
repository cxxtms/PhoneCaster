"""Cast Streaming media: encryption, packets, receiver feedback and sender reports."""

import secrets
import struct
import time

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

# ---- settings ---- #
MAX_PACKET_PAYLOAD = 1400
NTP_EPOCH_OFFSET = 2208988800


# ---- helpers ---- #
def ntp_now():
    now = time.time() + NTP_EPOCH_OFFSET
    seconds = int(now)
    return seconds, int((now - seconds) * (1 << 32))


def crypt_frame(frame_id, data, aes_key, iv_mask):
    """AES-CTR, so the same call encrypts and decrypts."""
    nonce = bytearray(16)
    struct.pack_into(">I", nonce, 8, frame_id & 0xFFFFFFFF)
    counter = bytes(left ^ right for left, right in zip(nonce, iv_mask))
    encryptor = Cipher(algorithms.AES(aes_key), modes.CTR(counter)).encryptor()
    return encryptor.update(data) + encryptor.finalize()


# ---- one audio or video stream ---- #
class OutgoingStream:
    def __init__(self, payload_type, clock_rate, send):
        self.payload_type = payload_type
        self.clock_rate = clock_rate
        self.send = send
        self.ssrc = secrets.randbelow(500000) + 500001
        self.aes_key = secrets.token_bytes(16)
        self.iv_mask = secrets.token_bytes(16)
        self.next_frame = 0
        self.checkpoint = -1
        self.sequence = secrets.randbelow(65536)
        self.packet_count = 0
        self.octet_count = 0
        self.resent_count = 0
        self.pending = {}
        self.feedback_ssrcs = set()

    def offer(self, index, details):
        return dict(
            details,
            index=index,
            rtpProfile="cast",
            rtpPayloadType=self.payload_type,
            ssrc=self.ssrc,
            targetDelay=400,
            aesKey=self.aes_key.hex(),
            aesIvMask=self.iv_mask.hex(),
            timeBase=f"1/{self.clock_rate}",
        )

    def send_frame(self, data, is_key, rtp_timestamp):
        frame_id = self.next_frame
        self.next_frame += 1
        encrypted = crypt_frame(frame_id, data, self.aes_key, self.iv_mask)
        chunks = [
            encrypted[start:start + MAX_PACKET_PAYLOAD]
            for start in range(0, len(encrypted), MAX_PACKET_PAYLOAD)
        ] or [b""]
        referenced = frame_id if is_key else frame_id - 1
        packets = []
        for packet_id, chunk in enumerate(chunks):
            marker = 0x80 if packet_id == len(chunks) - 1 else 0
            header = struct.pack(
                ">IIBBHHB", rtp_timestamp & 0xFFFFFFFF, self.ssrc,
                (0x80 if is_key else 0) | 0x40, frame_id & 0xFF,
                packet_id, len(chunks) - 1, referenced & 0xFF,
            )
            packets.append((marker | self.payload_type, header + chunk))
        self.pending[frame_id] = packets
        for packet in packets:
            self.send_packet(packet)

    def send_packet(self, packet):
        second_byte, rest = packet
        self.send(struct.pack(">BBH", 0x80, second_byte, self.sequence) + rest)
        self.sequence = (self.sequence + 1) & 0xFFFF
        self.packet_count += 1
        self.octet_count += len(rest) - 15

    def send_report(self, rtp_now):
        seconds, fraction = ntp_now()
        self.send(
            struct.pack(
                ">BBHIIIIII", 0x80, 200, 6, self.ssrc, seconds, fraction,
                rtp_now & 0xFFFFFFFF, self.packet_count, self.octet_count & 0xFFFFFFFF,
            )
        )

    def handle_feedback(self, data):
        offset = 0
        while offset + 4 <= len(data):
            first, packet_type, words = struct.unpack_from(">BBH", data, offset)
            body = data[offset + 4:offset + 4 + words * 4]
            offset += 4 + words * 4
            if packet_type != 206 or first & 0x1F != 15 or body[8:12] != b"CAST":
                continue
            receiver_ssrc, sender_ssrc = struct.unpack_from(">II", body)
            if sender_ssrc != self.ssrc:
                continue
            self.feedback_ssrcs.add(receiver_ssrc)
            advance = (body[12] - self.checkpoint) & 0xFF
            if advance < 128:
                self.checkpoint += advance
            for index in range(body[13]):
                frame_low, packet_id, bits = struct.unpack_from(">BHB", body, 16 + index * 4)
                self.resend(self.checkpoint + ((frame_low - self.checkpoint) & 0xFF), packet_id, bits)
        for frame_id in [key for key in self.pending if key <= self.checkpoint]:
            del self.pending[frame_id]

    def resend(self, frame_id, packet_id, bits):
        packets = self.pending.get(frame_id, [])
        if packet_id == 0xFFFF:
            wanted = range(len(packets))
        else:
            wanted = [packet_id] + [packet_id + 1 + bit for bit in range(8) if bits >> bit & 1]
        for index in wanted:
            if index < len(packets):
                self.send_packet(packets[index])
                self.resent_count += 1
