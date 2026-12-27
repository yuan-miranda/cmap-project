"""Keeps only the newest version of each mod in dist/ and moves older ones to dist/old_mods/."""
import re
import shutil
from pathlib import Path

DIST = Path(__file__).resolve().parent / "dist"
OLD = DIST / "old_mods"

mods = {}
for jar in DIST.glob("*.jar"):
    match = re.fullmatch(r"(.+)-(\d+(?:\.\d+)*)\.jar", jar.name)
    if match:
        version = tuple(int(part) for part in match[2].split("."))
        mods.setdefault(match[1], []).append((version, jar))

moved = 0
for versions in mods.values():
    for _, jar in sorted(versions)[:-1]:  # all but the newest
        OLD.mkdir(exist_ok=True)
        shutil.move(str(jar), str(OLD / jar.name))
        print(f"moved {jar.name} to old_mods")
        moved += 1

print(f"Done: {moved} moved. Newest of each:")
for jar in sorted(DIST.glob("*.jar")):
    print(f"  {jar.name}")
