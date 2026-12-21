import os
import threading
import time

from update_map import push_tiles, update_heatmap_tiles

DRAW_INTERVAL_S = 2
PUSH_INTERVAL_S = 60


def push_forever():
    while True:
        try:
            push_tiles()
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