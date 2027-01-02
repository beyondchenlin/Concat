# SPDX-License-Identifier: AGPL-3.0-or-later
"""Isolated AVD smoke test. Never selects a physical phone, public server or existing user data."""
import argparse
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile
import wave
import lan
import relay

PACKAGE = "com.beyondchenlin.bkcut.synctest"
ROOT = "/cloud/v1/projects/library/"


def fixture(path):
    relay.initialize(path)
    token = relay.issue(path,"fixture")
    app = relay.relay(path)
    def send(route,obj,**headers):
        binary = isinstance(obj,bytes)
        data = obj if binary else relay.encode(obj)
        env = dict(PATH_INFO=route if route.startswith("/") else ROOT+route,REQUEST_METHOD="PUT" if binary else "POST",
                   CONTENT_LENGTH=str(len(data)),HTTP_AUTHORIZATION="Bearer "+token,
                   **{"wsgi.input":io.BytesIO(data)},**headers)
        status=[]
        result=b"".join(app(env,lambda code,headers:status.append(code)))
        assert status==["200 OK"],status
        return json.loads(result)
    send("copies/save",dict(text="sync-probe",group="probe",episode=1))
    send("materials/LOCAL-probe/commit",dict(base=0,baseTag="",snapshot=dict(
        key="LOCAL-probe",fields=dict(title="probe"),assets=[])))
    output=io.BytesIO()
    with wave.open(output,"wb") as stream:
        stream.setparams((1,2,16000,0,"NONE","NONE"))
        stream.writeframes(bytes(32000))
    raw=output.getvalue()
    digest=relay.sha(raw)
    bgm=dict(name="probe",sha=digest,size=len(raw),ext="wav",favorite=False,volume=0.25,fade=1.5)
    send("bgm/prepare",bgm)
    send("bgm/audio/"+digest,raw,HTTP_UPLOAD_OFFSET="0",HTTP_CHUNK_SHA256=digest)
    send("bgm/save",bgm)
    pid="b"*32
    identity="bkcat-project:"+pid
    project={"manifest":dict(bkCutNativeDocument=1,bkCatProjectId=identity,name="LAN 1",
                concat="0.2.15",video=dict(width=1280,height=720,rateNum=30,rateDen=1)),
             "nativeDoc":{"concat-project":1,"bkCatProjectId":identity,"media":{},"mint":{"0":4},
                "view":{"showing":"tl1","tabs":["tl1"]},
                "sequences":{"tl1":{"name":"Timeline","frame":{"width":1280,"height":720,"rate":{"num":30,"den":1}}}},
                "lanes":{"t2":{"sequence":"tl1","order":"i"}},"items":{},"fonts":[]},
             "assets":[]}
    route="/cloud/v1/projects/"+pid+"/commits"
    first=send(route,dict(base=0,baseTag="",requestId="c"*32,project=project))
    def update():
        project["manifest"]["name"]="LAN 2"
        send(route,dict(base=1,baseTag=first["revisionTag"],requestId="d"*32,project=project))
    return app,update


def run(adb,path,lost_reply=False,review=False):
    app,update=fixture(path)
    tls,pin=lan.identity(path,"10.0.2.2")
    replaced = []
    def gateway(env, respond):
        if lost_reply and env["PATH_INFO"] == "/cloud/v1/projects/pair":
            status = []
            list(app(env, lambda code, headers: status.append(code)))
            assert status == ["200 OK"]
            replaced.append(True)
            respond("502 Bad Gateway", [("Content-Length","0")])
            return [b""]
        return app(env, respond)
    server=lan.serve("127.0.0.1",tls,gateway)
    try:
        libraries = ["bgm", "copies", "materials"]
        invite=relay.new_pairing(path,"https://10.0.2.2:17423","emulator",
                                 preauthorized=None if review else libraries)
        invite.update(kind="bkcut-lan-sync",pin=pin)
        subprocess.run(adb+["shell","run-as",PACKAGE,"sh","-c","'mkdir -p files && cat > files/sync-fixture.json'"],
                       input=relay.encode(invite),check=True)
        command=adb+["shell","am","instrument","-w","-r",PACKAGE+".test/app.concat.editor.ui.projects.SyncInstrumentation"]
        with subprocess.Popen(command,stdout=subprocess.PIPE,text=True,encoding="utf-8",errors="replace") as proc:
            success=False
            for line in proc.stdout:
                match=re.search("matchCode=([0-9a-f]{12})",line)
                if match:
                    if review:
                        relay.approve_local(path, "emulator", match[1], libraries)
                        print("PASS pinned enrollment and local approval")
                    else:
                        with relay.connect(path) as db:
                            assert relay.pending_device(db) is None
                            assert db.execute("SELECT 1 FROM device WHERE label='emulator'").fetchone()
                        print("PASS pinned enrollment without further approval")
                elif "receivedV1=yes" in line:
                    update()
                    print("PASS server published v2")
                elif "sync=PASS" in line:
                    success=True
                elif "failure=" in line or "shortMsg=" in line or "Error:" in line:
                    print(line.strip()[:180])
            if proc.wait()!=0 or not success:
                raise RuntimeError("AVD check failed")
            with relay.connect(path) as db:
                texts = [json.loads(row[0])["text"] for row in db.execute(
                    "SELECT payload FROM revision WHERE project LIKE 'library:copies:%'")]
                assert sorted(texts) == sorted(["sync-probe", "🎬𠮷"])
            print("PASS supplementary Unicode draft uploaded exactly once")
            if lost_reply:
                assert len(replaced) == 1
                print("PASS pairing survived lost reply (HTTP 502), no duplicate claim")
        print("PASS Android keystore, TLS, preview, drafts, audio, material, in-place v2 update")
    finally:
        server.shutdown()
        server.server_close()


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("serial")
    parser.add_argument("--adb",default="adb")
    parser.add_argument("--lost-reply",action="store_true")
    parser.add_argument("--review",action="store_true")
    args=parser.parse_args()
    if not re.fullmatch("emulator-[0-9]+",args.serial):
        parser.error("requires a disposable Android emulator")
    with tempfile.TemporaryDirectory() as root:
        run([args.adb,"-s",args.serial],Path(root),args.lost_reply,args.review)
