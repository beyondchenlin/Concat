# SPDX-License-Identifier: AGPL-3.0-or-later
"""Single-owner BK CUT pilot relay. Mount application behind an HTTPS proxy."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import time
from contextlib import closing, contextmanager

MIB = 1 << 20
CHUNK = 4 * MIB
MAX_JSON = 7 * MIB
UPLOAD_TTL = 24 * 60 * 60
ID = r"[0-9a-f]{32}"
SHA = r"[0-9a-f]{64}"
IMAGE = {"jpg", "jpeg", "png", "webp"}
MEDIA = IMAGE | {"mp4", "webm", "wav", "m4a", "mp3", "aac", "flac"}
SCHEMA = """
CREATE TABLE IF NOT EXISTS server(id TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS device(
 token TEXT PRIMARY KEY, label TEXT UNIQUE NOT NULL, scope TEXT, principal TEXT NOT NULL,
 first_rev INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS project(
 id TEXT PRIMARY KEY, head INTEGER NOT NULL DEFAULT 0, name TEXT NOT NULL DEFAULT '');
CREATE TABLE IF NOT EXISTS revision(
 project TEXT, rev INTEGER, author TEXT, request TEXT, fingerprint TEXT,
 created INTEGER, payload BLOB NOT NULL, PRIMARY KEY(project,rev), UNIQUE(project,request));
CREATE TABLE IF NOT EXISTS asset(
 project TEXT, sha TEXT, size INTEGER, used INTEGER, owner TEXT, updated INTEGER,
 published INTEGER DEFAULT 0, PRIMARY KEY(project,sha));
CREATE TABLE IF NOT EXISTS chunk(
 project TEXT, sha TEXT, pos INTEGER, data BLOB NOT NULL, PRIMARY KEY(project,sha,pos),
 FOREIGN KEY(project,sha) REFERENCES asset(project,sha) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS dependency(
 project TEXT, rev INTEGER, sha TEXT, PRIMARY KEY(project,rev,sha));
"""


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encode(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"), sort_keys=True,
                      allow_nan=False).encode()


class Refusal(Exception):
    def __init__(self, status, code):
        self.status, self.code = status, code


def require(ok, status=400, code="invalid"):
    if not ok:
        raise Refusal(status, code)


def check_text(value, depth=0):
    require(depth < 96)
    if isinstance(value, dict):
        for k, v in value.items():
            require(k.lower() not in {"cookie", "cookies", "authorization", "token", "localpath",
                                      "apikey", "access_token"})
            check_text(k, depth + 1)
            check_text(v, depth + 1)
    elif isinstance(value, list):
        for v in value:
            check_text(v, depth + 1)
    elif isinstance(value, str):
        require(not value.startswith(("/", "\\")) and not re.search(
            r"(:[/\\]|\.\.[/\\]|xsec_token=|[?&]token=|signature=|authorization:|cookie:|"
            r"sessionid=|web_session=)", value, re.I))


def assets(items):
    require(isinstance(items, list) and len(items) <= 4096)
    found = {}
    for a in items:
        require(isinstance(a, dict))
        require(isinstance(a["refId"], str) and a["refId"])
        if a["kind"] == "font":
            require(isinstance(a["builtinFontFamily"], str) and a["builtinFontFamily"].strip())
            continue
        key, size, ext = a["sha256"], a["bytes"], a["ext"]
        require(a["kind"] == "media" and ext in MEDIA and re.fullmatch(SHA, key))
        require(type(size) is int and 0 < size <= (48 if ext in IMAGE else 512) * MIB)
        require(found.setdefault(key, size) == size)
    return found


def validate(p):
    check_text(p)
    require(set(p) == {"manifest", "nativeDoc", "assets"})
    m, doc = p["manifest"], p["nativeDoc"]
    require(isinstance(m, dict) and isinstance(doc, dict))
    require(integer(m["bkCutNativeDocument"]) == 1 and integer(doc["concat-project"]) == 1)
    # Keep the same manifest invariants as concat-host::projects::describe_manifest.
    require(not ({"bkCutDraft", "timelines", "tracks", "clips", "media"} & m.keys()))
    require(("concat" in m) != ("wolfcut" in m))
    require(isinstance(m.get("concat", m.get("wolfcut")), str))
    video = m["video"]
    require(isinstance(video, dict))
    for key in ("width", "height", "rateNum", "rateDen"):
        limit = 2**32 if key in ("width", "height") else 2**63
        require(type(video[key]) is int and 0 < video[key] < limit)
    if "canvas" in video:
        color = video["canvas"]
        require((isinstance(color, str) and re.fullmatch(r"#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?",color))
                or (isinstance(color,list) and len(color) in (3,4)
                    and all(type(c) is int and 0 <= c <= 255 for c in color)))
    for key in ("media", "sequences", "lanes", "items"):
        entries = doc.get(key, {})
        require(isinstance(entries, dict) and all(isinstance(v, dict) for v in entries.values()))
    require(isinstance(doc.get("fonts", []), list))
    require(m["bkCatProjectId"] == doc["bkCatProjectId"] and
            re.fullmatch("bkcat-project:" + ID, m["bkCatProjectId"]))
    name = m["name"]
    require(isinstance(name, str) and name.strip() and len(name.encode("utf-16-le")) <= 240
            and not re.search(r"[/\\:\x00-\x1f\x7f-\x9f]", name))
    files = assets(p["assets"])
    refs = {a["refId"]: a for a in p["assets"]}
    require(len(refs) == len(p["assets"]))
    for ref, item in doc.get("media", {}).items():
        require(item["path"] == ref and refs.pop(ref)["kind"] == "media")
    for font in doc.get("fonts", []):
        entry = refs.pop(font["path"])
        require(entry["kind"] == "font" and entry["builtinFontFamily"] == font["family"])
    require(not refs)
    return name, files


@contextmanager
def connect(root, write=False):
    with closing(sqlite3.connect(root / "relay.sqlite3", timeout=10)) as db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA synchronous=FULL")
        db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        with db:
            yield db


def initialize(root):
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    with closing(sqlite3.connect(root / "relay.sqlite3")) as db:
        db.execute("PRAGMA journal_mode=WAL")
        db.executescript(SCHEMA)
        with db:
            db.execute("INSERT INTO server SELECT ? WHERE NOT EXISTS (SELECT 1 FROM server)",
                       (secrets.token_hex(16),))


def issue(root, label, scope=None):
    """Scoped devices start at the version visible at the instant of issue."""
    require(re.fullmatch(r"[\w.-]{1,48}", label))
    require(scope is None or re.fullmatch(ID, scope))
    token = secrets.token_hex(32)
    with connect(root, True) as db:
        first = 0
        if scope:
            row = db.execute("SELECT head FROM project WHERE id=? AND head>0", (scope,)).fetchone()
            require(row)
            first = row[0]
        principal = secrets.token_hex(16) if scope else "owner"
        db.execute("INSERT INTO device VALUES(?,?,?,?,?)",
                   (sha(token.encode()), label, scope, principal, first))
    return token


def revoke(root, label):
    with connect(root, True) as db:
        db.execute("DELETE FROM asset WHERE published=0 AND owner IN "
                   "(SELECT token FROM device WHERE label=?)", (label,))
        return db.execute("DELETE FROM device WHERE label=?", (label,)).rowcount


def verify(root):
    """Read-only logical restore check. Never serve this endpoint over HTTP."""
    with connect(root) as db:
        require(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], 500, "integrity")
        require(not db.execute("PRAGMA foreign_key_check").fetchone(), 500, "integrity")
        servers = db.execute("SELECT id FROM server").fetchall()
        require(len(servers) == 1 and re.fullmatch(ID, servers[0][0]), 500, "identity")
        projects = revisions = files = 0
        for pid, head in db.execute("SELECT id,head FROM project"):
            projects += 1
            previous = 0
            previous_tag = ""
            for number, raw, request_id, tag in db.execute(
                    "SELECT rev,payload,request,fingerprint FROM revision WHERE project=? ORDER BY rev", (pid,)):
                require(number == previous + 1, 500, "revision_gap")
                previous = number
                revisions += 1
                payload = json.loads(raw)
                committed = dict(base=number-1, requestId=request_id, project=payload)
                # Pre-tag clients have the same envelope without baseTag.
                require(sha(encode(committed)) == tag or
                        sha(encode(dict(committed, baseTag=previous_tag))) == tag,
                        500, "revision_integrity")
                previous_tag = tag
                _, expected = validate(payload)
                require(payload["manifest"]["bkCatProjectId"] == "bkcat-project:" + pid, 500, "identity")
                refs = dict(db.execute("""SELECT sha,size FROM dependency JOIN asset USING(project,sha)
                    WHERE project=? AND rev=? AND published=1""", (pid, number)))
                require(refs == expected, 500, "references")
            require(previous == head and head > 0, 500, "head")
        require(revisions == db.execute("SELECT count(*) FROM revision").fetchone()[0],
                500, "unlinked_revision")
        for pid, digest, size in db.execute("SELECT project,sha,size FROM asset WHERE published=1"):
            h = hashlib.sha256()
            offset = 0
            for pos, part in db.execute("SELECT pos,data FROM chunk WHERE project=? AND sha=? "
                                        "ORDER BY pos", (pid, digest)):
                require(pos == offset and len(part) == min(CHUNK, size-offset), 500, "chunk")
                h.update(part)
                offset += len(part)
            require(offset == size and h.hexdigest() == digest, 500, "hash")
            files += 1
        return dict(projects=projects, revisions=revisions, files=files)


def backup(root, destination):
    """Create a separate consistent database, refusing to overwrite an existing backup."""
    source = root / "relay.sqlite3"
    require(source.is_file(), 404, "uninitialized")
    destination.mkdir(mode=0o700, parents=True, exist_ok=False)
    with closing(sqlite3.connect(source)) as src, closing(
            sqlite3.connect(destination / "relay.sqlite3")) as dst:
        src.backup(dst, pages=256)
    return verify(destination)


def integer(n):
    require(type(n) is int and 0 <= n < 2**53)
    return n


def auth(db, env):
    header = env.get("HTTP_AUTHORIZATION", "")
    require(re.fullmatch("Bearer " + SHA, header), 401, "auth")
    token = sha(header[7:].encode())
    row = db.execute("SELECT label,scope,principal,first_rev FROM device WHERE token=?", (token,)).fetchone()
    require(row, 401, "auth")
    return token, *row


def usage(db):
    return db.execute("""SELECT coalesce((SELECT sum(size) FROM asset),0)
        +coalesce((SELECT sum(length(payload)) FROM revision),0)""").fetchone()[0]


def check_access(db, pid, first, digest):
    # A hash alone must never let a guest attach a pre-invitation file to a new revision.
    if first:
        require(db.execute("SELECT 1 FROM dependency WHERE project=? AND rev>=? AND sha=?",
                           (pid, first, digest)).fetchone(), 403, "scope")


def check_base(db, pid, obj, head):
    require(integer(obj["base"]) == head, 409, "version")
    # Older clients only send the counter. New ones also pin the actual
    # committed request, so restoring a backup cannot reuse a counter silently.
    if "baseTag" in obj:
        tag = db.execute("SELECT fingerprint FROM revision WHERE project=? AND rev=?",
                         (pid, head)).fetchone()
        require(obj["baseTag"] == (tag[0] if tag else ""), 409, "version")


def prepare(db, pid, token, obj, head, quota, first):
    check_base(db, pid, obj, head)
    missing = []
    now = int(time.time())
    project_bytes = integer(obj.get("projectBytes", 0))
    require(project_bytes <= MAX_JSON, 413, "too_large")
    db.execute("DELETE FROM asset WHERE published=0 AND updated<=?", (now - UPLOAD_TTL,))
    files = assets(obj["assets"])
    # A prepare describes the whole snapshot. Never discard another device's
    # transfer, or an earlier reservation if the new plan itself is rejected.
    abandoned = [(pid, token, key) for (key,) in db.execute(
        "SELECT sha FROM asset WHERE project=? AND owner=? AND published=0", (pid, token))
        if key not in files]
    db.executemany("DELETE FROM asset WHERE project=? AND owner=? AND sha=? AND published=0",
                   abandoned)
    for digest, size in files.items():
        row = db.execute("SELECT size,used,owner,published FROM asset WHERE project=? AND sha=?",
                         (pid, digest)).fetchone()
        if row:
            if row[3]:
                check_access(db, pid, first, digest)
            require(row[0] == size)
            if row[3]:
                continue
            # Another device may be resuming this file. Do not steal or erase its partial.
            require(row[2] == token, 409, "upload_busy")
            db.execute("UPDATE asset SET updated=? WHERE project=? AND sha=?", (now,pid,digest))
            if row[1] == size:
                continue
        if not row:
            db.execute("INSERT INTO asset VALUES(?,?,?,0,?,?,0)", (pid, digest, size, token, now))
        missing.append({"sha256": digest, "offset": row[1] if row else 0})
    require(usage(db) + project_bytes <= quota, 507, "quota")
    return {"missing": missing, "chunkBytes": CHUNK}


def append(db, pid, token, digest, env, data):
    row = db.execute("SELECT size,used FROM asset WHERE project=? AND sha=? AND owner=? "
                     "AND published=0 AND updated>?",
                     (pid, digest, token, int(time.time()) - UPLOAD_TTL)).fetchone()
    require(row, 410, "expired")
    size, pos = row
    require(str(pos) == env["HTTP_UPLOAD_OFFSET"], 409, "offset")
    require(0 < len(data) == min(CHUNK, size - pos) and sha(data) == env["HTTP_CHUNK_SHA256"])
    db.execute("INSERT INTO chunk VALUES(?,?,?,?)", (pid, digest, pos, data))
    pos += len(data)
    if pos == size:
        h = hashlib.sha256()
        for (part,) in db.execute("SELECT data FROM chunk WHERE project=? AND sha=? ORDER BY pos",
                                  (pid, digest)):
            h.update(part)
        if h.hexdigest() != digest:
            db.execute("DELETE FROM asset WHERE project=? AND sha=?", (pid, digest))
            return {"error": "hash_mismatch"}
    db.execute("UPDATE asset SET used=?,updated=? WHERE project=? AND sha=?",
               (pos, int(time.time()), pid, digest))
    return {"offset": pos}


def commit(db, pid, token, label, obj, head, quota, first):
    require(not (obj.keys() - {"requestId", "base", "baseTag", "project"}))
    req = obj["requestId"]
    require(re.fullmatch(ID, req))
    fingerprint = sha(encode(obj))
    prior = db.execute("SELECT rev,fingerprint FROM revision WHERE project=? AND request=?",
                       (pid, req)).fetchone()
    if prior:
        require(prior[0] >= first, 403, "scope")
        require(prior[1] == fingerprint, 409, "request_id")
        return {"revision": prior[0], "revisionTag": prior[1]}
    check_base(db, pid, obj, head)
    p = obj["project"]
    name, files = validate(p)
    require(p["manifest"]["bkCatProjectId"] == "bkcat-project:" + pid)
    raw = encode(p)
    require(len(raw) <= MAX_JSON, 413, "too_large")
    cutoff = int(time.time()) - UPLOAD_TTL
    expired = db.execute("SELECT sha FROM asset WHERE project=? AND published=0 AND owner=? "
                         "AND updated<=?", (pid, token, cutoff))
    require(not any(key in files for (key,) in expired), 410, "expired")
    db.execute("DELETE FROM asset WHERE published=0 AND updated<=?", (cutoff,))
    require(usage(db) + len(raw) <= quota, 507, "quota")
    if not head:
        require(db.execute("SELECT count(*) FROM project WHERE head>0").fetchone()[0] < 500,
                413, "project_limit")
        db.execute("INSERT INTO project(id) VALUES(?)", (pid,))
    rev = head + 1
    for digest, size in files.items():
        if first and db.execute("SELECT 1 FROM asset WHERE project=? AND sha=? AND published=1",
                                (pid, digest)).fetchone():
            check_access(db, pid, first, digest)
        updated = db.execute("UPDATE asset SET published=1 WHERE project=? AND sha=? "
                             "AND size=? AND used=size AND (published=1 OR owner=?)",
                             (pid, digest, size, token))
        require(updated.rowcount == 1, 409, "missing")
        db.execute("INSERT INTO dependency VALUES(?,?,?)", (pid, rev, digest))
    changed = db.execute("UPDATE project SET name=?,head=? WHERE id=? AND head=?",
                         (name, rev, pid, head))
    require(changed.rowcount == 1, 409, "prepare_first")
    db.execute("INSERT INTO revision VALUES(?,?,?,?,?,?,?)",
               (pid, rev, label, req, fingerprint, int(time.time()), raw))
    return {"revision": rev, "revisionTag": fingerprint}


def download(db, pid, rev, digest, env):
    row = db.execute("SELECT size FROM asset JOIN dependency USING(project,sha) "
                     "WHERE project=? AND rev=? AND sha=? AND published=1",
                     (pid, rev, digest)).fetchone()
    require(row, 404, "missing")
    size = row[0]
    etag = '"' + digest + '"'
    match = re.fullmatch(r"bytes=(\d+)-(\d+)", env.get("HTTP_RANGE", ""))
    require(match and env.get("HTTP_IF_RANGE", etag) == etag, 416, "range")
    start, end = map(int, match.groups())
    require(start % CHUNK == 0 and start < size and end == min(start+CHUNK, size)-1, 416, "range")
    data = db.execute("SELECT data FROM chunk WHERE project=? AND sha=? AND pos=?",
                      (pid, digest, start)).fetchone()
    require(data and len(data[0]) == end-start+1, 503, "storage")
    return 206, [("ETag", etag), ("Content-Range", f"bytes {start}-{end}/{size}"),
                 ("Content-Type", "application/octet-stream")], data[0]


def route(db, env, body, quota):
    token, label, scope, principal, first = auth(db, env)
    method, path = env["REQUEST_METHOD"], env["PATH_INFO"]
    if method == "GET" and path == "/cloud/v1/projects":
        result = db.execute("""SELECT p.id,p.name,p.head,r.author,r.created,r.fingerprint FROM project p
            JOIN revision r ON p.id=r.project AND p.head=r.rev
            WHERE (? IS NULL OR p.id=?) ORDER BY r.created DESC,p.id LIMIT 501""", (scope, scope))
        items = [dict(id=k, name=n, revision=v, author=a, created=t, revisionTag=tag)
                 for k,n,v,a,t,tag in result]
        require(len(items) <= 500, 413, "project_limit")
        return dict(server=db.execute("SELECT id FROM server").fetchone()[0], principal=principal,
                    projects=items, canCreate=scope is None)
    match = re.fullmatch(f"/cloud/v1/projects/({ID})/(.+)", path)
    require(match, 404, "unknown")
    pid, action = match.groups()
    require(scope is None or pid == scope, 403, "scope")
    head = (db.execute("SELECT head FROM project WHERE id=?", (pid,)).fetchone() or (0,))[0]
    if method == "POST" and action in ("prepare", "commits"):
        require(not scope or head > 0, 403, "scope")
        obj = json.loads(body)
        if action == "prepare":
            return prepare(db, pid, token, obj, head, quota, first)
        return commit(db, pid, token, label, obj, head, quota, first)
    upload = re.fullmatch(f"uploads/({SHA})", action)
    if method == "PUT" and upload:
        return append(db, pid, token, upload[1], env, body)
    version = re.fullmatch(r"versions/([1-9][0-9]{0,14})(?:/files/(" + SHA + "))?", action)
    if method == "GET" and version:
        rev = int(version[1])
        require(rev >= first, 403, "scope")
        if version[2]:
            return download(db, pid, rev, version[2], env)
        row = db.execute("SELECT payload FROM revision WHERE project=? AND rev=?", (pid, rev)).fetchone()
        require(row, 404, "missing")
        return 200, [], row[0]
    raise Refusal(404, "unknown")


def relay(root, quota=2048*MIB):
    def application(env, start_response):
        from http import HTTPStatus
        headers = []
        try:
            with connect(root) as db:
                auth(db, env)
            write = env["REQUEST_METHOD"] in ("PUT", "POST")
            limit = CHUNK if env["REQUEST_METHOD"] == "PUT" else MAX_JSON
            n = int(env.get("CONTENT_LENGTH") or 0)
            require(0 <= n <= limit, 413, "too_large")
            require((n > 0) == write)
            body = env["wsgi.input"].read(n)
            require(len(body) == n)
            with connect(root, write) as db:
                result = route(db, env, body, quota)
            if isinstance(result, tuple):
                status, headers, data = result
            else:
                status, data = (422 if "error" in result else 200), encode(result)
        except Refusal as e:
            status, data = e.status, encode({"error": e.code})
        except (KeyError, TypeError, ValueError, AttributeError, OverflowError, RecursionError):
            status, data = 400, b'{"error":"invalid"}'
        except (sqlite3.Error, OSError):
            status, data = 503, b'{"error":"storage"}'
        if not headers:
            headers = [("Content-Type", "application/json")]
        headers.extend([("Content-Length", str(len(data))), ("Cache-Control", "no-store")])
        start_response(f"{status} {HTTPStatus(status).phrase}", headers)
        return [data]
    return application


def application(env, start_response):
    return relay(Path(os.environ["BKCUT_CLOUD_DIR"]))(env, start_response)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("init")
    add = sub.add_parser("issue")
    add.add_argument("label")
    access = add.add_mutually_exclusive_group(required=True)
    access.add_argument("--owner", action="store_true", help="full access to all projects")
    access.add_argument("--project", metavar="ID",
                        help="grant edit and read access from the current project revision onward")
    sub.add_parser("projects")
    sub.add_parser("backup").add_argument("destination", type=Path)
    sub.add_parser("verify")
    sub.add_parser("revoke").add_argument("label")
    sub.add_parser("local").add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    os.umask(0o077)
    if args.action == "init":
        initialize(args.directory)
    elif not (args.directory / "relay.sqlite3").is_file():
        parser.error("uninitialized directory")
    elif args.action in ("backup", "verify"):
        try:
            counts = (backup(args.directory, args.destination) if args.action == "backup"
                      else verify(args.directory))
        except (Refusal, OSError, sqlite3.Error, ValueError, TypeError, KeyError, AttributeError) as e:
            parser.error("check failed: " + (e.code if isinstance(e, Refusal) else type(e).__name__))
        print(json.dumps(counts))
    elif args.action == "issue":
        try:
            print(issue(args.directory, args.label, args.project))
        except (Refusal, sqlite3.IntegrityError):
            parser.error("invalid project or invalid/duplicate device label")
    elif args.action == "projects":
        with connect(args.directory) as conn:
            for row in conn.execute("SELECT id,head,name FROM project WHERE head>0"):
                print(*row, sep="\t")
    elif args.action == "revoke":
        if not revoke(args.directory, args.label):
            parser.error("unknown device")
    else:
        from wsgiref.simple_server import make_server
        with make_server("127.0.0.1", args.port, relay(args.directory)) as server:
            server.serve_forever()
