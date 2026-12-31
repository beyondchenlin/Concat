# SPDX-License-Identifier: AGPL-3.0-or-later
"""Cold process, rapid Me > Settings > Providers > Network taps on BKCutM0."""
import argparse
import csv
import io
import re
import subprocess
import time
from xml.etree import ElementTree

pkg = "com.beyondchenlin.bkcut.synctest"
serial = "emulator-5588"


def adb(*args):
    return subprocess.check_output(
        ["adb", "-s", serial, *args], timeout=45, stderr=subprocess.STDOUT
    ).decode("utf-8", "replace").strip()


def shell(*args):
    return adb("shell", *args)


def labels():
    # Read the view hierarchy without retaining the device name or the pairing pin.
    xml = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    if "</hierarchy>" not in xml:
        return set()
    root = ElementTree.fromstring(xml[:xml.index("</hierarchy>") + len("</hierarchy>")])
    return {node.get("text") for node in root.iter("node")}


def measure(actions, gap):
    shell("dumpsys", "gfxinfo", pkg, "reset")
    markers = shell(f"; sleep {gap}; ".join(
        "cat /proc/uptime; input tap " + xy for xy in actions.values()
    ))
    starts = [float(line.split()[0]) * 1e9 for line in markers.splitlines()]
    time.sleep(2)
    view = labels()
    frames = frame_samples()
    windows = zip(actions, starts, starts[1:] + [float("inf")])
    peaks = {name: max((ms for at, ms in frames if lo <= at < hi), default=None)
             for name, lo, hi in windows}
    print(" ".join(f"{name}_ms={ms:.1f}" if ms is not None else f"{name}_ms=NA"
                   for name, ms in peaks.items()), flush=True)
    return view, [ms for _, ms in frames]


def frame_samples():
    stats = shell("dumpsys", "gfxinfo", pkg, "framestats")
    frames = []
    for block in stats.split("---PROFILEDATA---"):
        if not block.strip().startswith("Flags,"):
            continue
        for frame in csv.DictReader(io.StringIO(block.strip())):
            if frame["Flags"] == "0":
                begin = int(frame["HandleInputStart"])
                frames.append((begin, (int(frame["SyncQueued"]) - begin) / 1e6))
    return frames


def wait_for_models(view):
    # Dedicated single-device fixture. The controller starts the real test host
    # once this page has opened offline. Do not tap Test or refresh the page.
    print("waiting_for_host", flush=True)
    deadline = time.monotonic() + 180
    saw_progress = False
    while time.monotonic() < deadline:
        text = "\n".join(label for label in view if label)
        if "校验失败" in text:
            raise RuntimeError("Desktop verification failed")
        if "电脑模型预热中" in text:
            if "在线" not in view or "缺模型" in text:
                raise RuntimeError("Incorrect preparation state")
            if not saw_progress:
                print("preparing, model index visible:", "第 " in text and "/5 项" in text, flush=True)
            saw_progress = True
        elif "在线" in view and "Qwen3-TTS" in text and "Whisper" in text:
            if not saw_progress:
                raise RuntimeError("Warmup too short to observe")
            print("ready, speech and recognition visible without manual refresh", flush=True)
            return view
        time.sleep(.5)
        view = labels()
    raise TimeoutError("Preparation did not reach the ready state")


def startup_timings(pid):
    log = adb("logcat", "-d", "--pid=" + pid, "BKCutStartup:I", "nativeloader:D", "*:S")
    events = {}
    for name, stamp in re.findall(r"event=(\S+) elapsedRealtimeNanos=(\d+)", log):
        events.setdefault(name, int(stamp))

    def duration(start, end):
        if start not in events or end not in events:
            return "NA"
        return round((events[end] - events[start]) / 1e6, 1)

    print(f"bootstrap_ms={duration('native.bootstrap.begin', 'native.bootstrap.result')} "
          f"library_ms={duration('engine.library.begin', 'engine.library.loaded')} "
          f"fully_drawn_ms={duration('activity.onCreate.enter', 'activity.fullyDrawn')} "
          f"loader_observed={'libconcat_mobile.so' in log} "
          f"sherpa_observed={'libsherpa-onnx-jni.so' in log} "
          f"phone_voice={'phone.voice.initialize.begin' in events}", flush=True)


