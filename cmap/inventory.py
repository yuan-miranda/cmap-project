"""Latest inventory snapshot of each player, one file each.

Kept outside tiles/ so it is not pushed to the public tiles repo.
"""
import json
import os
import re
import shutil

from servers import clean_name

FOLDER = os.path.join(os.path.dirname(os.path.abspath(__file__)), "inventories")
SIZES = {"inventory": 36, "worn": 5, "ender": 27}
STATS = ("play_ticks", "deaths", "mob_kills", "player_kills", "mined", "level")


def path_of(server, player):
    """None for a name that is not a Minecraft name (Bedrock names start with a dot)."""
    if not isinstance(player, str) or not re.fullmatch(r"\.?[A-Za-z0-9_]{1,32}", player):
        return None
    return os.path.join(FOLDER, clean_name(server), f"{player}.json")


def item(stack):
    """Only what the card shows: which item, how many, and whether it is enchanted."""
    if not isinstance(stack, dict):
        return None
    item_id = str(stack.get("id", "")).removeprefix("minecraft:")
    if not re.fullmatch(r"[a-z0-9_.:/-]{1,100}", item_id) or item_id == "air":
        return None
    components = stack.get("components") or {}
    enchanted = bool(components.get("minecraft:enchantments") or components.get("minecraft:stored_enchantments"))
    count = stack.get("count", 1)
    return {"id": item_id, "n": count if isinstance(count, int) else 1, "ench": enchanted}


def save(data):
    path = path_of(data.get("server"), data.get("player_name"))
    if not path:
        return False
    snapshot = {}
    for key, size in SIZES.items():
        stacks = data.get(key)
        stacks = stacks[:size] if isinstance(stacks, list) else []
        snapshot[key] = [item(s) for s in stacks] + [None] * (size - len(stacks))
    stats = data.get("stats") if isinstance(data.get("stats"), dict) else {}
    snapshot["stats"] = {key: stats[key] for key in STATS if isinstance(stats.get(key), int)}
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path + ".tmp", "w", encoding="utf-8") as file:
        json.dump(snapshot, file, separators=(",", ":"))
    os.replace(path + ".tmp", path)
    return True


def load(server, player):
    path = path_of(server, player)
    if not path:
        return None
    try:
        with open(path, "r", encoding="utf-8") as file:
            return json.load(file)
    except (OSError, ValueError):
        return None


def delete(server):
    shutil.rmtree(os.path.join(FOLDER, clean_name(server)), ignore_errors=True)
