import csv
import sqlite3
import math
import os
import subprocess
import json
import time
from PIL import Image
from servers import clean_name, prefix

DB_PATH = "coordinates.db"
TILE_SIZE = 512

# 16 shades, from lightest gray (210) down to pure black (0) in steps of 14
HEATMAP_SCALES = [(v, v, v, 255) for v in range(210, -1, -14)]


def get_darker_color(current_rgba):
    if current_rgba[3] == 0:
        return HEATMAP_SCALES[0]
    # First shade darker than the current one, so tiles drawn with other shades still work
    return next((s for s in HEATMAP_SCALES if s[0] < current_rgba[0]), HEATMAP_SCALES[-1])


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
    """Draws one server's rows. Returns the paths changed, relative to tiles/."""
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
    changed = {f"{root}players.json"}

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
        changed.add(git_path)

    for git_path, img in opened_tiles.items():
        os.makedirs(os.path.dirname(f"tiles/{git_path}"), exist_ok=True)
        img.save(f"tiles/{git_path}.tmp", "PNG")
        os.replace(f"tiles/{git_path}.tmp", f"tiles/{git_path}")

    os.makedirs(os.path.dirname(players_path), exist_ok=True)
    with open(f"{players_path}.tmp", "w") as f:
        json.dump(list(player_data.values()), f, indent=4)
    os.replace(f"{players_path}.tmp", players_path)

    changed.update(append_coordinate_logs(rows, root))
    return changed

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

    git_updated_tiles = set()
    for server, server_rows in by_server.items():
        git_updated_tiles.update(draw_server(server, server_rows))
    mapped_row_ids = [row[0] for row in rows]
    cursor.execute(
        f"DELETE FROM coordinates WHERE rowid IN ({','.join(map(str, mapped_row_ids))})"
    )
    conn.commit()
    conn.close()

    try:
        tiles_dir = os.path.abspath("tiles")
        for path in git_updated_tiles:
            subprocess.run(["git", "add", path], cwd=tiles_dir, check=True)

        commit_res = subprocess.run(
            ["git", "commit", "--amend", "-m", "update map tiles"],
            cwd=tiles_dir,
            capture_output=True,
            text=True,
        )

        if commit_res.returncode != 0:
            subprocess.run(
                ["git", "commit", "-m", "update map tiles"],
                cwd=tiles_dir,
                check=True,
            )

        subprocess.run(
            ["git", "push", "-f", "origin", "main"], cwd=tiles_dir, check=True
        )

    except subprocess.CalledProcessError as e:
        print(f"Git routine failed: {e}")


if __name__ == "__main__":
    update_heatmap_tiles()
