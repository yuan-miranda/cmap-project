# cmap

A live web map of where players have been on a Minecraft server.

## How it works

1. `cmap-fabric` (server-side mod) sends the positions of players who moved, every 2 seconds.
2. `cmap/app.py` receives them on port 5000 and serves the web page.
3. `cmap/runner.py` runs `cmap/update_map.py` every 10 seconds, which draws heatmap tiles and pushes them to your tiles repo.
4. The web page loads tiles from that repo through rawcdn.githack.com.

## Server setup (Ubuntu)

Create a **public** GitHub repo for the tiles, then run as root:

```bash
git clone https://github.com/yuan-miranda/cmap.git cmap-project
bash cmap-project/setup.sh <owner>/<tiles-repo>
```

The script prints an SSH key and waits. Add it to the tiles repo under Settings → Deploy keys with **Allow write access**, then press Enter.

The site is then at `http://<server-ip>:5000`. If your host has a separate firewall, open port 5000 there too.

Logs: `journalctl -u cmap-app -u cmap-runner -f`

## Update

No need to stop anything first. This downloads the new code and restarts the services:

```bash
git -C cmap-project pull && bash cmap-project/setup.sh
```

## Stop and start

```bash
systemctl stop cmap-app cmap-runner
```

```bash
systemctl start cmap-app cmap-runner
```

Stopped services start again after a reboot. To keep them off:

```bash
systemctl disable --now cmap-app cmap-runner
```

## Mod setup

1. Set `API_COORDINATES` in `cmap-fabric/src/main/java/net/yuanmiranda/CmapFabric.java` to your server's address.
2. Build with JDK 25: `cd cmap-fabric` then `./gradlew build` (`.\gradlew.bat build` on Windows).
3. Copy `cmap-fabric/build/libs/cmap-fabric-1.0.0.jar` and Fabric API into the Minecraft server's `mods` folder.

Built for Minecraft 26.3.

## Data

The tiles repo holds:

- `<dimension>/tile_<x>_<z>.png`: 512×512 heatmap tiles, 16 shades from light gray to black
- `players.json`: each player's last position
- `logs/<dimension>/<UTC date>.csv`: every recorded position (`timestamp,player_name,x,z`)

## Privacy and security

- The tiles repo is public, so player names, positions and times are public.
- The API has no authentication. Anyone who can reach the server can send positions or download the database.
