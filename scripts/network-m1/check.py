# SPDX-License-Identifier: AGPL-3.0-or-later
"""Run against Loopback.cs only, using the isolated root for the second screen."""
import argparse
import hashlib
import http.client
import json
import pathlib
import subprocess
import socket
import secrets
import ssl
import sys
import time
import uuid
import io
import wave as wav
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

parser = argparse.ArgumentParser(description="Loopback checks. The default test revokes all fixture grants.")
parser.add_argument("root", type=pathlib.Path)
mode = parser.add_mutually_exclusive_group()
for option in ("models", "lifecycle", "series", "burst", "revoke-active", "memory"):
    mode.add_argument("--" + option, action="store_true")
parser.add_argument("--natural", action="store_true", help="Measure 10000 requests without forced GC")
args = parser.parse_args()
if not __debug__ or (args.natural and not args.memory):
    parser.error("Keep assertions enabled and only use --natural with --memory")
root = args.root.resolve()
if root.name != "bkcut-sync-test-data" or (root/".bkcut-sync-test").read_text().strip() != "BK CUT isolated sync data v1":
    raise RuntimeError("Expected the isolated test directory")
address = ("127.0.0.2" if root.parent.name == "parallel" else "127.0.0.1", 17421)
if (args.revoke_active or args.memory) and root.parent.name != "parallel":
    raise RuntimeError("Use the parallel fixture for live revocation or memory diagnostics")
pem = ssl.get_server_certificate(address)
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
ctx.load_verify_locations(cadata=pem)
ctx.check_hostname = False  # exact certificate pinned via the second screen below
sha = lambda b: hashlib.sha256(b).hexdigest().upper()
pin = sha(ssl.PEM_cert_to_DER_cert(pem))


def request(path, token=None, data=None, status=200, method=None, discard=False):
    conn = http.client.HTTPSConnection(*address, timeout=60, context=ctx)
    conn.connect()
    assert sha(conn.sock.getpeercert(binary_form=True)) == pin
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    conn.request(method or ("GET" if data is None else "POST"), "/v1/"+path, data, headers)
    res = conn.getresponse()
    if discard:
        # Accepted, but no job ID reaches the caller.
        res.close()
        conn.close()
        assert res.status == status
        return
    body = res.read()
    conn.close()
    assert res.status == status, (path, res.status, status)
    if body and res.status == 200:
        return json.loads(body)


def action(command):
    staged = root / "action.tmp"
    staged.write_text(command)
    staged.replace(root / "action")


def pair():
    token = secrets.token_hex(32)
    digest = sha(token.encode())
    payload = json.dumps({"name": "Loopback", "digest": digest}).encode()
    nonce = request("pair", data=payload)["nonce"]
    code = sha((pin+digest+nonce).encode())[:16]
    for _ in range(20):
        time.sleep(.15)
        if (root/"pending").read_text() == code:
            break
    assert (root/"pending").read_text() == code
    action(code)
    time.sleep(.6)
    for _ in range(90):
        caps = request("capabilities", token)
        if not caps.get("checking"):
            break
        time.sleep(1)
    assert caps["asr"] and caps["tts"]
    time.sleep(3)
    request("pair", data=payload, status=400)
    time.sleep(3.1)
    return token


assert request("info")["version"] == 1
request("capabilities", status=401)
if args.memory:
    token = pair()
    marker = root / "measured"
    natural = args.natural
    batches = 20 if natural else 4
    with ThreadPoolExecutor(max_workers=4) as pool:
        for batch in range(batches + 1):
            if batch:
                replies = pool.map(lambda _: request("capabilities", token), range(500))
                assert all(r["asr"] and r["tts"] for r in replies)
            time.sleep(2)
            marker.unlink(missing_ok=True)
            action("sample" if natural else "measure")
            deadline = time.monotonic() + 30
            while not marker.exists():
                if time.monotonic() > deadline:
                    raise TimeoutError("host measurement")
                time.sleep(.2)
            print("capability requests", batch * 500, flush=True)
    print(f"PASS: {batches * 500} capability responses, compare host measurements separately")
    sys.exit(0)
