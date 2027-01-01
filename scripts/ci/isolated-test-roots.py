# SPDX-License-Identifier: AGPL-3.0-or-later
"""Provide each CI test job with new, marked roots outside installed profiles."""

import os
from pathlib import Path
import tempfile


def main():
    env = Path(os.environ["GITHUB_ENV"])
    base = Path(tempfile.mkdtemp(prefix="bkcut-ci-", dir=os.environ["RUNNER_TEMP"])).resolve()
    sync = base / "bkcut-sync-test-data"
    sync.mkdir()
    (sync / ".bkcut-sync-test").write_bytes(b"BK CUT isolated sync data v1")
    migration = base / "migration"
    migration.mkdir()
    (migration / ".bkcut-migration-fixtures").write_bytes(b"BK CUT migration synthetic fixtures v1\n")
    with env.open("a", encoding="utf-8") as out:
        print(f"BK_CUT_SYNC_TEST_ROOT={sync}", file=out)
        print(f"BK_CUT_MIGRATION_FIXTURE_ROOT={migration}", file=out)


if __name__ == "__main__":
    main()
