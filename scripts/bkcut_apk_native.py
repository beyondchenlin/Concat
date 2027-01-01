# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check native code as packaged, including libraries contributed by AARs."""
import hashlib
import io
import json
import re
import struct
import zipfile

MACHINES = {"arm64-v8a": 183, "x86_64": 62}
REQUIRED = {"libconcat_mobile.so", "libc++_shared.so", "libonnxruntime.so",
            "libsherpa-onnx-jni.so", "libbkqwen.so"}
# youtubedl-android packages its Python stdlib and FFmpeg runtime archives as .zip.so JNI entries.
ZIP_PAYLOADS = {"libpython.zip.so", "libffmpeg.zip.so"}
PAGE = 16384


def check_elf(data, abi, path):
    """Read the little-endian ELF64 program headers, not just ZIP alignment."""
    if len(data) < 64 or data[:6] != b"\x7fELF\x02\x01":
        raise ValueError(f"{path}: expected little-endian ELF64")
    kind, machine = struct.unpack_from("<HH", data, 16)
    if kind != 3 or machine != MACHINES[abi]:
        raise ValueError(f"{path}: wrong ABI or ELF type")
    offset, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    if offset < 64 or size != 56 or offset + size * count > len(data):
        raise ValueError(f"{path}: invalid ELF program header table")
    loads = 0
    for index in range(count):
        segment, _, start, address, _, length, mem_size, align = struct.unpack_from(
            "<II6Q", data, offset + index * size
        )
        if segment != 1:  # PT_LOAD
            continue
        loads += 1
        if length > mem_size or start + length > len(data):
            raise ValueError(f"{path}: truncated load segment")
        if align < PAGE or align & (align - 1) or (address - start) % align:
            raise ValueError(f"{path}: incompatible load segment alignment")
    if not loads:
        raise ValueError(f"{path}: no loadable segments")


def check_native(archive, badging, identity):
    """Check each advertised ABI against the ZIP inventory and engine identity."""
    lines = re.findall(r"^native-code:\s*(.+)$", badging, re.MULTILINE)
    if len(lines) != 1 or not re.fullmatch(r"'[^']+'(?:\s+'[^']+')*\s*", lines[0]):
        raise ValueError("Missing or malformed APK ABI inventory")
    abis = re.findall(r"'([^']+)'", lines[0])
    if "arm64-v8a" not in abis or len(set(abis)) != len(abis) or set(abis) - MACHINES.keys():
        raise ValueError("Expected ARM64, optionally with x86_64")
    inventory = {abi: set() for abi in abis}
    for entry in archive.infolist():
        if not entry.filename.startswith("lib/") or entry.is_dir():
            continue
        path = entry.filename
        match = re.fullmatch(r"lib/([^/]+)/(lib[^/]+\.so)", path)
        if not match or match[1] not in inventory:
            raise ValueError(f"Unexpected native entry: {path}")
        abi, name = match.groups()
        if name in inventory[abi]:
            raise ValueError(f"Duplicate native library: {path}")
        inventory[abi].add(name)
        data = archive.read(entry)
        if name in ZIP_PAYLOADS:
            try:
                with zipfile.ZipFile(io.BytesIO(data)) as payload:
                    bad = payload.testzip()
                    if bad is not None or not payload.namelist():
                        raise ValueError(f"{path}: corrupt zip payload ({bad})")
            except zipfile.BadZipFile as exc:
                raise ValueError(f"{path}: invalid zip payload") from exc
        else:
            check_elf(data, abi, path)
        if name == "libconcat_mobile.so":
            if identity.encode() not in data or b"com.beyondchenlin.bkcut.synctest" in data:
                raise ValueError(f"{path}: wrong native identity")
            if identity == "com.beyondchenlin.bkcut" and b"com.beyondchenlin.bkcut.beta" in data:
                raise ValueError(f"{path}: unexpected beta engine")
    for abi, names in inventory.items():
        if not REQUIRED.issubset(names) or names != inventory["arm64-v8a"]:
            raise ValueError(f"{abi}: incomplete or inconsistent native library inventory")
    return inventory

def check_public_previews(archive):
    """Public Beta contains just the stock previews, never the private overlay."""
    styles = ("bright", "dialogue", "documentary", "guide", "host", "podcast", "story", "travel")
    expected = {f"assets/neutts-samples/{voice}-{style}.ogg"
                for voice in ("lin", "wei", "jun") for style in styles}
    found = [name for name in archive.namelist()
             if name.startswith("assets/neutts") or name.endswith(("/libbkneu.so", ".gguf", ".mtv"))]
    if sorted(found) != sorted(expected):
        raise ValueError("Public Beta requires exactly the 24 stock NeuTTS previews and no private pack")
    for name in expected:
        if archive.read(name)[:4] != b"OggS":
            raise ValueError(f"Invalid NeuTTS preview: {name}")


def check_neutts(archive, abis):
    """Verify the actual APK, including the separate private voice overlay."""
    for abi in abis:
        path = f"lib/{abi}/libbkneu.so"
        check_elf(archive.read(path), abi, path)
    index = json.loads(archive.read("assets/neutts/index.json"))
    required = {"neutts-backbone-q8_0.gguf", "neutts-decoder-q8_0.gguf",
                "data/zh_g2p.bin", "data/base/acronyms.txt"}
    voices = ["lin", "wei", "jun"] + [f"voice-{i}" for i in range(6100, 6145)]
    required.update(f"{voice}.{suffix}" for voice in voices for suffix in ("mtv", "txt"))
    if not required.issubset(index):
        raise ValueError("Missing NeuTTS resources or voice profiles")
    for name, expected in index.items():
        with archive.open("assets/neutts/" + name) as data:
            actual = hashlib.file_digest(data, "sha256").hexdigest()
        if actual != expected or actual == hashlib.sha256(b"").hexdigest():
            raise ValueError(f"Invalid NeuTTS resource: {name}")
    styles = ("bright", "dialogue", "documentary", "guide", "host", "podcast", "story", "travel")
    samples = [f"{name}-{style}" for name in voices[:3] for style in styles]
    for voice in samples + voices[3:]:
        if archive.read(f"assets/neutts-samples/{voice}.ogg")[:4] != b"OggS":
            raise ValueError(f"Invalid NeuTTS preview for {voice}")
    if not archive.read("assets/neutts-licenses/LICENSE"):
        raise ValueError("Missing NeuTTS license")