def run(gap, history=False, direct=False, cycles=0, warmup=False, startup_only=False):
    started = time.monotonic()
    start = shell("am", "start", "-S", "-W", "-n", pkg + "/app.concat.editor.MainActivity")
    if "Status: ok" not in start:
        raise RuntimeError("Failed to launch isolated app")
    pid = shell("pidof", pkg).split()[0]
    deadline = time.monotonic() + 35
    while "新建项目" not in labels():
        if time.monotonic() >= deadline or pid not in shell("pidof " + pkg + " || true").split():
            raise RuntimeError("Expected the Chinese projects home on the isolated emulator")
        time.sleep(.5)
    first = next((line.split()[-1] for line in start.splitlines() if line.startswith("TotalTime:")), "NA")
    print(f"first_frame_ms={first} home_observed_ms={round((time.monotonic()-started)*1000)}", flush=True)
    if startup_only:
        # A new process owns this buffer. Sample before resetting gfxinfo or sending a tap.
        ui = [ms for _, ms in frame_samples() if ms >= 0]
        same = pid in shell("pidof " + pkg + " || true").split()
        print(f"startup_samples={len(ui)} max_ui_ms={max(ui, default=0):.1f} "
              f"over_50ms={sum(t > 50 for t in ui)} same_pid={same}", flush=True)
        startup_timings(pid)
        return same and bool(ui)
    actions = dict(me="923 2265", settings="977 212")
    if direct:
        actions.update(network="341 1055")
    else:
        actions.update(providers="341 903", network="483 346")
    view, frames = measure(actions, gap)
    reached = {"网络服务", "任务记录"} <= view
    if warmup and reached:
        view = wait_for_models(view)
    history_ok = None
    if (history or cycles) and reached:
        tasks, samples = measure(dict(history="963 194"), gap)
        frames.extend(samples)
        markers = {"删除记录", "查看结果", "查询原任务", "还没有网络任务"}
        history_ok = bool(tasks & markers)
        for i in range(cycles):
            if not history_ok:
                break
            shell("input swipe 540 1700 540 680 240; sleep .4; input keyevent 4")
            if not {"网络服务", "任务记录"} <= labels():
                history_ok = False
                break
            shell(f"input tap 963 194; sleep {gap}")
            history_ok = bool(labels() & markers)
            print(f"cycle={i + 1} history={history_ok}", flush=True)
    logs = adb("logcat", "-d", "--pid=" + pid, "WebViewFactory:I", "AndroidRuntime:E", "libc:F",
               "BKCutStartup:I", "*:S")
    errors = adb("logcat", "-b", "events", "-d", "am_anr:I", "*:S")
    anr = f",{pid},{pkg}," in errors
    crash = "FATAL EXCEPTION" in logs or "Fatal signal" in logs
    webview = "WebViewFactory: Loading" in logs
    voice = "event=phone.voice.initialize.begin" in logs
    if direct:
        print(f"direct_phone_voice_started={voice} trace_present={'event=activity.onCreate.enter' in logs}", flush=True)
    online = "在线" in view
    same = pid in shell("pidof " + pkg + " || true").split()
    print(f"gap={gap} frames={len(frames)} max_ui_ms={max(frames, default=0):.1f} "
          f"network={reached} history={history_ok} online={online} webview={webview} anr={anr} crash={crash} same_pid={same}", flush=True)
    return (reached and history_ok is not False and same and bool(frames) and not webview
            and not anr and not crash and not (direct and voice))


