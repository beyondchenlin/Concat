# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check native code as packaged, including libraries contributed by AARs."""
import re
import struct

MACHINES = {"arm64-v8a": 183, "x86_64": 62}
REQUIRED = {"libconcat_mobile.so", "libc++_shared.so", "libonnxruntime.so",
            "libsherpa-onnx-jni.so", "libbkqwen.so"}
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
