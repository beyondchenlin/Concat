# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check matching, durable M1 receipts without printing device credentials or content."""
import argparse
from collections import Counter
from datetime import datetime
import json
from pathlib import Path
import re
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument("workspace", type=Path)
parser.add_argument("--since", type=datetime.fromisoformat, required=True)
parser.add_argument("--expect", type=int, help="Expected number of distinct test receipts")
parser.add_argument("--endurance-log", type=Path, help="Reconcile the complete endurance probe log and phone totals")
parser.add_argument("--api36", action="store_true", help="Audit the second dedicated phone instead of BKCutM0")
args = parser.parse_args()
root = args.workspace.resolve() / "bkcut-sync-test-data"
if (root / ".bkcut-sync-test").read_text().strip() != "BK CUT isolated sync data v1":
    raise RuntimeError("Expected the dedicated test host")
if args.since.tzinfo is None:
    parser.error("Include the UTC offset with --since")
serial, avd = ("emulator-5592", b"BKCutM1Api36") if args.api36 else ("emulator-5588", b"BKCutM0")
adb = ["adb", "-s", serial]
pkg = "com.beyondchenlin.bkcut.synctest"
if subprocess.check_output(adb + ["emu", "avd", "name"]).splitlines()[0] != avd:
    raise RuntimeError("Expected the dedicated Android test device")


def read(*cmd):
    return subprocess.check_output(adb + ["exec-out", "run-as", pkg, *cmd], timeout=90)


def require(test, message):
    if not test:
        raise RuntimeError(message)


db = json.loads(read("cat", "no_backup/generation/ledger.json"))
mobile = db["jobs"]
grants = {device["account"] for device in db["devices"].values()}
rows = [json.loads(path.read_bytes()) for path in (root / "jobs").glob("*.json")]
recent = [x for x in rows if x["Owner"] in grants and datetime.fromisoformat(x["Updated"]) >= args.since]
require(recent, "No matching Windows receipts")
if args.expect is not None:
    require(len(recent) == args.expect, "Unexpected number of Windows receipts")
require(len({x["Request"] for x in recent}) == len(recent), "Request submitted more than once")
require(len({x["Id"] for x in recent}) == len(recent), "Duplicate desktop job ID")
if args.endurance_log:
    events = args.endurance_log.read_text(encoding="utf-8-sig")
    starts = re.findall(r"^START pid=(\d+) prior=(\d+)$", events, re.M)
    finishes = re.findall(r"^PASS: pid=(\d+) rounds=(\d+) jobs=(\d+) drops=(\d+) background=(\d+)$", events, re.M)
    require(len(starts) == len(finishes) == 1, "Expected one complete endurance run")
    pid, prior = map(int, starts[0])
    last_pid, rounds, jobs, drops, switches = map(int, finishes[0])
    require(pid == last_pid and rounds == drops + switches and jobs == 4 * rounds == len(recent),
            "Probe and desktop totals differ")
    require(len(mobile) == prior + jobs, "Unexpected phone record count")
    require(sum(datetime.fromisoformat(x["Updated"]) >= args.since for x in rows) == jobs,
            "Unexpected activity from another account on the dedicated test host")
    require(len({x["Owner"] for x in recent}) == 1, "Account changed")
    completed = re.findall(r"^round=(\d+) voice=(\S+) asr=(\S+) captions=[1-9]\d* cancelled=1 unique=(\d+) ", events, re.M)
    require(len(completed) == rounds, "Missing round evidence")
    expected = Counter({("captions", "tiny", "received"): rounds, ("tts", "qwen-06", "cancelled"): rounds})
    for i, (number, voice, asr, unique) in enumerate(completed, 1):
        require(int(number) == i and int(unique) == 4 * i, "Incomplete round")
        expected["tts", voice, "received"] += 1
        expected["text", asr, "received"] += 1
    require(Counter((x["Kind"], x["Model"], x["State"]) for x in recent) == expected,
            "Unexpected model or delivery counts")
    print(f"phone prior={prior} final={len(mobile)} rounds={rounds} models matched, one account")
files = set(read("ls", "-1", "no_backup/generation").decode().splitlines())
require(not any(f.endswith(".part") for f in files), "Orphan partial download")
counts = Counter()
docs = set()
for x in recent:
    require(all(re.fullmatch("[a-fA-F0-9-]{32,36}", x[k]) for k in ("Request", "Id")),
            "Invalid test receipt identifier")
    t = mobile[x["Request"]]
    require(x["Id"] == t["job"] and x["Owner"] == t["account"] and t["request"] == x["Request"],
            "Wrong request, account or job")
    require(x["Kind"] == t["kind"] and not t.get("ack"), "Kind or ACK mismatch")
    if x["State"] == "cancelled":
        require(t["state"] == "已取消" and "manifest" not in t, "Cancelled job delivered")
        require(x["Request"] + ".wav" not in files, "Cancelled WAV retained")
    else:
        require(x["State"] == "received" and x["Model"] == t["actual"], "Unexpected state/model")
        require(t["state"] == {"tts": "已接收", "captions": "待校对", "text": "全文"}[x["Kind"]],
                "Unexpected phone state")
        m = t["manifest"]
        require(m["bytes"] == x["Bytes"] and m["sha256"].upper() == x["Sha256"].upper(), "Manifest mismatch")
        require(not (root / "jobs" / (x["Id"] + ".result")).exists(), "ACK did not release result")
        if t["kind"] == "tts":
            path = "no_backup/generation/" + x["Request"] + ".wav"
            require(read("sha256sum", path).split()[0].decode().upper() == x["Sha256"].upper(), "Wave changed")
    counts[(x["Kind"], x["State"])] += 1
    docs.add(t["path"] + "/project.concat")
print("matched", len(recent), "unique receipts, no pending ACK or orphan .part")
print("phone ledger entries", len(mobile))
for (kind, state), n in sorted(counts.items()):
    print(kind, state, n)
logdir = "files/app.concat.editor/logs"
logs = [logdir + "/" + f for f in read("ls", "-1", logdir).decode().splitlines()
        if re.fullmatch(r"[a-zA-Z0-9_.-]+\.log", f)]
require(logs, "Expected app logs for this run")
needles = [x.encode().lower() for x in grants] + [b"bearer ", b"10.0.2.2:17421", b"/v1/jobs/"]
for path in sorted(docs) + logs:
    # The emulator shell sees shared storage. run-as is needed for internal app logs.
    if path in docs:
        prefix = "/storage/emulated/0/Android/data/" + pkg + "/files/BK CUT/"
        require(re.fullmatch(re.escape(prefix) + r"QA-[a-f0-9-]+/project\.concat", path),
                "Unexpected project directory")
        data = subprocess.check_output(adb + ["exec-out", "cat", path], timeout=90).lower()
    else:
        data = read("cat", path).lower()
    require(not data.startswith(b"cat:") and (data or path not in docs), "Unreadable project or log")
    require(not any(word in data for word in needles), "Sensitive marker in project or log")
print("checked", len(docs), "test projects and", len(logs), "logs for credentials and temporary routes")
