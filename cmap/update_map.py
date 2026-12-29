import csv
import sqlite3
import math
import os
import shutil
import inventory
import subprocess
import json
import time
import world
from PIL import Image
from servers import DEFAULT, clean_name, prefix

DB_PATH = "coordinates.db"
TILE_SIZE = 512

# 16 shades from light gray (235) to black (0). The curve keeps early visits light and darkens faster near the end.
HEATMAP_SCALES = [(v, v, v, 255) for v in (round(235 * (1 - (i / 15) ** 1.6)) for i in range(16))]


def get_darker_color(current_rgba):
    if current_rgba[3] == 0:
        return HEATMAP_SCALES[0]
    # First shade darker than the current one, so tiles drawn with other shades still work
    return next((s for s in HEATMAP_SCALES if s[0] < current_rgba[0]), current_rgba)


def append_coordinate_logs(rows, root):
    """Appends positions to tiles/<root>logs/<dimension>/<UTC date>.csv. Returns the repo paths changed."""
    grouped = {}
    for _, player_name, x, z, dimension, timestamp in rows:
        day = time.strftime("%Y-%m-%d", time.gmtime(timestamp or 0))
        grouped.setdefault((dimension, day), []).append((timestamp, player_name, x, z))

    paths = []
    for (dimension, day), entries in grouped.items():
        path = f"{root}logs/{dimension}/{day}.csv"
        full_path = f"tiles/{path}"
        os.makedirs(os.path.dirname(full_path), exist_ok=True)
        is_new = not os.path.exists(full_path)
        with open(full_path, "a", newline="", encoding="utf-8") as f:
            writer = csv.writer(f, lineterminator="\n")
            if is_new:
                writer.writerow(("timestamp", "player_name", "x", "z"))
            writer.writerows(entries)
        paths.append(path)
    return paths


def draw_server(server, rows):
    """Draws one server's rows into tiles/."""
    root = prefix(server)
    players_path = f"tiles/{root}players.json"

    player_data = {}
    if os.path.exists(players_path):
        try:
            with open(players_path, "r") as f:
                for p in json.load(f):
                    player_data[p["player_name"]] = p
        except json.JSONDecodeError:
            pass

    opened_tiles = {}

    for _, player_name, x, z, dimension, timestamp in rows:
        tile_x = math.floor(x / TILE_SIZE)
        tile_z = math.floor(z / TILE_SIZE)
        git_path = f"{root}{dimension}/tile_{tile_x}_{tile_z}.png"

        if git_path not in opened_tiles:
            if os.path.exists(f"tiles/{git_path}"):
                opened_tiles[git_path] = Image.open(f"tiles/{git_path}").convert("RGBA")
            else:
                opened_tiles[git_path] = Image.new(
                    "RGBA", (TILE_SIZE, TILE_SIZE), (0, 0, 0, 0)
                )

        img = opened_tiles[git_path]
        pixel = (x % TILE_SIZE, z % TILE_SIZE)
        img.putpixel(pixel, get_darker_color(img.getpixel(pixel)))

        existing = player_data.get(player_name, {})
        player_data[player_name] = {
            "player_name": player_name,
            "x": x,
            "z": z,
            "dimension": dimension,
            "last_seen": max(timestamp or 0, existing.get("last_seen", 0)),
        }

    for git_path, img in opened_tiles.items():
        os.makedirs(os.path.dirname(f"tiles/{git_path}"), exist_ok=True)
        img.save(f"tiles/{git_path}.tmp", "PNG")
        os.replace(f"tiles/{git_path}.tmp", f"tiles/{git_path}")

    os.makedirs(os.path.dirname(players_path), exist_ok=True)
    with open(f"{players_path}.tmp", "w") as f:
        json.dump(list(player_data.values()), f, indent=4)
    os.replace(f"{players_path}.tmp", players_path)

    append_coordinate_logs(rows, root)

def delete_map(server):
    """Removes a server's tiles, players and CSV logs. coordinates_log in the database is kept."""
    root = os.path.join("tiles", prefix(server))
    if server != DEFAULT:
        shutil.rmtree(root, ignore_errors=True)
        return
    # The default map shares the top folder with .git and other servers, so remove only its own parts
    for name in ("overworld", "nether", "the_end", "logs"):
        shutil.rmtree(os.path.join(root, name), ignore_errors=True)
    if os.path.exists(os.path.join(root, "players.json")):
        os.remove(os.path.join(root, "players.json"))


def process_deletions(conn):
    try:
        servers = [row[0] for row in conn.execute("SELECT server FROM deletions")]
    except sqlite3.OperationalError:
        return  # app.py has not created the table yet
    for server in map(clean_name, servers):
        delete_map(server)
        inventory.delete(server)
        world.delete(server)
        with conn:
            # drop positions not drawn yet, so they do not bring the map back
            conn.execute("DELETE FROM coordinates WHERE server = ?", (server,))
            conn.execute("DELETE FROM deletions WHERE server = ?", (server,))
        print(f"Deleted map: {server}")


def update_heatmap_tiles():
    conn = sqlite3.connect(DB_PATH, timeout=15)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    cursor = conn.cursor()

    cursor.execute(
        "SELECT name FROM sqlite_master WHERE type='table' AND name='coordinates'"
    )
    if not cursor.fetchone():
        conn.close()
        return

    process_deletions(conn)

    cursor.execute(
        "SELECT rowid, player_name, x, z, dimension, timestamp, server FROM coordinates"
    )
    rows = cursor.fetchall()

    if not rows:
        conn.close()
        return

    by_server = {}
    for row in rows:
        by_server.setdefault(clean_name(row[6]), []).append(row[:6])

    for server, server_rows in by_server.items():
        draw_server(server, server_rows)
    mapped_row_ids = [row[0] for row in rows]
    cursor.execute(
        f"DELETE FROM coordinates WHERE rowid IN ({','.join(map(str, mapped_row_ids))})"
    )
    conn.commit()
    conn.close()


def git(*args, check=True):
    return subprocess.run(
        ["git", *args], cwd="tiles", check=check, capture_output=True, text=True
    )


def push_tiles():
    """Backs up the tiles folder to GitHub. Kept separate from drawing so it never delays the map."""
    try:
        if git("status", "--porcelain", "--", ".", ":!*.tmp").stdout:
            git("add", "-A", "--", ".", ":!*.tmp")
            if git("commit", "--amend", "--allow-empty", "-m", "update map tiles", check=False).returncode:
                git("commit", "-m", "update map tiles")
        head = git("rev-parse", "HEAD").stdout
        pushed = git("rev-parse", "-q", "--verify", "origin/main", check=False).stdout
        if head != pushed:  # also retries an earlier push that failed
            git("push", "-f", "origin", "main")
    except subprocess.CalledProcessError as e:
        print(f"Git routine failed: {e.stderr or e}")


def prune_tiles():
    """Deletes the replaced versions of the tiles that git keeps after each amended commit."""
    try:
        # git's own cleanup repacks everything, which runs out of memory on a small server
        git("config", "gc.auto", "0")
        git("config", "core.logAllRefUpdates", "false")
        git("reflog", "expire", "--expire=now", "--all")
        git("prune", "--expire=now")
    except subprocess.CalledProcessError as e:
        print(f"Git cleanup failed: {e.stderr or e}")


if __name__ == "__main__":
    update_heatmap_tiles()
    push_tiles()
