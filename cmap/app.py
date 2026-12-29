from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.middleware.gzip import GZipMiddleware
from fastapi.responses import FileResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from starlette.background import BackgroundTask
import hmac
import inventory
import sqlite3
import time
import json
import os
import re
import tempfile
import urllib.parse
import urllib.request
import uvicorn
import world
from servers import ARCHIVES, DEFAULT, clean_name, prefix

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


@app.get("/api/tiles/{dimension}")
def list_tiles(dimension: str, server: str = DEFAULT):
    """[x, z, version] of every tile. The version changes whenever the tile is redrawn."""
    if dimension not in ("overworld", "nether", "the_end"):
        raise HTTPException(status_code=404, detail="Unknown dimension")
    return tiles_in(os.path.join(server_folder(server), dimension))


@app.get("/api/world/{dimension}")
def list_world_tiles(dimension: str, server: str = DEFAULT):
    """Like list_tiles, for the top-down world view."""
    if dimension not in world.DIMENSIONS:
        raise HTTPException(status_code=404, detail="Unknown dimension")
    return tiles_in(os.path.join(world.folder(server), dimension))


@app.post("/api/world")
def receive_world(data: dict):
    try:
        world.save(data)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    return {"ok": True}


@app.get("/world/{path:path}")
def get_world_tile(path: str):
    full_path = world.tile_path(path)
    if not full_path or not os.path.isfile(full_path):
        raise HTTPException(status_code=404, detail="No such tile")
    return FileResponse(full_path, headers={"Cache-Control": "public, max-age=31536000, immutable"})


def tiles_in(folder):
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
def list_servers():
    """The default server, plus every folder in the tiles repo that has players."""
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
    return [DEFAULT] + live + archived


def load_players(server=DEFAULT):
    path = os.path.join(server_folder(server), "players.json")
    try:
        with open(path, "r", encoding="utf-8") as file:
            return json.load(file)
    except Exception:
        return []

@app.get("/api/players")
def get_players(server: str = DEFAULT):
    return load_players(server)

@app.get("/tiles/players.json")
def get_players_json():
    return load_players()


# Only tile images are served; the rest of the tiles folder (including .git) stays private
@app.get("/tiles/{path:path}")
def get_tile(path: str):
    pattern = r"([a-z0-9_-]+/)?(overworld|nether|the_end)/tile_-?\d+_-?\d+\.png"
    if not re.fullmatch(pattern, path):
        raise HTTPException(status_code=404, detail="No such tile")
    server, _, rest = path.partition("/")
    full_path = os.path.join(server_folder(server), rest) if server in ARCHIVES else os.path.join(TILES_DIR, path)
    if not os.path.isfile(full_path):
        raise HTTPException(status_code=404, detail="No such tile")
    # The page adds ?v=<version>, so a given URL never changes content
    return FileResponse(full_path, headers={"Cache-Control": "public, max-age=31536000, immutable"})


# Password for deleting a map. Put your own in /etc/cmap-secret; the default is public.
SECRET_FILE = "/etc/cmap-secret"


def read_secret():
    try:
        with open(SECRET_FILE, "r", encoding="utf-8") as file:
            return file.read().strip() or "qqqq"
    except FileNotFoundError:
        return "qqqq"


def check_password(body):
    if not hmac.compare_digest(str(body.get("password", "")).encode(), read_secret().encode()):
        time.sleep(1)  # slows down guessing
        raise HTTPException(status_code=403, detail="Wrong password")


@app.get("/api/pins")
def list_pins(server: str = DEFAULT):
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
def list_homes(server: str = DEFAULT, dimension: str = "overworld"):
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
def download_coordinates_db():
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
    return {"status": "success"}


@app.get("/api/inventory")
def get_inventory(player: str, server: str = DEFAULT):
    snapshot = inventory.load(server, player)
    if not snapshot:
        raise HTTPException(status_code=404, detail="No snapshot")
    return snapshot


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
    uvicorn.run(app, host="127.0.0.1", port=5000)
