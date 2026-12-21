from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
import hmac
import sqlite3
import time
import json
import os
import re
import urllib.parse
import urllib.request
import uvicorn
from servers import DEFAULT, clean_name, prefix

app = FastAPI()

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
TILES_DIR = os.path.join(BASE_DIR, "tiles")
DB_PATH = os.path.join(BASE_DIR, "coordinates.db")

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
conn.execute("PRAGMA journal_mode=WAL;")
conn.close()


@app.get("/api/tiles/{dimension}")
def list_tiles(dimension: str, server: str = DEFAULT):
    """[x, z, version] of every tile. The version changes whenever the tile is redrawn."""
    if dimension not in ("overworld", "nether", "the_end"):
        raise HTTPException(status_code=404, detail="Unknown dimension")
    folder = os.path.join(TILES_DIR, prefix(clean_name(server)), dimension)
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
    return [DEFAULT] + [
        name for name in names
        if os.path.isfile(os.path.join(TILES_DIR, name, "players.json"))
    ]


def load_players(server=DEFAULT):
    path = os.path.join(TILES_DIR, prefix(clean_name(server)), "players.json")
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
    full_path = os.path.join(TILES_DIR, path)
    if not re.fullmatch(pattern, path) or not os.path.isfile(full_path):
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


@app.post("/api/delete-map")
def delete_map(body: dict):
    if not hmac.compare_digest(str(body.get("password", "")).encode(), read_secret().encode()):
        time.sleep(1)  # slows down guessing
        raise HTTPException(status_code=403, detail="Wrong password")
    server = clean_name(body.get("server"))
    conn = sqlite3.connect(DB_PATH, timeout=15)
    with conn:
        conn.execute("INSERT OR IGNORE INTO deletions (server) VALUES (?)", (server,))
    conn.close()
    return {"status": "queued", "server": server}


@app.get("/api/coordinates.db")
def download_coordinates_db():
    return FileResponse(
        DB_PATH,
        filename="coordinates.db",
        media_type="application/octet-stream",
    )


@app.post("/api/coordinates")
async def receive_coordinates(request: Request):
    data = await request.json()
    conn = sqlite3.connect(DB_PATH, timeout=15)
    cursor = conn.cursor()
    for entry in data:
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
