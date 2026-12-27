"""Render four timelapses from coordinates.db: all dimensions, then each one alone.

A dimension's own video starts at its first coordinate and counts only its own.

usage: python c_timelapse.py [--db coordinates.db] [--server NAME] [--out DIR]
"""

import argparse
import datetime
import io
import json
import math
import multiprocessing
import os
import shutil
import sqlite3
import subprocess
import tempfile
import urllib.parse
import urllib.request

import numpy as np
from PIL import Image, ImageDraw, ImageFont

SCALE = 2  # 1 = 1080p, 2 = 4K; text, heads and margins grow with it
VIDEO_W, VIDEO_H = 1920 * SCALE, 1080 * SCALE
FPS = 30
TARGET_DURATION_SECONDS = 30

# the view starts at least this many blocks wide, then widens as players explore
MIN_SPAN = 256
# the view starts widening this many frames before a new place is reached
ZOOM_FRAMES = 3 * FPS
MAX_ZOOM = 2 * SCALE  # pixels per block

# The view leaves out a separate area holding less than this share of the
# dimension's visited blocks, if fitting it in would widen the view this much.
FAR_SHARE = 0.05
FAR_WIDEN = 1.25
AREA_CELL = 256  # visited cells of this many blocks that touch form one area

# two positions of a player are joined by a line if they are this close; further
# apart means a teleport, portal or relog
JOIN_BLOCKS = 64
JOIN_SECONDS = 10

# a head stays on the map this long (in recorded time) after its last point
ONLINE_SECONDS = 120

DIMENSIONS = ["overworld", "nether", "the_end"]
LABELS = {"overworld": "overworld", "nether": "nether", "the_end": "end"}

BG_COLOR = (255, 255, 255)
LINE_COLOR = (0, 0, 0)
ACTIVE_COLOR = (255, 0, 0)

HERE = os.path.dirname(os.path.abspath(__file__))
HEAD_CACHE = os.path.join(tempfile.gettempdir(), "cmap_heads")

FONT = ImageFont.load_default(size=24 * SCALE)
FONT_BIG = ImageFont.load_default(size=64 * SCALE)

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
    """One dimension's visited blocks, drawn to fit whatever area the view covers."""

    def __init__(self):
        self.blocks = set()
        self.x = np.zeros(1024, np.int64)
        self.z = np.zeros(1024, np.int64)
        self.last = {}  # player -> (x, z, time)

    def add(self, name, x, z, ts):
        previous = self.last.get(name)
        self.last[name] = (x, z, ts)
        steps = 0
        if previous and ts - previous[2] <= JOIN_SECONDS:
            px, pz, _ = previous
            distance = max(abs(x - px), abs(z - pz))
            if 1 < distance <= JOIN_BLOCKS:
                steps = distance
        for step in range(1, steps):
            self.mark(px + round((x - px) * step / steps), pz + round((z - pz) * step / steps))
        self.mark(x, z)

    def mark(self, x, z):
        if (x, z) in self.blocks:
            return
        n = len(self.blocks)
        if n == len(self.x):
            self.x = np.concatenate([self.x, self.x])
            self.z = np.concatenate([self.z, self.z])
        self.blocks.add((x, z))
        self.x[n], self.z[n] = x, z

    def render(self, bounds, box):
        """Return the image, where to paste it, and a block -> frame position function."""
        x0, y0, x1, y1 = box
        left, top = x0 + 24 * SCALE, y0 + 64 * SCALE
        box_w, box_h = x1 - 24 * SCALE - left, y1 - 56 * SCALE - top
        min_x, max_x, min_z, max_z = bounds
        ratio = min(box_w / (max_x - min_x), box_h / (max_z - min_z), MAX_ZOOM)
        # block position of the box's top left corner, keeping the view centred
        origin_x = (min_x + max_x) / 2 - box_w / ratio / 2
        origin_z = (min_z + max_z) / 2 - box_h / ratio / 2

        n = len(self.blocks)
        px = ((self.x[:n] - origin_x) * ratio).astype(np.int64)
        pz = ((self.z[:n] - origin_z) * ratio).astype(np.int64)
        inside = (px >= 0) & (px < box_w) & (pz >= 0) & (pz < box_h)
        # solid black wherever anyone has been
        pixels = np.full(box_w * box_h, 255, np.uint8)
        at = pz[inside] * box_w + px[inside]
        pixels[at] = 0
        if ratio > 1:  # zoomed in: a block is more than one pixel, so widen the line
            size = math.ceil(ratio)
            for offset in [dz * box_w + dx for dz in range(size) for dx in range(size)]:
                pixels[np.minimum(at + offset, box_w * box_h - 1)] = 0

        def position(x, z):
            return left + int((x - origin_x) * ratio), top + int((z - origin_z) * ratio)

        return Image.fromarray(pixels.reshape(box_h, box_w)), (left, top), position


