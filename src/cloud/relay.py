# SPDX-License-Identifier: AGPL-3.0-or-later
"""Single-owner BK CUT pilot relay. Mount application behind an HTTPS proxy."""
import argparse
from functools import lru_cache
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
CREATE TABLE IF NOT EXISTS pairing(
 slot INTEGER PRIMARY KEY CHECK(slot=1), code TEXT UNIQUE NOT NULL,
 expires INTEGER NOT NULL, label TEXT UNIQUE NOT NULL, candidate TEXT,
 check_code TEXT, request TEXT, preauthorized TEXT);
CREATE TABLE IF NOT EXISTS device(
 token TEXT PRIMARY KEY, label TEXT UNIQUE NOT NULL, scope TEXT, principal TEXT NOT NULL,
 first_rev INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS library_grant(
 token TEXT REFERENCES device(token) ON DELETE CASCADE, kind TEXT,
 PRIMARY KEY(token,kind));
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
            db.execute("BEGIN IMMEDIATE")
            if "preauthorized" not in {row[1] for row in db.execute("PRAGMA table_info(pairing)")}:
                # Existing invitations still need an owner's separate decision.
                db.execute("ALTER TABLE pairing ADD COLUMN preauthorized TEXT")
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
        # A preapproved code is already a grant. Serialize with claim_pairing
        # so either the unused code or the just-created device is revoked.
        cancelled = 0
        if db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='pairing'").fetchone():
            cancelled = db.execute("DELETE FROM pairing WHERE label=?", (label,)).rowcount
        db.execute("DELETE FROM asset WHERE published=0 AND owner IN "
                   "(SELECT token FROM device WHERE label=?)", (label,))
        return db.execute("DELETE FROM device WHERE label=?", (label,)).rowcount or cancelled


def new_pairing(root, origin, label, *, preauthorized=None):
    """Local administrator action. Issuing another invitation invalidates the old one."""
    from urllib.parse import urlsplit
    require(re.fullmatch(r"https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?", origin))
    parsed = urlsplit(origin)
    require(parsed.hostname and parsed.port != 0)
    require(re.fullmatch(r"[a-zA-Z0-9_-]{1,32}", label))
    # NULL means manual review. An empty list authorizes projects only.
    if preauthorized is not None:
        require(set(preauthorized) <= {"copies", "bgm", "materials"})
        preauthorized = json.dumps(sorted(set(preauthorized)))
    code = secrets.token_urlsafe(16)
    with connect(root, True) as db:
        require(not db.execute("SELECT 1 FROM device WHERE label=?", (label,)).fetchone(), 409, "label")
        db.execute("DELETE FROM pairing")
        db.execute("INSERT INTO pairing(slot,code,expires,label,preauthorized) VALUES(1,?,?,?,?)",
                   (sha(code.encode()), int(time.time())+300, label, preauthorized))
    return dict(kind="bkcut-project-pair", version=1, gateway=origin, code=code)


def claim_pairing(db, body):
    # Only the issuer chooses permissions. The phone supplies its own key digest.
    obj = json.loads(body)
    require(set(obj) == {"code", "digest"})
    require(re.fullmatch("[A-Za-z0-9_-]{22}", obj["code"]) and re.fullmatch(SHA, obj["digest"]))
    candidate = obj["digest"]
    check = sha((obj["code"] + ":" + candidate).encode())[:12]
    result = db.execute("""UPDATE pairing SET candidate=?,check_code=?,request=?
        WHERE code=? AND expires>? AND candidate IS NULL""",
        (candidate, check, secrets.token_hex(16), sha(obj["code"].encode()), int(time.time())))
    require(result.rowcount == 1, 410, "expired")
    request, grants = db.execute("SELECT request,preauthorized FROM pairing WHERE slot=1").fetchone()
    if grants is None:
        return {"pending": True}
    decide_pairing(db, {"request": request, "approve": True}, json.loads(grants))
    return {"pending": False}


def pending_device(db):
    row = db.execute("SELECT request,label,check_code FROM pairing WHERE candidate IS NOT NULL AND expires>?",
                     (int(time.time()),)).fetchone()
    return dict(request=row[0], label=row[1], check=row[2]) if row else None


def decide_pairing(db, obj, libraries=()):
    require(set(obj) == {"request", "approve"} and type(obj["approve"]) is bool)
    require(re.fullmatch(ID, obj["request"]))
    row = db.execute("SELECT candidate,label FROM pairing WHERE request=? AND expires>?",
                     (obj["request"], int(time.time()))).fetchone()
    require(row, 410, "expired")
    if obj["approve"]:
        require(not db.execute("SELECT 1 FROM device WHERE label=? OR token=?", (row[1],row[0])).fetchone(),
                409, "device")
        db.execute("INSERT INTO device VALUES(?,?,NULL,'paired-projects',0)", row)
        for kind in set(libraries):
            require(kind in ("copies", "bgm", "materials"))
            db.execute("INSERT INTO library_grant VALUES(?,?)", (row[0], kind))
    db.execute("DELETE FROM pairing")
    return {"approved": obj["approve"]}


def approve_local(root, label, check, libraries=()):
    """Local administrator only. Verify the phone display and grant in one transaction."""
    with connect(root, True) as db:
        pending = pending_device(db)
        require(pending and pending["label"] == label and pending["check"] == check,
                410, "no_matching_device")
        decide_pairing(db, {"request": pending["request"], "approve": True}, libraries)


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
        for pid, number, raw, tag in db.execute(
                "SELECT project,rev,payload,fingerprint FROM revision WHERE project LIKE 'material:%'"):
            require(sha(raw) == tag, 500, "material_integrity")
            expected = material_files(pid.removeprefix("material:"), json.loads(raw))
            refs = dict(db.execute("""SELECT sha,size FROM dependency JOIN asset USING(project,sha)
                WHERE project=? AND rev=? AND published=1""", (pid, number)))
            require(refs == expected, 500, "material_references")
            revisions += 1
        for pid, raw, tag in db.execute(
                "SELECT project,payload,fingerprint FROM revision WHERE project LIKE 'library:%'"):
            _, kind, identity = pid.split(":")
            require(sha(raw) == tag == identity, 500, "library_integrity")
            item = json.loads(raw)
            library_validate(kind, item)
            if kind == "bgm":
                require(db.execute("SELECT 1 FROM asset JOIN dependency USING(project,sha) "
                                   "WHERE project=? AND sha=? AND size=? AND published=1 AND rev=1",
                                   ("audio:"+item["sha"], item["sha"], item["size"])).fetchone(),
                        500, "library_reference")
            revisions += 1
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
        # A restore must never reactivate a cancelled or consumed invitation.
        if dst.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='pairing'").fetchone():
            with dst:
                dst.execute("DELETE FROM pairing")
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


def estimate(db, pid, token, obj, head, first):
    """Never reserve capacity, release partial data or expose another user's files."""
    check_base(db, pid, obj, head)
    missing = 0
    cutoff = int(time.time()) - UPLOAD_TTL
    for digest, size in assets(obj["assets"]).items():
        row = db.execute("SELECT size,used,owner,published,updated FROM asset "
                         "WHERE project=? AND sha=?", (pid, digest)).fetchone()
        if row and row[3]:
            check_access(db, pid, first, digest)
            require(row[0] == size)
        elif row and row[2] == token and row[4] > cutoff:
            require(row[0] == size)
            missing += size - row[1]
        else:
            missing += size
    return {"mediaBytes": missing}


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


# Material keys live outside the 32-hex project namespace. Only owner devices
# may access them, even if a scoped collaborator knows a work ID or a hash.
WORK_KEY = r"(?:DY|KS|IG|XHS|LOCAL)-[A-Za-z0-9_-]{1,180}"


def material_files(key, snapshot):
    require(set(snapshot) <= {"key", "fields", "label", "category", "private", "assets"})
    require(snapshot["key"] == key and re.fullmatch(WORK_KEY, key))
    require(isinstance(snapshot["fields"], dict))
    require(all(isinstance(v, str) for v in snapshot["fields"].values()))
    for field in ("label", "category"):
        require(isinstance(snapshot.get(field, ""), str))
    private = snapshot.get("private", {})
    require(isinstance(private, dict) and set(private) <= {"note", "draft"})
    require(all(isinstance(v, str) and len(v) <= 20000 for v in private.values()))
    parts = snapshot["assets"]
    require(len(parts) <= 256)
    files = assets(parts)
    for entry in parts:
        require(entry["kind"] == "media" and entry["role"] in ("cover", "thumb", "media"))
        require(entry["role"] == "media" or entry["ext"] in IMAGE)
    return files


def material_route(db, env, key, action, body, token, label, quota):
    pid = "material:" + key
    method = env["REQUEST_METHOD"]
    row = db.execute("SELECT rev,fingerprint,payload FROM revision WHERE project=? ORDER BY rev DESC LIMIT 1",
                     (pid,)).fetchone()
    head, tag, old = row if row else (0, "", b"{}")
    if method == "GET" and action == "head":
        snapshot = json.loads(old)
        parts = snapshot.get("assets", [])
        return dict(revision=head, tag=tag, hasPrivate="private" in snapshot,
                    hasMedia=any(a["role"] == "media" for a in parts),
                    mediaBytes=sum(a["bytes"] for a in parts if a["role"] == "media"),
                    imageBytes=sum(a["bytes"] for a in parts if a["role"] != "media"))
    version = re.fullmatch(r"versions/([1-9][0-9]{0,14})(?:/files/(" + SHA + "))?", action)
    if version and method == "GET":
        rev = int(version[1])
        require(rev == head and env.get("HTTP_IF_MATCH") == tag, 409, "version")
        if version[2]:
            return download(db, pid, rev, version[2], env)
        result = json.loads(old)
        if env.get("HTTP_INCLUDE_PRIVATE") != "1":
            result.pop("private", None)
        return result
    upload = re.fullmatch(f"uploads/({SHA})", action)
    if method == "PUT" and upload:
        return append(db, pid, token, upload[1], env, body)
    require(method == "POST" and action in ("prepare", "commit"), 404, "unknown")
    obj = json.loads(body)
    require("baseTag" in obj)
    check_base(db, pid, obj, head)
    snap = obj["snapshot"]
    material_files(key, snap)
    previous = json.loads(old)
    # Different devices often have only part of a work. Missing values never
    # mean deletion, and conflicting private edits need explicit resolution.
    prior_fields = previous.get("fields", {})
    for name, value in prior_fields.items():
        if not snap["fields"].get(name, "").strip():
            snap["fields"][name] = value
    for name in ("label", "category"):
        if not snap.get(name, "").strip() and name in previous:
            snap[name] = previous[name]
    for name, value in previous.get("private", {}).items():
        supplied = snap.setdefault("private", {}).get(name, "")
        require(not (value.strip() and supplied.strip() and supplied != value), 422, "private_conflict")
        if not supplied.strip():
            snap["private"][name] = value
    old_media = [a["sha256"] for a in previous.get("assets", []) if a["role"] == "media"]
    new_media = [a["sha256"] for a in snap["assets"] if a["role"] == "media"]
    require(not old_media or not new_media or old_media == new_media, 422, "original_conflict")
    if old_media and not new_media:
        for field in ("width", "height", "duration", "bytes", "bitrate", "fps", "mime", "sha256",
                      "mediaType", "imageCount", "pageCount"):
            if field in prior_fields:
                snap["fields"][field] = prior_fields[field]
            else:
                snap["fields"].pop(field, None)
    roles = {a["role"] for a in snap["assets"]}
    snap["assets"].extend(a for a in previous.get("assets", []) if a["role"] not in roles)
    files = material_files(key, snap)
    raw = encode(snap)
    require(len(raw) <= MIB, 413, "too_large")
    if not head:
        # Both routes run in a write transaction. Another device may fill the
        # last slot between prepare and commit. Count works, not revisions.
        count = db.execute("SELECT count(DISTINCT project) FROM revision "
                           "WHERE project LIKE 'material:%'").fetchone()[0]
        require(count < 500, 413, "library_limit")
    if old == raw:
        if action == "prepare":
            return dict(unchanged=True, chunkBytes=CHUNK, missing=[])
        return dict(revision=head, tag=tag)
    if action == "prepare":
        return prepare(db, pid, token, dict(base=head, assets=snap["assets"], projectBytes=len(raw)),
                       head, quota, 0)
    require(usage(db) + len(raw) <= quota, 507, "quota")
    rev = head + 1
    for digest, size in files.items():
        changed = db.execute("UPDATE asset SET published=1 WHERE project=? AND sha=? AND size=? AND used=size "
                             "AND (published=1 OR (owner=? AND updated>?))",
                             (pid, digest, size, token, int(time.time()) - UPLOAD_TTL))
        require(changed.rowcount == 1, 409, "missing")
        db.execute("INSERT INTO dependency VALUES(?,?,?)", (pid, rev, digest))
    db.execute("INSERT INTO revision VALUES(?,?,?,?,?,?,?)",
               (pid, rev, label, secrets.token_hex(16), sha(raw), int(time.time()), raw))
    return dict(revision=rev, tag=sha(raw))


def grant_library(root, label, kind, allow):
    require(kind in ("copies", "bgm", "materials"))
    with connect(root, True) as db:
        row = db.execute("SELECT token FROM device WHERE label=? AND principal='paired-projects'",
                         (label,)).fetchone()
        require(row, 404, "paired_device_required")
        if allow:
            db.execute("INSERT OR IGNORE INTO library_grant VALUES(?,?)", (row[0], kind))
        else:
            db.execute("DELETE FROM library_grant WHERE token=? AND kind=?", (row[0], kind))
            prefix = {"materials": "material:%", "bgm": "audio:%"}.get(kind)
            if prefix:
                db.execute("DELETE FROM asset WHERE published=0 AND owner=? AND project LIKE ?",
                           (row[0], prefix))


def library_validate(kind, item):
    require(type(item) is dict)
    if kind == "copies":
        require(set(item) == {"text", "group", "episode"})
        require(isinstance(item["text"], str) and item["text"].strip() and
                len(item["text"].encode("utf-16-le")) <= 131072)
        require(isinstance(item["group"], str) and len(item["group"].encode("utf-16-le")) <= 48)
        require(integer(item["episode"]) < 2147483647)
    else:
        require(kind == "bgm" and set(item) == {"sha","size","name","ext","favorite","volume","fade"})
        require(re.fullmatch(SHA,item["sha"]) and 0 < integer(item["size"]) <= 512*MIB)
        require(item["ext"] in {"m4a","mp3","wav","aac","flac"})
        require(isinstance(item["name"],str) and 0 < len(item["name"]) <= 240)
        require(type(item["favorite"]) is bool and type(item["volume"]) in (int,float)
                and type(item["fade"]) in (int,float) and 0.05 <= item["volume"] <= 1 and 0 <= item["fade"] <= 5)
    check_text(item)


def library_route(db, env, kind, action, body, token, label, quota):
    # Immutable private snapshots. A different draft or different playback
    # preferences create a separate record, never a destructive replacement.
    method = env["REQUEST_METHOD"]
    if kind == "materials":
        if action:
            match = re.fullmatch(f"({WORK_KEY})/(.+)",action)
            require(match,404,"unknown")
            return material_route(db,env,*match.groups(),body,token,label,quota)
        require(method == "GET")
        rows = db.execute("""
            SELECT project,rev,fingerprint FROM revision
            WHERE project LIKE 'material:%' AND (project,rev) IN
            (SELECT project,max(rev) FROM revision WHERE project LIKE 'material:%' GROUP BY project)
            ORDER BY project LIMIT 501""").fetchall()
        require(len(rows) <= 500,413,"library_limit")
        items = []
        for pid, rev, tag in rows:
            item = json.loads(db.execute("SELECT payload FROM revision WHERE project=? AND rev=?",
                                         (pid,rev)).fetchone()[0])
            items.append(dict(id=item["key"],name=item["fields"].get("title","")[:80] or item["key"],
                              revision=rev,tag=tag,
                              size=sum(a["bytes"] for a in item["assets"] if a["role"]=="media")))
        return dict(items=items)
    prefix = "library:"+kind+":"
    if method == "GET" and not action:
        rows = db.execute("SELECT fingerprint,payload FROM revision WHERE project LIKE ? "
                          "ORDER BY created DESC,project LIMIT 501", (prefix+"%",)).fetchall()
        require(len(rows) <= 500, 413, "library_limit")
        items = []
        for tag, raw in rows:
            item = json.loads(raw)
            name = item["text"][:48] if kind == "copies" else item["name"]
            items.append(dict(id=tag, name=name, size=item.get("size",len(raw)),
                              group=item.get("group",""), episode=item.get("episode",0)))
            if kind == "bgm":
                items[-1]["sha"] = item["sha"]
        return dict(items=items)
    if method == "GET" and re.fullmatch(SHA, action):
        row = db.execute("SELECT payload FROM revision WHERE project=?", (prefix+action,)).fetchone()
        require(row,404,"missing")
        return json.loads(row[0])
    if kind == "bgm" and re.fullmatch("audio/"+SHA, action):
        digest = action[6:]
        pid = "audio:"+digest
        if method == "PUT":
            return append(db,pid,token,digest,env,body)
        if method == "GET":
            return download(db,pid,1,digest,env)
    require(method == "POST" and action in ("prepare","save"),404,"unknown")
    item = json.loads(body)
    library_validate(kind,item)
    raw = encode(item)
    tag = sha(raw)
    pid = prefix+tag
    if db.execute("SELECT 1 FROM revision WHERE project=?", (pid,)).fetchone():
        return dict(id=tag, existing=True)
    require(db.execute("SELECT count(*) FROM revision WHERE project LIKE ?",(prefix+"%",)).fetchone()[0] < 500,
            413,"library_limit")
    if kind == "bgm":
        digest, size = item["sha"],item["size"]
        audio = "audio:"+digest
        if action == "prepare":
            entry = dict(kind="media",refId="audio",sha256=digest,bytes=size,ext=item["ext"])
            return prepare(db,audio,token,dict(base=0,assets=[entry],projectBytes=len(raw)),0,quota,0)
        ready = db.execute("UPDATE asset SET published=1 WHERE project=? AND sha=? AND size=? AND used=size "
                           "AND (published=1 OR (owner=? AND updated>?))",
                           (audio,digest,size,token,int(time.time())-UPLOAD_TTL))
        require(ready.rowcount==1,409,"missing")
        db.execute("INSERT OR IGNORE INTO dependency VALUES(?,1,?)",(audio,digest))
    require(action=="save")
    require(usage(db)+len(raw)<=quota,507,"quota")
    db.execute("INSERT INTO revision VALUES(?,1,?,?,?,?,?)",
               (pid,label,secrets.token_hex(16),tag,int(time.time()),raw))
    return dict(id=tag,existing=False)


def route(db, env, body, quota):
    token, label, scope, principal, first = auth(db, env)
    method, path = env["REQUEST_METHOD"], env["PATH_INFO"]
    library = re.fullmatch(r"/cloud/v1/projects/library/(copies|bgm|materials)(?:/(.+))?", path)
    if principal == "paired-projects":
        # A project invitation never implies management or private-library access.
        if path != "/cloud/v1/projects" and not re.fullmatch(f"/cloud/v1/projects/{ID}/.+",path):
            kind = library[1] if library else ("materials" if path.startswith("/cloud/v1/materials/") else None)
            require(kind and db.execute("SELECT 1 FROM library_grant WHERE token=? AND kind=?",
                                        (token,kind)).fetchone(),403,"scope")
    if library:
        require(scope is None,403,"scope")
        return library_route(db,env,library[1],library[2] or "",body,token,label,quota)
    material = re.fullmatch(f"/cloud/v1/materials/({WORK_KEY})/(.+)", path)
    if material:
        require(scope is None, 403, "scope")
        return material_route(db, env, *material.groups(), body, token, label, quota)
    if method == "POST" and path == "/cloud/v1/projects/pairing":
        require(principal == "owner" and scope is None, 403, "scope")
        return decide_pairing(db, json.loads(body))
    if method == "GET" and path == "/cloud/v1/projects":
        result = db.execute("""SELECT p.id,p.name,p.head,r.author,r.created,r.fingerprint FROM project p
            JOIN revision r ON p.id=r.project AND p.head=r.rev
            WHERE (? IS NULL OR p.id=?) ORDER BY r.created DESC,p.id LIMIT 501""", (scope, scope))
        items = [dict(id=k, name=n, revision=v, author=a, created=t, revisionTag=tag)
                 for k,n,v,a,t,tag in result]
        require(len(items) <= 500, 413, "project_limit")
        # Bindings belong to the same personal project space across a device
        # credential change. Authorization above always uses the real role.
        identity = "owner" if principal == "paired-projects" else principal
        result = dict(server=db.execute("SELECT id FROM server").fetchone()[0], principal=identity,
                      projects=items, canCreate=scope is None, estimate=True)
        if principal == "owner" and scope is None and db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='pairing'").fetchone():
            result["pendingDevice"] = pending_device(db)
        return result
    match = re.fullmatch(f"/cloud/v1/projects/({ID})/(.+)", path)
    require(match, 404, "unknown")
    pid, action = match.groups()
    require(scope is None or pid == scope, 403, "scope")
    head = (db.execute("SELECT head FROM project WHERE id=?", (pid,)).fetchone() or (0,))[0]
    if method == "POST" and action in ("estimate", "prepare", "commits"):
        require(not scope or head > 0, 403, "scope")
        obj = json.loads(body)
        if action == "estimate":
            return estimate(db, pid, token, obj, head, first)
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
    from threading import Lock
    gate = Lock()
    # Cap unauthenticated work even without a proxy. Also rate-limit by
    # source at the HTTPS edge. Never trust user-supplied forwarding headers.
    arrivals = []
    def application(env, start_response):
        from http import HTTPStatus
        headers = []
        try:
            pairing = env["PATH_INFO"] == "/cloud/v1/projects/pair" and env["REQUEST_METHOD"] == "POST"
            if not pairing:
                with connect(root) as db:
                    auth(db, env)
            write = env["REQUEST_METHOD"] in ("PUT", "POST")
            limit = 512 if pairing else CHUNK if env["REQUEST_METHOD"] == "PUT" else MAX_JSON
            n = int(env.get("CONTENT_LENGTH") or 0)
            require(0 <= n <= limit, 413, "too_large")
            require((n > 0) == write)
            body = env["wsgi.input"].read(n)
            require(len(body) == n)
            if pairing:
                obj = json.loads(body)
                code = sha(str(obj.get("code", "")).encode())
                source = env.get("REMOTE_ADDR")
                with gate:
                    now = time.monotonic()
                    arrivals[:] = [a for a in arrivals if now - a[0] < 60]
                    require(len(arrivals) < 60 and
                            sum(a[1] == source for a in arrivals) < 30 and
                            sum(a[2] == code for a in arrivals) < 10, 429, "rate")
                    arrivals.append((now, source, code))
            with connect(root, write) as db:
                result = claim_pairing(db, body) if pairing else route(db, env, body, quota)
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


@lru_cache(maxsize=2)
def _worker_app(root):
    return relay(root)


def application(env, start_response):
    return _worker_app(Path(os.environ["BKCUT_CLOUD_DIR"]))(env, start_response)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("init")
    pair = sub.add_parser("pair", help="authorize one device for all projects by one-time code")
    pair.add_argument("label")
    pair.add_argument("origin", help="public HTTPS origin without a path")
    pair.add_argument("--review", action="store_true", help="require separate approval after scanning")
    pair.add_argument("--library", choices=["copies", "bgm", "materials"], action="append", default=[])
    sub.add_parser("cancel-pair")
    confirm = sub.add_parser("approve", help="local administrator: verify the phone's check code")
    confirm.add_argument("label")
    confirm.add_argument("--library", choices=["copies", "bgm", "materials"], action="append", default=[])
    grant = sub.add_parser("library", help="change one private library permission for a paired device")
    grant.add_argument("label")
    grant.add_argument("kind", choices=["copies","bgm","materials"])
    grant.add_argument("access", choices=["allow","deny"])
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
    elif args.action == "pair":
        try:
            initialize(args.directory)
            if args.review and args.library:
                parser.error("with --review, select libraries when approving")
            payload = new_pairing(args.directory, args.origin, args.label,
                                  preauthorized=None if args.review else args.library)
        except (ValueError, Refusal, sqlite3.Error):
            parser.error("check HTTPS origin and unique device label")
        print("Private one-time code, expires in 5 minutes. Do not share.")
        if not args.review:
            print("First device to redeem gets all projects and these libraries:", args.library)
        try:
            import qrcode
            qr = qrcode.QRCode(border=4)
            qr.add_data(encode(payload))
            qr.print_ascii(invert=True)
        except ImportError:
            import shutil
            import subprocess
            tool = shutil.which("qrencode")
            if tool:
                # Read the invitation via stdin, never in the process arguments.
                subprocess.run([tool, "-t", "UTF8"], input=encode(payload), check=False)
            else:
                print("Install the optional qrcode package to display a terminal QR.")
        except UnicodeEncodeError:
            print("Use a UTF-8 terminal for the QR or enter the following address and code.")
        print(payload["gateway"], payload["code"])
        if args.review:
            print("Once scanned, use the local approve command or refresh an existing owner device.")
        else:
            print("Scan and confirm on the phone. No further approval needed.")
    elif args.action == "approve":
        print("Approve read/write to ALL projects for", args.label, "and libraries:", args.library)
        try:
            check = input("Enter the 12 characters shown on your phone: ").strip().lower()
            approve_local(args.directory, args.label, check, args.library)
        except (EOFError, Refusal, sqlite3.Error):
            parser.error("no matching pending device, expired or already approved")
        print("Approved. Check the connection on the phone.")
    elif args.action == "library":
        try:
            grant_library(args.directory,args.label,args.kind,args.access=="allow")
        except Refusal:
            parser.error("select an existing paired project device")
    elif args.action == "cancel-pair":
        with connect(args.directory, True) as db:
            db.execute("DELETE FROM pairing")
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
