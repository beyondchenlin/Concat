# SPDX-License-Identifier: AGPL-3.0-or-later
"""Run only on the disposable Android test profiles with the debug probe."""
import argparse
from pathlib import Path
import queue
import re
import secrets
import socket
import subprocess
import threading
import time


def adb(*args):
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=30).decode("utf-8", "replace").strip()


def probe(phase, on_status, timeout, expect_stop=False):
    cmd = ["adb", "-s", serial, "shell", "am", "instrument", "-w", "-e", "phase",
           phase if phase == "discover" else "qa-" + phase, pkg + "/app.concat.editor.generation.Probe"]
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE)
    lines = queue.Queue()

    def output():
        for raw in proc.stdout:
            lines.put(raw.decode("utf-8", "replace").strip())
        lines.put(None)

    threading.Thread(target=output, daemon=True).start()
    passed = False
    stopped = False
    deadline = time.monotonic() + timeout
    try:
        while True:
            line = lines.get(timeout=max(0, deadline - time.monotonic()))
            if line is None:
                break
            if "progress=" in line:
                status = line.split("progress=", 1)[1]
                print(status, flush=True)
                stopped = on_status(status) or stopped
            if "failure=" in line or "Acceptance.kt" in line or "shortMsg=" in line:
                print(line, flush=True)
            passed |= "result=PASS" in line
        proc.wait(timeout=15)
        if not (stopped and not passed if expect_stop else passed and proc.returncode == 0):
            raise RuntimeError(phase + " did not finish as expected")
    finally:
        if proc.poll() is None:
            adb("shell", "am", "force-stop", pkg)
            proc.wait(timeout=15)


def flaps():
    if "enabled" not in adb("shell", "cmd", "wifi", "status").splitlines()[0]:
        raise RuntimeError("Wi-Fi must be on at start")
    data = adb("shell", "settings", "get", "global", "mobile_data")
    elapsed = []

    def toggle(status):
        if status.startswith("DROP "):
            adb("shell", "svc", "wifi", "disable")
        elif status.startswith("RESTORE "):
            adb("shell", "svc", "wifi", "enable")
        elif status.startswith("ONLINE "):
            elapsed.append(int(status.split("ms=")[1]))

    try:
        adb("shell", "svc", "data", "disable")
        probe("flaps", toggle, 900)
    finally:
        adb("shell", "svc", "wifi", "enable")
        adb("shell", "svc", "data", "disable" if data == "0" else "enable")
    if len(elapsed) != 10:
        raise RuntimeError("missing rounds")
    print("PASS: ten recoveries, within 5s including Wi-Fi startup:", sum(ms <= 5000 for ms in elapsed))


def recovery():
    def kill(status):
        if "process ready for force-stop" in status:
            adb("shell", "am", "force-stop", pkg)
            return True

    probe("kill", kill, 120, expect_stop=True)
    probe("fetch", lambda status: None, 180)
    print("PASS: stopped during partial download and resumed")


def endurance():
    """Run the paired phone for at least 30 minutes without restarting the process."""
    if serial != "emulator-5588" or "enabled" not in adb("shell", "cmd", "wifi", "status").splitlines()[0]:
        raise RuntimeError("Start BKCutM0 with Wi-Fi enabled")
    data = adb("shell", "settings", "get", "global", "mobile_data")
    if data not in ("0", "1"):
        raise RuntimeError("Unknown mobile data setting")
    started = time.monotonic()
    pid = None
    rounds = switches = drops = resumed = 0
    completed = False

    def top():
        state = adb("shell", "dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity'")
        return pkg + "/app.concat.editor.MainActivity" in state

    def alive():
        if not pid or adb("shell", "pidof", pkg) != pid:
            raise RuntimeError("Process changed")

    def event(status):
        nonlocal pid, rounds, switches, drops, resumed, completed
        if status.startswith("START "):
            pid = re.search(r"pid=(\d+)", status)[1]
            alive()
        elif status.startswith("DROP "):
            alive()
            adb("shell", "svc", "wifi", "disable")
            drops += 1
        elif status.startswith("RESTORE "):
            time.sleep(3)
            adb("shell", "svc", "wifi", "enable")
        elif status.startswith("RESUMED "):
            resumed += 1
        elif status.startswith("BACKGROUND "):
            adb("shell", "input", "keyevent", "KEYCODE_HOME")
            time.sleep(4)
            backgrounded = not top()
            adb("shell", "am", "start", "-W", "-n", pkg + "/app.concat.editor.MainActivity")
            alive()
            if not backgrounded or not top():
                raise RuntimeError("Background transition not observed")
            switches += 1
        elif status.startswith("round="):
            rounds += 1
            alive()
            mem = adb("shell", "dumpsys", "meminfo", "-s", pid)
            pss = re.search(r"TOTAL PSS:\s*(\d+)", mem)
            rss = re.search(r"TOTAL RSS:\s*(\d+)", mem)
            print(f"sample={rounds} seconds={int(time.monotonic()-started)} "
                  f"pssKiB={pss[1] if pss else 'NA'} rssKiB={rss[1] if rss else 'NA'} "
                  f"resumed={resumed} background={switches}", flush=True)
        elif status.startswith("END "):
            completed = (f"rounds={rounds} recovered={resumed} " in status and
                         int(status.split("elapsedMs=")[1]) >= 1800000)

    try:
        adb("shell", "svc", "data", "disable")
        probe("endurance", event, 5400)
    finally:
        adb("shell", "svc", "wifi", "enable")
        adb("shell", "svc", "data", "enable" if data == "1" else "disable")
    if not completed or drops != resumed or switches + resumed != rounds or switches < 2:
        raise RuntimeError("Incomplete endurance run")
    print(f"PASS: pid={pid} rounds={rounds} jobs={rounds*4} drops={drops} background={switches}")


