# SPDX-License-Identifier: AGPL-3.0-or-later
"""Intermediate sync release gate. Removal requires reviewed G6 approval.

This version intentionally has no allow path. Ordinary local unit tests do
not call it; packaging, release/signing workflows must call it first.
"""
import sys


def main():
    print("BK CUT: isolated upstream-sync checkpoint; release, signing and distribution are blocked.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
