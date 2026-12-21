"""Makes textures/<item>.png for the inventory card.

The pictures are Mojang's, so they are not in this repo. They are taken from the
official Minecraft client, downloaded from Mojang, or from a jar you give:

    python get_textures.py [client.jar]
"""
import io
import json
import os
import sys
import urllib.request
import zipfile

VERSION = "26.3"
MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
FOLDER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "textures")


def fetch(url):
    with urllib.request.urlopen(url, timeout=120) as response:
        return response.read()


def client_jar():
    if len(sys.argv) > 1:
        return zipfile.ZipFile(sys.argv[1])
    version = next(v for v in json.loads(fetch(MANIFEST))["versions"] if v["id"] == VERSION)
    url = json.loads(fetch(version["url"]))["downloads"]["client"]["url"]
    print(f"Downloading Minecraft {VERSION} client from Mojang...")
    return zipfile.ZipFile(io.BytesIO(fetch(url)))


def main():
    if os.path.isdir(FOLDER) and len(sys.argv) == 1:
        return  # already made
    jar = client_jar()
    files = set(jar.namelist())

    def load(kind, ref):
        path = f"assets/minecraft/{kind}/{ref.split(':')[-1]}.json"
        return json.loads(jar.read(path)) if path in files else {}

    def find_model(node):
        if isinstance(node, dict):
            for key in ("model", "base"):
                if isinstance(node.get(key), str):
                    return node[key]
            node = list(node.values())
        if isinstance(node, list):
            return next((found for found in map(find_model, node) if found), None)
        return None

    def texture_of(item_id):
        ref = find_model(load("items", item_id).get("model", {}))
        textures = {}
        while ref:
            model = load("models", ref)
            textures = {**model.get("textures", {}), **textures}
            ref = model.get("parent")
        for key in ("layer0", "front", "side", "all", "top", "cross", "particle", *textures):
            value = textures.get(key)
            while isinstance(value, str) and value.startswith("#"):
                value = textures.get(value[1:])
            if isinstance(value, dict):
                value = value.get("sprite")
            if value:
                return f"assets/minecraft/textures/{value.split(':')[-1]}.png"
        return None

    os.makedirs(FOLDER, exist_ok=True)
    made = 0
    for name in files:
        if not (name.startswith("assets/minecraft/items/") and name.endswith(".json")):
            continue
        item_id = name.rsplit("/", 1)[1][:-5]
        path = texture_of(item_id)
        if path in files:
            with open(os.path.join(FOLDER, f"{item_id}.png"), "wb") as out:
                out.write(jar.read(path))
            made += 1
    print(f"{made} item pictures")


if __name__ == "__main__":
    main()
