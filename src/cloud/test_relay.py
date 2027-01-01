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

    def plan(self, base=0, files=None, **kw):
        return self.call(BASE+"/prepare", {"base":base, "assets":files if files is not None else [FILE]}, **kw)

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
