"""Check the Windows Beta application and its installed speech workers, offline."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import wave
import tempfile


def verify(app):
    launcher = app / "BK-CUT-Beta.exe"
    header = (app / "READ-ME-BETA.txt").read_text(encoding="utf-8-sig").splitlines()[0]
    version = re.match(r"BK CUT Beta (\d+\.\d+\.\d+)-beta\.(\d+)\b", header)
    if not version:
        raise ValueError("Missing Windows Beta version in READ-ME-BETA.txt")
    base = Path(os.environ["LOCALAPPDATA"]) / f"BK CUT Beta {version[1]}-{version[2]} Data"
    prior = set(base.glob("diagnostic-*"))
    result = subprocess.run([launcher, "--smoke"], cwd=app, timeout=150,
                            capture_output=True, creationflags=subprocess.CREATE_NO_WINDOW)
    if result.returncode:
        raise RuntimeError(result.returncode, result.stderr[-1000:])
    session, = set(base.glob("diagnostic-*")) - prior
    logs = [path.read_bytes() for path in session.rglob("concat-*.log")]
    if not any(b"smoke      ok" in log and b"run ended cleanly" in log for log in logs):
        raise RuntimeError("Missing smoke completion in this launch's own logs")
    root = session / "bkcut-sync-test-data"
    data = root / "app.concat.editor"
    sense = data / "whisper-models/sensevoice-small-int8"
    assert (sense / "verified-v1").read_text() == sense.name
    print("Startup and first-run model staging OK")
    env = dict(os.environ, BK_CUT_SYNC_TEST_ROOT=str(root), APPDATA=str(session/"Roaming"),
               LOCALAPPDATA=str(session/"Local"), TEMP=str(session/"Temp"), TMP=str(session/"Temp"),
               PATH=os.pathsep.join([str(app), str(Path(os.environ["SystemRoot"])/"System32"),
                                     os.environ["SystemRoot"]]))
    project = session / "Projects" / "测试 项目"
    project.mkdir()
    (project / "concat.json").write_text("{}")

    def run(op, req, fail=False):
        inp = json.dumps(dict(config=str(data), data=str(data), request=req)) + "\n"
        # The editor keeps the control pipe open. EOF asks a worker to cancel.
        with tempfile.TemporaryFile() as output, tempfile.TemporaryFile() as errors:
            with subprocess.Popen([app / "concat.exe", "--worker", op], cwd=app, env=env,
                                  stdin=subprocess.PIPE, stdout=output, stderr=errors,
                                  creationflags=subprocess.CREATE_NO_WINDOW) as proc:
                proc.stdin.write(inp.encode())
                proc.stdin.flush()
                try:
                    proc.wait(timeout=130)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    raise
            output.seek(0)
            errors.seek(0)
            lines = [json.loads(line) for line in output if line.strip()]
            diagnostics = errors.read()[-1000:]
        if fail and any("failed" in line for line in lines):
            return lines[-1]
        if proc.returncode or not lines or "done" not in lines[-1] or fail:
            raise RuntimeError(op,proc.returncode,lines[-3:],diagnostics)
        return lines[-1]["done"]

    def speak(text, voice=6000, speed=1.0):
        out = run("speak", dict(project=str(project),modelId="neutts-mini-1",text=text,voice=voice,speed=speed))
        path = Path(out["path"])
        assert path.is_file() and path.parent == project / "audio"
        with wave.open(str(path)) as wav:
            assert wav.getnchannels() == 1 and wav.getsampwidth() == 2
            assert abs(wav.getnframes()/wav.getframerate()-out["duration"]) < 0.001
        return out

    utterance = "今天下午三点，我们一起去公园散步。"
    example = speak(utterance)
    req = dict(path=example["path"], audioStream=None, sourceStart=0.0, window=example["duration"],
               modelId=sense.name, language="zh")
    def check(req):
        cues = run("transcribe",req)
        text = "".join(c["text"] for c in cues).replace("\n","")
        words = [word for c in cues for word in c["words"]]
        assert words and "公园散步" in text, (text, words)
        for spans in [cues,words]:
            assert all(0 <= c["start"] < c["end"] <= req["window"]+0.001 for c in spans), spans
            assert all(a["end"] <= b["start"]+0.001 for a,b in zip(spans,spans[1:])), spans
        print("Recognized",text,len(cues),"cues",len(words),"timed units")
        return cues
    cues = check(req)
    (session/"recognized.json").write_text(json.dumps(cues,ensure_ascii=False,indent=2),encoding="utf8")
    check(dict(req,language="auto",sourceStart=0.15,window=req["window"]-0.15))
    longer = speak(utterance*5, 6100, 1.1)
    assert longer["duration"]>8
    print("Multi-chunk WAV",longer["duration"])
    check(dict(req, path=longer["path"],window=longer["duration"]))
    bad = dict(project=str(project),modelId="neutts-mini-1",voice=6145,text=utterance,speed=1.0)
    assert "voice" in run("speak",bad,True)["failed"]
    # Tamper only with the new diagnostic profile. The install and real user data stay intact.
    tokens = sense / "sensevoice.tokens.txt"
    original = tokens.read_bytes()
    tokens.write_bytes(bytes([original[0]^1])+original[1:])
    try:
        assert "damaged" in run("transcribe",req,True)["failed"]
    finally:
        tokens.write_bytes(original)
    print("Out-of-range voice, damaged model rejected")
    print("Speech checks passed",session)


if __name__ == "__main__":
    verify(Path(sys.argv[1]).resolve())