if args.lifecycle:
    # Only for the private test host, with no other benchmark or probe in progress.
    token=pair()
    package=root.parent/"package"
    voice="jobs?kind=tts&model=auto&voice=Serena&request="
    key=str(uuid.uuid4())
    job=request(voice+key,token,"清晨六点，第一班列车穿过山谷。".encode())["jobId"]
    queued=request(voice+str(uuid.uuid4()),token,"等待取消。".encode())["jobId"]
    assert request("jobs/"+job,token)["state"]=="running"
    assert request("jobs/"+queued,token)["state"]=="queued"
    request("jobs/"+queued,token,method="DELETE")
    assert request("jobs/"+job,token)["state"]=="running"
    assert request("jobs/"+queued,token)["state"]=="cancelled"
    sample=root.parent/"qa"/"minute.wav"
    order=dict(config=str(root),data=str(root),original_segments=True,request=dict(
        path=str(sample),sourceStart=0,window=60,modelId="tiny",language="zh"))
    worker=subprocess.Popen([str(package/"concat.exe"),"--worker","transcribe"],cwd=package,
        stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,
        creationflags=subprocess.CREATE_NO_WINDOW)
    worker.stdin.write(json.dumps(order).encode()+b"\n")
    worker.stdin.flush()  # EOF is the worker's explicit cancellation signal.
    action("stop")
    for _ in range(100):
        time.sleep(.1)
        with socket.socket() as sock:
            if sock.connect_ex(address)!=0:
                break
    else:
        raise TimeoutError("port not released")
    assert worker.wait(timeout=120)==0
    replies=[json.loads(line) for line in worker.stdout]
    worker.stdin.close()
    assert any(isinstance(r,dict) and r.get("done") for r in replies)
    print("PASS: cancelled only the queued job, stopped service released port, independent local ASR finished",flush=True)
    host=subprocess.Popen([str(root.parent/"testhost"/"Loopback.exe"),str(root),str(package/"concat.exe")],
                          creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        for _ in range(90):
            time.sleep(1)
            assert host.poll() is None
            try:
                old=request("requests/"+key,token)
                break
            except (OSError,http.client.HTTPException):
                pass
        else:
            raise TimeoutError("service did not restart")
        assert old["state"]=="interrupted" and old["jobId"]==job
        assert request("jobs/"+queued,token)["state"]=="cancelled"
        assert request(voice+key,token,"清晨六点，第一班列车穿过山谷。".encode())["state"]=="interrupted"
        print("PASS: interrupted task retained original job ID without rescheduling")
    finally:
        if host.poll() is None:
            action("stop")
            host.wait(timeout=60)
    sys.exit(0)
if args.models:
    a=pair()
    caps=request("capabilities",a)
    assert caps["asrModels"]==["small","base","tiny"]
    assert caps["ttsModels"]==["qwen-17","qwen-06"]
    assert caps["asrModel"]=="small" and caps["ttsModel"]=="qwen-17"
else:
    a, b = pair(), pair()
with wav.open(str(root.parent/"test.wav")) as f:
    assert f.getframerate() == 24000 and f.getnchannels() == 1 and f.getsampwidth() == 2
    samples = f.readframes(f.getnframes())
buf = io.BytesIO()
with wav.open(buf, 'wb') as out:
    out.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
    out.writeframes(b''.join(samples[i:i+4] for i in range(0, len(samples)-6, 6)))
wave = buf.getvalue()
if args.burst:
    # Two grants reuse the same request UUID. Each must get exactly one independent ticket.
    seen = set()
    with ThreadPoolExecutor(max_workers=8) as pool:
        for i in range(12):
            key = str(uuid.uuid4())
            path = "jobs?kind=text&model=tiny&request=" + key
            request(path, a, wave, discard=True)
            barrier = Barrier(8, timeout=15)

            def retry(token):
                barrier.wait()
                return request(path, token, wave)["jobId"]

            retries = list(pool.map(retry, [a, b] * 4))
            first, second = retries[:2]
            assert retries == [first, second] * 4 and first != second
            assert not seen.intersection(retries)
            seen.update(retries)
            for token, own, other in ((a, first, second), (b, second, first)):
                assert request("requests/" + key, token)["jobId"] == own
                # DELETE deliberately returns OK even when there is nothing owned to cancel.
                request("jobs/" + other, token, method="DELETE")
                request("jobs/" + other, token, status=404)
                request("jobs/" + other + "/results/1/ack", token, b"", status=404)
                request(path, token, wave[:-2], status=409)
            for token, job in ((a, first), (b, second)):
                route = "jobs/" + job
                deadline = time.monotonic() + 120
                while request(route, token)["state"] in ("queued", "running"):
                    if time.monotonic() > deadline:
                        raise TimeoutError("burst result")
                    time.sleep(.4)
                url = route + "/results/1"
                assert request(url, token)["text"].strip()
                list(pool.map(lambda _: request(url + "/ack", token, b""), range(4)))
                assert request(path, token, wave)["state"] == "received"
                request(url, token, status=410)
            print("burst", i + 1, "tickets", len(seen), flush=True)
    print("PASS: discarded receipts, concurrent retries, same UUID across grants, concurrent ACK")
    sys.exit(0)
if args.models:
    def submit(kind,model,policy="",status=200):
        query=f"jobs?kind={kind}&model={model}&voice=Serena&request="+str(uuid.uuid4())+policy
        data="清晨六点，第一班列车穿过山谷。".encode() if kind=="tts" else wave
        return request(query,a,data,status)
    for kind,expected,policy in (("tts","qwen-06",""),("tts","qwen-17","&routing=quality"),
                                 ("text","tiny",""),("captions","small","&routing=quality")):
        t=submit(kind,"auto",policy)
        assert t["model"]==expected and t["kind"]==kind
        request("jobs/"+t["jobId"],a,method="DELETE")
        assert request("jobs/"+t["jobId"],a)["state"]=="cancelled"
        time.sleep(.5)
    submit("tts","tiny",status=422)
    submit("captions","qwen-17",status=422)
    submit("text","not-installed",status=422)
    submit("text","tiny","&script=invalid",400)
    print("PASS: catalog, legacy auto, quality auto, exact model rejection and script validation")
    sys.exit(0)
key = str(uuid.uuid4())
path = "jobs?kind=captions&model=tiny&request="+key
request(path,b,b"invalid",422)
t = request(path,a,wave)
job = "jobs/"+t["jobId"]
assert request(path,a,wave)["jobId"] == t["jobId"]
request(path,a,wave[:-2],409)
assert request("requests/"+key,a)["jobId"] == t["jobId"]
request("requests/"+key,b,status=404)
request(job,b,status=404)
for _ in range(120):
    t = request(job,a)
    if t["state"] not in ("running","queued"):
        break
    time.sleep(1)
assert t["state"] == "ready",t
result = job+"/results/1"
request(result,b,status=404)
payload = request(result,a)
assert payload == request(result,a)
assert payload["segments"] and all(s["timing"] == "original" and "words" not in s for s in payload["segments"])
if args.revoke_active:
    # A has one undelivered result, one active voice and another queued voice.
    # B must still receive its queued transcription under the original grant.
    voice = "jobs?kind=tts&model=qwen-06&voice=Serena&request="
    first = request(voice + str(uuid.uuid4()), a, "清晨六点，第一班列车穿过山谷。".encode())["jobId"]
    second = request(voice + str(uuid.uuid4()), a, "等待撤权。".encode())["jobId"]
    other = request("jobs?kind=text&model=tiny&request=" + str(uuid.uuid4()), b, wave)["jobId"]
    assert request("jobs/" + first, a)["state"] == "running"
    assert request("jobs/" + second, a)["state"] == request("jobs/" + other, b)["state"] == "queued"
    action("revoke:" + sha(a.encode()))
    deadline = time.monotonic() + 15
    while (root / "action").exists() or (root / "jobs" / (t["jobId"] + ".result")).exists():
        if time.monotonic() > deadline:
            raise TimeoutError("revocation")
        time.sleep(.2)
    request(result, a, status=401)
    for item in (first, second, t["jobId"]):
        request("jobs/" + item, a, status=401)
        request("jobs/" + item, b, status=404)
        receipt = json.loads((root / "jobs" / (item + ".json")).read_bytes())
        assert receipt["State"] == "cancelled"
        assert not (root / "jobs" / (item + ".result")).exists()
    route = "jobs/" + other
    deadline = time.monotonic() + 120
    while request(route, b)["state"] in ("queued", "running"):
        if time.monotonic() > deadline:
            raise TimeoutError("remaining account")
        time.sleep(.4)
    assert request(route + "/results/1", b)["text"].strip()
    request(route + "/results/1/ack", b, b"")
    assert request(route, b)["state"] == "received"
    print("PASS: live revocation cleared ready, running and queued jobs, unrelated queued job delivered")
    sys.exit(0)
if args.series:
    # Keep the first result unacknowledged while the real worker completes 33 more.
    request("jobs?kind=text&model=missing&request="+str(uuid.uuid4()),a,wave,422)
    request("jobs?kind=tts&model=auto&voice=Serena&request="+str(uuid.uuid4()),a,b"x"*1601,413)
    request("jobs?kind=tts&model=auto&voice=Serena&request="+str(uuid.uuid4()),a,b"x"*201,422)
    ids = {t["jobId"]}
    for i in range(33):
        model = "auto" if i % 2 else "tiny"
        item = request(f"jobs?kind=text&model={model}&request="+str(uuid.uuid4()), a, wave)
        assert item["jobId"] not in ids and item["model"] == "tiny"
        ids.add(item["jobId"])
        route = "jobs/"+item["jobId"]
        for _ in range(180):
            time.sleep(.3)
            state = request(route, a)["state"]
            if state not in ("running", "queued"):
                break
        assert state == "ready", state
        assert request(route+"/results/1",a)["text"].strip()
        request(route+"/results/1/ack", a, b"")
        print("completed",len(ids),flush=True)
    assert request(result,a) == payload
    action("stop")
    print("Restart Loopback with the same test profile",flush=True)
    for _ in range(180):
        time.sleep(1)
        try:
            if not (root/"action").exists() and request("requests/"+key,a)["jobId"] == t["jobId"]:
                break
        except (OSError,http.client.HTTPException):
            pass
    else:
        raise TimeoutError("test host not restarted")
    assert request(result,a) == payload
    print("PASS: 34 real jobs, first receipt and result preserved after restart",flush=True)
for _ in range(2):
    request(result+"/ack",a,b"")
request(result,a,status=410)
assert not (root/"jobs"/(t["jobId"]+".result")).exists()
voice = "jobs?kind=tts&model=qwen-06&voice=Serena&request="
jobs = [request(voice+str(uuid.uuid4()),a,"取消测试".encode()) for _ in range(5)]
request(voice+str(uuid.uuid4()),a,b"queue",429)
for job in reversed(jobs):
    request("jobs/"+job["jobId"],a,method="DELETE")
    assert request("jobs/"+job["jobId"],a)["state"] == "cancelled"
if args.series:
    print("PASS: invalid model, size limits, replay, isolation, repeat GET/ACK, queue, cancellation")
    sys.exit(0)
action("revoke")
time.sleep(1)
request("capabilities",a,status=401)
request("capabilities",b,status=401)
print("PASS: pairing, replay, routing, ASR, isolation, dedup, repeat GET/ACK, queue, cancellation, revocation")
