from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.middleware.cors import CORSMiddleware
from fastapi.middleware.gzip import GZipMiddleware
from fastapi.responses import FileResponse, RedirectResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from starlette.background import BackgroundTask
import asyncio
import hashlib
import hmac
import inventory
import sqlite3
import time
import json
import os
import re
import tempfile
import threading
import urllib.parse
import urllib.request
import uvicorn
from servers import ARCHIVES, DEFAULT, LOCKED, clean_name, prefix

app = FastAPI()
app.add_middleware(GZipMiddleware, minimum_size=2000)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
TILES_DIR = os.path.join(BASE_DIR, "tiles")
ARCHIVES_DIR = os.path.join(BASE_DIR, "archives")
DB_PATH = os.path.join(BASE_DIR, "coordinates.db")


def server_folder(server):
    """Where a server's tiles and players are: the live tiles repo, or a read-only archive."""
    server = clean_name(server)
    if server in ARCHIVES:
        return os.path.join(ARCHIVES_DIR, server)
    return os.path.join(TILES_DIR, prefix(server))

conn = sqlite3.connect(DB_PATH)
conn.execute("""
    CREATE TABLE IF NOT EXISTS coordinates (
        player_name TEXT,
        x           INTEGER,
        z           INTEGER,
        dimension   TEXT,
        timestamp   INTEGER
    )
""")
conn.execute("""
    CREATE TABLE IF NOT EXISTS coordinates_log (
        id          INTEGER PRIMARY KEY AUTOINCREMENT,
        player_name TEXT,
        x           INTEGER,
        z           INTEGER,
        dimension   TEXT,
        timestamp   INTEGER
    )
""")
# Databases made before server names existed gain the column here
for table in ("coordinates", "coordinates_log"):
    if "server" not in [column[1] for column in conn.execute(f"PRAGMA table_info({table})")]:
        conn.execute(f"ALTER TABLE {table} ADD COLUMN server TEXT DEFAULT 'default'")
# Maps waiting to be deleted; runner.py does it, so deleting never collides with drawing
conn.execute("CREATE TABLE IF NOT EXISTS deletions (server TEXT PRIMARY KEY)")
# Pins on the map that open the 3D view of a base
conn.execute("""
    CREATE TABLE IF NOT EXISTS pins (
        id     INTEGER PRIMARY KEY AUTOINCREMENT,
        server TEXT,
        name   TEXT,
        x      INTEGER,
        z      INTEGER
    )
""")
# Players' /home spots, replaced as a whole each time a Minecraft server sends them
conn.execute("""
    CREATE TABLE IF NOT EXISTS homes (
        server    TEXT,
        owner     TEXT,
        name      TEXT,
        x         INTEGER,
        z         INTEGER,
        dimension TEXT
    )
""")
# Homes someone asked to delete on the page, waiting for the Minecraft server to do it
conn.execute("""
    CREATE TABLE IF NOT EXISTS home_deletions (
        id     INTEGER PRIMARY KEY AUTOINCREMENT,
        server TEXT,
        owner  TEXT,
        name   TEXT,
        x      INTEGER,
        z      INTEGER
    )
""")
conn.execute("PRAGMA journal_mode=WAL;")
conn.close()


# Passwords. Put your own in /etc/cmap-secret; the default is public. It deletes things and opens locked maps.
SECRET_FILE = "/etc/cmap-secret"
# Optional: a second one that only opens locked maps, to share with people who should not delete anything
VIEW_SECRET_FILE = "/etc/cmap-view-secret"
VIEW_COOKIE = "cmap_view"
VIEW_DAYS = 30
password_checks = threading.Semaphore(3)


def read_password(path):
    try:
        with open(path, "r", encoding="utf-8") as file:
            return file.read().strip()
    except FileNotFoundError:
        return ""


def same(given, password):
    return hmac.compare_digest(str(given).encode(), password.encode())


def refuse_password():
    time.sleep(1)  # slows down guessing
    raise HTTPException(status_code=403, detail="Wrong password")


def check_password(body, *also):
    """Stops the request unless it has the password, or one of the others given here."""
    if not password_checks.acquire(blocking=False):  # so many guesses at once do not help, or keep the site busy
        raise HTTPException(status_code=429, detail="Too many tries, wait a moment")
    try:
        accepted = [read_password(SECRET_FILE) or "qqqq", *filter(None, also)]
        if not any([same(body.get("password", ""), password) for password in accepted]):
            refuse_password()
    finally:
        password_checks.release()


