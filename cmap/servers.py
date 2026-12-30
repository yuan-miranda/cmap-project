"""Server names. "default" lives at the top of the tiles repo; others get their own folder."""
import re

DEFAULT = "default"
RESERVED = {"overworld", "nether", "the_end", "logs"}
# Finished maps, kept read-only in archives/<name>/ (setup.sh downloads them)
ARCHIVES = {"stier-v1"}
# Maps that only open with a password (see "Lock a map" in the README)
LOCKED = {"fabric_26_3_4193739"}


def clean_name(name):
    """A safe folder name. Anything unusable becomes "default"."""
    name = re.sub(r"[^a-z0-9_-]+", "-", str(name or "").lower()).strip("-")[:32]
    return DEFAULT if not name or name in RESERVED else name


def prefix(server):
    return "" if server == DEFAULT else f"{server}/"
