# SPDX-License-Identifier: AGPL-3.0-or-later
"""Replay existing synthetic runtime contracts, without provider credentials."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

ALLOWED = {
    "SYSTEMROOT", "WINDIR", "PATH", "PATHEXT", "COMSPEC",
    "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "SYSTEMDRIVE",
    "PROCESSOR_ARCHITECTURE", "NUMBER_OF_PROCESSORS",
    "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMDATA",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--reference", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    root = args.repo.resolve() / "src" / "agent-runtime"
    reference = args.reference.resolve(strict=True)
    if not reference.is_dir():
        parser.error("reference must be a pinned, verified local runtime directory")
    tests = sorted(str(p.relative_to(root)) for p in (root / "test").glob("*.test.*")
                   if p.suffix in {".ts", ".mjs"})
    if not tests:
        parser.error("no runtime contract tests")
    run = args.out.resolve()
    run.mkdir(parents=True, exist_ok=False)
    env = {k: v for k, v in os.environ.items() if k.upper() in ALLOWED}
    for name in ("APPDATA", "LOCALAPPDATA", "TEMP", "TMP", "HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME"):
        folder = run / name.lower()
        folder.mkdir()
        env[name] = str(folder)
    env["BK_CAT_PI_REFERENCE"] = str(reference)
    node = shutil.which("node", path=env.get("PATH", ""))
    if not node:
        raise RuntimeError("Node executable not found")
    version = subprocess.check_output([node, "--version"], env=env, text=True).strip()
    command = [node, "--test", "--test-reporter=tap", *tests]
    started = time.monotonic()
    with (run / "tests.stdout.log").open("wb") as out, (run / "tests.stderr.log").open("wb") as err:
        try:
            result = subprocess.run(command, cwd=root, env=env, stdout=out, stderr=err, timeout=600)
            exit_code = result.returncode
        except subprocess.TimeoutExpired:
            exit_code = 124
    output = (run / "tests.stdout.log").read_text(encoding="utf-8", errors="replace")
    counts = {k: int(v) for k, v in re.findall(
        r"^# (tests|pass|fail|cancelled|skipped|todo) (\d+)\s*$", output, re.M)}
    expected = {"tests", "pass", "fail", "cancelled", "skipped", "todo"}
    passed = (exit_code == 0 and set(counts) == expected and counts["tests"] > 0
              and counts["pass"] == counts["tests"]
              and all(counts[k] == 0 for k in ("fail", "cancelled", "skipped", "todo")))
    receipt = {"command": command, "node": version, "exit": exit_code,
               "counts": counts, "elapsedSeconds": round(time.monotonic() - started, 2),
               "fixtureOnly": True, "paidModelVerification": False,
               "productionAcceptance": False, "passed": passed}
    (run / "result.json").write_text(json.dumps(receipt, indent=2), encoding="utf-8")
    print(json.dumps(receipt, indent=2))
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
