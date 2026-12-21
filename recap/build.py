"""Turns a zip of world/players into data for index.html.

    python build.py [players.zip] [names files...]

Names come from any usercache.json / whitelist.json / ops.json (or a .txt with one
name per line) placed next to this script or given on the command line.
Item pictures are taken from your own Minecraft client jar.

Wealth uses worth.yml next to this script, from
https://gist.github.com/queengooborg/92d08120f0d6d25175f6c7a30e3ccac7 (GPL-2.0).
"""
import glob
import gzip
import hashlib
import io
import json
import os
import struct
import sys
import uuid
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))


def read_nbt(data):
    f = io.BytesIO(gzip.decompress(data))

    def num(fmt):
        return struct.unpack(fmt, f.read(struct.calcsize(fmt)))[0]

    def text():
        return f.read(num(">H")).decode("utf-8", "replace")

    def value(tag):
        if tag in (1, 2, 3, 4, 5, 6):
            return num({1: ">b", 2: ">h", 3: ">i", 4: ">q", 5: ">f", 6: ">d"}[tag])
        if tag == 7:
            return f.read(num(">i"))
        if tag == 8:
            return text()
        if tag == 9:
            kind = num(">b")
            return [value(kind) for _ in range(num(">i"))]
        if tag == 10:
            result = {}
            while kind := num(">b"):
                name = text()
                result[name] = value(kind)
            return result
        if tag in (11, 12):
            return [num(">i" if tag == 11 else ">q") for _ in range(num(">i"))]
        raise ValueError(f"Unknown NBT tag {tag}")

    root = num(">b")
    text()
    return value(root)


def offline_uuid(name):
    """The UUID a server in offline mode gives a name."""
    raw = bytearray(hashlib.md5(f"OfflinePlayer:{name}".encode()).digest())
    raw[6] = raw[6] & 0x0F | 0x30
    raw[8] = raw[8] & 0x3F | 0x80
    return str(uuid.UUID(bytes=bytes(raw)))


def load_names(paths):
    names = {}
    for path in paths:
        try:
            with open(path, encoding="utf-8-sig") as file:
                if path.endswith(".txt"):
                    entries = [{"name": line.strip()} for line in file if line.strip()]
                else:
                    entries = json.load(file)
        except (OSError, ValueError):
            continue
        for entry in entries:
            name = entry.get("name") or entry.get("player_name")
            if not name:
                continue
            names.setdefault(offline_uuid(name), name)
            if entry.get("uuid"):
                names[entry["uuid"]] = name
    return names


def load_prices():
    """Item prices from worth.yml next to this script (an EssentialsX price list)."""
    prices = {}
    try:
        with open(os.path.join(HERE, "worth.yml"), encoding="utf-8") as file:
            for line in file:
                key, separator, value = line.strip().rpartition(": ")
                if separator and not key.startswith("#"):
                    try:
                        prices[key] = float(value)
                    except ValueError:
                        pass
    except OSError:
        print("No worth.yml here: wealth will show as 0. See README notes in build.py.")
    return prices


PRICES = load_prices()


def stack_value(stack):
    """Price of a stack, plus whatever a shulker box or bundle holds."""
    key = stack.get("id", "").split(":")[-1].replace("_", "")
    components = stack.get("components", {})
    inside = [s.get("item", {}) for s in components.get("minecraft:container", [])]
    inside += components.get("minecraft:bundle_contents", [])
    # dyed boxes and bundles are not listed, so they count as the plain ones
    plain = next((kind for kind in ("shulkerbox", "bundle") if key.endswith(kind)), key)
    return PRICES.get(key, PRICES.get(plain, 0)) * stack.get("count", 1) + sum(map(stack_value, inside))


def wealth(stacks):
    """Total value counted in diamonds."""
    return round(sum(map(stack_value, stacks)) / (PRICES.get("diamond") or 1), 1)


