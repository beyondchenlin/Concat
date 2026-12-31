#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Adapt the 2.1.0 feature check for an emulator build using the portable CPU kernels."""
from pathlib import Path
import sys
src = Path(sys.argv[1]) / "src/neutts.cpp"
code = src.read_text()
guard = "#if defined(__x86_64__) || defined(_M_X64)\n#if defined(_WIN32)\n    const bool avx2"
new = ("// Modified by BK CUT for Android emulator tests. Only x86 optimized kernels require AVX2.\n"
       "#if defined(NEUTTS_X86_KERNELS)\n#if defined(_WIN32)\n    const bool avx2")
if new not in code:
    if code.count(guard) != 1:
        raise ValueError("Expected the NeuTTS 2.1.0 model-open check")
    src.write_text(code.replace(guard, new))