def moves():
    """Alternate the direct address with a fresh relay on the emulator Wi-Fi."""
    def relay(*cmd):
        return subprocess.check_output(["adb", "-s", "emulator-5590", *cmd], timeout=30).decode().strip()

    def ip(command):
        wifi = command("shell", "ip", "-4", "addr", "show", "wlan0")
        return re.search(r"inet (10\.0\.2\.\d+)/", wifi)[1]

    if (serial != "emulator-5588" or relay("emu", "avd", "name").splitlines()[0] != "BKCutM0Relay"
            or relay("shell", "getprop", "sys.boot_completed") != "1"
            or "app.bkcut.m0/.Relay" not in relay("shell", "pm", "list", "instrumentation")):
        raise RuntimeError("Requires the primary AVD and the dedicated M0 relay")
    first = []
    for i in range(10):
        elapsed = []

        def sample(status):
            if status.startswith("NSD "):
                elapsed.append(int(status.split()[2]))

        print("relay", i + 1, flush=True)
        try:
            relay("shell", "am", "instrument", "-e", "repeat", "yes", "-e", "host", ip(relay),
                  "-e", "peer", ip(adb), "-e", "service", "BKCutTest-" + secrets.token_hex(4),
                  "-e", "port", "17421", "app.bkcut.m0/.Relay")
            probe("discover", sample, 210)
            if len(elapsed) != 10:
                raise RuntimeError("Missing discovery samples")
            first.append(elapsed[0])
        finally:
            relay("shell", "am", "force-stop", "app.bkcut.m0")
    print("PASS: ten relay rounds, first discovery within 5s:", sum(t <= 5000 for t in first))


def restarts(workspace, host):
    """Start with the test listener stopped. Only stop processes this run owns."""
    root = workspace.resolve() / "bkcut-sync-test-data"
    if (root / ".bkcut-sync-test").read_text().strip() != "BK CUT isolated sync data v1":
        raise RuntimeError("Requires the isolated test directory")
    exe = root.parent / "package" / "concat.exe"
    if host.name.lower() != "loopback.exe" or not host.is_file() or not exe.is_file():
        raise RuntimeError("Requires the Loopback test host and the staged worker")
    proc = None
    timings = []

    def start():
        nonlocal proc
        started = time.monotonic()
        with socket.socket() as sock:
            sock.settimeout(.1)
            if sock.connect_ex(("127.0.0.1", 17421)) == 0:
                raise RuntimeError("Stop the existing test listener first")
        proc = subprocess.Popen([str(host.resolve()), str(root), str(exe)],
                                creationflags=subprocess.CREATE_NO_WINDOW)
        for _ in range(300):
            if proc.poll() is not None:
                raise RuntimeError(f"Test host exited during startup ({proc.returncode})")
            with socket.socket() as sock:
                sock.settimeout(.2)
                if sock.connect_ex(("127.0.0.1", 17421)) == 0:
                    print("listener ms=", round(1000*(time.monotonic()-started)), flush=True)
                    return
            time.sleep(.1)
        raise TimeoutError("Listener failed to start")

    def stop():
        if proc and proc.poll() is None:
            started = time.monotonic()
            tmp = root / "stop.tmp"
            tmp.write_text("stop")
            tmp.rename(root / "action")
            proc.wait(timeout=90)
            print("stop ms=", round(1000*(time.monotonic()-started)), flush=True)
        if proc and proc.returncode:
            raise RuntimeError(f"Test host exited with code {proc.returncode}")

    def event(status):
        if status.startswith("DROP "):
            stop()
        elif status.startswith("RESTORE "):
            start()
        elif status.startswith("ONLINE "):
            timings.append(int(status.split("ms=")[1]))

    try:
        start()
        probe("flaps", event, 1200)
        if len(timings) != 10:
            raise RuntimeError("Missing restart measurements")
        print("PASS: ten restarts, within 5s:", sum(t <= 5000 for t in timings))
    finally:
        stop()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("case", choices=["flaps", "recovery", "restarts", "moves", "endurance"])
    parser.add_argument("--workspace", type=Path, default=Path(".build/network-m1"))
    parser.add_argument("--host", type=Path)
    parser.add_argument("--api36", action="store_true")
    args = parser.parse_args()
    pkg = "com.beyondchenlin.bkcut.synctest"
    serial, name = ("emulator-5592", "BKCutM1Api36") if args.api36 else ("emulator-5588", "BKCutM0")
    if adb("emu", "avd", "name").splitlines()[0] != name or adb("shell", "getprop", "sys.boot_completed") != "1":
        raise RuntimeError("Requires the dedicated running AVD")
    if args.case == "flaps":
        flaps()
    elif args.case == "endurance":
        endurance()
    elif args.case == "moves":
        moves()
    elif args.case == "restarts":
        restarts(args.workspace, args.host or args.workspace / "testhost" / "Loopback.exe")
    else:
        recovery()