def view_token(server):
    """What a browser keeps once a map is unlocked. Changing either password makes old ones useless."""
    key = hashlib.sha256(f"{read_password(SECRET_FILE)}\n{read_password(VIEW_SECRET_FILE)}".encode()).digest()
    return hmac.new(key, f"view {server}".encode(), hashlib.sha256).hexdigest()


def may_view(request, server):
    """Whether this browser has unlocked a locked map."""
    # without a password of its own, a locked map stays shut: everyone knows the default one
    return bool(read_password(SECRET_FILE)) and same(request.cookies.get(f"{VIEW_COOKIE}_{server}", ""), view_token(server))


def check_view(request, *servers):
    """Stops the request if one of these maps is locked and this browser has not unlocked it."""
    for server in map(clean_name, servers):
        if server in LOCKED and not may_view(request, server):
            raise HTTPException(status_code=401, detail="This map is locked", headers={"Cache-Control": "no-store"})


@app.post("/api/unlock")
def unlock(body: dict, request: Request, response: Response):
    server = clean_name(body.get("server"))
    if server not in LOCKED:
        return {"status": "open"}
    if not read_password(SECRET_FILE):
        raise HTTPException(status_code=409, detail="No password has been set on the server yet")
    check_password(body, read_password(VIEW_SECRET_FILE))
    response.set_cookie(f"{VIEW_COOKIE}_{server}", view_token(server), max_age=VIEW_DAYS * 86400, httponly=True, samesite="lax",
                        secure=request.headers.get("x-forwarded-proto") == "https")
    return {"status": "open"}


@app.get("/api/tiles/{dimension}")
def list_tiles(request: Request, dimension: str, server: str = DEFAULT):
    """[x, z, version] of every tile. The version changes whenever the tile is redrawn."""
    if dimension not in ("overworld", "nether", "the_end"):
        raise HTTPException(status_code=404, detail="Unknown dimension")
    check_view(request, server)
    folder = os.path.join(server_folder(server), dimension)
    try:
        entries = list(os.scandir(folder))
    except FileNotFoundError:
        return []
    tiles = []
    for entry in entries:
        match = re.fullmatch(r"tile_(-?\d+)_(-?\d+)\.png", entry.name)
        if match:
            tiles.append([int(match[1]), int(match[2]), str(entry.stat().st_mtime_ns)])
    return tiles

@app.get("/api/servers")
def list_servers(request: Request, status: bool = False):
    """The default server, plus every folder in the tiles repo that has players. With ?status=true also whether each is locked."""
    try:
        names = sorted(os.listdir(TILES_DIR))
    except FileNotFoundError:
        names = []
    live = [
        name for name in names
        if name not in ARCHIVES and os.path.isfile(os.path.join(TILES_DIR, name, "players.json"))
    ]
    archived = [
        name for name in sorted(ARCHIVES)
        if os.path.isfile(os.path.join(server_folder(name), "players.json"))
    ]
    servers = [DEFAULT] + live + archived
    if not status:
        return servers

    def status_of(name):
        if name in ARCHIVES:
            return "finished"
        if name not in LOCKED:
            return "open"
        return "unlocked" if may_view(request, name) else "locked"

    return [{"name": name, "status": status_of(name)} for name in servers]


def load_players(server=DEFAULT):
    path = os.path.join(server_folder(server), "players.json")
    try:
        with open(path, "r", encoding="utf-8") as file:
            return json.load(file)
    except Exception:
        return []

@app.get("/api/players")
def get_players(request: Request, server: str = DEFAULT):
    check_view(request, server)
    return load_players(server)

@app.get("/tiles/players.json")
def get_players_json(request: Request):
    check_view(request, DEFAULT)
    return load_players()


# Only tile images are served; the rest of the tiles folder (including .git) stays private
@app.get("/tiles/{path:path}")
def get_tile(request: Request, path: str):
    pattern = r"([a-z0-9_-]+/)?(overworld|nether|the_end)/tile_-?\d+_-?\d+\.png"
    if not re.fullmatch(pattern, path):
        raise HTTPException(status_code=404, detail="No such tile")
    server, _, rest = path.partition("/")
    server = server if path.count("/") == 2 else DEFAULT
    check_view(request, server)
    full_path = os.path.join(server_folder(server), rest) if server in ARCHIVES else os.path.join(TILES_DIR, path)
    if not os.path.isfile(full_path):
        raise HTTPException(status_code=404, detail="No such tile")
    # The page adds ?v=<version>, so a given URL never changes content
    kept_by = "private" if server in LOCKED else "public"
    return FileResponse(full_path, headers={"Cache-Control": f"{kept_by}, max-age=31536000, immutable"})


