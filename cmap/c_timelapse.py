"""Render four timelapses from coordinates.db: all dimensions, then each one alone.

usage: python c_timelapse.py [--db coordinates.db] [--server NAME] [--out DIR]
"""

import argparse
import datetime
import io
import json
import math
import os
import shutil
import sqlite3
import subprocess
import tempfile
import urllib.parse
import urllib.request

from PIL import Image, ImageDraw, ImageFont

VIDEO_W, VIDEO_H = 2560, 1440
FPS = 60
TARGET_DURATION_SECONDS = 60

# a head stays on the map this long (in recorded time) after its last point
ONLINE_SECONDS = 120

DIMENSIONS = ["overworld", "nether", "the_end"]
LABELS = {"overworld": "overworld", "nether": "nether", "the_end": "end"}

BG_COLOR = (255, 255, 255)
LINE_COLOR = (0, 0, 0)
ACTIVE_COLOR = (255, 0, 0)
SHADES = [210, 180, 150, 120, 90, 60, 30, 0]

HERE = os.path.dirname(os.path.abspath(__file__))
HEAD_CACHE = os.path.join(tempfile.gettempdir(), "cmap_heads")

FONT = ImageFont.load_default(size=24)
FONT_BIG = ImageFont.load_default(size=64)

CELL_W, CELL_H = VIDEO_W // 2, VIDEO_H // 2
# panels of the "all" video
CELLS = {
    "overworld": (CELL_W, 0, VIDEO_W, CELL_H),
    "nether": (0, CELL_H, CELL_W, VIDEO_H),
    "the_end": (CELL_W, CELL_H, VIDEO_W, VIDEO_H),
}


def fetch(url):
    request = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(request, timeout=10) as response:
        return response.read()


def bedrock_head(tag):
    base = "https://bedrockviewer.com"
    profile = json.loads(fetch(f"{base}/profile/{urllib.parse.quote(tag, safe='')}/json"))
    url = profile.get("avatar_url") or profile["thumbnail_url"]
    return fetch(urllib.parse.urljoin(base, url))


def load_head(name):
    """Same sources as the web map: mc-heads for Java, bedrockviewer for '.' names."""
    path = os.path.join(HEAD_CACHE, urllib.parse.quote(name, safe="") + ".png")
    try:
        if not os.path.exists(path):
            if name.startswith("."):
                data = bedrock_head(name[1:])
            else:
                data = fetch(f"https://mc-heads.net/avatar/{urllib.parse.quote(name)}/64")
            Image.open(io.BytesIO(data)).verify()
            with open(path, "wb") as f:
                f.write(data)
        return Image.open(path).convert("RGB")
    except Exception as e:
        print(f"no head for {name}: {e}")
        return Image.open(os.path.join(HERE, "images", "Player.png")).convert("RGB")