def far_cells(blocks):
    """Cells of the small, far away areas that the view should not widen for."""
    cells = {}
    for x, z in blocks:
        cells.setdefault((x // AREA_CELL, z // AREA_CELL), []).append((x, z))
    areas, left = [], set(cells)
    while left:
        stack, area = [left.pop()], []
        while stack:
            cx, cz = stack.pop()
            area.append((cx, cz))
            for near in [(cx + dx, cz + dz) for dx in (-1, 0, 1) for dz in (-1, 0, 1)]:
                if near in left:
                    left.remove(near)
                    stack.append(near)
        xs, zs = zip(*(block for cell in area for block in cells[cell]))
        areas.append((len(xs), (min(xs), max(xs), min(zs), max(zs)), area))
    areas.sort(key=lambda a: a[0], reverse=True)

    def width(b):
        return max(b[1] - b[0], (b[3] - b[2]) * VIDEO_W / VIDEO_H, MIN_SPAN)

    ignored, view = set(), None
    for size, b, area in areas:
        wider = b if view is None else (
            min(view[0], b[0]), max(view[1], b[1]), min(view[2], b[2]), max(view[3], b[3]))
        if view and size < FAR_SHARE * len(blocks) and width(wider) > FAR_WIDEN * width(view):
            ignored.update(area)
        else:
            view = wider
    return ignored


def camera_path(rows, per_frame):
    """For each frame and dimension, the block bounds (min x, max x, min z, max z) to show."""
    frames = math.ceil(len(rows) / per_frame)
    paths = {}
    for d in DIMENSIONS:
        far = far_cells({(x, z) for _, x, z, dim, _ in rows if dim == d})
        bounds = None
        targets = np.zeros((frames, 4))
        first = None
        for i, (_, x, z, dim, _) in enumerate(rows):
            if dim == d and (x // AREA_CELL, z // AREA_CELL) not in far:
                if bounds is None:
                    bounds = [x, x, z, z]
                    first = i // per_frame
                bounds = [min(bounds[0], x), max(bounds[1], x), min(bounds[2], z), max(bounds[3], z)]
            if bounds and ((i + 1) % per_frame == 0 or i == len(rows) - 1):
                targets[i // per_frame] = bounds
        if first is None:
            paths[d] = np.tile([-MIN_SPAN / 2, MIN_SPAN / 2] * 2, (frames, 1))
            continue
        targets[:first] = targets[first]
        for low, high in ((0, 1), (2, 3)):
            span = targets[:, high] - targets[:, low]
            extra = np.maximum(MIN_SPAN - span, 0) / 2 + span * 0.02
            targets[:, low] -= extra
            targets[:, high] += extra
        # Average over the coming frames: the view only ever grows, so this eases
        # each jump in while never being narrower than what is already drawn.
        ahead = np.vstack([targets, np.repeat(targets[-1:], ZOOM_FRAMES, axis=0)])
        total = np.vstack([np.zeros(4), np.cumsum(ahead, axis=0)])
        paths[d] = (total[ZOOM_FRAMES:-1] - total[:frames]) / ZOOM_FRAMES
    return paths


def right_text(draw, right, y, text):
    draw.text((right - draw.textlength(text, font=FONT), y), text, font=FONT, fill=LINE_COLOR)


def draw_panel(frame, draw, box, dimension, view, bounds, count, last_ts, online, heads, head_size):
    x0, y0, x1, y1 = box
    draw.rectangle(box, outline=LINE_COLOR, width=SCALE)
    image, origin, position = view.render(bounds, box)
    frame.paste(image, origin)
    draw.text((x0 + 16 * SCALE, y0 + 16 * SCALE), LABELS[dimension], font=FONT, fill=LINE_COLOR)
    stamp = datetime.datetime.fromtimestamp(last_ts).strftime("%Y-%m-%d %H:%M:%S") if last_ts else "--"
    right_text(draw, x1 - 16 * SCALE, y0 + 16 * SCALE, stamp)
    right_text(draw, x1 - 16 * SCALE, y1 - 40 * SCALE, f"{count:,} coordinates")

    for name, x, z in online:
        px, pz = position(x, z)
        if not (x0 <= px <= x1 and y0 <= pz <= y1):
            continue  # in an area the view leaves out
        left = px - head_size // 2
        top = pz - head_size // 2
        left = min(max(left, x0 + 2), x1 - head_size - 2)
        top = min(max(top, y0 + 2), y1 - head_size - 2)
        draw.rectangle((left - SCALE, top - SCALE, left + head_size + SCALE - 1, top + head_size + SCALE - 1),
                       fill=LINE_COLOR)
        frame.paste(heads[name].resize((head_size, head_size), Image.NEAREST), (left, top))


def open_video(ffmpeg, path):
    return subprocess.Popen(
        [ffmpeg, "-y", "-loglevel", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
         "-s", f"{VIDEO_W}x{VIDEO_H}", "-framerate", str(FPS), "-i", "-",
         "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", path],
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


# set in each worker process by start_worker
job_state = {}


def start_worker(db_path, server, heads, camera, ffmpeg):
    rows = load_rows(db_path, server)
    job_state.update(rows=rows, heads=heads, camera=camera, ffmpeg=ffmpeg)


def render_frame(key, dim, maps, counts, last_ts, online, total, frame_index):
    heads, camera = job_state["heads"], job_state["camera"][key]
    frame = Image.new("RGB", (VIDEO_W, VIDEO_H), BG_COLOR)
    draw = ImageDraw.Draw(frame)
    if key != "all":
        draw_panel(frame, draw, (0, 0, VIDEO_W, VIDEO_H), key, maps[key], camera[key][frame_index],
                   counts[key], last_ts[key], online[key], heads, 16 * SCALE)
        return frame
    draw.rectangle((0, 0, CELL_W, CELL_H), outline=LINE_COLOR, width=SCALE)
    draw.text((24 * SCALE, 24 * SCALE), "CMAP - Coordinate Mapper", font=FONT_BIG, fill=LINE_COLOR)
    right_text(draw, CELL_W - 16 * SCALE, CELL_H - 40 * SCALE, f"{total:,} coordinates total")
    for d in DIMENSIONS:
        draw_panel(frame, draw, CELLS[d], d, maps[d], camera[d][frame_index], counts[d],
                   last_ts[d], online[d], heads, 8 * SCALE)
    draw.rectangle(CELLS[dim], outline=ACTIVE_COLOR, width=SCALE)
    return frame


def render_segment(job):
    """Render frames [start, end) of one video, replaying the earlier rows first."""
    key, start, end, per_frame, path = job
    rows = job_state["rows"]
    maps = {d: Map() for d in DIMENSIONS}
    counts = dict.fromkeys(DIMENSIONS, 0)
    last_ts = dict.fromkeys(DIMENSIONS)
    players = {}

    video = open_video(job_state["ffmpeg"], path)
    total = len(rows) if key == "all" else sum(row[3] == key for row in rows)
    i = -1  # position among the rows this video counts
    for name, x, z, dim, ts in rows:
        maps[dim].add(name, x, z, ts)
        counts[dim] += 1
        last_ts[dim] = ts
        players[name] = (dim, x, z, ts)

        if key != "all" and dim != key:
            continue  # only needed to know that the player left
        i += 1
        frame_index = i // per_frame
        if frame_index >= end:
            break
        if frame_index < start or ((i + 1) % per_frame and i != total - 1):
            continue
        online = {d: [] for d in DIMENSIONS}
        for player, (d, px, pz, seen) in players.items():
            if ts - seen <= ONLINE_SECONDS:
                online[d].append((player, px, pz))
        frame = render_frame(key, dim, maps, counts, last_ts, online, i + 1, frame_index)
        video.stdin.write(frame.tobytes())

    video.stdin.close()
    if video.wait():
        raise RuntimeError(f"ffmpeg failed on {path}")
    print(f"done {os.path.basename(path)}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", default="coordinates.db")
    parser.add_argument("--server", help="default: the server of the newest row")
    parser.add_argument("--out", default=".")
    parser.add_argument("--workers", type=int, default=os.cpu_count() or 1,
                        help="processes to render with; each needs about 500 MB of RAM")
    parser.add_argument("--only", nargs="+", choices=["all", *LABELS.values()],
                        help="render just these videos")
    options = parser.parse_args()

    rows = load_rows(options.db, options.server)
    if not rows:
        print("No rows found in coordinates_log, nothing to render.")
        return

    os.makedirs(HEAD_CACHE, exist_ok=True)
    os.makedirs(options.out, exist_ok=True)
    heads = {name: load_head(name) for name in sorted({r[0] for r in rows})}

    names = {"all": "timelapse_all.mp4", **{d: f"timelapse_{LABELS[d]}.mp4" for d in DIMENSIONS}}
    if options.only:
        names = {k: v for k, v in names.items() if LABELS.get(k, k) in options.only}
    ffmpeg = find_ffmpeg()
    per_frame, frames, camera = {}, {}, {}
    for key in list(names):
        own = rows if key == "all" else [r for r in rows if r[3] == key]
        if not own:
            print(f"no coordinates in {LABELS[key]} yet, skipping {names.pop(key)}")
            continue
        per_frame[key] = max(1, math.ceil(len(own) / (FPS * TARGET_DURATION_SECONDS)))
        frames[key] = math.ceil(len(own) / per_frame[key])
        camera[key] = camera_path(own, per_frame[key])
    total_rows = len(rows)
    del rows

    with tempfile.TemporaryDirectory() as parts_dir:
        # more segments than workers, so a finished worker picks up more work
        jobs, parts = [], {key: [] for key in names}
        for key in names:
            step = math.ceil(frames[key] / options.workers)
            for start in range(0, frames[key], step):
                path = os.path.join(parts_dir, f"{key}_{start:06d}.mp4")
                parts[key].append(path)
                jobs.append((key, start, min(start + step, frames[key]), per_frame[key], path))

        with multiprocessing.Pool(
            options.workers, start_worker, (options.db, options.server, heads, camera, ffmpeg)
        ) as pool:
            pool.map(render_segment, jobs, chunksize=1)

        for key, name in names.items():
            listing = os.path.join(parts_dir, f"{key}.txt")
            with open(listing, "w", encoding="utf-8") as f:
                f.writelines(f"file '{os.path.basename(part)}'\n" for part in parts[key])
            subprocess.run(
                [ffmpeg, "-y", "-loglevel", "error", "-f", "concat", "-safe", "0", "-i", listing,
                 "-c", "copy", os.path.join(options.out, name)],
                check=True,
            )
    print(f"Wrote {', '.join(names.values())} from {total_rows:,} rows")


if __name__ == "__main__":
    main()
