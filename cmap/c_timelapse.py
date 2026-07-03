import sqlite3
import os
import math
import shutil
import subprocess
import datetime
from PIL import Image, ImageDraw, ImageFont

# ----------------------------------------------------------------------------
# CONFIG
# ----------------------------------------------------------------------------
DB_PATH = "coordinates.db"
OUTPUT_VIDEO = "timelapse.mp4"
FRAMES_DIR = "timelapse_frames"
FFMPEG_PATH = "ffmpeg"

VIDEO_W, VIDEO_H = 2560, 1440
FPS = 60
TARGET_DURATION_SECONDS = 60
GRID_LINE_WIDTH = 1

ACTIVE_BORDER_COLOR = (255, 0, 0, 255)
ACTIVE_BORDER_WIDTH = 1

PANEL_PADDING = 12
DIMENSIONS = ["overworld", "nether", "the_end"]
DIMENSION_LABELS = {"overworld": "overworld", "nether": "nether", "the_end": "end"}

BG_COLOR = (255, 255, 255, 255)
GRID_COLOR = (0, 0, 0, 255)
TEXT_COLOR = (0, 0, 0, 255)

HEATMAP_SCALES = [
    (210, 210, 210, 255),
    (180, 180, 180, 255),
    (150, 150, 150, 255),
    (120, 120, 120, 255),
    (90, 90, 90, 255),
    (60, 60, 60, 255),
    (30, 30, 30, 255),
    (0, 0, 0, 255),
]

COLOR_TRANSITIONS = {
    HEATMAP_SCALES[i][:3]: HEATMAP_SCALES[i + 1] for i in range(len(HEATMAP_SCALES) - 1)
}


def get_darker_color(current_rgba):
    if current_rgba[3] == 0:
        return HEATMAP_SCALES[0]
    return COLOR_TRANSITIONS.get(current_rgba[:3], HEATMAP_SCALES[-1])


def load_font(size):
    try:
        return ImageFont.load_default(size=size)
    except TypeError:
        return ImageFont.load_default()


FONT_TITLE = load_font(24)
FONT_LABEL = load_font(24)
FONT_BIG = load_font(64)


def get_total_rows():
    conn = sqlite3.connect(DB_PATH)
    cursor = conn.cursor()
    cursor.execute("SELECT COUNT(*) FROM coordinates_log")
    total = cursor.fetchone()[0]
    conn.close()
    return total


def compute_bounds_sql():
    bounds = {}
    conn = sqlite3.connect(DB_PATH)
    cursor = conn.cursor()
    cursor.execute("""
        SELECT dimension, MIN(x), MAX(x), MIN(z), MAX(z) 
        FROM coordinates_log 
        GROUP BY dimension
    """)
    for dim, min_x, max_x, min_z, max_z in cursor.fetchall():
        bounds[dim] = [min_x, max_x, min_z, max_z]
    conn.close()
    return bounds


