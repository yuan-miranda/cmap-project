"""Downloads the server's LOD Server Support config into lod-config/. Changes nothing on the server."""
import ftplib
import importlib
import sys
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent.parent))
import io
import posixpath
from pathlib import Path

deploy = importlib.import_module("deploy-mods")
env = deploy.settings()
config = posixpath.join(posixpath.dirname((env.get("FTP_MODS_DIR") or "mods").rstrip("/")), "config")
out = Path(__file__).resolve().parent / "lod-config"
ftp = deploy.connect(env)


def fetch(folder):
    found = 0
    for path in ftp.nlst(folder):
        name = path.rsplit("/", 1)[-1]
        if not name.lower().startswith(("lss", "lod")):
            continue
        remote, data = posixpath.join(folder, name), io.BytesIO()
        try:
            ftp.retrbinary(f"RETR {remote}", data.write)
        except ftplib.error_perm:  # a folder, not a file
            found += fetch(remote)
            continue
        out.mkdir(exist_ok=True)
        (out / name).write_bytes(data.getvalue())
        print(f"saved {name}")
        found += 1
    return found


count = fetch(config)
ftp.quit()
print(f"{count} file(s) in {out}" if count else f"No LOD config found in {config}")
