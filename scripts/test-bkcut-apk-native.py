# SPDX-License-Identifier: AGPL-3.0-or-later
import io
import struct
import unittest
import warnings
import zipfile

from bkcut_apk_native import check_native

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


if __name__ == "__main__":
    unittest.main()
