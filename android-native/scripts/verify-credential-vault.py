# SPDX-License-Identifier: AGPL-3.0-or-later
"""Compile the installed source and run the historical envelope contract.
AndroidKeyStore/JNI execution is a separate device gate, not claimed here.
"""
from pathlib import Path
import argparse
import subprocess
import json
import hashlib
p = argparse.ArgumentParser()
p.add_argument("--jdk", type=Path, required=True)
p.add_argument("--sdk", type=Path, required=True)
p.add_argument("--out", type=Path, required=True)
args = p.parse_args()
root = Path(__file__).resolve().parents[2]
src = root / "android-native/app/src/main/java/app/concat/editor"
legacy = root / "tests/legacy-android"
names = ("BKCatCredentialPolicy.java", "BKCatCredentials.java")
for name in names:
    assert (src / name).read_bytes() == (legacy / "java" / name).read_bytes(), name
args.out.mkdir(parents=True, exist_ok=False)
classes = args.out / "classes"
classes.mkdir()
javac = args.jdk / "bin/javac.exe"
java = args.jdk / "bin/java.exe"
jar = args.sdk / "platforms/android-35/android.jar"
subprocess.run([str(javac), "-encoding", "UTF-8", "-classpath", str(jar),
                "-d", str(classes), *[str(src / n) for n in names]], check=True)
subprocess.run([str(javac), "-encoding", "UTF-8", "-classpath", str(classes),
                "-d", str(classes), str(legacy / "tests/BKCatCredentialPolicyTest.java")], check=True)
test = subprocess.run([str(java), "-cp", str(classes),
                       "app.concat.editor.BKCatCredentialPolicyTest"],
                      check=True, capture_output=True, text=True)
print(test.stdout)
assert test.stdout.count("PASS:") == 7
receipt = {"status":"passed", "activeSourceHashes":{
    n: hashlib.sha256((src/n).read_bytes()).hexdigest() for n in names},
    "envelopeAssertions":7, "deviceKeyStoreTested":False, "jniTested":False}
(args.out / "result.json").write_text(json.dumps(receipt, indent=2), encoding="utf-8")
print(json.dumps(receipt))
