# SPDX-License-Identifier: AGPL-3.0-or-later
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
import io
import json
from pathlib import Path
import tempfile
import unittest

import relay as r

ROOT = "/cloud/v1/projects"
ID = "a"*32
BASE = ROOT + "/" + ID
DATA = b"sample"
DIGEST = r.sha(DATA)
FILE = {"refId":"m1", "kind":"media", "sha256":DIGEST, "bytes":len(DATA), "ext":"mp4"}
IDENTITY = "bkcat-project:" + ID
PROJECT = {
    "manifest":{"bkCutNativeDocument":1, "name":"测试", "bkCatProjectId":IDENTITY,
                "concat":"0.2.15", "video":{"width":1280,"height":720,"rateNum":30,"rateDen":1}},
    "nativeDoc":{"concat-project":1, "bkCatProjectId":IDENTITY, "media":{"m1":{"path":"m1"}}},
    "assets":[FILE],
}


class RelayTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        r.initialize(self.root)
        self.token = r.issue(self.root, "phone")
        self.app = r.relay(self.root)

    def call(self, path=ROOT, obj=None, token=None, status=200, **headers):
        method, body = "GET", b""
        if isinstance(obj, bytes):
            method, body = "PUT", obj
        elif obj is not None:
            method, body = "POST", r.encode(obj)
        env = dict(PATH_INFO=path, REQUEST_METHOD=method, CONTENT_LENGTH=str(len(body)),
                   HTTP_AUTHORIZATION="Bearer "+(self.token if token is None else token),
                   **{"wsgi.input":io.BytesIO(body)}, **headers)
        seen = []
        data = b"".join(self.app(env, lambda code, hdr: seen.append((int(code.split()[0]), dict(hdr)))))
        self.assertIn(seen[0][0], status if isinstance(status, tuple) else (status,), data[:100])
        self.assertEqual(int(seen[0][1]["Content-Length"]), len(data))
        if status == 206:
            self.assertEqual(seen[0][1]["ETag"], '"'+path.split("/")[-1]+'"')
            return data
        return json.loads(data)

    def test_material_limit_counts_works_and_rechecks_commit(self):
        base = ROOT + "/library/materials"
        with r.connect(self.root, True) as db:
            for i in range(499):
                key = f"LOCAL-{i}"
                raw = r.encode(dict(key=key, fields={}, assets=[]))
                db.execute("INSERT INTO revision VALUES(?,?,?,?,?,?,?)",
                           ("material:"+key, 1, "phone", f"{i:032x}", r.sha(raw), 1, raw))
        def request(key):
            return dict(base=0, baseTag="", snapshot=dict(key=key, fields={}, assets=[]))
        last, extra = request("LOCAL-last"), request("LOCAL-extra")
        self.call(base+"/LOCAL-extra/prepare", extra)
        tag = self.call(base+"/LOCAL-last/commit", last)["tag"]
        for phase in ("prepare", "commit"):
            self.call(base+"/LOCAL-extra/"+phase, extra, status=413)
        last.update(base=1, baseTag=tag)
        last["snapshot"]["fields"]["title"] = "更新"
        self.assertEqual(self.call(base+"/LOCAL-last/commit", last)["revision"], 2)
        self.assertEqual(len(self.call(base)["items"]), 500)

    def test_material_commit_rejects_expired_unpublished_file(self):
        key = "KS-expired"
        path = "/cloud/v1/materials/" + key
        req = dict(base=0, baseTag="", snapshot=dict(key=key, fields={}, assets=[dict(FILE, role="media")]))
        self.call(path+"/prepare", req)
        self.call(path+"/uploads/"+DIGEST, DATA, HTTP_CHUNK_SHA256=DIGEST, HTTP_UPLOAD_OFFSET="0")
        with r.connect(self.root, True) as db:
            db.execute("UPDATE asset SET updated=0")
        self.call(path+"/commit", req, status=409)
        self.assertEqual(self.call(path+"/head")["revision"], 0)

    def test_material_partial_metadata_and_conflicts(self):
        key = "KS-example123"
        path = "/cloud/v1/materials/" + key
        first = dict(key=key, fields={"title": "作品"}, label="旅行", category="记录",
                     private={"draft":"原稿"}, assets=[])
        v = self.call(path+"/commit", dict(base=0, baseTag="", snapshot=first))
        second = dict(key=key, fields={"title":""}, label="", category="",
                      private={"draft":"", "note":"我的备注"}, assets=[])
        v = self.call(path+"/commit", dict(base=1, baseTag=v["tag"], snapshot=second))
        second["private"]["draft"] = "不同内容"
        for phase in ("prepare", "commit"):
            self.call(path+"/"+phase, dict(base=2, baseTag=v["tag"], snapshot=second), status=422)
        restored = self.call(path+"/versions/2", HTTP_IF_MATCH=v["tag"], HTTP_INCLUDE_PRIVATE="1")
        self.assertEqual(restored["private"], {"note":"我的备注", "draft":"原稿"})
        for field in ("fields", "label", "category"):
            self.assertEqual(restored[field], first[field])

    def test_single_material_owns_its_assets_and_preserves_omitted_parts(self):
        key = "KS-example123"
        path = "/cloud/v1/materials/" + key
        head = self.call(path+"/head")
        self.assertEqual(head["revision"], 0)
        item = dict(key=key, fields={"title":"示例", "height":"1080"}, label="旅行",
                    private={"draft":"记录"}, assets=[dict(FILE, role="media")])
        req = dict(base=0, baseTag="", snapshot=item)
        self.call(path+"/prepare", req)
        self.call(path+"/commit", req, status=409)
        self.call(path+"/uploads/"+DIGEST, DATA, HTTP_CHUNK_SHA256=DIGEST, HTTP_UPLOAD_OFFSET="0")
        v = self.call(path+"/commit", req)
        self.call(path+"/commit", req, status=409)
        self.assertEqual(self.call()["projects"], [])
        self.assertTrue(self.call(path+"/head")["hasMedia"])
        req = dict(base=1, baseTag=v["tag"], snapshot=dict(key=key, fields={"height":"720", "bitrate":"1"}, label="更新", assets=[]))
        self.call(path+"/prepare", req)
        tag = self.call(path+"/commit", req)["tag"]
        self.assertNotIn("private", self.call(path+"/versions/2", HTTP_IF_MATCH=tag))
        snap = self.call(path+"/versions/2", HTTP_IF_MATCH=tag, HTTP_INCLUDE_PRIVATE="1")
        self.assertEqual(snap["private"], item["private"])
        self.assertEqual(snap["assets"], item["assets"])
        self.assertEqual(snap["fields"], item["fields"])
        self.assertEqual(self.call(path+"/versions/2/files/"+DIGEST, status=206,
                                   HTTP_IF_MATCH=tag, HTTP_RANGE="bytes=0-5"), DATA)
        self.assertEqual(r.verify(self.root)["files"], 1)
        self.call(path+"/head", token="0"*64, status=401)
        self.assertEqual(self.call(path+"/head")["mediaBytes"], len(DATA))
        different = dict(item, assets=[dict(FILE, role="media", sha256=r.sha(b"other"))])
        self.call(path+"/prepare", dict(base=2, baseTag=tag, snapshot=different), status=422)
        self.call(path+"/versions/1", HTTP_IF_MATCH=v["tag"], status=409)
        req.update(base=2, baseTag=tag)
        self.assertTrue(self.call(path+"/prepare", req)["unchanged"])
        self.assertEqual(self.call(path+"/commit", req)["revision"], 2)
        self.plan()
        self.put()
        self.commit()
        guest = r.issue(self.root, "guest", ID)
        self.call(path+"/head", token=guest, status=403)
        self.call(path+"/prepare", req, token=guest, status=403)
        self.call(path+"/versions/2/files/"+DIGEST, token=guest, status=403,
                  HTTP_IF_MATCH=tag, HTTP_RANGE="bytes=0-5")

    def plan(self, base=0, files=None, **kw):
        return self.call(BASE+"/prepare", {"base":base, "assets":files if files is not None else [FILE]}, **kw)

    def test_estimate_never_releases_reservations(self):
        self.plan()
        self.put()
        with r.connect(self.root) as db:
            before = db.execute("SELECT * FROM asset").fetchall()
        for files in ([], [FILE]):
            out = self.call(BASE+"/estimate", {"base":0, "baseTag":"", "assets":files})
            self.assertEqual(out, {"mediaBytes":0})
        with r.connect(self.root) as db:
            self.assertEqual(before, db.execute("SELECT * FROM asset").fetchall())
        self.commit()
        self.call(BASE+"/estimate", {"base":0, "assets":[FILE]}, status=409)
        self.assertEqual(self.call(BASE+"/estimate", {"base":1,"assets":[FILE]})["mediaBytes"], 0)

    def test_upgrade_does_not_preauthorize_an_old_invite(self):
        code = "x"*22
        with r.connect(self.root, True) as db:
            db.execute("DROP TABLE pairing")
            db.execute("""CREATE TABLE pairing(
                slot INTEGER PRIMARY KEY CHECK(slot=1), code TEXT UNIQUE NOT NULL,
                expires INTEGER NOT NULL, label TEXT UNIQUE NOT NULL, candidate TEXT,
                check_code TEXT, request TEXT)""")
            db.execute("INSERT INTO pairing(slot,code,expires,label) VALUES(1,?,?,?)",
                       (r.sha(code.encode()), int(r.time.time())+60, "old"))
        r.initialize(self.root)
        r.initialize(self.root)
        token = "a"*64
        claim = dict(code=code, digest=r.sha(token.encode()))
        self.assertEqual(self.call(ROOT+"/pair", claim, token=""), {"pending": True})
        self.call(token=token, status=401)
        r.approve_local(self.root, "old", self.call()["pendingDevice"]["check"])
        self.call(token=token)

    def test_preapproved_code_is_single_use_and_only_grants_issuer_selection(self):
        invite = r.new_pairing(self.root, "https://sync.example.org", "mine", preauthorized=["copies"])
        tokens = ["b"*64, "c"*64]
        def redeem(token):
            body = dict(code=invite["code"], digest=r.sha(token.encode()))
            return self.call(ROOT+"/pair", body, token="", status=(200, 410))
        self.call(ROOT+"/pair", dict(code=invite["code"], digest="a"*64, libraries=["bgm"]), token="", status=400)
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(redeem, tokens))
        self.assertCountEqual(results, [{"pending": False}, {"error": "expired"}])
        winner = tokens[results.index({"pending": False})]
        self.assertIsNone(self.call()["pendingDevice"])
        self.assertTrue(self.call(token=winner)["canCreate"])
        self.call(token=next(t for t in tokens if t != winner), status=401)
        self.call(ROOT+"/library/copies", token=winner)
        self.call(ROOT+"/library/bgm", token=winner, status=403)
        self.call(ROOT+"/library/materials", token=winner, status=403)
        r.revoke(self.root, "mine")
        self.call(token=winner, status=401)

    def test_revoke_covers_unredeemed_and_concurrently_redeemed_grants(self):
        token = "b"*64
        def invite():
            code = r.new_pairing(self.root, "https://sync.example.org", "mine",
                                 preauthorized=["materials"])["code"]
            return dict(code=code, digest=r.sha(token.encode()))
        obj = invite()
        self.assertFalse(r.revoke(self.root, "another"))
        self.assertTrue(r.revoke(self.root, "mine"))
        self.call(ROOT+"/pair", obj, token="", status=410)
        obj = invite()
        with ThreadPoolExecutor(max_workers=2) as pool:
            claim = pool.submit(self.call, ROOT+"/pair", obj, "", (200, 410))
            self.assertTrue(pool.submit(r.revoke, self.root, "mine").result())
            claim.result()
        self.call(ROOT+"/pair", obj, token="", status=410)
        self.call(token=token, status=401)
        with r.connect(self.root) as db:
            self.assertFalse(db.execute("SELECT 1 FROM library_grant").fetchall())

    def test_reissued_and_expired_preapproval_cannot_leak_grants(self):
        def issue(grants):
            return r.new_pairing(self.root, "https://sync.example.org", "mine", preauthorized=grants)["code"]
        token = "b"*64
        def claim(code, status):
            return self.call(ROOT+"/pair", dict(code=code, digest=r.sha(token.encode())), token="", status=status)
        first = issue(["materials"])
        second = issue(["bgm"])
        claim(first, 410)
        with r.connect(self.root, True) as db:
            db.execute("UPDATE pairing SET expires=0")
        claim(second, 410)
        self.assertEqual(claim(issue([]), 200), {"pending": False})
        self.call(token=token)
        for kind in ("copies", "materials", "bgm"):
            self.call(ROOT+"/library/"+kind, token=token, status=403)

    def test_pairing_is_one_use_approved_and_project_only(self):
        payload = r.new_pairing(self.root, "https://sync.example.org", "second")
        candidate = "d"*64
        obj = {"code":payload["code"], "digest":r.sha(candidate.encode())}
        def claim(_):
            return self.call(ROOT+"/pair", obj, token="", status=(200,410))
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(claim, range(2)))
        self.assertEqual(sum(result.get("pending", False) for result in results),1)
        self.call(token=candidate,status=401)
        pending = self.call()["pendingDevice"]
        self.assertEqual(pending["check"],r.sha((obj["code"]+":"+obj["digest"]).encode())[:12])
        decision = {"request":pending["request"], "approve":True}
        self.call(ROOT+"/pairing", decision, token="", status=401)
        self.publish()
        guest = r.issue(self.root,"guest",ID)
        self.assertNotIn("pendingDevice",self.call(token=guest))
        self.call(ROOT+"/pairing", decision, token=guest, status=403)
        self.call(ROOT+"/pairing", decision)
        self.call(ROOT+"/pairing", decision,status=410)
        self.assertTrue(self.call(token=candidate)["canCreate"])
        self.assertEqual(self.call(token=candidate)["principal"],self.call()["principal"])
        self.assertNotIn("pendingDevice",self.call(token=candidate))
        self.call(ROOT+"/pairing", decision, token=candidate, status=403)
        self.call("/cloud/v1/materials/KS-example123/head",token=candidate,status=403)
        copies = ROOT+"/library/copies"
        self.call(copies,token=candidate,status=403)
        r.grant_library(self.root,"second","copies",True)
        self.call(copies,token=candidate)
        self.call(ROOT+"/library/bgm",token=candidate,status=403)
        r.grant_library(self.root,"second","copies",False)
        self.call(copies,token=candidate,status=403)
        r.grant_library(self.root,"second","bgm",True)
        r.revoke(self.root,"second")
        self.call(token=candidate,status=401)
        with r.connect(self.root) as db:
            self.assertFalse(db.execute("SELECT 1 FROM library_grant").fetchall())

    def test_invites_are_not_restored_and_worker_rate_limit_persists(self):
        from unittest.mock import patch
        payload = r.new_pairing(self.root, "https://sync.example.org", "other")
        restored = self.root / "restored"
        r.backup(self.root, restored)
        self.app = r.application
        with patch.dict(r.os.environ, BKCUT_CLOUD_DIR=str(restored)):
            obj = {"code":payload["code"], "digest":"f"*64}
            for _ in range(10):
                self.call(ROOT+"/pair",obj,token="",status=410)
            self.call(ROOT+"/pair",obj,token="",status=429)
            self.call()

    def test_first_phone_is_approved_locally_by_matching_label_and_display(self):
        r.revoke(self.root,"phone")
        invite = r.new_pairing(self.root, "https://sync.example.org", "first")
        candidate = "3"*64
        digest = r.sha(candidate.encode())
        self.call(ROOT+"/pair",dict(code=invite["code"],digest=digest),token="")
        check = r.sha((invite["code"]+":"+digest).encode())[:12]
        with self.assertRaises(r.Refusal):
            r.approve_local(self.root, "another", check)
        with self.assertRaises(r.Refusal):
            r.approve_local(self.root, "first", "incorrect")
        self.call(token=candidate,status=401)
        r.approve_local(self.root, "first", check, ["copies", "bgm"])
        self.assertNotIn("pendingDevice",self.call(token=candidate))
        self.call(ROOT+"/library/copies",token=candidate)
        self.call(ROOT+"/library/bgm",token=candidate)
        self.call("/cloud/v1/materials/KS-example123/head",token=candidate,status=403)
        with self.assertRaises(r.Refusal):
            r.approve_local(self.root, "first", check)

    def test_expiry_reissue_and_rejection(self):
        path = ROOT+"/pair"
        def invite():
            payload = r.new_pairing(self.root,"https://test.example","phone2")
            return dict(code=payload["code"],digest=r.sha(b"a"*64))
        old = invite()
        fresh = invite()
        self.call(path,old,status=410)
        self.call(path,fresh)
        request = self.call()["pendingDevice"]["request"]
        self.call(ROOT+"/pairing",dict(request=request,approve=False))
        self.call(token="a"*64,status=401)
        expired = invite()
        with r.connect(self.root,True) as db:
            db.execute("UPDATE pairing SET expires=0")
        self.call(path,expired,status=410)
        self.call(path,b"bad",token="",status=401)

    def test_library_revocation_invalidates_uncommitted_audio(self):
        invite = r.new_pairing(self.root, "https://sync.example.org", "music")
        candidate = "9"*64
        digest = r.sha(candidate.encode())
        self.call(ROOT+"/pair",dict(code=invite["code"],digest=digest),token="")
        r.approve_local(self.root, "music", self.call()["pendingDevice"]["check"], ["bgm"])
        music = ROOT + "/library/bgm"
        song = dict(name="demo",sha=DIGEST,size=len(DATA),ext="wav",favorite=False,volume=0.25,fade=0)
        self.call(music+"/prepare",song,token=candidate)
        self.call(music+"/audio/"+DIGEST,DATA,token=candidate,
                  HTTP_UPLOAD_OFFSET="0",HTTP_CHUNK_SHA256=DIGEST)
        r.grant_library(self.root,"music","bgm",False)
        self.call(music+"/save",song,token=candidate,status=403)
        self.call(token=candidate)
        r.grant_library(self.root,"music","bgm",True)
        self.call(music+"/save",song,token=candidate,status=409)
        self.assertEqual(self.call(music,token=candidate)["items"],[])
        self.assertEqual(self.call(music+"/prepare",song,token=candidate)["missing"][0]["offset"],0)

    def test_private_drafts_and_audio_are_independent_immutable_copies(self):
        text = ROOT + "/library/copies"
        music = ROOT + "/library/bgm"
        draft = dict(text="不改字幕",group="第一组",episode=3)
        self.call(text+"/save",dict(draft,token="private"),status=400)
        self.call(text+"/save",dict(draft,episode=-1),status=400)
        key = self.call(text+"/save",draft)["id"]
        self.assertTrue(self.call(text+"/save",draft)["existing"])
        self.call(text+"/save",dict(draft,text="另一个稿"))
        self.assertEqual(len(self.call(text)["items"]),2)
        self.assertEqual(self.call(text+"/"+key),draft)
        song = dict(name="demo",sha=DIGEST,size=len(DATA),ext="m4a",favorite=True,volume=0.25,fade=1.5)
        self.call(music+"/save",song,status=409)
        self.assertEqual(self.call(music+"/prepare",song)["missing"][0]["offset"],0)
        file = music+"/audio/"+DIGEST
        self.call(file,DATA,HTTP_UPLOAD_OFFSET="0",HTTP_CHUNK_SHA256=DIGEST)
        self.call(file,HTTP_RANGE="bytes=0-5",status=404)
        self.call(music+"/save",song)
        variant = dict(song,volume=0.5)
        self.assertEqual(self.call(music+"/prepare",variant)["missing"],[])
        self.call(music+"/save",variant)
        self.assertEqual(len(self.call(music)["items"]),2)
        self.assertEqual(self.call(file,HTTP_RANGE="bytes=0-5",status=206),DATA)
        self.assertEqual(self.call()["projects"],[])
        self.assertEqual(r.verify(self.root)["files"],1)
        self.publish()
        guest = r.issue(self.root,"project-edit",ID)
        self.call(file,token=guest,status=403)
        self.call(text,token=guest,status=403)
        with r.connect(self.root, True) as db:
            db.execute("DELETE FROM dependency WHERE project=?", ("audio:"+DIGEST,))
        with self.assertRaises(r.Refusal):
            r.verify(self.root)

    def put(self, data=DATA, digest=DIGEST, offset=0, **kw):
        return self.call(BASE+"/uploads/"+digest, data, HTTP_UPLOAD_OFFSET=str(offset),
                         HTTP_CHUNK_SHA256=r.sha(data), **kw)

    def commit(self, base=0, project=PROJECT, key="b", **kw):
        return self.call(BASE+"/commits", {"requestId":key*32, "base":base, "project":project}, **kw)

    def publish(self):
        self.plan()
        self.put()
        self.commit()

    def test_partial_is_invisible_dedup_and_lost_reply(self):
        self.plan()
        self.assertEqual(self.call()["projects"], [])
        self.commit(status=409)
        self.put()
        self.assertEqual(self.call()["projects"], [])
        self.commit()
        self.assertEqual(self.plan(1)["missing"], [])
        p = deepcopy(PROJECT)
        p["manifest"]["name"] = "改名"
        self.commit(1, p, "c")
        self.assertEqual(self.commit()["revision"], 1)
        self.commit(0, p, status=409)
        self.assertEqual(self.call()["projects"][0]["revision"], 2)
        self.assertEqual(self.call(BASE+"/versions/1"),PROJECT)
        self.assertEqual(self.call(BASE+"/versions/2"),p)
        with r.connect(self.root) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM chunk").fetchone()[0], 1)

    def test_resume_restart_and_range(self):
        data = b"x"*r.CHUNK + DATA
        digest = r.sha(data)
        files = [dict(FILE, bytes=len(data), sha256=digest)]
        self.plan(files=files)
        self.put(data[:r.CHUNK], digest)
        self.app = r.relay(self.root)
        self.assertEqual(self.plan(files=files)["missing"][0]["offset"],r.CHUNK)
        self.put(DATA, digest, 0, status=409)
        self.put(DATA, digest, r.CHUNK)
        self.commit(project=dict(PROJECT, assets=files))
        path = BASE+"/versions/1/files/"+digest
        self.call(path, HTTP_RANGE="bytes=1-3",status=416)
        span = f"bytes={r.CHUNK}-{len(data)-1}"
        self.call(path, HTTP_RANGE=span,HTTP_IF_RANGE='"old"',status=416)
        self.assertEqual(self.call(path,HTTP_RANGE=span,status=206), DATA)

    def test_auth_scope_revoke_and_wrong_version(self):
        self.call(token="",status=401)
        self.publish()
        guest = r.issue(self.root,"friend",ID)
        self.assertFalse(self.call(token=guest)["canCreate"])
        self.call(ROOT+"/"+"e"*32+"/versions/1", token=guest,status=403)
        self.call(BASE+"/versions/2/files/"+DIGEST,token=guest,status=404)
        self.plan(1, token=guest)
        r.revoke(self.root,"friend")
        self.commit(1,key="e",token=guest,status=401)
        self.call(BASE+"/versions/1/files/"+DIGEST,token=guest,status=401)
        self.assertEqual(self.call()["projects"][0]["revision"],1)

    def test_validation_and_quota(self):
        self.app=r.relay(self.root,1)
        self.plan(status=507)
        self.app=r.relay(self.root)
        self.plan()
        self.put(b"broken",status=422)
        self.assertEqual(self.plan()["missing"][0]["offset"],0)
        self.put()
        for k,v in (("path","../x"),("path","C:\\secret"),("cookie","private"),("url","https://example.org")):
            p=deepcopy(PROJECT)
            p["nativeDoc"]["media"]["m1"][k]=v
            self.commit(project=p,status=400)
        self.assertEqual(self.call()["projects"],[])

    def test_guest_cannot_read_or_reattach_old_files(self):
        self.publish()
        empty = deepcopy(PROJECT)
        empty["assets"] = []
        empty["nativeDoc"]["media"] = {}
        self.commit(1, empty, "c")
        guest = r.issue(self.root, "guest", ID)
        self.call(BASE+"/versions/1", token=guest, status=403)
        self.call(BASE+"/versions/1/files/"+DIGEST, token=guest, status=403)
        self.assertEqual(self.call(BASE+"/versions/2", token=guest), empty)
        self.plan(2, token=guest, status=403)
        self.commit(2, key="d", token=guest, status=403)
        self.commit(2, empty, "e", token=guest)
        self.assertEqual(self.call()["projects"][0]["author"], "guest")

    def test_two_new_projects_without_media(self):
        empty = deepcopy(PROJECT)
        empty["assets"] = []
        empty["nativeDoc"]["media"] = {}
        other = ROOT + "/" + "e"*32
        self.plan(files=[])
        self.call(other+"/prepare", {"base":0, "assets":[]})
        self.commit(project=empty)
        other_commit = {"requestId":"f"*32, "base":0, "project":empty}
        self.call(other+"/commits", other_commit, status=400)
        for obj in ("nativeDoc", "manifest"):
            empty[obj]["bkCatProjectId"] = "bkcat-project:" + "e"*32
        self.call(other+"/commits", other_commit)
        self.assertEqual(len(self.call()["projects"]), 2)

    def test_backup_can_resume_and_detects_corrupt_media(self):
        self.publish()
        self.commit(1, key="c")
        destination = self.root / "backup"
        self.assertEqual(r.backup(self.root, destination), dict(projects=1, revisions=2, files=1))
        with self.assertRaises(FileExistsError):
            r.backup(self.root, destination)
        before = self.call()
        self.app = r.relay(destination)
        self.assertEqual(self.call(), before)
        self.commit(2, key="d")
        self.assertEqual(self.call()["projects"][0]["revision"], 3)
        self.assertEqual(r.verify(self.root)["revisions"], 2)
        with r.connect(destination, True) as db:
            db.execute("UPDATE chunk SET data=?", (b"broken",))
        with self.assertRaises(r.Refusal) as failed:
            r.verify(destination)
        self.assertEqual(failed.exception.code, "hash")

    def test_two_writers(self):
        self.publish()
        self.plan(1)
        def submit(key):
            result = self.commit(1, key=key, status=(200,409))
            if "error" in result:
                self.assertEqual(result["error"], "version")
                return 0
            return result["revision"]
        with ThreadPoolExecutor(2) as pool:
            self.assertEqual(sorted(pool.map(submit,["c","d"])),[0,2])
        self.assertEqual(self.call()["projects"][0]["revision"],2)

    def test_restored_database_reusing_a_revision_number_requires_new_tag(self):
        self.publish()
        restored = self.root / "restore"
        r.backup(self.root, restored)
        old = self.commit(1, key="e")["revisionTag"]
        self.app = r.relay(restored)
        other = deepcopy(PROJECT)
        other["manifest"]["name"] = "另一个版本"
        new = self.commit(1, other, "f")["revisionTag"]
        self.assertNotEqual(old, new)
        self.assertEqual(self.call()["projects"][0]["revisionTag"], new)
        self.call(BASE+"/prepare", {"base":2, "baseTag":old, "assets":[FILE]}, status=409)
        attempt = {"base":2, "baseTag":old, "requestId":"c"*32, "project":PROJECT}
        self.call(BASE+"/commits", attempt, status=409)
        attempt["baseTag"] = new
        self.assertEqual(self.call(BASE+"/commits", attempt)["revision"], 3)
        self.assertEqual(r.verify(restored)["revisions"], 3)

    def test_one_device_cannot_discard_another_upload(self):
        self.plan()
        other = r.issue(self.root, "second")
        self.plan(token=other,status=409)
        self.put(token=other,status=410)
        self.put()
        self.commit()
        self.assertEqual(self.plan(1,token=other)["missing"],[])

    def test_quota_is_checked_before_sending_the_video(self):
        self.app = r.relay(self.root, len(DATA) + len(r.encode(PROJECT)) - 1)
        self.call(BASE+"/prepare", {"base":0, "assets":[FILE],
                  "projectBytes":len(r.encode(PROJECT))}, status=507)
        with r.connect(self.root) as db:
            self.assertEqual(r.usage(db), 0)

    def test_stale_upload_cannot_be_finished_or_committed(self):
        def expire():
            with r.connect(self.root, True) as db:
                db.execute("UPDATE asset SET updated=0")
        self.plan()
        expire()
        self.put(status=410)
        self.plan()
        self.put()
        expire()
        self.commit(status=410)
        self.assertEqual(self.plan()["missing"][0]["offset"], 0)
        self.assertEqual(self.call()["projects"], [])

    def test_invalid_revision_does_not_replace_a_readable_one(self):
        self.publish()
        for broken in ({"bkCutDraft":True}, {"video":{}}, {"clips":[]},
                       {"bkCutNativeDocument":True}, {"name":"bad\x7f"},
                       {"video":dict(PROJECT["manifest"]["video"],canvas="invalid")}):
            p = deepcopy(PROJECT)
            p["manifest"].update(broken)
            self.commit(1,p,"e",status=400)
        p = deepcopy(PROJECT)
        p["nativeDoc"]["items"] = "invalid"
        self.commit(1,p,"e",status=400)
        self.assertEqual(self.call()["projects"][0]["revision"], 1)

    def test_verify_detects_valid_json_corruption_in_history(self):
        self.publish()
        self.commit(1,key="d")
        changed = deepcopy(PROJECT)
        changed["manifest"]["name"] = "changed"
        with r.connect(self.root, True) as db:
            db.execute("UPDATE revision SET payload=? WHERE rev=1", (r.encode(changed),))
        with self.assertRaises(r.Refusal) as failed:
            r.verify(self.root)
        self.assertEqual(failed.exception.code, "revision_integrity")

    def test_replanning_releases_superseded_reservations(self):
        self.app = r.relay(self.root, 1000)
        self.plan(files=[dict(FILE,sha256="a"*64,bytes=999)])
        self.assertEqual(self.plan()["missing"], [{"sha256":DIGEST,"offset":0}])
        self.put()
        self.commit()


if __name__=="__main__":
    unittest.main()
