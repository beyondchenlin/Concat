# SPDX-License-Identifier: AGPL-3.0-or-later
"""Run the standalone editor tests that need only JDK 17 and the Java sources."""
from pathlib import Path
import re
import subprocess
import tempfile


def main():
    root = Path(__file__).resolve().parents[2] / "android-native"
    # The workbench and lifecycle reason tests require Gradle's Android classes.
    gradle_tests = {"WorkbenchCoreLogicTest.java", "BKCatRuntimeLifecycleReasonTest.java"}
    tests = sorted(p for p in (root / "tests").glob("*Test.java") if p.name not in gradle_tests)
    if not tests:
        raise RuntimeError("No standalone Android tests found")
    with tempfile.TemporaryDirectory() as output:
        subprocess.run([
            "javac", "-encoding", "UTF-8", "--release", "17", "-d", output,
            "-sourcepath", root / "app/src/main/java", *tests,
        ], check=True)
        for path in tests:
            package = re.search(r"^package ([\w.]+);", path.read_text("utf-8"), re.M)
            name = (package[1] + "." if package else "") + path.stem
            print(name, flush=True)
            subprocess.run(["java", "-ea", "-cp", output, name], check=True, timeout=90)


if __name__ == "__main__":
    main()
