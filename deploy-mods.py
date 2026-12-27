"""Uploads the newest jar of each of our mods in dist/ to the Minecraft server over FTP.

  python deploy-mods.py            upload what changed and remove the older versions on the server
  python deploy-mods.py --dry-run  only show what it would do
  python deploy-mods.py --force    upload even if the server already has the same file

The login is read from .env next to this file. Restart the server afterwards.
"""
import ftplib
import re
import sys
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


def main():
    dry, force = "--dry-run" in sys.argv, "--force" in sys.argv
    env = settings()
    skip = {name.strip() for name in env.get("SKIP_MODS", "").split(",") if name.strip()}
    jars = newest_jars(skip)
    if not jars:
        sys.exit("There are no jars in dist.")

    ftp = connect(env)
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
                part = jar.name + ".part"
                with jar.open("rb") as file:
                    ftp.storbinary(f"STOR {part}", file)
                if ftp.size(part) != jar.stat().st_size:
                    sys.exit(f"{jar.name} did not upload completely, nothing was removed for it.")
                if jar.name in on_server:
                    ftp.delete(jar.name)
                ftp.rename(part, jar.name)
        for name in older:
            print(f"{'would remove' if dry else 'removing'} {name}")
            if not dry:
                ftp.delete(name)
    ftp.quit()
    if changed and not dry:
        print("Done. Restart the Minecraft server to load the new mods.")
    elif not changed:
        print("Nothing to update.")


if __name__ == "__main__":
    main()
