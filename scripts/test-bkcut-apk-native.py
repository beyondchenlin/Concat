# SPDX-License-Identifier: AGPL-3.0-or-later
import hashlib
import io
import json
import struct
import unittest
import warnings
import zipfile

from bkcut_apk_native import check_native, check_neutts, check_public_previews

BETA = "com.beyondchenlin.bkcut.beta"
ARM = "arm64-v8a"
X86 = "x86_64"
ENGINE = "libconcat_mobile.so"


def library(machine, identity=BETA):
    data = bytearray(256)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<HH", data, 16, 3, machine)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 1)
    struct.pack_into("<II6Q", data, 64, 1, 0, 0, 0, 0, 256, 256, 16384)
    data[128:128 + len(identity)] = identity.encode()
    return data


def inventory():
    return {f"lib/{abi}/{name}": library(machine)
            for abi, machine in ((ARM, 183), (X86, 62))
            for name in (ENGINE, "libc++_shared.so", "libonnxruntime.so",
                         "libsherpa-onnx-jni.so", "libjnidispatch.so", "libbkqwen.so")}


def verify(files, abis=(ARM, X86), duplicate=False):
    with zipfile.ZipFile(io.BytesIO(), "w") as archive:
        for path, data in files.items():
            archive.writestr(path, data)
        if duplicate:
            with warnings.catch_warnings():
                warnings.simplefilter("ignore", UserWarning)
                archive.writestr(f"lib/{X86}/{ENGINE}", library(62))
        return check_native(archive, "native-code: " + " ".join(map(repr, abis)), BETA)


class NativePackageTests(unittest.TestCase):
    def test_both_supported_variants(self):
        files = inventory()
        self.assertEqual(set(verify(files)), {ARM, X86})
        arm = {path: data for path, data in files.items() if X86 not in path}
        self.assertEqual(set(verify(arm, (ARM,))), {ARM})

    def test_public_beta_rejects_private_or_incomplete_assets(self):
        def check(files):
            with zipfile.ZipFile(io.BytesIO(), "w") as archive:
                for name, data in files.items():
                    archive.writestr(name, data)
                check_public_previews(archive)

        files = {f"assets/neutts-samples/{voice}-{style}.ogg": b"OggS"
                 for voice in ("lin", "wei", "jun")
                 for style in ("bright", "dialogue", "documentary", "guide", "host", "podcast", "story", "travel")}
        check(files)
        for path in ("assets/neutts/index.json", "assets/neutts-samples/voice-6100.ogg",
                     f"lib/{ARM}/libbkneu.so", "assets/voice.mtv", "assets/model.gguf",
                     "assets/neutts-samples/jun-guide.ogg"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                check({**files, path: b"broken"})
        files.popitem()
        with self.assertRaises(ValueError):
            check(files)

    def test_neutts_full_pack(self):
        files = {f"lib/{ARM}/libbkneu.so": library(183), f"lib/{X86}/libbkneu.so": library(62),
                 "assets/neutts-licenses/LICENSE": b"license"}
        profiles = ["lin", "wei", "jun"] + [f"voice-{i}" for i in range(6100, 6145)]
        resources = ["neutts-backbone-q8_0.gguf", "neutts-decoder-q8_0.gguf",
                     "data/zh_g2p.bin", "data/base/acronyms.txt"]
        resources += [f"{name}.{ext}" for name in profiles for ext in ("mtv", "txt")]
        index = {}
        for name in resources:
            data = name.encode()
            index[name] = hashlib.sha256(data).hexdigest()
            files["assets/neutts/" + name] = data
        files["assets/neutts/index.json"] = json.dumps(index)
        for name in profiles[:3]:
            for style in ("bright", "dialogue", "documentary", "guide", "host", "podcast", "story", "travel"):
                files[f"assets/neutts-samples/{name}-{style}.ogg"] = b"OggS"
        for name in profiles[3:]:
            files[f"assets/neutts-samples/{name}.ogg"] = b"OggS"

        def check(pack):
            with zipfile.ZipFile(io.BytesIO(), "w") as archive:
                for name, data in pack.items():
                    archive.writestr(name, data)
                check_neutts(archive, (ARM, X86))

        check(files)
        for path in [f"lib/{X86}/libbkneu.so", "assets/neutts/lin.mtv",
                     "assets/neutts-samples/jun-guide.ogg", "assets/neutts/data/zh_g2p.bin",
                     "assets/neutts/voice-6144.txt", "assets/neutts-samples/voice-6100.ogg"]:
            with self.subTest(path=path), self.assertRaises((KeyError, ValueError)):
                check({**files, path: b"broken"})
        del index["voice-6100.mtv"]
        with self.assertRaises(ValueError):
            check({**files, "assets/neutts/index.json": json.dumps(index)})

    def test_qwen_cpu_required_even_when_both_abis_match(self):
        files = inventory()
        for abi in (ARM, X86):
            del files[f"lib/{abi}/libbkqwen.so"]
        with self.assertRaisesRegex(ValueError, "incomplete"):
            verify(files)

    def test_wrong_second_engine(self):
        for engine in (library(183), library(62, "com.beyondchenlin.bkcut"),
                       library(62, "com.beyondchenlin.bkcut.synctest")):
            with self.assertRaises(ValueError):
                verify({**inventory(), f"lib/{X86}/{ENGINE}": engine})

    def test_mismatched_or_unreviewed_abi(self):
        for abis in ((ARM,), (X86,), (ARM, "x86"), (ARM, X86, ARM)):
            with self.assertRaises(ValueError):
                verify(inventory(), abis)

    def test_missing_or_duplicate_library(self):
        files = inventory()
        with self.assertRaises(ValueError):
            verify(files, duplicate=True)
        del files[f"lib/{X86}/libjnidispatch.so"]
        with self.assertRaises(ValueError):
            verify(files)
        files = inventory()
        for abi in (ARM, X86):
            del files[f"lib/{abi}/{ENGINE}"]
        with self.assertRaises(ValueError):
            verify(files)

    def test_aar_library_segment_checks(self):
        for offset, value in ((112, 4096), (80, 1), (32, 4096), (64, 0), (96, 257)):
            files = inventory()
            struct.pack_into("<Q", files[f"lib/{X86}/libjnidispatch.so"], offset, value)
            with self.assertRaises(ValueError):
                verify(files)

    def test_youtubedl_zip_payloads_validated_and_arbitrary_zip_rejected(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as payload:
            payload.writestr("usr/lib/python.txt", b"ok")
        valid_zip = buf.getvalue()
        files = inventory()
        for abi in (ARM, X86):
            files[f"lib/{abi}/libpython.zip.so"] = valid_zip
            files[f"lib/{abi}/libffmpeg.zip.so"] = valid_zip
        self.assertEqual(set(verify(files)), {ARM, X86})

        corrupt = {**files, f"lib/{ARM}/libpython.zip.so": b"not-a-zip"}
        with self.assertRaisesRegex(ValueError, "zip payload"):
            verify(corrupt)

        arbitrary = {**inventory(), f"lib/{ARM}/libunknown.zip.so": valid_zip, f"lib/{X86}/libunknown.zip.so": valid_zip}
        with self.assertRaisesRegex(ValueError, "ELF64"):
            verify(arbitrary)


if __name__ == "__main__":
    unittest.main()
