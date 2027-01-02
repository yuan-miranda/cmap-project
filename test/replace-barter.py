"""Puts dist/fast_barter-1.0.1.jar on the Minecraft server and deletes the old fast_barter jar there."""
import importlib
import sys
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent.parent))
from pathlib import Path

NEW = "fast_barter-1.0.1.jar"
OLD = "fast_barter v.1.0.0+1.21-1.21.10.jar"

deploy = importlib.import_module("deploy-mods")
env = deploy.settings()
ftp = deploy.connect(env)
ftp.cwd(env.get("FTP_MODS_DIR") or "mods")

with open(Path(__file__).resolve().parent.parent / "dist" / NEW, "rb") as jar:
    ftp.storbinary(f"STOR {NEW}", jar)
print(f"uploaded {NEW}")

if OLD in [name.rsplit("/", 1)[-1] for name in ftp.nlst()]:
    ftp.delete(OLD)
    print(f"deleted {OLD}")
else:
    print(f"{OLD} is not there")
ftp.quit()
