"""Exercise a configured server through hbbs, hbbr, encrypted login and video.

Requires Python 3.11+, PyNaCl and grpcio-tools. Example:
  python scripts/test-live-relay.py --target-id 123456789
Uses the saved account credential in memory. Does not send input or save video.
"""
import argparse
import base64
import json
import hashlib
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import time
import tomllib
import urllib.request
import uuid

from nacl.public import Box, PrivateKey, PublicKey
from nacl.secret import SecretBox
from nacl.signing import VerifyKey


def report(stage, **details):
    print(json.dumps({"stage": stage, **details}), flush=True)


def recv_exact(stream, size):
    data = bytearray()
    while len(data) < size:
        part = stream.recv(size - len(data))
        if not part:
            raise ConnectionError("Stream closed")
        data.extend(part)
    return bytes(data)


def receive(stream):
    first = recv_exact(stream, 1)
    length = int.from_bytes(first + recv_exact(stream, (first[0] & 3)), "little") >> 2
    if length > 32 * 1024 * 1024:
        raise ValueError("Oversized frame")
    return recv_exact(stream, length)


def send(stream, payload):
    length = len(payload)
    size = next(n for n in range(1, 5) if length < (1 << (8 * n - 2)))
    stream.sendall(((length << 2) | (size - 1)).to_bytes(size, "little") + payload)


class FrameProbe:
    """累积 VP8、VP9 或 H.265 数据，在内存中解码最新完整画面。"""

    MAX_BYTES = 16 * 1024 * 1024
    PROBE_INTERVAL = 0.5
    WIDTH = 160
    HEIGHT = 90

    def __init__(self, codec, width, height):
        self.codec = codec
        self.width = width
        self.height = height
        self.frames = []
        self.total_bytes = 0
        self.waiting_for_key = False
        self.last_attempt = None

    def add(self, video):
        for frame in getattr(video, self.codec).frames:
            data = frame.data
            if not data:
                continue
            if frame.key:
                self.frames = []
                self.total_bytes = 0
                self.waiting_for_key = False
            elif self.waiting_for_key:
                continue
            self.frames.append(data)
            self.total_bytes += len(data)
            if self.total_bytes > self.MAX_BYTES:
                self.frames = []
                self.total_bytes = 0
                self.waiting_for_key = True

        now = time.monotonic()
        if not self.frames or (self.last_attempt is not None
                               and now - self.last_attempt < self.PROBE_INTERVAL):
            return None
        self.last_attempt = now
        return self._decode()

    def _ivf(self):
        fourcc = b'VP90' if self.codec == 'vp9s' else b'VP80'
        ivf = bytearray(struct.pack('<4sHH4sHHIIII', b'DKIF', 0, 32, fourcc,
                                    self.width, self.height, 1, 1, len(self.frames), 0))
        for i, data in enumerate(self.frames):
            ivf.extend(struct.pack('<IQ', len(data), i + 1))
            ivf.extend(data)
        return bytes(ivf)

    def _decode(self):
        if self.codec == 'h265s':
            fmt, payload = 'hevc', b''.join(self.frames)
        else:
            fmt, payload = 'ivf', self._ivf()
        try:
            result = subprocess.run(
                ['ffmpeg', '-v', 'error', '-f', fmt, '-i', 'pipe:0',
                 '-vf', f'scale={self.WIDTH}:{self.HEIGHT}', '-pix_fmt', 'gray',
                 '-f', 'rawvideo', 'pipe:1'],
                input=payload, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                timeout=10, check=False)
        except (OSError, subprocess.TimeoutExpired):
            return None
        frame_size = self.WIDTH * self.HEIGHT
        if result.returncode != 0 or len(result.stdout) < frame_size:
            return None
        pixels = result.stdout[-frame_size:]
        return min(pixels), max(pixels), len(self.frames)


