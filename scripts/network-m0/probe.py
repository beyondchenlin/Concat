# SPDX-License-Identifier: AGPL-3.0-or-later
"""M0 loopback test fixture. Never binds a LAN address or modifies a production APK."""
import argparse
import datetime as dt
import hashlib
import io
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import ssl
import subprocess
import tempfile
import threading
import time
import wave
from http.server import BaseHTTPRequestHandler, HTTPServer

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from zeroconf import ServiceInfo, Zeroconf

ROOT = Path(__file__).resolve().parents[2]
TEXT = "清晨六点，第一班列车穿过山谷。"
APP = "com.beyondchenlin.bkcut.synctest"
PROMPT = "wide cinematic landscape, winding mountain road after rain at sunrise, pine forest, low mist, golden light, detailed photography, no people"
KIND = "_bkcut-gen._tcp.local."


def tls_context(folder, addresses):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "BK CUT disposable M0 fixture")])
    now = dt.datetime.now(dt.timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - dt.timedelta(minutes=5))
            .not_valid_after(now + dt.timedelta(hours=1))
            .add_extension(x509.SubjectAlternativeName([
                x509.IPAddress(ipaddress.ip_address(ip)) for ip in addresses
            ]), critical=False).sign(key, hashes.SHA256()))
    pem = cert.public_bytes(serialization.Encoding.PEM)
    path = folder / "ephemeral.pem"
    path.write_bytes(pem + key.private_bytes(serialization.Encoding.PEM,
                     serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(path)
    path.unlink()
    return ctx, pem.decode("ascii")


def ready(path, manifest):
    return all((path / item["path"]).is_file() and
               (path / item["path"]).stat().st_size == item["bytes"] for item in manifest)


def validate_models(args, manifest):
    if not ready(args.qwen, manifest):
        raise ValueError("missing Qwen weights")
    for item in manifest:
        h = hashlib.sha256()
        with (args.qwen / item["path"]).open("rb") as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                h.update(block)
        if h.hexdigest() != item["sha256"]:
            raise ValueError("weight mismatch: " + item["path"])


def recognize(args, folder, inp, duration):
    """Use the real Windows executable, without a project or editing RPC."""
    root = folder / "bkcut-sync-test-data"
    root.mkdir(exist_ok=True)
    (root / ".bkcut-sync-test").write_text("BK CUT isolated sync data v1")
    env = dict(os.environ, BK_CUT_SYNC_TEST_ROOT=str(root))
    order = dict(config=str(root), data=str(args.models), request=dict(
        path=str(inp), audioStream=None, sourceStart=0.0, window=duration,
        modelId="tiny", language="zh"))
    # The worker cancels on EOF. Keep stdin open until the final receipt.
    with subprocess.Popen([args.desktop, "--worker", "transcribe"], cwd=folder,
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, env=env) as process:
        timer = threading.Timer(120, process.kill)
        timer.start()
        try:
            process.stdin.write((json.dumps(order) + "\n").encode())
            process.stdin.flush()
            for line in process.stdout:
                event = json.loads(line)
                if isinstance(event, dict) and "done" in event:
                    # Layout may use estimated word timing. Never claim forced alignment.
                    segments = [{k: part[k] for k in ("start", "end", "text")}
                                for part in event["done"]]
                    if process.wait(timeout=10) == 0:
                        return json.dumps(dict(segments=segments, timing="engine-layout"),
                                          ensure_ascii=False).encode()
        finally:
            timer.cancel()
            if process.poll() is None:
                process.kill()
    raise RuntimeError("desktop transcription failed")


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *unused):
        pass

    def reply(self, status, data=b""):
        print("HTTP", status, len(data), flush=True)
        self.send_response(status)
        self.send_header("Connection", "close")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        state = self.server
        try:
            n = int(self.headers.get("Content-Length", "-1"))
            if not 0 <= n <= 8388608:
                return self.reply(413)
            body = self.rfile.read(n)
            if self.path == "/pair":
                if (state.used or time.monotonic() > state.expires or
                        not secrets.compare_digest(body, state.invite.encode())):
                    return self.reply(403)
                state.used = True
                return self.reply(200, state.token.encode())
            if not state.used or not secrets.compare_digest(
                    self.headers.get("Authorization", ""), "Bearer " + state.token):
                return self.reply(401)
            args, record = state.args, state.record
            if self.path == "/caps":
                return self.reply(200, json.dumps(dict(speech=ready(state.weights, state.manifest),
                                                      image=args.image)).encode())
            if self.path == "/finish":
                state.used = False
                state.expires = 0
                self.reply(200)
                threading.Thread(target=state.shutdown, daemon=True).start()
                return
            start = time.monotonic()
            if self.path == "/speech" and body == TEXT.encode():
                if not ready(state.weights, state.manifest):
                    return self.reply(409)
                output = state.folder / "voice.wav"
                subprocess.run([args.tts, "--task", "tts", "--family", "qwen3_tts",
                                "--model", state.weights, "--backend", "cpu", "--threads", "8",
                                "--speaker", "Serena", "--language", "Chinese", "--text", TEXT,
                                "--seed", "42", "--max-tokens", "125", "--out", output],
                               check=True, timeout=390, cwd=state.folder, capture_output=True)
                data = output.read_bytes()
                with wave.open(io.BytesIO(data)) as wav:
                    assert (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (24000, 1, 2)
                    record["duration"] = wav.getnframes() / 24000
                    state.expected = wav.readframes(wav.getnframes())[4800:-4800]
                shutil.copyfile(output, args.out / "voice.wav")
                if args.withdraw:
                    # Only the freshly created fixture copy, never the source directory.
                    (state.folder / "copy" / "model.safetensors").rename(state.folder / "withdrawn")
                    record["withdrawnCopyNotReady"] = not ready(state.weights, state.manifest)
            elif self.path == "/transcribe":
                with wave.open(io.BytesIO(body)) as wav:
                    if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) != (24000, 1, 2):
                        return self.reply(400)
                    if not state.expected or wav.readframes(wav.getnframes()) != state.expected:
                        return self.reply(400)
                    duration = wav.getnframes() / 24000
                record["verifiedWindowSeconds"] = duration
                inp = state.folder / "window.wav"
                inp.write_bytes(body)
                data = recognize(args, state.folder, inp, duration)
                record["recognition"] = json.loads(data)
            elif self.path == "/image" and args.image and body == PROMPT.encode():
                output = args.out / "frame.png"
                subprocess.run([os.sys.executable, str(Path(__file__).with_name("image_worker.py")),
                                args.sd, output, PROMPT], check=True, timeout=390)
                data = output.read_bytes()
                record["gpu"] = json.loads(output.with_suffix(".json").read_text())
            else:
                return self.reply(404)
            record[self.path] = dict(seconds=round(time.monotonic()-start, 3),
                                     received=len(body), returned=len(data),
                                     sha256=hashlib.sha256(data).hexdigest())
            print(self.path, record[self.path], flush=True)
            self.reply(200, data)
        except Exception as exc:
            state.record["workerError"] = type(exc).__name__
            print("Worker error", type(exc).__name__, flush=True)
            self.reply(500)


def wifi_ip(adb, serial):
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise ValueError("test emulator required")
    raw = subprocess.check_output([adb, "-s", serial, "shell", "ip", "-4", "addr", "show", "wlan0"])
    match = re.search(rb"inet (10\.0\.2\.\d+)/",raw)
    if not match:
        raise RuntimeError("AndroidWifi not ready")
    return match[1].decode()


def run(args, folder, record):
    adb = [args.adb, "-s", args.serial]
    def shell(*cmd, **opts):
        return subprocess.run(adb + ["shell", *cmd], check=True, capture_output=True,
                              **opts).stdout.decode("utf-8", "replace")
    if not args.serial.startswith("emulator-") or shell("getprop", "ro.kernel.qemu").strip() != "1":
        raise ValueError("use only a disposable emulator")
    manifest = json.loads((ROOT / "android-native/app/src/main/assets/tts-models.json")
                          .read_text(encoding="utf8"))["qwen-06"]
    validate_models(args, manifest)
    record["missingWeightsRejected"] = not ready(folder, manifest)
    weights = args.qwen
    if args.withdraw:
        weights = folder / "copy"
        for item in manifest:
            dst = weights / item["path"]
            dst.parent.mkdir(exist_ok=True, parents=True)
            shutil.copyfile(args.qwen / item["path"], dst)
    name = "BKCutTest-" + secrets.token_hex(4)
    addresses = ["127.0.0.1", "10.0.2.2"]
    if args.relay:
        relay_ip = wifi_ip(args.adb, args.relay)
        client_ip = wifi_ip(args.adb, args.serial)
        if relay_ip == client_ip:
            raise ValueError("two different emulators required")
        addresses.append(relay_ip)
    ctx, pem = tls_context(folder, addresses)
    with HTTPServer(("127.0.0.1", 0), Fixture) as server:
        server.folder, server.args, server.record = folder, args, record
        server.used, server.expected, server.manifest = False, None, manifest
        server.weights = weights
        server.invite, server.token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
        server.socket.settimeout(5)
        port = server.server_port
        config = dict(port=0 if args.relay else port, relay=bool(args.relay), cert=pem, withdraw=args.withdraw,
                      invite=server.invite, name=name, prompt=PROMPT)
        # adb is only used for test control and out-of-band invitation delivery.
        shell("run-as", APP, "sh", "-c", "'umask 077; cat >files/m0.json'",
              input=json.dumps(config).encode())
        info = ServiceInfo(KIND, name + "." + KIND, port=port,
                           parsed_addresses=["127.0.0.1"], server=name + ".local.",
                           properties={"major": "1"})
        zc = Zeroconf(interfaces=["127.0.0.1"])
        try:
            zc.register_service(info)
            client = Zeroconf(interfaces=["127.0.0.1"])
            try:
                found = client.get_service_info(KIND, info.name, timeout=5000)
                record["hostLoopbackResolve"] = bool(found and found.port == port)
            finally:
                client.close()
            server.expires = time.monotonic() + 120
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                if args.relay:
                    cmd = [args.adb, "-s", args.relay, "shell", "am", "instrument",
                           "-e", "host", relay_ip, "-e", "peer", client_ip,
                           "-e", "service", name, "-e", "port", str(port),
                           "app.bkcut.m0/.Relay"]
                    subprocess.run(cmd, check=True, timeout=15)
                    record["transport"] = "AndroidWifi NSD relay to Windows loopback"
                else:
                    record["transport"] = "emulator direct to Windows loopback"
                result = shell("am", "instrument", "-w", "app.bkcut.m0/.M0", timeout=940)
                print(result, flush=True)
                record["instrumentation"] = result.strip().splitlines()
                if "probe=PASS" not in result or "INSTRUMENTATION_CODE: -1" not in result:
                    raise RuntimeError("instrumentation failed")
            finally:
                if args.relay:
                    subprocess.run([args.adb,"-s",args.relay,"shell","am","force-stop","app.bkcut.m0"],
                                   timeout=15, check=False)
                server.shutdown()
                thread.join()
        finally:
            zc.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--relay", help="second emulator serial for AndroidWifi NSD testing")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--image", action="store_true")
    parser.add_argument("--withdraw", action="store_true", help="test removal on a disposable weight copy")
    for key in ("desktop", "models", "tts", "qwen", "out", "sd"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=key != "sd")
    opts = parser.parse_args()
    if opts.image and not opts.sd:
        parser.error("--image requires --sd")
    opts.out.mkdir(exist_ok=False, parents=True)
    evidence = {}
    try:
        with tempfile.TemporaryDirectory(prefix="bkcut-m0-") as work:
            run(opts, Path(work), evidence)
    finally:
        (opts.out / "result.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2),
                                                encoding="utf8")
