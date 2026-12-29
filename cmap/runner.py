import os
import threading
import time

from update_map import prune_tiles, push_tiles, update_heatmap_tiles

DRAW_INTERVAL_S = 2
PUSH_INTERVAL_S = 60
PRUNE_INTERVAL_S = 3600


def push_forever():
    last_prune = None  # also cleans up right after a start
    while True:
        try:
            push_tiles()
            if last_prune is None or time.monotonic() - last_prune >= PRUNE_INTERVAL_S:
                last_prune = time.monotonic()
                prune_tiles()
        except Exception as e:
            print(f"Backup failed: {e}")
        time.sleep(PUSH_INTERVAL_S)


os.chdir(os.path.dirname(os.path.abspath(__file__)))
threading.Thread(target=push_forever, daemon=True).start()

while True:
    try:
        update_heatmap_tiles()
    except Exception as e:
        print(f"Update failed: {e}")

    time.sleep(DRAW_INTERVAL_S)