def focused_navigation():
    """One tap per visible target. Separate from the fixed-gap stress sequence."""
    start = shell("am", "start", "-S", "-W", "-n", pkg + "/app.concat.editor.MainActivity")
    if "Status: ok" not in start:
        raise RuntimeError("Launch failed")
    pid = shell("pidof", pkg)
    history = {"删除记录", "查看结果", "查询原任务", "还没有网络任务"}
    for name, label, required in [
        ("me", "我", {"新建项目"}),
        ("settings", "设置", {"我"}),
        ("network", "网络服务", {"设置"}),
        ("history", "任务记录", {"网络服务", "在线"}),
        ("done", None, set()),
    ]:
        started = time.monotonic()
        limit = 35 if name == "me" else 20
        while time.monotonic() - started < limit:
            xml = adb("exec-out", "uiautomator", "dump", "/dev/tty")
            if "</hierarchy>" not in xml:
                time.sleep(.2)
                continue
            root = ElementTree.fromstring(xml[:xml.index("</hierarchy>") + 12])
            nodes = [e for e in root.iter("node") if e.get("package") == pkg and e.get("enabled") == "true"]
            view = {e.get(k) for e in nodes for k in ("text", "content-desc")}
            target = next((e for e in nodes if label and label in (e.get("text"), e.get("content-desc"))), None)
            ready = bool(view & history) if label is None else target is not None and required <= view
            if ready and pkg in shell("dumpsys window | grep mCurrentFocus | head -1"):
                if shell("pidof", pkg) != pid:
                    raise RuntimeError("Process changed")
                print(f"focused={name} wait_ms={round((time.monotonic() - started) * 1000)}", flush=True)
                if target is not None:
                    left, top, right, bottom = map(int, re.findall(r"-?\d+", target.get("bounds")))
                    if not (0 <= left < right <= 1080 and 0 <= top < bottom <= 2400):
                        raise RuntimeError("Target not fully on screen")
                    shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                break
            time.sleep(.2)
        else:
            raise RuntimeError(f"Missing focused target {name}, no tap repeated")
    logs = adb("logcat", "-d", "--pid=" + pid, "BKCutStartup:I", "AndroidRuntime:E", "libc:F", "*:S")
    events = adb("logcat", "-b", "events", "-d", "am_anr:I", "am_crash:I", "*:S")
    for event in ("native.bootstrap.begin", "engine.initialize.begin"):
        if logs.count("event=" + event) != 1:
            raise RuntimeError("Missing or duplicate " + event)
    # Android may show its lock screen during boot. Only a real background stop,
    # not a configuration relaunch, permits stopping and resuming the monitor.
    stops = adb("logcat", "-b", "events", "-d", "--pid=" + pid, "wm_on_stop_called:I", "*:S")
    background = sum("app.concat.editor.MainActivity,STOP_ACTIVITY_ITEM" in line for line in stops.splitlines())
    begins = logs.count("event=network.monitor.begin")
    ends = logs.count("event=network.monitor.end")
    print(f"monitor_starts={begins} monitor_stops={ends} background_stops={background}")
    if (f",{pid},{pkg}," in events or "Fatal signal" in logs or "FATAL EXCEPTION" in logs
            or "event=phone.voice.initialize.begin" in logs or begins != ends + 1 or ends > background):
        raise RuntimeError("Unexpected lifecycle, voice startup or fatal error")
    print("PASS: four single taps, same PID, online, history, one startup, creates=",
          logs.count("event=activity.onCreate.enter"), flush=True)
    return pid