def plain_text(value):
    """Custom item names are text components: a string, a list or a dict."""
    if isinstance(value, str):
        return value
    if isinstance(value, list):
        return "".join(map(plain_text, value))
    if isinstance(value, dict):
        return value.get("text", value.get("", "")) + plain_text(value.get("extra", []))
    return ""


def convert_item(stack, used):
    item_id = stack.get("id", "")
    if not item_id or item_id == "minecraft:air":
        return None
    used.add(item_id)
    item = {"id": item_id.removeprefix("minecraft:"), "n": stack.get("count", 1)}
    components = stack.get("components", {})
    name = plain_text(components.get("minecraft:custom_name", ""))
    if name:
        item["name"] = name
    enchantments = components.get("minecraft:enchantments") or components.get("minecraft:stored_enchantments")
    if enchantments:
        levels = enchantments.get("levels", enchantments)
        item["ench"] = [f"{key.split(':')[-1].replace('_', ' ')} {level}" for key, level in levels.items()]
    # shulker boxes keep each stack in its slot; bundles are just a list
    boxed = components.get("minecraft:container", [])
    bundled = components.get("minecraft:bundle_contents", [])
    if boxed or bundled:
        inside = [None] * 27
        for entry in boxed:
            if 0 <= entry.get("slot", -1) < 27:
                inside[entry["slot"]] = convert_item(entry.get("item", {}), used)
        if bundled:
            inside = [convert_item(stack, used) for stack in bundled]
        item["inside"] = inside
    return item


def slots(stacks, used, size, start=0):
    result = [None] * size
    for stack in stacks:
        index = stack.get("Slot", -1) - start
        if 0 <= index < size:
            result[index] = convert_item(stack, used)
    return result


def read_stats(data):
    stats = json.loads(data).get("stats", {})
    custom = stats.get("minecraft:custom", {})

    def short(key):
        return key.split(":")[-1].replace("_", " ")

    def count(name):
        return custom.get(f"minecraft:{name}", 0)

    def km(*ways):
        return round(sum(count(f"{way}_one_cm") for way in ways) / 100000, 1)

    def top(group):
        values = stats.get(f"minecraft:{group}", {})
        if not values:
            return None
        key = max(values, key=values.get)
        return [short(key), values[key]]

    return {
        "hours": round(count("play_time") / 72000, 1),
        "deaths": count("deaths"),
        "kills": count("mob_kills"),
        "mined": sum(stats.get("minecraft:mined", {}).values()),
        "km": km("walk", "sprint", "crouch", "swim", "fly", "aviate", "boat", "horse", "minecart"),
        "pvp": count("player_kills"),
        "crafted": sum(stats.get("minecraft:crafted", {}).values()),
        "topMined": top("mined"),
        "topUsed": top("used"),
        "topCrafted": top("crafted"),
        "topKilled": top("killed"),
        "killedBy": top("killed_by"),
        "dealt": round(count("damage_dealt") / 10),  # stored as tenths of a health point
        "taken": round(count("damage_taken") / 10),
        "foot": km("walk", "sprint", "crouch"),
        "elytra": km("aviate"),
        "boat": km("boat"),
        "horse": km("horse"),
        "jumps": count("jump"),
        "sleeps": count("sleep_in_bed"),
        "trades": count("traded_with_villager"),
        "bred": count("animals_bred"),
        "fish": count("fish_caught"),
        "alive": round(count("time_since_death") / 72000, 1),
    }


def count_advancements(data):
    # recipe unlocks are saved as advancements too, but are not real ones
    return sum(1 for key, value in json.loads(data).items()
               if isinstance(value, dict) and value.get("done") and ":recipes/" not in key)


def place(position, dimension):
    if not position or len(position) < 3:
        return None
    where = str(dimension or "minecraft:overworld").split(":")[-1].replace("_", " ").removeprefix("the ")
    return f"{int(position[0] // 1)}, {int(position[1] // 1)}, {int(position[2] // 1)} ({where})"

