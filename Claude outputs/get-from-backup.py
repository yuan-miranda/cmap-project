"""Pull one player's files out of a huge remote zip without downloading it all.
Usage: python get-from-backup.py   (then paste the backup download link)"""
import io, os, re, sys, time, zipfile, urllib.request

UUID = "15fbd1d3-f55a-4126-9158-7370e5ca6a96"


class Remote(io.RawIOBase):
    def __init__(self, url):
        self.url, self.pos = url, 0
        with self._get(0, 0) as r:
            if r.status != 206:
                sys.exit("This link does not allow partial downloads, so this script cannot be used.")
            self.size = int(re.search(r"/(\d+)", r.headers["Content-Range"]).group(1))

    def _get(self, a, b):
        req = urllib.request.Request(self.url, headers={"Range": f"bytes={a}-{b}", "User-Agent": "Mozilla/5.0"})
        return urllib.request.urlopen(req, timeout=60)

    def readable(self): return True
    def seekable(self): return True
    def tell(self): return self.pos

    def seek(self, n, whence=0):
        self.pos = n + (0, self.pos, self.size)[whence]
        return self.pos

    def readinto(self, buf):
        if self.pos >= self.size:
            return 0
        with self._get(self.pos, min(self.pos + len(buf), self.size) - 1) as r:
            data = r.read()
        buf[:len(data)] = data
        self.pos += len(data)
        return len(data)


url = input("Paste the backup download link: ").strip().strip('"')
remote = Remote(url)
print(f"Backup is {remote.size / 1e9:.1f} GB. Reading its file list...")
try:
    z = zipfile.ZipFile(io.BufferedReader(remote, 1 << 20))
except zipfile.BadZipFile:
    sys.exit("The link did not give a zip file.")
hits = [i for i in z.infolist() if UUID in i.filename and "data/" in i.filename
        and i.filename.endswith((".dat", ".dat_old"))]
if not hits:
    sys.exit("Your player file is not in this backup.")
os.makedirs("from_backup", exist_ok=True)
for i in hits:
    out = os.path.join("from_backup", os.path.basename(i.filename))
    with open(out, "wb") as f:
        f.write(z.read(i))
    print("Saved", out, "(file dated %04d-%02d-%02d %02d:%02d)" % i.date_time[:5])
