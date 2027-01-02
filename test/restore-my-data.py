"""Puts from_backup/<your uuid>.dat on the server. The current file is kept on the server and on this PC."""
import ftplib, importlib.util, sys, time
from pathlib import Path

UUID = "15fbd1d3-f55a-4126-9158-7370e5ca6a96"
ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("deploy", ROOT.parent / "deploy-mods.py")
deploy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(deploy)

source = ROOT / "from_backup" / f"{UUID}.dat"
if not source.exists():
    sys.exit(f"{source} is missing.")
print("You must be LOGGED OUT of the server. Anything you are carrying now will be replaced.")
if input("Type yes when you are logged out: ").strip().lower() != "yes":
    sys.exit("Nothing was changed.")

ftp = deploy.connect(deploy.settings())
name = f"{UUID}.dat"
for folder in ("default/fabric_26_3_4193739/players/data", "fabric_26_3_4193739/players/data"):
    try:
        ftp.cwd("/" + folder)
        break
    except ftplib.error_perm:
        pass
else:
    sys.exit("Could not find the players/data folder. Nothing was changed.")
ftp.voidcmd("TYPE I")

stamp = time.strftime("%Y%m%d-%H%M%S")
local = ROOT / "from_backup" / f"before-restore-{stamp}.dat"
with open(local, "wb") as f:
    ftp.retrbinary(f"RETR {name}", f.write)
print("Saved your current file to", local)
kept = f"{name}.bak-{stamp}"
with open(local, "rb") as f:
    ftp.storbinary(f"STOR {kept}", f)

data = source.read_bytes()
deploy.upload(ftp, name, data, True)
if ftp.size(name) != len(data):
    sys.exit("The size on the server is wrong. Do not join, and send this message.")
ftp.quit()
print("Done. You can join the server now.")
