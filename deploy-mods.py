"""Uploads the newest jar of each of our mods in dist/, and the texts in server-config/, to the Minecraft server over FTP.

  python deploy-mods.py            upload what changed and remove the older versions on the server
  python deploy-mods.py --dry-run  only show what it would do
  python deploy-mods.py --force    upload even if the server already has the same file

The login is read from .env next to this file. Restart the server after new mods; the rules and tips
change right away. If the server's copy of a text was different, it is kept in server-config/backup/.
"""
import difflib
import ftplib
import io
import re
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent
JAR = re.compile(r"(.+)-(\d+(?:\.\d+)*)\.jar")


def settings():
    path = ROOT / ".env"
    if not path.exists():
        sys.exit("There is no .env file next to this script.")
    values = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        key, found, value = line.partition("=")
        if found and not line.lstrip().startswith("#"):
            value = value.strip()
            if len(value) > 1 and value[0] == value[-1] and value[0] in "\"'":
                value = value[1:-1]
            values[key.strip()] = value
    for key in ("FTP_HOST", "FTP_USER", "FTP_PASSWORD"):
        if not values.get(key):
            sys.exit(f"Put {key} in .env first.")
    return values


def newest_jars(skip):
    newest = {}
    for jar in (ROOT / "dist").glob("*.jar"):
        match = JAR.fullmatch(jar.name)
        if not match or match[1] in skip:
            continue
        version = tuple(int(part) for part in match[2].split("."))
        if match[1] not in newest or version > newest[match[1]][0]:
            newest[match[1]] = (version, jar)
    return {name: jar for name, (_, jar) in sorted(newest.items())}


def connect(env):
    port = int(env.get("FTP_PORT") or 21)
    for kind in (ftplib.FTP_TLS, ftplib.FTP):
        ftp = kind(timeout=60)
        try:
            ftp.connect(env["FTP_HOST"], port)
            if kind is ftplib.FTP_TLS:
                ftp.auth()
        except (OSError, ftplib.Error) as error:
            ftp.close()
            if kind is ftplib.FTP:
                sys.exit(f"Could not connect: {error}")
            print("The server has no encrypted FTP, using plain FTP.")
            continue
        try:
            ftp.login(env["FTP_USER"], env["FTP_PASSWORD"])
        except ftplib.error_perm:
            sys.exit("Login failed, check FTP_USER and FTP_PASSWORD in .env.")
        if kind is ftplib.FTP_TLS:
            ftp.prot_p()
        return ftp


def upload(ftp, name, data, exists):
    """Sends it under another name first, so a broken upload never replaces a working file."""
    part = name + ".part"
    ftp.storbinary(f"STOR {part}", io.BytesIO(data))
    if ftp.size(part) != len(data):
        sys.exit(f"{name} did not upload completely, the server still has the old one.")
    if exists:
        ftp.delete(name)
    ftp.rename(part, name)


def deploy_texts(ftp, folder, dry):
    """Makes the server's config texts the same as the ones in server-config/."""
    texts = sorted((ROOT / "server-config").glob("*.txt"))
    if not texts:
        return
    try:
        ftp.cwd(folder)
    except ftplib.error_perm:
        sys.exit(f"The server has no '{folder}' folder. Set FTP_CONFIG_DIR in .env.")
    on_server = [name.rsplit("/", 1)[-1] for name in ftp.nlst()]
    ftp.voidcmd("TYPE I")
    for text in texts:
        new = text.read_bytes().replace(b"\r\n", b"\n")
        old = io.BytesIO()
        if text.name in on_server:
            ftp.retrbinary(f"RETR {text.name}", old.write)
        old = old.getvalue()
        if old.replace(b"\r\n", b"\n") == new:
            print(f"{text.name} is up to date")
            continue
        print(f"{'would update' if dry else 'updating'} {text.name}")
        lines = [data.decode("utf-8", "replace").splitlines() for data in (old, new)]
        for line in difflib.unified_diff(*lines, lineterm="", n=0):
            if line[0] in "+-" and not line.startswith(("+++", "---")):
                print(f"  {line}")
        if dry:
            continue
        if old:
            backup = ROOT / "server-config" / "backup"
            backup.mkdir(exist_ok=True)
            (backup / f"{text.stem}-{time.strftime('%Y%m%d-%H%M%S')}.txt").write_bytes(old)
        upload(ftp, text.name, new, text.name in on_server)


def main():
    dry, force = "--dry-run" in sys.argv, "--force" in sys.argv
    env = settings()
    skip = {name.strip() for name in env.get("SKIP_MODS", "").split(",") if name.strip()}
    jars = newest_jars(skip)
    if not jars:
        sys.exit("There are no jars in dist.")

    ftp = connect(env)
    home = ftp.pwd()
    folder = env.get("FTP_MODS_DIR") or "mods"
    try:
        ftp.cwd(folder)
    except ftplib.error_perm:
        sys.exit(f"The server has no '{folder}' folder. Set FTP_MODS_DIR in .env.")
    on_server = [name.rsplit("/", 1)[-1] for name in ftp.nlst()]
    ftp.voidcmd("TYPE I")  # listing switches to text mode, and SIZE needs binary

    changed = 0
    for mod, jar in jars.items():
        older = [name for name in on_server
                 if name != jar.name and (match := JAR.fullmatch(name)) and match[1] == mod]
        same = jar.name in on_server and ftp.size(jar.name) == jar.stat().st_size
        if same and not older and not force:
            print(f"{jar.name} is up to date")
            continue
        changed += 1
        if not same or force:
            print(f"{'would upload' if dry else 'uploading'} {jar.name}")
            if not dry:
                upload(ftp, jar.name, jar.read_bytes(), jar.name in on_server)
        for name in older:
            print(f"{'would remove' if dry else 'removing'} {name}")
            if not dry:
                ftp.delete(name)
    ftp.cwd(home)
    # the config folder is next to the mods folder
    deploy_texts(ftp, env.get("FTP_CONFIG_DIR") or re.sub(r"[^/]+/*$", "config", folder), dry)
    ftp.quit()
    if changed and not dry:
        print("Done. Restart the Minecraft server to load the new mods.")
    elif not changed:
        print("No mods to update.")


if __name__ == "__main__":
    main()