@app.get("/api/pins")
def list_pins(request: Request, server: str = DEFAULT):
    check_view(request, server)
    conn = sqlite3.connect(DB_PATH, timeout=15)
    rows = conn.execute("SELECT id, name, x, z FROM pins WHERE server = ? ORDER BY id", (clean_name(server),)).fetchall()
    conn.close()
    return [{"id": id, "name": name, "x": x, "z": z} for id, name, x, z in rows]


@app.post("/api/pins")
def add_pin(body: dict):
    check_password(body)
    name = " ".join(str(body.get("name", "")).split())[:60]
    try:
        x, z = int(body["x"]), int(body["z"])
    except (KeyError, TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Bad coordinates")
    if not name or abs(x) > 30_000_000 or abs(z) > 30_000_000:
        raise HTTPException(status_code=400, detail="Bad pin")
    server = clean_name(body.get("server"))  # archived maps can be pinned too: a pin only marks a spot
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        cursor = conn.execute("INSERT INTO pins (server, name, x, z) VALUES (?, ?, ?, ?)", (server, name, x, z))
    conn.close()
    return {"id": cursor.lastrowid, "name": name, "x": x, "z": z}


@app.post("/api/pins/delete")
def delete_pin(body: dict):
    check_password(body)
    try:
        pin_id = int(body["id"])
    except (KeyError, TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Bad pin")
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        conn.execute("DELETE FROM pins WHERE id = ? AND server = ?", (pin_id, clean_name(body.get("server"))))
    conn.close()
    return {"status": "deleted", "id": pin_id}


@app.get("/api/homes")
def list_homes(request: Request, server: str = DEFAULT, dimension: str = "overworld"):
    check_view(request, server)
    conn = sqlite3.connect(DB_PATH, timeout=15)
    rows = conn.execute(
        "SELECT owner, name, x, z FROM homes WHERE server = ? AND dimension = ?", (clean_name(server), dimension)
    ).fetchall()
    conn.close()
    return [{"owner": owner, "name": name, "x": x, "z": z} for owner, name, x, z in rows]


@app.post("/api/homes")
def receive_homes(body: dict):
    server = clean_name(body.get("server"))
    if server in ARCHIVES:
        raise HTTPException(status_code=400, detail="Archived maps take no homes")
    try:
        rows = [
            (server, str(home["owner"])[:32], str(home["name"])[:60], int(home["x"]), int(home["z"]), str(home["dimension"])[:16])
            for home in body["homes"][:5000]
        ]
    except (KeyError, TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Bad homes")
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        conn.execute("DELETE FROM homes WHERE server = ?", (server,))
        conn.executemany("INSERT INTO homes (server, owner, name, x, z, dimension) VALUES (?, ?, ?, ?, ?, ?)", rows)
    conn.close()
    return {"status": "success"}


@app.post("/api/homes/delete")
def request_home_deletion(body: dict):
    check_password(body)
    server = clean_name(body.get("server"))
    try:
        home = (server, str(body["owner"]), str(body["name"]), int(body["x"]), int(body["z"]))
    except (KeyError, TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Bad home")
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        found = conn.execute("SELECT 1 FROM homes WHERE server = ? AND owner = ? AND name = ? AND x = ? AND z = ?", home).fetchone()
        if found:
            conn.execute("INSERT INTO home_deletions (server, owner, name, x, z) VALUES (?, ?, ?, ?, ?)", home)
    conn.close()
    if not found:
        raise HTTPException(status_code=404, detail="No such home")
    return {"status": "queued"}


@app.get("/api/homes/deletions")
def list_home_deletions(server: str = DEFAULT):
    conn = sqlite3.connect(DB_PATH, timeout=15)
    rows = conn.execute("SELECT id, owner, name, x, z FROM home_deletions WHERE server = ?", (clean_name(server),)).fetchall()
    conn.close()
    return [{"id": id, "owner": owner, "name": name, "x": x, "z": z} for id, owner, name, x, z in rows]


@app.post("/api/homes/deletions/done")
def finish_home_deletions(body: dict):
    server = clean_name(body.get("server"))
    try:
        ids = [(int(id), server) for id in body["ids"]]
    except (KeyError, TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Bad ids")
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        conn.executemany("DELETE FROM home_deletions WHERE id = ? AND server = ?", ids)
    conn.close()
    return {"status": "success"}


@app.post("/api/delete-map")
def delete_map(body: dict):
    check_password(body)
    server = clean_name(body.get("server"))
    if server in ARCHIVES:
        raise HTTPException(status_code=400, detail="Archived maps cannot be deleted")
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        conn.execute("INSERT OR IGNORE INTO deletions (server) VALUES (?)", (server,))
    conn.close()
    return {"status": "queued", "server": server}


@app.get("/api/coordinates.db")
def download_coordinates_db(request: Request):
    check_view(request, *LOCKED)  # it holds every map
    # The file on disk is not a whole database while it is being written: recent
    # rows sit in the -wal file and pages change mid-send. Send a snapshot instead.
    handle, snapshot = tempfile.mkstemp(suffix=".db")
    os.close(handle)
    try:
        source = sqlite3.connect(DB_PATH, timeout=15)
        target = sqlite3.connect(snapshot)
        try:
            source.backup(target)
        finally:
            target.close()
            source.close()
    except Exception:
        os.remove(snapshot)
        raise
    return FileResponse(
        snapshot,
        filename="coordinates.db",
        media_type="application/octet-stream",
        background=BackgroundTask(os.remove, snapshot),
    )


@app.post("/api/coordinates")
async def receive_coordinates(request: Request):
    data = await request.json()
    conn = sqlite3.connect(DB_PATH, timeout=15)
    cursor = conn.cursor()
    for entry in data:
        if clean_name(entry.get("server")) in ARCHIVES:
            continue  # archived maps take no new positions
        values = (
            entry.get("player_name"),
            entry.get("x"),
            entry.get("z"),
            entry.get("dimension"),
            entry.get("timestamp"),
            clean_name(entry.get("server")),
        )
        cursor.execute(
            "INSERT INTO coordinates (player_name, x, z, dimension, timestamp, server) VALUES (?, ?, ?, ?, ?, ?)",
            values,
        )
        cursor.execute(
            "INSERT INTO coordinates_log (player_name, x, z, dimension, timestamp, server) VALUES (?, ?, ?, ?, ?, ?)",
            values,
        )
    conn.commit()
    conn.close()
    return {"status": "success"}


# (server, player) -> a queue for each open card, which gets every new inventory of that player
watchers = {}


@app.post("/api/inventory")
async def receive_inventory(request: Request):
    body = await request.body()
    if len(body) > 1_000_000:
        raise HTTPException(status_code=413, detail="Too large")
    try:
        data = json.loads(body)
    except ValueError:
        raise HTTPException(status_code=400, detail="Not JSON")
    if not isinstance(data, dict) or clean_name(data.get("server")) in ARCHIVES or not inventory.save(data):
        raise HTTPException(status_code=400, detail="Not accepted")
    server, player = clean_name(data.get("server")), data["player_name"]
    for queue in watchers.get((server, player), ()):
        queue.put_nowait(inventory.load(server, player))
    return {"status": "success"}


@app.get("/api/inventory/live")
async def live_inventory(request: Request, player: str, server: str = DEFAULT):
    """A player's inventory now, and again each time the mod sends a new one (server-sent events)."""
    check_view(request, server)
    server = clean_name(server)
    if not inventory.path_of(server, player):
        raise HTTPException(status_code=404, detail="No such player")

    async def events():
        queue = asyncio.Queue()
        watchers.setdefault((server, player), set()).add(queue)
        try:
            snapshot = inventory.load(server, player)
            end = time.monotonic() + 600  # the browser connects again by itself
            while time.monotonic() < end:
                yield f"data: {json.dumps(snapshot)}\n\n" if snapshot else ": nothing new\n\n"
                try:
                    snapshot = await asyncio.wait_for(queue.get(), 20)
                except asyncio.TimeoutError:
                    snapshot = None  # the line above keeps the connection open
        finally:
            watchers[(server, player)].discard(queue)
            if not watchers[(server, player)]:
                del watchers[(server, player)]

    # "identity": compressing would hold events back
    return StreamingResponse(events(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-store", "Content-Encoding": "identity"})


@app.get("/api/inventory")
def get_inventory(request: Request, player: str, server: str = DEFAULT):
    check_view(request, server)
    snapshot = inventory.load(server, player)
    if not snapshot:
        raise HTTPException(status_code=404, detail="No snapshot")
    return snapshot


@app.get("/api/playtimes")
def get_playtimes(request: Request, server: str = DEFAULT):
    """Seconds played by each player whose statistics the mod has sent."""
    check_view(request, server)
    return {name: ticks // 20 for name, ticks in inventory.play_ticks(server).copy().items()}


def open_url(url):
    request = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    return urllib.request.urlopen(request, timeout=10)


@app.get("/api/playerHeads")
def get_player_head(tag: str):
    base = "https://bedrockviewer.com"
    try:
        with open_url(f"{base}/profile/{urllib.parse.quote(tag, safe='')}/json") as response:
            profile = json.load(response)
    except Exception:
        raise HTTPException(status_code=404, detail="Profile not found")

    for key in ("avatar_url", "thumbnail_url"):
        if not profile.get(key):
            continue
        image_url = urllib.parse.urljoin(base, profile[key])
        try:
            with open_url(image_url):
                return {"url": image_url}
        except Exception:
            continue

    raise HTTPException(status_code=502, detail="No usable avatar image")


@app.middleware("http")
async def always_check_page_files(request: Request, call_next):
    response = await call_next(request)
    # Without this, browsers keep using the old page after an update
    if request.url.path in ("/", "/main.js", "/styles.css"):
        response.headers["Cache-Control"] = "no-cache"
    return response

# Web page. Files are listed one by one so the database and source stay private.
app.mount("/images", StaticFiles(directory=os.path.join(BASE_DIR, "images")), name="images")


# Item pictures made by get_textures.py
app.mount("/textures", StaticFiles(directory=os.path.join(BASE_DIR, "textures"), check_dir=False), name="textures")


# The STIER v1 recap: the page is in ../recap, its data is uploaded with the player cards
RECAP_PAGE = os.path.join(BASE_DIR, "..", "recap", "index.html")
RECAP_DATA = os.path.join(inventory.FOLDER, "stier-v1", "recap-data.js")
app.mount("/recap/textures", StaticFiles(directory=os.path.join(BASE_DIR, "textures"), check_dir=False), name="recap-textures")


@app.get("/recap")
def recap_redirect():
    return RedirectResponse("/recap/")  # the slash makes the page's relative links work


@app.get("/recap/")
def recap_page():
    return FileResponse(RECAP_PAGE, headers={"Cache-Control": "no-cache"})


@app.get("/recap/data.js")
def recap_data():
    if not os.path.isfile(RECAP_DATA):
        raise HTTPException(status_code=404, detail="Recap data not uploaded")
    return FileResponse(RECAP_DATA, media_type="text/javascript", headers={"Cache-Control": "no-cache"})


# The STIER v1 builds in 3D: a BlueMap web folder, uploaded like the recap data
VIEW_3D_DIR = os.path.join(BASE_DIR, "view3d")


@app.get("/3d")
def view_3d_redirect():
    return RedirectResponse("/3d/")


@app.get("/3d/{path:path}")
def view_3d(path: str):
    full_path = os.path.realpath(os.path.join(VIEW_3D_DIR, path or "index.html"))
    if not full_path.startswith(os.path.realpath(VIEW_3D_DIR) + os.sep):
        raise HTTPException(status_code=404)
    if os.path.isfile(full_path):
        return FileResponse(full_path)
    # BlueMap stores its map data gzipped and expects the server to say so
    if os.path.isfile(full_path + ".gz"):
        media_type = "application/json" if path.endswith(".json") else "application/octet-stream"
        return FileResponse(full_path + ".gz", media_type=media_type, headers={"Content-Encoding": "gzip"})
    raise HTTPException(status_code=404)


@app.get("/")
def index():
    return FileResponse(os.path.join(BASE_DIR, "index.html"))


@app.get("/main.js")
def main_js():
    return FileResponse(os.path.join(BASE_DIR, "main.js"))


@app.get("/styles.css")
def styles_css():
    return FileResponse(os.path.join(BASE_DIR, "styles.css"))


@app.get("/favicon.ico")
def favicon():
    return FileResponse(os.path.join(BASE_DIR, "favicon.ico"))


if __name__ == "__main__":
    # Only reachable from this machine; Caddy is the public front (see setup.sh)
    # Open cards keep a connection, which a restart would otherwise wait for
    uvicorn.run(app, host="127.0.0.1", port=5000, timeout_graceful_shutdown=2)
