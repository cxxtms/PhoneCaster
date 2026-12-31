"""Read-only: print whether the app on a Cast device is playing, paused or idle."""

import argparse
import json

from castv2 import CastChannel, PLATFORM_RECEIVER, RECEIVER_NAMESPACE

# ---- settings ---- #
MEDIA_NAMESPACE = "urn:x-cast:com.google.cast.media"

# ---- arguments ---- #
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("host", help="IP address of the Cast device")
args = parser.parse_args()


# ---- helpers ---- #
def wait_for(channel, message_type, timeout=5):
    while True:
        message = channel.receive(timeout)
        if message is None:
            return None, None
        payload = json.loads(message["payload"])
        if payload.get("type") == message_type:
            return message, payload


# ---- running app ---- #
channel = CastChannel(args.host)
channel.connect(PLATFORM_RECEIVER)
channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "GET_STATUS"})
_, receiver_status = wait_for(channel, "RECEIVER_STATUS")
applications = (receiver_status or {}).get("status", {}).get("applications", [])

# ---- output: playback state only, no titles ---- #
for application in applications:
    namespaces = [entry["name"] for entry in application.get("namespaces", [])]
    print(f"app: {application.get('displayName')}  has media channel: {MEDIA_NAMESPACE in namespaces}")
    if MEDIA_NAMESPACE in namespaces:
        channel.connect(application["transportId"])
        channel.request(application["transportId"], MEDIA_NAMESPACE, {"type": "GET_STATUS"})
        _, media_status = wait_for(channel, "MEDIA_STATUS")
        sessions = (media_status or {}).get("status", [])
        print(f"player states: {[session.get('playerState') for session in sessions]}")
channel.close()
