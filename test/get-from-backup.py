"""Pulls one player's files out of a huge backup zip on the server, without downloading the whole zip.
It logs in over FTP with the same .env as deploy-mods.py and changes nothing on the server."""
import contextlib, ftplib, importlib.util, io, os, sys, zipfile
from pathlib import Path

UUID = "15fbd1d3-f55a-4126-9158-7370e5ca6a96"
ROOT = Path(__file__).resolve().parent

spec = importlib.util.spec_from_file_location("deploy", ROOT.parent / "deploy-mods.py")
deploy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(deploy)


def find_zips(ftp, folder, depth=0):
    try:
        entries = list(ftp.mlsd(folder))
    except ftplib.error_perm:
        entries = []
        lines = []
        try:
            ftp.retrlines(f"LIST {folder}", lines.append)
        except ftplib.error_perm:
            return
        for line in lines:  # unix style listing
            parts = line.split(maxsplit=8)
            if len(parts) == 9:
                entries.append((parts[8], {"type": "dir" if line[0] == "d" else "file",
                                           "size": parts[4], "modify": " ".join(parts[5:8])}))
    for name, info in entries:
        if name in (".", ".."):
            continue
        path = folder.rstrip("/") + "/" + name
        if info.get("type") == "dir":
            if depth < 2 or "backup" in path.lower():
                if depth < 4:
                    yield from find_zips(ftp, path, depth + 1)
        elif name.lower().endswith(".zip") and int(info.get("size", 0)) > 50_000_000:
            yield path, int(info["size"]), info.get("modify", "")


class Remote(io.RawIOBase):
    def __init__(self, env, path, size):
        self.env, self.path, self.size, self.pos, self.got = env, path, size, 0, 0

    def readable(self): return True
    def seekable(self): return True
    def tell(self): return self.pos

    def seek(self, n, whence=0):
        self.pos = n + (0, self.pos, self.size)[whence]
        return self.pos

    def readinto(self, buf):
        want = min(len(buf), self.size - self.pos)
        if want <= 0:
            return 0
        with contextlib.redirect_stdout(io.StringIO()):  # no repeated FTP notes
            ftp = deploy.connect(self.env)
        ftp.voidcmd("TYPE I")
        data = bytearray()
        with ftp.transfercmd(f"RETR {self.path}", rest=self.pos) as conn:
            while len(data) < want:
                chunk = conn.recv(min(65536, want - len(data)))
                if not chunk:
                    break
                data += chunk
        ftp.close()  # the rest of the file is never sent
        if not data:
            sys.exit("The server stopped sending the backup.")
        buf[:len(data)] = data
        self.pos += len(data)
        self.got += len(data)
        print(f"\r  read {self.got / 1e6:.1f} MB", end="", flush=True)
        return len(data)


def main():
    env = deploy.settings()
    ftp = deploy.connect(env)
    print("Looking for backup zips on the server...")
    zips = sorted(find_zips(ftp, ftp.pwd()), key=lambda z: z[2])
    ftp.close()
    if not zips:
        sys.exit("No backup zip found over FTP. Send a screenshot of where you see the 25 GB zip.")
    for number, (path, size, modified) in enumerate(zips, 1):
        when = f"{modified[:4]}-{modified[4:6]}-{modified[6:8]} {modified[8:10]}:{modified[10:12]} UTC" \
            if modified[:14].isdigit() else modified
        print(f"  {number}. {path}   {size / 1e9:.1f} GB   {when}")
    choice = input("Which number? (pick one from before you died) ").strip()
    if not (choice.isdigit() and 1 <= int(choice) <= len(zips)):
        sys.exit("That is not in the list.")
    path, size, _ = zips[int(choice) - 1]

    remote = Remote(env, path, size)
    try:
        z = zipfile.ZipFile(io.BufferedReader(remote, 4 << 20))
        hits = [i for i in z.infolist() if UUID in i.filename and "data/" in i.filename
                and i.filename.endswith((".dat", ".dat_old"))]
        if not hits:
            sys.exit("\nYour player file is not in that backup.")
        out = ROOT / "from_backup"
        out.mkdir(exist_ok=True)
        print()
        for i in hits:
            target = out / os.path.basename(i.filename)
            target.write_bytes(z.read(i))
            print("\nSaved", target, "(file dated %04d-%02d-%02d %02d:%02d)" % i.date_time[:5])
    except zipfile.BadZipFile:
        sys.exit("\nThat zip is broken or still being made. Try another one.")
    except ftplib.error_perm as error:
        sys.exit(f"\nThe server refused to send part of the file: {error}")


if __name__ == "__main__":
    main()