def extract_textures(used):
    """Finds each item's picture through the game's item and model files."""
    jars = sorted(glob.glob(os.path.expandvars(
        r"%APPDATA%\PrismLauncher\libraries\com\mojang\minecraft\*\minecraft-*-client.jar")))
    jars += sorted(glob.glob(os.path.expandvars(r"%APPDATA%\.minecraft\versions\*\*.jar")))
    if not jars:
        print("No Minecraft client jar found: items will show as text.")
        return {}
    jar = zipfile.ZipFile(jars[-1])
    files = set(jar.namelist())
    os.makedirs(os.path.join(HERE, "textures"), exist_ok=True)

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

    found = {}
    for item_id in used:
        namespace, _, short = item_id.partition(":")
        path = texture_of(short) if namespace == "minecraft" else None
        if path in files:
            with open(os.path.join(HERE, "textures", f"{short}.png"), "wb") as out:
                out.write(jar.read(path))
            found[short] = 1
    return found


def main():
    source = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser("~/Downloads/players_last.zip")
    name_files = sys.argv[2:] + glob.glob(os.path.join(HERE, "*cache*.json")) + [
        os.path.join(HERE, name) for name in ("whitelist.json", "ops.json", "names.txt")]
    names = load_names(name_files)
    players, used = [], set()
    with zipfile.ZipFile(source) as archive:
        files = set(archive.namelist())
        for path in files:
            folder, _, filename = path.rpartition("/")
            if not folder.endswith("players/data") or not filename.endswith(".dat"):
                continue
            player_id = filename[:-4]
            try:
                data = read_nbt(archive.read(path))
            except Exception as error:
                print(f"Skipped {filename}: {error}")
                continue
            root = folder[: -len("data")]
            stats_path = f"{root}stats/{player_id}.json"
            inventory = data.get("Inventory", [])
            worn = data.get("equipment", {})
            # older files keep armour in the inventory under slots 100-103 and -106
            for slot, key in ((100, "feet"), (101, "legs"), (102, "chest"), (103, "head"), (-106, "offhand")):
                worn.setdefault(key, next((s for s in inventory if s.get("Slot") == slot), {}))
            advancements_path = f"{root}advancements/{player_id}.json"
            death = data.get("LastDeathLocation", {})
            players.append({
                "advancements": count_advancements(archive.read(advancements_path)) if advancements_path in files else 0,
                "lastSeenAt": place(data.get("Pos"), data.get("Dimension")),
                "diedAt": place(death.get("pos"), death.get("dimension")),
                "uuid": player_id,
                "name": names.get(player_id) or data.get("bukkit", {}).get("lastKnownName"),
                "level": data.get("XpLevel", 0),
                "inv": slots(inventory, used, 36),
                "worn": [convert_item(worn[k], used) for k in ("head", "chest", "legs", "feet", "offhand")],
                "ender": slots(data.get("EnderItems", []), used, 27),
                "wealthInv": wealth(inventory + [s for s in worn.values() if s and "Slot" not in s]),
                "wealthEnder": wealth(data.get("EnderItems", [])),
                **read_stats(archive.read(stats_path) if stats_path in files else "{}"),
            })
    for player in players:
        player["wealth"] = round(player["wealthInv"] + player["wealthEnder"], 1)
    players.sort(key=lambda p: -p["hours"])
    recap = {"players": players, "textures": extract_textures(used)}
    with open(os.path.join(HERE, "data.js"), "w", encoding="utf-8") as out:
        # "<" is escaped so that no item name can end the script
        out.write("window.RECAP = " + json.dumps(recap, separators=(",", ":")).replace("<", "\\u003c") + ";")
    named = sum(1 for p in players if p["name"])
    print(f"{len(players)} players, {named} with names, {len(recap['textures'])}/{len(used)} item pictures")


if __name__ == "__main__":
    main()