def local_voice_after_network(pid):
    """Continue from focused_navigation(), without relaunching or downloading a model."""
    def trace():
        if shell("pidof", pkg) != pid:
            raise RuntimeError("Process changed")
        return adb("logcat", "-d", "--pid=" + pid, "BKCutStartup:I", "nativeloader:D", "*:S")

    def wait_for(label, tap=False):
        until = time.monotonic() + 45
        while time.monotonic() < until:
            xml = adb("exec-out", "uiautomator", "dump", "/dev/tty")
            if "</hierarchy>" not in xml:
                continue
            root = ElementTree.fromstring(xml[:xml.index("</hierarchy>") + 12])
            for node in root.iter("node"):
                if node.get("package") != pkg or node.get("text") != label:
                    continue
                if tap:
                    if pkg not in shell("dumpsys window | grep mCurrentFocus | head -1"):
                        break
                    x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", node.get("bounds")))
                    if not (0 <= x1 < x2 <= 1080 and 0 <= y1 < y2 <= 2400):
                        raise RuntimeError("Control outside viewport")
                    shell("input", "tap", str((x1+x2)//2), str((y1+y2)//2))
                return
            time.sleep(.3)
        raise RuntimeError("Expected " + label)

    shell("input", "keyevent", "4")
    wait_for("任务记录")
    shell("input", "keyevent", "4")
    wait_for("字幕模型")
    log = trace()
    if "event=engine.library.loaded" not in log or "libconcat_mobile.so" not in log:
        raise RuntimeError("Require isolated startup traces and native loader diagnostics")
    if any(s in log for s in ("event=captions.library.", "libsherpa-onnx-jni.so", "event=phone.voice.")):
        raise RuntimeError("Network navigation started a local speech component")
    print("PASS: no Sherpa or phone voice through settings, network and history", flush=True)
    for _ in range(2):
        wait_for("字幕模型", tap=True)
        wait_for("国产中文精准字幕")
        log = trace()
        if (log.count("event=captions.library.begin") != 1 or log.count("event=captions.library.ready") != 1
                or "libsherpa-onnx-jni.so" not in log or "event=phone.voice." in log):
            raise RuntimeError("Expected one successful caption backend verification and no Android TTS")
        shell("input", "keyevent", "4")
        wait_for("朗读模型")
    print("PASS: caption model appeared twice, one library check, no Android TTS", flush=True)
    wait_for("朗读模型", tap=True)
    deadline = time.monotonic() + 45
    while "event=phone.voice.ready" not in trace():
        if time.monotonic() >= deadline:
            raise RuntimeError("Android TTS did not become ready")
        time.sleep(.4)
    log = trace()
    if (log.count("event=phone.voice.initialize.begin") != 1 or log.count("event=captions.library.begin") != 1
            or f",{pid},{pkg}," in adb("logcat", "-b", "events", "-d", "am_anr:I", "am_crash:I", "*:S")):
        raise RuntimeError("Repeated initialization or fatal event")
    print("PASS: same PID, Android TTS ready on demand, no crash or ANR", flush=True)


def recreation():
    """Trigger system resource relaunches on the paired, isolated AVD only."""
    overlay = "com.android.theme.font.notoserifsource"
    if shell("am", "get-current-user") != "0" or "[ ] " + overlay not in shell("cmd", "overlay", "list", "android").splitlines():
        raise RuntimeError("Requires the default user with the optional font overlay disabled")
    pid = shell("pidof", pkg)
    markers = {"删除记录", "查看结果", "查询原任务", "还没有网络任务"}

    def trace():
        return adb("logcat", "-d", "--pid=" + pid, "BKCutStartup:I", "AndroidRuntime:E", "libc:F", "*:S")

    def verify(route, count):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            if shell("pidof", pkg) != pid:
                raise RuntimeError("App process changed")
            log = trace()
            if log.count("event=activity.onCreate.enter") >= count and log.count("event=content.install.end") >= count - before + installed:
                view = labels()
                if (bool(view & markers) if route == "history" else {"网络服务", "任务记录", "在线"} <= view):
                    print(f"route={route} creates={count} same_pid=True", flush=True)
                    return
            time.sleep(.25)
        raise RuntimeError(f"Did not restore {route} with {count} Activity creations")

    original = trace()
    count = original.count("event=activity.onCreate.enter")
    before = count
    installed = original.count("event=content.install.end")
    if count < 1 or "event=network.monitor.begin" not in original or not labels() & markers:
        raise RuntimeError("Requires traced performance build in task history")
    try:
        shell("cmd", "overlay", "enable", "--user", "0", overlay)
        verify("history", count + 1)
        shell("input", "keyevent", "4")
        verify("network", count + 1)
    finally:
        shell("cmd", "overlay", "disable", "--user", "0", overlay)
        if "[ ] " + overlay not in shell("cmd", "overlay", "list", "android").splitlines():
            raise RuntimeError("Font overlay restoration failed")
    verify("network", count + 2)
    log = trace()
    for event in ("native.bootstrap.begin", "engine.initialize.begin", "network.monitor.begin"):
        if log.count("event=" + event) != 1:
            raise RuntimeError("Repeated or missing startup stage " + event)
    if "event=network.monitor.end" in log:
        raise RuntimeError("Connection monitor stopped during resource relaunch")
    print("PASS: two resource relaunches, one bootstrap, one engine load, one monitor", flush=True)
    shell("input", "keyevent", "KEYCODE_HOME")
    try:
        deadline = time.monotonic() + 10
        while "event=network.monitor.end" not in trace():
            if time.monotonic() >= deadline:
                raise RuntimeError("Background monitor did not stop")
            time.sleep(.25)
    finally:
        shell("am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
              "-f", "0x10200000", "-n", pkg + "/app.concat.editor.MainActivity")
    verify("network", count + 2)
    log = trace()
    events = adb("logcat", "-b", "events", "-d", "am_anr:I", "am_crash:I", "*:S")
    if (log.count("event=network.monitor.begin") != 2 or log.count("event=network.monitor.end") != 1
            or log.count("event=engine.initialize.begin") != 1 or "event=phone.voice.initialize.begin" in log
            or f",{pid},{pkg}," in events or "Fatal signal" in log or "FATAL EXCEPTION" in log):
        raise RuntimeError("Unexpected lifecycle, voice startup or fatal error")
    print("PASS: background stopped monitor, foreground resumed once, online, no crash or ANR", flush=True)


def sustain(minutes):
    """Use the second, paired phone with an empty history during the first phone's load."""
    if serial != "emulator-5592" or "enabled" not in shell("cmd", "wifi", "status").splitlines()[0]:
        raise RuntimeError("Requires the second AVD with Wi-Fi enabled")
    data = shell("settings", "get", "global", "mobile_data")
    if data not in ("0", "1"):
        raise RuntimeError("Unknown data state")
    pid = shell("pidof", pkg).split()[0]
    started = time.monotonic()
    count = outages = 0

    def screen(state):
        deadline = time.monotonic() + 80
        while time.monotonic() < deadline:
            if shell("pidof " + pkg + " || true") != pid:
                raise RuntimeError("Process changed")
            view = labels()
            if view & {"删除记录", "查询原任务", "查看结果"}:
                raise RuntimeError("Unexpected history on the second phone")
            if state == "empty" and "还没有网络任务" in view:
                return
            if {"网络服务", "任务记录"} <= view:
                if state == "online" and "在线" in view:
                    return
                if state == "offline" and "在线" not in view and any("自动重连中" in s for s in view if s):
                    return
            time.sleep(.5)
        raise TimeoutError("Expected screen " + state)

    def check_events():
        events = adb("logcat", "-d", "-b", "events", "am_anr:I", "am_crash:I", "*:S")
        if f",{pid},{pkg}," in events:
            raise RuntimeError("ANR or crash for the monitored app")

    print(f"START UI pid={pid} minutes={minutes}", flush=True)
    screen("online")
    try:
        shell("svc", "data", "disable")
        while time.monotonic() - started < minutes * 60:
            shell("input tap 966 190; sleep .7")
            screen("empty")
            shell("input keyevent KEYCODE_HOME")
            time.sleep(12 if count % 5 == 0 else 3)
            if pkg in shell("dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity'"):
                raise RuntimeError("App remained in foreground")
            shell("am", "start", "-W", "-n", pkg + "/app.concat.editor.MainActivity")
            screen("empty")
            shell("input tap 70 190; sleep .7")
            screen("online")
            if count % 3 == 0:
                shell("svc", "wifi", "disable")
                screen("offline")
                restored = time.monotonic()
                shell("svc", "wifi", "enable")
                screen("online")
                outages += 1
                print(f"UI reconnect={outages} observedMs={round((time.monotonic()-restored)*1000)}", flush=True)
            check_events()
            mem = shell("dumpsys", "meminfo", "-s", pid)
            pss = re.search(r"TOTAL PSS:\s*(\d+)", mem)
            rss = re.search(r"TOTAL RSS:\s*(\d+)", mem)
            count += 1
            print(f"cycle={count} seconds={round(time.monotonic()-started)} "
                  f"pssKiB={pss[1] if pss else 'NA'} rssKiB={rss[1] if rss else 'NA'} "
                  f"history=empty same_pid=True online=True", flush=True)
    finally:
        shell("svc", "wifi", "enable")
        shell("svc", "data", "disable" if data == "0" else "enable")
    check_events()
    print(f"PASS: cycles={count} outages={outages} pid={pid}", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--gap", type=float, default=.95)
    parser.add_argument("--history", action="store_true")
    parser.add_argument("--direct", action="store_true")
    parser.add_argument("--focused", action="store_true",
                        help="One navigation using visible targets and window focus, without fixed-gap taps")
    parser.add_argument("--lazy-voice", action="store_true",
                        help="Follow focused navigation with native caption and Android TTS loading checks")
    parser.add_argument("--recreate", action="store_true",
                        help="Verify resource relaunches and background/foreground on an isolated AVD")
    parser.add_argument("--warmup", action="store_true", help="Observe a single paired desktop starting from offline")
    parser.add_argument("--startup-only", action="store_true", help="Sample cold start through home before navigation")
    parser.add_argument("--cycles", type=int, default=0)
    parser.add_argument("--api36", action="store_true", help="Use the isolated API 36 test AVD")
    parser.add_argument("--sustain", type=int, metavar="MINUTES",
                        help="Start on the connected API 36 device page with empty history")
    args = parser.parse_args()
    if args.runs < 1 or args.cycles < 0 or not .2 <= args.gap <= 5:
        parser.error("Specify at least one run and a 0.2–5 second gap")
    serial, avd = ("emulator-5592", "BKCutM1Api36") if args.api36 else ("emulator-5588", "BKCutM0")
    if (adb("emu", "avd", "name").splitlines()[0] != avd
            or not shell("wm", "size").endswith("1080x2400")
            or not shell("wm", "density").endswith("420")):
        raise RuntimeError(f"Requires {avd} at 1080x2400, density 420")
    if args.lazy_voice and not args.focused:
        parser.error("Use --lazy-voice with --focused --runs 1")
    if args.focused:
        if (args.sustain is not None or args.warmup or args.startup_only or args.recreate or args.cycles
                or args.history or args.direct or args.runs != 1):
            parser.error("Use --focused --runs 1 separately")
        pid = focused_navigation()
        if args.lazy_voice:
            local_voice_after_network(pid)
        raise SystemExit(0)
    if args.sustain is not None:
        if (not (1 <= args.sustain <= 180 and args.api36) or args.history or args.cycles or args.warmup
                or args.startup_only or args.recreate):
            parser.error("Use --api36 --sustain with 1 to 180 minutes separately")
        sustain(args.sustain)
        raise SystemExit(0)
    if args.warmup and (args.runs != 1 or args.api36):
        parser.error("Warmup requires --runs 1 on BKCutM0")
    if args.startup_only and (args.history or args.cycles or args.warmup or args.direct):
        parser.error("Use --startup-only separately from navigation checks")
    if args.recreate and (not args.direct or not args.history or args.runs != 1 or args.warmup or args.cycles):
        parser.error("Use --recreate with --direct --history --runs 1")
    results = [run(args.gap, args.history, args.direct, args.cycles, args.warmup, args.startup_only)
               for _ in range(args.runs)]
    if args.recreate and all(results):
        recreation()
    raise SystemExit(0 if all(results) else 1)