def parse_host_port(raw, default_port):
    text = (raw or "").strip()
    for scheme in ("http://", "https://"):
        if text.lower().startswith(scheme):
            text = text[len(scheme):].strip()
            break
    text = text.split("/", 1)[0].strip()
    if text.startswith("["):
        end = text.find("]")
        if end != -1:
            host = text[1:end]
            rest = text[end + 1:]
            if rest.startswith(":") and rest[1:].isdigit():
                port = int(rest[1:])
                if 1 <= port <= 65535:
                    return host, port
            return host, default_port
    if text.count(":") == 1:
        host, _, port_text = text.partition(":")
        if port_text.isdigit():
            port = int(port_text)
            if 1 <= port <= 65535:
                return host, port
        return host, default_port
    return text, default_port


def format_host_port(host, port):
    return f"[{host}]:{port}" if ":" in host else f"{host}:{port}"


def run(args, rv, msg):
    config_dir = Path(args.config_dir)
    local = tomllib.loads((config_dir / "RustDesk_local.toml").read_text(encoding="utf-8"))
    options = tomllib.loads((config_dir / "RustDesk2.toml").read_text(encoding="utf-8"))["options"]
    token = local.get("options", {}).get("access_token", "")
    host, id_port = parse_host_port(options.get("custom-rendezvous-server", ""), 21116)
    server_key = options["key"]
    base = options.get("api-server") or f"http://{format_host_port(host, id_port - 2)}"

    def api(method, path, body=None):
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(base.rstrip("/") + path, data=data, method=method,
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=12) as response:
            return json.load(response)

    devices = api("GET", "/api/account/devices")["devices"] if token else []
    report("account_devices", credential_available=bool(token),
        devices=[{"id": d["id"], "online": d["online"]} for d in devices])
    ids = list(dict.fromkeys([args.target_id] + [d["id"] for d in devices]))
    with socket.create_connection((host, id_port - 1), timeout=12) as stream:
        send(stream, rv.RendezvousMessage(online_request=rv.OnlineRequest(peers=ids)).SerializeToString())
        response = rv.RendezvousMessage.FromString(receive(stream))
        states = response.online_response.states
        if len(states) != (len(ids) + 7) // 8:
            raise AssertionError("Malformed online response")
        online = {peer: bool(states[i // 8] & (0x80 >> (i % 8))) for i, peer in enumerate(ids)}
        report("rendezvous_online", states=online)

    remark_passed = None
    if args.check_remarks and not token:
        report("remark_survives_sync", skipped="Account is logged out")
    if args.check_remarks and token:
        test_id = str(800000000 + uuid.uuid4().int % 100000000)
        try:
            api("POST", "/api/account/devices/sync", {"id": test_id, "hostname": "relay-smoke-test"})
            api("PUT", "/api/account/devices/" + test_id, {"device_name": "smoke-remark"})
            result = api("POST", "/api/account/devices/sync", {
                "id": test_id, "device_name": "relay-smoke-test", "hostname": "relay-smoke-test"})
            saved = next(d for d in result["devices"] if d["id"] == test_id)
            remark_passed = saved["device_name"] == "smoke-remark"
            report("remark_survives_sync", passed=remark_passed)
        finally:
            api("DELETE", "/api/account/devices/" + test_id)
            report("temporary_device_removed")

    if not online.get(args.target_id):
        raise RuntimeError("Target is not registered online at hbbs")
    attempts = 3 if args.session_sid is not None else 2
    for attempt in range(1, attempts + 1):
        requester = "relay-smoke-" + uuid.uuid4().hex[:12]
        ticket = None
        if token and not args.use_local_password:
            ticket = api("POST", "/api/account/same-account-ticket", {
                "target_peer_id": args.target_id, "requester_peer_id": requester})["ticket"]
        with socket.create_connection((host, id_port), timeout=12) as stream:
            send(stream, rv.RendezvousMessage(punch_hole_request=rv.PunchHoleRequest(
                id=args.target_id, nat_type=2, licence_key=server_key, force_relay=True,
                version="1.5.5")).SerializeToString())
            initial = rv.RendezvousMessage.FromString(receive(stream))
            kind = initial.WhichOneof("union")
            if kind not in ("relay_response", "punch_hole_response"):
                raise RuntimeError("Unexpected punch response: " + str(kind))
            signed_identity = getattr(initial, kind).pk
            identity = rv.IdPk.FromString(VerifyKey(base64.b64decode(server_key)).verify(signed_identity))
            if identity.id != args.target_id:
                raise AssertionError("Server returned a different peer identity")
            report("peer_discovery", peer_identity_verified=True, attempt=attempt)
        if kind == "relay_response" and initial.relay_response.uuid:
            if initial.relay_response.refuse_reason:
                raise RuntimeError("Peer refused relay request")
            relay_uuid = str(uuid.UUID(initial.relay_response.uuid))
            reported_relay = initial.relay_response.relay_server
            report("rendezvous_relay", accepted=True, peer_identity_verified=True,
                   reused_initial_response=True)
        else:
            relay_uuid = str(uuid.uuid4())
            with socket.create_connection((host, id_port), timeout=12) as stream:
                send(stream, rv.RendezvousMessage(request_relay=rv.RequestRelay(
                    id=args.target_id, uuid=relay_uuid,
                    relay_server=format_host_port(host, id_port + 1), secure=True)).SerializeToString())
                reply = rv.RendezvousMessage.FromString(receive(stream))
                if reply.WhichOneof("union") != "relay_response" or reply.relay_response.refuse_reason:
                    raise RuntimeError("hbbs did not accept relay request")
                reported_relay = reply.relay_response.relay_server
                report("rendezvous_relay", accepted=True, peer_identity_verified=True)

        relay_raw = (reported_relay or "").strip() or (options.get("relay-server") or "").strip()
        if relay_raw:
            relay_host, relay_port = parse_host_port(relay_raw, id_port + 1)
        else:
            relay_host, relay_port = host, id_port + 1

        selected = False
        info = None
        with socket.create_connection((relay_host, relay_port), timeout=12) as stream:
            send(stream, rv.RendezvousMessage(request_relay=rv.RequestRelay(
                id=args.target_id, uuid=relay_uuid, licence_key=server_key)).SerializeToString())
            signed = msg.Message.FromString(receive(stream))
            if signed.WhichOneof("union") != "signed_id":
                raise RuntimeError("Relay did not deliver peer key exchange")
            peer = rv.IdPk.FromString(VerifyKey(identity.pk).verify(signed.signed_id.id))
            if peer.id != args.target_id:
                raise AssertionError("Peer signed a different identity")
            private_key = PrivateKey.generate()
            session_key = os.urandom(32)
            wrapped = Box(private_key, PublicKey(peer.pk)).encrypt(session_key, bytes(24)).ciphertext
            send(stream, msg.Message(public_key=msg.PublicKey(
                asymmetric_value=bytes(private_key.public_key), symmetric_value=wrapped)).SerializeToString())
            cipher = SecretBox(session_key)
            rx_seq = tx_seq = 0

            def send_encrypted(message):
                nonlocal tx_seq
                tx_seq += 1
                nonce = tx_seq.to_bytes(8, "little") + bytes(16)
                send(stream, cipher.encrypt(message.SerializeToString(), nonce).ciphertext)

            def receive_encrypted():
                nonlocal rx_seq
                payload = receive(stream)
                if len(payload) > 1:
                    rx_seq += 1
                    payload = cipher.decrypt(payload, rx_seq.to_bytes(8, "little") + bytes(16))
                return msg.Message.FromString(payload)

            challenge = receive_encrypted()
            if challenge.WhichOneof("union") != "hash":
                raise RuntimeError("Peer did not send an encrypted authentication challenge")
            report("relay_peer_encryption", verified=True)
            if args.real_codec:
                option = msg.OptionMessage(disable_audio=2, disable_clipboard=2,
                    disable_keyboard=2, enable_file_transfer=1, custom_fps=60,
                    supported_decoding=msg.SupportedDecoding(
                        ability_vp9=1, ability_h264=1, ability_h265=1,
                        ability_vp8=1, ability_av1=1,
                        i444=msg.CodecAbility(vp9=True, av1=True)))
            else:
                option = msg.OptionMessage(disable_audio=2, disable_clipboard=2,
                    disable_keyboard=2, enable_file_transfer=1, custom_fps=5,
                    supported_decoding=msg.SupportedDecoding(ability_vp9=1, ability_vp8=1))
            if ticket:
                password = ("__uu_same_account__:" + ticket).encode()
            elif args.use_local_password:
                import winreg
                config = tomllib.loads((config_dir / "RustDesk.toml").read_text(encoding="utf-8"))
                with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Cryptography",
                                    access=winreg.KEY_READ | winreg.KEY_WOW64_64KEY) as registry:
                    machine_id = winreg.QueryValueEx(registry, "MachineGuid")[0].encode()
                keys = [machine_id[:32].ljust(32, b"\0"), bytes(config["key_pair"][1])]

                def decrypt_saved(value):
                    if not value.startswith(("00", "01")):
                        return value.encode()
                    payload = base64.b64decode(value[2:])
                    for key in keys:
                        try:
                            if payload[0] == 1:
                                return SecretBox(key).decrypt(payload[25:], payload[1:25])
                            return SecretBox(key).decrypt(payload, bytes(24))
                        except Exception:
                            pass
                    raise ValueError("Cannot decrypt local configuration")

                local_id = decrypt_saved(config["enc_id"]).decode()
                if local_id != args.target_id:
                    raise ValueError("Local-password test must target this machine's own ID")
                permanent = decrypt_saved(config["password"])
                if config["password"].startswith("01"):
                    if config["salt"] != challenge.hash.salt or not permanent.startswith(b"00"):
                        raise ValueError("Running peer has different password storage or salt")
                    h1 = base64.b64decode(permanent[2:])
                else:
                    h1 = hashlib.sha256(permanent + challenge.hash.salt.encode()).digest()
                password = hashlib.sha256(h1 + challenge.hash.challenge.encode()).digest()
            else:
                raise RuntimeError("Log into the account client or select --use-local-password")
            send_encrypted(msg.Message(login_request=msg.LoginRequest(username=args.target_id,
                password=password, my_id=requester,
                my_name="Relay smoke test", my_platform="Windows", version="1.5.5", option=option)))
            deadline = time.monotonic() + 20
            content_deadline = None
            authenticated = False
            frame_probe = None
            while time.monotonic() < deadline:
                try:
                    message = receive_encrypted()
                except (ConnectionError, OSError):
                    if selected:
                        break
                    raise
                kind = message.WhichOneof("union")
                if kind == "login_response":
                    if message.login_response.WhichOneof("union") == "error":
                        raise RuntimeError("Peer rejected login: " + message.login_response.error)
                    authenticated = True
                    content_deadline = time.monotonic() + 12
                    info = message.login_response.peer_info
                    sessions = info.windows_sessions
                    if args.inspect:
                        report("peer_info",
                            hostname=info.hostname,
                            displays=[{"width": d.width, "height": d.height, "name": d.name}
                                      for d in info.displays],
                            current_display=info.current_display,
                            windows_sessions={
                                "current_sid": sessions.current_sid,
                                "sessions": [{"sid": s.sid, "name": s.name}
                                             for s in sessions.sessions],
                            },
                            encoding={
                                "h264": info.encoding.h264 if info.encoding else False,
                                "h265": info.encoding.h265 if info.encoding else False,
                                "vp8": info.encoding.vp8 if info.encoding else False,
                                "av1": info.encoding.av1 if info.encoding else False,
                            })
                        return
                    report("account_ticket_login" if ticket else "password_login", authenticated=True,
                        displays=len(info.displays))
                    if sessions.sessions:
                        known = {s.sid: s.name for s in sessions.sessions}
                        report("windows_sessions", current_sid=sessions.current_sid,
                               sessions=[{"sid": s.sid, "name": s.name} for s in sessions.sessions])
                        desired = (args.session_sid if args.session_sid is not None
                                   else sessions.current_sid)
                        if args.session_sid is not None and desired not in known:
                            raise RuntimeError(f"Requested session {desired} is not available: {known}")
                        report("select_session", sid=desired, name=known.get(desired, ""))
                        send_encrypted(msg.Message(misc=msg.Misc(selected_sid=desired)))
                        selected = True
                        if desired != sessions.current_sid:
                            continue
                elif kind == "test_delay" and not message.test_delay.from_client:
                    send_encrypted(message)
                elif kind == "video_frame":
                    if not authenticated or info is None:
                        raise AssertionError("Video arrived before authentication")
                    codec = message.video_frame.WhichOneof("union")
                    report("video_frame", received=True, codec=codec,
                           bytes=message.video_frame.ByteSize())
                    if args.probe_frame:
                        if codec in ("vp8s", "vp9s", "h265s"):
                            display_idx = message.video_frame.display
                            if display_idx >= len(info.displays):
                                raise RuntimeError(
                                    f"Video frame references display {display_idx}, "
                                    f"but login reported {len(info.displays)} displays")
                            display = info.displays[display_idx]
                            if frame_probe is None or frame_probe.codec != codec:
                                frame_probe = FrameProbe(codec, display.width, display.height)
                            decoded = frame_probe.add(message.video_frame)
                            if decoded is None:
                                if (args.wait_content and content_deadline is not None
                                        and time.monotonic() < content_deadline):
                                    report("frame_not_ready", reason="decode")
                                    continue
                                raise ValueError("Unable to decode video frame")
                            low, high, frame_count = decoded
                            report("decoded", width=display.width, height=display.height,
                                   low=low, high=high, frames=frame_count)
                            if high - low < 3:
                                if (args.wait_content and content_deadline is not None
                                        and time.monotonic() < content_deadline):
                                    report("frame_not_ready", reason="uniform")
                                    continue
                                raise ValueError("Decoded frame appears uniform")
                        else:
                            report("decoded", skipped=f"codec {codec}")
                    if args.check_remarks and remark_passed is not True:
                        raise RuntimeError("Remark verification failed or requires account login")
                    return
        if selected:
            time.sleep(1)
            continue
        raise TimeoutError("No video frame after authentication")
    raise TimeoutError("No video frame after session selection")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target-id", required=True)
    parser.add_argument('--probe-frame', action='store_true', help='Decode the first VP8/VP9/H.265 frame in memory using ffmpeg')
    parser.add_argument('--wait-content', action='store_true',
                        help='With --probe-frame, keep waiting for a non-uniform decoded frame for up to 12 seconds')
    parser.add_argument('--inspect', action='store_true', help='Print peer display and Windows session info, then exit')
    parser.add_argument('--real-codec', action='store_true',
                        help='Advertise H264/H265/AV1 like the desktop client so the server may choose hardware encoding')
    parser.add_argument('--session-sid', type=int,
                        help='Select a Windows session SID reported by peer_info')
    parser.add_argument("--config-dir", default=str(Path(os.environ.get("APPDATA", "~")) / "RustDesk/config"))
    parser.add_argument("--use-local-password", action="store_true",
                        help="Authenticate to this machine using its saved permanent password")
    parser.add_argument("--check-remarks", action="store_true", help="Create and remove a temporary account device")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    with tempfile.TemporaryDirectory(prefix="rustdesk-proto-") as generated:
        for source in [root / "rustdesk/libs/hbb_common/protos/rendezvous.proto",
                       root / "rustdesk/libs/base/protos/message.proto"]:
            subprocess.run([sys.executable, "-m", "grpc_tools.protoc", "-I", str(source.parent),
                            "--python_out=" + generated, str(source)], check=True)
        sys.path.insert(0, generated)
        import rendezvous_pb2
        import message_pb2
        run(args, rendezvous_pb2, message_pb2)


if __name__ == "__main__":
    main()
