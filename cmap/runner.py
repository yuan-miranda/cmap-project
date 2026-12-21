import os
import subprocess
import sys
import time

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
SCRIPT_PATH = os.path.join(BASE_DIR, "update_map.py")

while True:
    try:
        subprocess.run([sys.executable, SCRIPT_PATH], cwd=BASE_DIR, check=True)
    except Exception as e:
        print(f"Update failed: {e}")

    time.sleep(10)