class Map:
    """One dimension drawn at the exact size it is shown, so no line is lost to resizing."""

    def __init__(self, bounds, box):
        x0, y0, x1, y1 = box
        left, top = x0 + 24, y0 + 64
        box_w, box_h = x1 - 24 - left, y1 - 56 - top
        self.bounds = bounds
        if bounds is None:
            self.image = None
            return
        min_x, max_x, min_z, max_z = bounds
        world_w, world_h = max_x - min_x + 1, max_z - min_z + 1
        self.ratio = min(box_w / world_w, box_h / world_h, 4)
        size = (max(1, math.ceil(world_w * self.ratio)), max(1, math.ceil(world_h * self.ratio)))
        self.origin = (left + (box_w - size[0]) // 2, top + (box_h - size[1]) // 2)
        self.image = Image.new("L", size, 255)
        self.pixels = self.image.load()

    def pixel(self, x, z):
        px = int((x - self.bounds[0]) * self.ratio)
        pz = int((z - self.bounds[2]) * self.ratio)
        return min(px, self.image.width - 1), min(pz, self.image.height - 1)

    def add(self, x, z):
        at = self.pixel(x, z)
        current = self.pixels[at]
        self.pixels[at] = next((s for s in SHADES if s < current), 0)


def right_text(draw, right, y, text):
    draw.text((right - draw.textlength(text, font=FONT), y), text, font=FONT, fill=LINE_COLOR)


def draw_panel(frame, draw, box, dimension, view, count, last_ts, online, heads, head_size):
    x0, y0, x1, y1 = box
    draw.rectangle(box, outline=LINE_COLOR)
    if view.image is not None:
        frame.paste(view.image, view.origin)
    draw.text((x0 + 16, y0 + 16), LABELS[dimension], font=FONT, fill=LINE_COLOR)
    stamp = datetime.datetime.fromtimestamp(last_ts).strftime("%Y-%m-%d %H:%M:%S") if last_ts else "--"
    right_text(draw, x1 - 16, y0 + 16, stamp)
    right_text(draw, x1 - 16, y1 - 40, f"{count:,} coordinates")

    for name, x, z in online:
        px, pz = view.pixel(x, z)
        left = view.origin[0] + px - head_size // 2
        top = view.origin[1] + pz - head_size // 2
        left = min(max(left, x0 + 2), x1 - head_size - 2)
        top = min(max(top, y0 + 2), y1 - head_size - 2)
        draw.rectangle((left - 1, top - 1, left + head_size, top + head_size), fill=LINE_COLOR)
        frame.paste(heads[name].resize((head_size, head_size), Image.NEAREST), (left, top))


def open_video(ffmpeg, path):
    return subprocess.Popen(
        [ffmpeg, "-y", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
         "-s", f"{VIDEO_W}x{VIDEO_H}", "-framerate", str(FPS), "-i", "-",
         "-c:v", "libx264", "-preset", "fast", "-pix_fmt", "yuv420p", path],
        stdin=subprocess.PIPE,
    )


def find_ffmpeg():
    found = shutil.which("ffmpeg")
    if found:
        return found
    import imageio_ffmpeg  # pip install imageio-ffmpeg
    return imageio_ffmpeg.get_ffmpeg_exe()


def load_rows(db_path, server):
    conn = sqlite3.connect(db_path)
    where, args = ["player_name NOT LIKE 'bot\\_%' ESCAPE '\\'"], []
    columns = [r[1] for r in conn.execute("PRAGMA table_info(coordinates_log)")]
    if "server" in columns:
        if server is None:
            latest = conn.execute(
                "SELECT server FROM coordinates_log ORDER BY timestamp DESC, id DESC LIMIT 1"
            ).fetchone()
            server = latest and latest[0]
        where.append("server = ?")
        args.append(server)
        print(f"server: {server}")
    rows = conn.execute(
        "SELECT player_name, x, z, dimension, timestamp FROM coordinates_log "
        f"WHERE {' AND '.join(where)} ORDER BY timestamp, id",
        args,
    ).fetchall()
    conn.close()
    return [r for r in rows if r[3] in DIMENSIONS]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", default="coordinates.db")
    parser.add_argument("--server", help="default: the server of the newest row")
    parser.add_argument("--out", default=".")
    options = parser.parse_args()

    rows = load_rows(options.db, options.server)
    if not rows:
        print("No rows found in coordinates_log, nothing to render.")
        return

    os.makedirs(HEAD_CACHE, exist_ok=True)
    os.makedirs(options.out, exist_ok=True)
    heads = {name: load_head(name) for name in sorted({r[0] for r in rows})}

    bounds = {}
    for _, x, z, dim, _ in rows:
        b = bounds.setdefault(dim, [x, x, z, z])
        b[0], b[1], b[2], b[3] = min(b[0], x), max(b[1], x), min(b[2], z), max(b[3], z)

    full = (0, 0, VIDEO_W, VIDEO_H)
    panel_maps = {d: Map(bounds.get(d), CELLS[d]) for d in DIMENSIONS}
    full_maps = {d: Map(bounds.get(d), full) for d in DIMENSIONS}
    counts = dict.fromkeys(DIMENSIONS, 0)
    last_ts = dict.fromkeys(DIMENSIONS)
    players = {}

    names = {"all": "timelapse_all.mp4", **{d: f"timelapse_{LABELS[d]}.mp4" for d in DIMENSIONS}}
    ffmpeg = find_ffmpeg()
    videos = {k: open_video(ffmpeg, os.path.join(options.out, v)) for k, v in names.items()}

    per_frame = max(1, math.ceil(len(rows) / (FPS * TARGET_DURATION_SECONDS)))
    for i, (name, x, z, dim, ts) in enumerate(rows):
        for view in (panel_maps[dim], full_maps[dim]):
            view.add(x, z)
        counts[dim] += 1
        last_ts[dim] = ts
        players[name] = (dim, x, z, ts)

        if (i + 1) % per_frame and i != len(rows) - 1:
            continue

        online = {d: [] for d in DIMENSIONS}
        for player, (d, px, pz, seen) in players.items():
            if ts - seen <= ONLINE_SECONDS:
                online[d].append((player, px, pz))

        combined = Image.new("RGB", (VIDEO_W, VIDEO_H), BG_COLOR)
        draw = ImageDraw.Draw(combined)
        draw.rectangle((0, 0, CELL_W, CELL_H), outline=LINE_COLOR)
        draw.text((24, 24), "CMAP - Coordinate Mapper", font=FONT_BIG, fill=LINE_COLOR)
        right_text(draw, CELL_W - 16, CELL_H - 40, f"{i + 1:,} coordinates total")
        for d in DIMENSIONS:
            draw_panel(combined, draw, CELLS[d], d, panel_maps[d], counts[d],
                       last_ts[d], online[d], heads, 16)
        draw.rectangle(CELLS[dim], outline=ACTIVE_COLOR)
        videos["all"].stdin.write(combined.tobytes())

        for d in DIMENSIONS:
            frame = Image.new("RGB", (VIDEO_W, VIDEO_H), BG_COLOR)
            draw_panel(frame, ImageDraw.Draw(frame), full, d, full_maps[d], counts[d],
                       last_ts[d], online[d], heads, 24)
            videos[d].stdin.write(frame.tobytes())

    for key, video in videos.items():
        video.stdin.close()
        if video.wait():
            raise SystemExit(f"ffmpeg failed on {names[key]}")
    print(f"Wrote {', '.join(names.values())} from {len(rows):,} rows: {counts}")


if __name__ == "__main__":
    main()
