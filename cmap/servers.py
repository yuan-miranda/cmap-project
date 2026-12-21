"""Server names. "default" lives at the top of the tiles repo; others get their own folder."""
import re

DEFAULT = "default"
RESERVED = {"overworld", "nether", "the_end", "logs"}


def clean_name(name):
    """A safe folder name. Anything unusable becomes "default"."""
    name = re.sub(r"[^a-z0-9_-]+", "-", str(name or "").lower()).strip("-")[:32]
    return DEFAULT if not name or name in RESERVED else name


def prefix(server):
    return "" if server == DEFAULT else f"{server}/"
