# SPDX-License-Identifier: AGPL-3.0-or-later
"""Default closed for production and automated sync workflows.

Only the separate Android beta channel has a local review path. The original
production package and debug/performance packages are never eligible here.
"""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import zipfile

from bkcut_apk_native import check_native, check_neutts, check_public_previews


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def main():
    if len(sys.argv) == 1:
        print("BK CUT: production release, signing and distribution remain blocked.", file=sys.stderr)
        return 1
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-beta", type=Path, required=True)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--stage", choices=("sign", "publish"), required=True)
    parser.add_argument("--certificate")
    parser.add_argument("--public-beta", action="store_true",
                        help="Require stock previews only and reject the private speech pack")
    args = parser.parse_args()
    apk = args.android_beta.resolve(strict=True)
    require(apk.suffix == ".apk" and hashlib.sha256(apk.read_bytes()).hexdigest() == args.sha256,
            "Beta input digest mismatch")
    require(subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() == args.commit
            and not subprocess.check_output(["git", "status", "--porcelain"]), "Expected clean candidate commit")
    tools = args.build_tools.resolve(strict=True)
    info = subprocess.check_output([tools / "aapt.exe", "dump", "badging", apk]).decode(errors="replace")
    require(re.search(r"^package: name='com\.beyondchenlin\.bkcut\.beta' versionCode='[1-9]\d*' versionName='[\d.]+-beta\.\d+'", info)
            and "application-debuggable" not in info
            and "application-label:'BK CUT Beta'" in info, "Wrong package, label or build variant")
    subprocess.run([tools / "zipalign.exe", "-c", "-P", "16", "4", apk], check=True)
    with zipfile.ZipFile(apk) as archive:
        require("assets/licenses/BK-CUT-LICENSE.txt" in archive.namelist(), "Missing license")
        try:
            inventory = check_native(archive, info, "com.beyondchenlin.bkcut.beta")
            if args.public_beta:
                check_public_previews(archive)
            else:
                check_neutts(archive, inventory)
        except (KeyError, ValueError) as error:
            raise SystemExit(str(error)) from error
    if args.stage == "publish":
        require(args.certificate and re.fullmatch("[a-f0-9]{64}", args.certificate), "Pin the beta certificate")
        result = subprocess.check_output(["java", "-jar", tools / "lib/apksigner.jar", "verify",
                                          "--verbose", "--print-certs", apk]).decode(errors="replace")
        require(re.findall(r"Signer #\d+ certificate SHA-256 digest: (\w+)", result) == [args.certificate]
                and "CN=BK CUT Beta," in result and "Android Debug" not in result
                and "Verified using v2 scheme (APK Signature Scheme v2): true" in result
                and "Verified using v3 scheme (APK Signature Scheme v3): true" in result,
                "Wrong beta signature")
    print("BK CUT Android beta checks passed for", args.stage)
    return 0


if __name__ == "__main__":
    sys.exit(main())
