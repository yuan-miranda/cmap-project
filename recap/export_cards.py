"""Makes the map's player cards for STIER v1 from a zip of world/players.

    python export_cards.py [players.zip]

Writes stier-v1-cards.zip. Unzip it into cmap/inventories/ on the server.
Names are found the same way as in build.py.
"""
import glob
import json
import os
import sys
import tempfile
import urllib.request
import zipfile

from build import HERE, load_names, offline_uuid, read_nbt

sys.path.insert(0, os.path.join(HERE, "..", "cmap"))
import inventory  # noqa: E402  the same code that stores the mod's snapshots

SERVER = "stier-v1"
MAP_PLAYERS = "https://raw.githubusercontent.com/yuan-miranda/tiles/main/players.json"


def by_slot(stacks, size):
    result = [None] * size
    for stack in stacks:
        if 0 <= stack.get("Slot", -1) < size:
            result[stack["Slot"]] = stack
    return result


def main():
    source = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser("~/Downloads/players_last.zip")
    with urllib.request.urlopen(MAP_PLAYERS, timeout=60) as response:
        on_map = {player["player_name"] for player in json.load(response)}
    names = load_names(glob.glob(os.path.join(HERE, "*cache*.json")) + [
        os.path.join(HERE, name) for name in ("whitelist.json", "ops.json", "names.txt")])
    # some login mods make the ID from the lower-case name
    for name in on_map:
        names.setdefault(offline_uuid(name.lower()), name)
    # capitals are ignored: the same account is often written both ways
    wanted = {name.lower() for name in on_map}

    with tempfile.TemporaryDirectory() as folder, zipfile.ZipFile(source) as archive:
        inventory.FOLDER = folder
        newest = {}  # one name can own several accounts; keep the one played last
        for path in archive.namelist():
            if not (path.endswith(".dat") and "players/data/" in path):
                continue
            data = read_nbt(archive.read(path))
            name = names.get(path.rsplit("/", 1)[1][:-4]) or data.get("bukkit", {}).get("lastKnownName")
            if not name or name.lower() not in wanted:
                continue
            played = archive.getinfo(path).date_time
            key = name.lower()
            if key not in newest or played > newest[key][0]:
                newest[key] = (played, data)

        made = 0
        for name in sorted(on_map):
            if name.lower() not in newest:
                continue
            data = newest[name.lower()][1]
            stacks = data.get("Inventory", [])
            worn = data.get("equipment", {})
            # older files keep armour in the inventory under slots 100-103 and -106
            old = {stack.get("Slot"): stack for stack in stacks}
            made += inventory.save({
                "server": SERVER,
                "player_name": name,
                "inventory": by_slot(stacks, 36),
                "worn": [worn.get(key) or old.get(slot) for slot, key in
                         ((103, "head"), (102, "chest"), (101, "legs"), (100, "feet"), (-106, "offhand"))],
                "ender": by_slot(data.get("EnderItems", []), 27),
                "stats": {"level": data.get("XpLevel", 0)},
            })

        target = os.path.join(HERE, "stier-v1-cards.zip")
        with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as out:
            for file in glob.glob(os.path.join(folder, SERVER, "*.json")):
                out.write(file, f"{SERVER}/{os.path.basename(file)}")
            # the recap page's data, made by build.py
            recap = os.path.join(HERE, "data.js")
            if os.path.exists(recap):
                out.write(recap, f"{SERVER}/recap-data.js")
            else:
                print("No data.js: run build.py first to include the recap page.")
    print(f"{made} of {len(on_map)} map players have a card: {target}")


if __name__ == "__main__":
    main()
