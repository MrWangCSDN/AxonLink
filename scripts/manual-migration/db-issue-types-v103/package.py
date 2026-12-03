#!/usr/bin/env python3
"""Build the standalone manual SQL ZIP from the repository's single migration source."""
import argparse
import hashlib
import pathlib
import zipfile

here = pathlib.Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("--output", type=pathlib.Path, required=True)
args = parser.parse_args()
migration = here.parents[2] / "src/main/resources/db/daoindex/V103__rename_replay_database_issue_peripheral_type.sql"
if not migration.is_file():
    migration = here / "02_migrate.sql"
files = {name: (here / name).read_bytes() for name in ("README.md", "01_precheck.sql", "03_verify.sql", "test_loopback.py", "package.py")}
files["02_migrate.sql"] = migration.read_bytes()
for name in ("V101__rename_replay_database_issue_types.sql", "V102__merge_replay_database_issue_design_difference_types.sql"):
    prerequisite = here.parents[2] / "src/main/resources/db/daoindex" / name
    if not prerequisite.is_file():
        prerequisite = here / "prerequisites" / name
    files["prerequisites/" + name] = prerequisite.read_bytes()
files["SHA256SUMS"] = "".join(hashlib.sha256(data).hexdigest() + "  " + name + "\n" for name, data in sorted(files.items())).encode()
args.output.parent.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(args.output, "w", zipfile.ZIP_DEFLATED) as output:
    for name, data in files.items():
        output.writestr("db-issue-types-v103/" + name, data)
print(args.output.resolve())
print("SHA256 " + hashlib.sha256(args.output.read_bytes()).hexdigest())
