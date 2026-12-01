"""Stage the pinned Android speech runtime from a locally verified archive."""
from pathlib import Path
import argparse, hashlib, json, tarfile, os

def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive",type=Path)
    a=parser.parse_args()
    root=Path(__file__).resolve().parent
    m=json.loads((root/"sherpa-onnx-v1.12.20.json").read_text(encoding="utf-8"))
    if sha(a.archive)!=m["archive_sha256"]:
        raise SystemExit("Unverified speech runtime archive")
    with tarfile.open(a.archive,"r:bz2") as t:
        for abi,digest in m["jni_sha256"].items():
            name="./jniLibs/"+abi+"/libsherpa-onnx-jni.so"
            member=t.getmember(name)
            if not member.isfile() or member.size>64*1024*1024:
                raise SystemExit("Unexpected archive member")
            data=t.extractfile(member).read()
            if hashlib.sha256(data).hexdigest()!=digest:
                raise SystemExit("Runtime hash mismatch")
            dest=root/"app/src/main/jniLibs"/abi/"libsherpa-onnx-jni.so"
            dest.parent.mkdir(parents=True,exist_ok=True)
            tmp=dest.with_suffix(".incoming")
            if tmp.exists():raise SystemExit("Unfinished staging file exists")
            tmp.write_bytes(data)
            os.replace(tmp,dest)
            print("VERIFIED",abi,digest)
if __name__=="__main__":main()
