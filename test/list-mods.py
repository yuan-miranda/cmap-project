"""Writes the names of the files in the Minecraft server's mods folder to mods.txt. Changes nothing on the server."""
import importlib
import sys
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent.parent))
from pathlib import Path

deploy = importlib.import_module("deploy-mods")
env = deploy.settings()
folder = env.get("FTP_MODS_DIR") or "mods"
ftp = deploy.connect(env)
names = sorted(name.rsplit("/", 1)[-1] for name in ftp.nlst(folder))
ftp.quit()

out = Path(__file__).resolve().parent / "mods.txt"
out.write_text("\n".join(names) + "\n", encoding="utf-8")
print(f"Wrote {len(names)} names to {out}")
