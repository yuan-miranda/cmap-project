"""The top-down world view: image tiles made of the block colors the Minecraft mod sends."""
import base64
import os
import re
import shutil
import threading

from PIL import Image
from servers import ARCHIVES, clean_name

# Kept out of tiles/, so the GitHub backup does not grow with it
FOLDER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "world")
DIMENSIONS = ("overworld", "nether", "the_end")
TILE_SIZE = 512
CHUNKS = TILE_SIZE // 16  # along each side of a tile
MAX_CHUNKS = 1024  # in one request
MAX_CHUNK = 1_875_000  # the world border

lock = threading.Lock()


def folder(server):
    return os.path.join(FOLDER, clean_name(server))


def save(data):
    """Draws the chunks of one request. Raises ValueError if the request is not usable."""
    try:
        server, dimension, sent = clean_name(data["server"]), data["dimension"], data["chunks"]
        palette = base64.b64decode(data["palette"], validate=True)
        if server in ARCHIVES or dimension not in DIMENSIONS or len(palette) != 768 or len(sent) > MAX_CHUNKS:
            raise ValueError("bad request")
        tiles = {}
        for x, z, colors in sent:
            colors = base64.b64decode(colors, validate=True)
            if type(x) is not int or type(z) is not int or max(abs(x), abs(z)) > MAX_CHUNK or len(colors) != 256:
                raise ValueError("bad chunk")
            tiles.setdefault((x // CHUNKS, z // CHUNKS), []).append((x % CHUNKS * 16, z % CHUNKS * 16, colors))
    except (KeyError, TypeError) as e:
        raise ValueError("bad request") from e

    target = os.path.join(folder(server), dimension)
    with lock:
        os.makedirs(target, exist_ok=True)
        for (tile_x, tile_z), chunks in tiles.items():
            path = os.path.join(target, f"tile_{tile_x}_{tile_z}.png")
            image = Image.new("P", (TILE_SIZE, TILE_SIZE), 0)
            if os.path.exists(path):
                with Image.open(path) as old:
                    image.paste(old)
            image.putpalette(palette)
            for x, z, colors in chunks:
                image.paste(Image.frombytes("P", (16, 16), colors), (x, z))
            # color 0 is "nothing there", shown as see-through
            image.save(path + ".tmp", "PNG", transparency=0)
            os.replace(path + ".tmp", path)


def delete(server):
    with lock:
        shutil.rmtree(folder(server), ignore_errors=True)


def tile_path(path):
    """The file of "<server>/<dimension>/tile_<x>_<z>.png", or None if that is not a tile."""
    match = re.fullmatch(r"([a-z0-9_-]+)/(overworld|nether|the_end)/(tile_-?\d+_-?\d+\.png)", path)
    return match and os.path.join(folder(match[1]), match[2], match[3])
