import subprocess
from fastapi import FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
import sqlite3
import json
import os
import re
import urllib.parse
import urllib.request
import uvicorn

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
PLAYERS_JSON_PATH = os.path.join(BASE_DIR, "tiles", "players.json")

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
conn.execute("PRAGMA journal_mode=WAL;")
conn.close()


@app.get("/api/sha")
def get_sha():
    try:
        result = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd="./tiles", text=True
        )
        return {"sha": result.strip()}
    except Exception:
        return {"sha": "main"}


@app.get("/api/tiles/{dimension}")
def list_tiles(dimension: str):
    """[x, z] of every tile that exists, so the zoomed-out page only requests those."""
    if dimension not in ("overworld", "nether", "the_end"):
        raise HTTPException(status_code=404, detail="Unknown dimension")
    try:
        names = os.listdir(os.path.join(TILES_DIR, dimension))
    except FileNotFoundError:
        return []
    matches = (re.fullmatch(r"tile_(-?\d+)_(-?\d+)\.png", name) for name in names)
    return [[int(m[1]), int(m[2])] for m in matches if m]


@app.get("/api/config")
def get_config():
    """Which GitHub repo the page loads tiles from, read from the tiles clone."""
    url = subprocess.check_output(
        ["git", "remote", "get-url", "origin"], cwd=TILES_DIR, text=True
    ).strip()
    owner, repo = url.removesuffix(".git").replace(":", "/").split("/")[-2:]
    return {"user": owner, "repo": repo}


def load_committed_players():
    try:
        result = subprocess.check_output(
            ["git", "show", "HEAD:players.json"], cwd=TILES_DIR, text=True
        )
        return json.loads(result)
    except Exception:
        try:
            with open(PLAYERS_JSON_PATH, "r", encoding="utf-8") as file:
                return json.load(file)
        except Exception:
            return []


@app.get("/api/players")
def get_players():
    return load_committed_players()

@app.get("/tiles/players.json")
def get_players_json():
    return load_committed_players()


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
        )
        cursor.execute(
            "INSERT INTO coordinates (player_name, x, z, dimension, timestamp) VALUES (?, ?, ?, ?, ?)",
            values,
        )
        cursor.execute(
            "INSERT INTO coordinates_log (player_name, x, z, dimension, timestamp) VALUES (?, ?, ?, ?, ?)",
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
