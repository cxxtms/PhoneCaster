"""Read-only: print what a Cast device is doing right now. Never launches or stops anything."""

import argparse
import json

from castv2 import CastChannel, PLATFORM_RECEIVER, RECEIVER_NAMESPACE

# ---- arguments ---- #
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("host", help="IP address of the Cast device")
args = parser.parse_args()

# ---- receiver status ---- #
channel = CastChannel(args.host)
channel.connect(PLATFORM_RECEIVER)
channel.request(PLATFORM_RECEIVER, RECEIVER_NAMESPACE, {"type": "GET_STATUS"})
status = None
while status is None:
    message = channel.receive(5)
    if message is None:
        break
    payload = json.loads(message["payload"])
    if payload.get("type") == "RECEIVER_STATUS":
        status = payload["status"]
channel.close()

# ---- output ---- #
if status is None:
    print("no status received")
else:
    print(f"active input: {status.get('isActiveInput')}  standby: {status.get('isStandBy')}")
    for application in status.get("applications", []):
        print(
            f"app: {application.get('displayName')} ({application.get('appId')})  "
            f"idle screen: {application.get('isIdleScreen')}  "
            f"status: {application.get('statusText')}"
        )
    if not status.get("applications"):
        print("no app running")