def build_dimension_state(bounds, dimension, max_canvas_px):
    if dimension not in bounds:
        return None

    min_x, max_x, min_z, max_z = bounds[dimension]
    pad = 8
    min_x -= pad
    max_x += pad
    min_z -= pad
    max_z += pad

    world_w = max(1, max_x - min_x)
    world_h = max(1, max_z - min_z)

    scale = max(1, math.ceil(max(world_w, world_h) / max_canvas_px))

    canvas_w = max(1, world_w // scale + 1)
    canvas_h = max(1, world_h // scale + 1)

    canvas = Image.new("RGBA", (canvas_w, canvas_h), (0, 0, 0, 0))

    return {
        "min_x": min_x,
        "min_z": min_z,
        "scale": scale,
        "canvas": canvas,
        "pixels": canvas.load(),
        "count": 0,
        "last_ts": None,
    }


def apply_point(state, x, z):
    px = (x - state["min_x"]) // state["scale"]
    pz = (z - state["min_z"]) // state["scale"]
    px = min(max(px, 0), state["canvas"].width - 1)
    pz = min(max(pz, 0), state["canvas"].height - 1)
    current = state["pixels"][px, pz]
    state["pixels"][px, pz] = get_darker_color(current)
    state["count"] += 1


def fit_nearest(img, box_w, box_h):
    if img.width == 0 or img.height == 0:
        return Image.new("RGBA", (box_w, box_h), (0, 0, 0, 0)), (0, 0)
    ratio = min(box_w / img.width, box_h / img.height)
    new_w = max(1, int(img.width * ratio))
    new_h = max(1, int(img.height * ratio))
    resized = img.resize((new_w, new_h), Image.NEAREST)
    offset = ((box_w - new_w) // 2, (box_h - new_h) // 2)
    return resized, offset


def draw_panel(frame_draw, frame_img, cell_box, title, right_label, map_img):
    x0, y0, x1, y1 = cell_box

    frame_draw.rectangle(cell_box, outline=GRID_COLOR, width=GRID_LINE_WIDTH)

    frame_draw.text((x0 + 16, y0 + 16), title, font=FONT_TITLE, fill=TEXT_COLOR)

    if right_label:
        rw = frame_draw.textlength(right_label, font=FONT_LABEL)
        frame_draw.text(
            (x1 - 16 - rw, y0 + 16), right_label, font=FONT_LABEL, fill=TEXT_COLOR
        )

    text_bbox = FONT_TITLE.getbbox(title)
    text_height = text_bbox[3] - text_bbox[1]

    map_top = y0 + 16 + text_height + 8

    box_w = (x1 - x0) - 2 * PANEL_PADDING
    box_h = (y1 - map_top) - PANEL_PADDING

    if box_w > 0 and box_h > 0 and map_img is not None:
        resized, (ox, oy) = fit_nearest(map_img, box_w, box_h)
        frame_img.paste(resized, (x0 + PANEL_PADDING + ox, map_top + oy), resized)


def render_frame(
    frame_index, total_frames, states, total_points_so_far, active_dimension
):
    frame = Image.new("RGBA", (VIDEO_W, VIDEO_H), BG_COLOR)
    draw = ImageDraw.Draw(frame)

    cell_w = VIDEO_W // 2
    cell_h = VIDEO_H // 2

    info_box = (0, 0, cell_w, cell_h)
    draw.rectangle(info_box, outline=GRID_COLOR, width=GRID_LINE_WIDTH)

    draw.text((24, 24), "CMAP - Coordinate Mapper", font=FONT_BIG, fill=TEXT_COLOR)

    cell_boxes = {
        "overworld": (cell_w, 0, VIDEO_W, cell_h),
        "nether": (0, cell_h, cell_w, VIDEO_H),
        "the_end": (cell_w, cell_h, VIDEO_W, VIDEO_H),
    }

    for dimension, box in cell_boxes.items():
        state = states.get(dimension)
        map_img = state["canvas"] if state else None

        dim_ts = state["last_ts"] if state else None
        dim_time_str = (
            datetime.datetime.fromtimestamp(dim_ts).strftime("%Y-%m-%d %H:%M:%S")
            if dim_ts
            else "--"
        )

        draw_panel(
            draw,
            frame,
            box,
            title=DIMENSION_LABELS[dimension],
            right_label=dim_time_str,
            map_img=map_img,
        )

    # CRITICAL: Active highlight frame must be drawn last to coat shared lines cleanly
    if active_dimension in cell_boxes:
        active_box = cell_boxes[active_dimension]
        draw.rectangle(
            active_box, outline=ACTIVE_BORDER_COLOR, width=ACTIVE_BORDER_WIDTH
        )

    return frame.convert("RGB")


def main():
    total_rows = get_total_rows()
    if total_rows == 0:
        print("No rows found in coordinates_log, nothing to render.")
        return

    auto_max_canvas_px = VIDEO_W // 2

    bounds = compute_bounds_sql()

    states = {
        dim: build_dimension_state(bounds, dim, auto_max_canvas_px)
        for dim in DIMENSIONS
    }
    states = {k: v for k, v in states.items() if v is not None}

    total_frames = max(1, min(total_rows, FPS * TARGET_DURATION_SECONDS))
    points_per_frame = max(1, math.ceil(total_rows / total_frames))

    if os.path.exists(FRAMES_DIR):
        shutil.rmtree(FRAMES_DIR)
    os.makedirs(FRAMES_DIR)

    conn = sqlite3.connect(DB_PATH)
    cursor = conn.cursor()

    cursor.execute(
        "SELECT player_name, x, z, dimension, timestamp FROM coordinates_log "
        "ORDER BY timestamp ASC, id ASC"
    )

    frame_index = 0
    active_dimension = None

    for i, row in enumerate(cursor):
        _player, x, z, dimension, ts = row

        state = states.get(dimension)
        if state:
            apply_point(state, x, z)
            active_dimension = dimension
            state["last_ts"] = ts

        is_last_row = i == total_rows - 1
        if (i + 1) % points_per_frame == 0 or is_last_row:
            total_points_so_far = sum(s["count"] for s in states.values())

            frame_img = render_frame(
                frame_index,
                total_frames,
                states,
                total_points_so_far,
                active_dimension,
            )
            frame_img.save(os.path.join(FRAMES_DIR, f"frame_{frame_index:06d}.png"))
            frame_index += 1

    conn.close()
    print(f"Rendered {frame_index} frames from {total_rows} coordinate rows.")

    if shutil.which(FFMPEG_PATH) is None and not os.path.exists(FFMPEG_PATH):
        print(
            f"\nERROR: could not find ffmpeg at '{FFMPEG_PATH}'.\n"
            "Frames were rendered successfully into the "
            f"'{FRAMES_DIR}' folder, but encoding to video was skipped.\n"
        )
        return

    ffmpeg_cmd = [
        FFMPEG_PATH,
        "-y",
        "-framerate",
        str(FPS),
        "-i",
        os.path.join(FRAMES_DIR, "frame_%06d.png"),
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-vf",
        f"scale={VIDEO_W}:{VIDEO_H}",
        OUTPUT_VIDEO,
    ]
    subprocess.run(ffmpeg_cmd, check=True)
    print(f"Wrote {OUTPUT_VIDEO}")


if __name__ == "__main__":
    main()
