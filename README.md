# cmap

A live web map of where players have been on a Minecraft server.

## How it works

1. `cmap-fabric` (server-side mod) sends the positions of players who moved, every 2 seconds.
2. `cmap/app.py` receives them and serves the web page, behind Caddy.
3. `cmap/runner.py` runs `cmap/update_map.py` every 10 seconds, which draws heatmap tiles and pushes them to your tiles repo.
4. The web page loads tiles from that repo through rawcdn.githack.com.

## Server setup (Ubuntu)

Create a **public** GitHub repo for the tiles, then run as root:

```bash
git clone https://github.com/yuan-miranda/cmap.git cmap-project
bash cmap-project/setup.sh <owner>/<tiles-repo> <domain>
```

`<domain>` is a hostname pointing at the server, such as a free No-IP one. It is remembered for later runs. Leave it out to serve plain HTTP.

The script prints an SSH key and waits. Add it to the tiles repo under Settings → Deploy keys with **Allow write access**, then press Enter.

The site is then at `https://<domain>`. If your host has a separate firewall, open ports 80 and 443 there too.

Logs: `journalctl -u cmap-app -u cmap-runner -u caddy -f`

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

### Server names

Each world is kept separate under its world name. Many servers use the name `world`, so give each its own name in `config/cmap.json` (created on first run), then restart it:

```json
{"server_name": "survival"}
```

Names use a-z, 0-9, `-` and `_`. A named server's data is stored under `<name>/` in the tiles repo; data sent without a name stays at the top, as `default`. The website shows a server picker once a second server has data.

## Data

The tiles repo holds:

- `<dimension>/tile_<x>_<z>.png`: 512×512 heatmap tiles, 16 shades from light gray to black
- `players.json`: each player's last position
- `logs/<dimension>/<UTC date>.csv`: every recorded position (`timestamp,player_name,x,z`)

## Privacy and security

- The tiles repo is public, so player names, positions and times are public.
- The API has no authentication. Anyone who can reach the server can send positions or download the database.
