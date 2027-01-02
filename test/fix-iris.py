"""Turns Iris off in the "FO 26.3" Prism instance, so Voxy can load. Close the game first.

Nothing is deleted: Iris is renamed to .jar.disabled.
"""
import os
import sys
from pathlib import Path

INSTANCE = Path(os.environ.get("APPDATA", "")) / "PrismLauncher" / "instances" / "FO 26.3"

mods = next((p for p in (INSTANCE / "minecraft" / "mods", INSTANCE / ".minecraft" / "mods") if p.is_dir()), None)
if not mods:
    sys.exit(f"No mods folder found in {INSTANCE}")

iris = list(mods.glob("iris-fabric-*.jar"))
try:
    for jar in iris:
        jar.replace(jar.with_name(jar.name + ".disabled"))
        print(f"disabled {jar.name}")
except PermissionError:
    sys.exit("Close Minecraft first, then run this again.")
print("Done. Start the game." if iris else "Iris is already off.")
