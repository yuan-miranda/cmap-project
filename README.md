# cmap

A live web map of where players have been on a Minecraft server.

## How it works

1. `cmap-fabric` (server-side mod) sends the positions of players who moved, every 2 seconds.
2. `cmap/app.py` receives them and serves the web page, behind Caddy.
3. `cmap/runner.py` runs `cmap/update_map.py` every 2 seconds, and pushes the tiles to your tiles repo once a minute as a backup.
4. The web page loads tiles straight from your server.

## Server setup (Ubuntu)

Create a GitHub repo for the tiles (**private** if any map is locked, see Lock a map), then run as root:

```bash
git clone https://github.com/yuan-miranda/cmap.git cmap-project
bash cmap-project/setup.sh <owner>/<tiles-repo> <domain>
```

`<domain>` is a hostname pointing at the server, such as a free No-IP one. It is remembered for later runs. Leave it out to serve plain HTTP.

The script prints an SSH key and waits. Add it to the tiles repo under Settings → Deploy keys with **Allow write access**, then press Enter.

The site is then at `https://<domain>`. If your host has a separate firewall, open ports 80 and 443 there too.

Logs: `journalctl -u cmap-app -u cmap-runner -u caddy -f`

## Update

Download the new code and restart the services:

```bash
cd cmap-project && git pull && systemctl restart cmap-app cmap-runner
```

Then press Ctrl+F5 on the map.

Run `bash setup.sh` instead of the restart only when `setup.sh` itself changed or an update needs new packages.

## Disk space

The runner amends its tiles commit every minute. Git keeps the replaced versions on the server, which can fill the disk. When the disk is full, the site answers with error 500 (deleting a home fails, for example).

The runner deletes those old versions when it starts and once an hour after that. Git's own cleanup is turned off because it runs out of memory on a small server.

If the disk is already full, run this from `cmap-project/cmap`:

```bash
systemctl stop cmap-runner
journalctl --vacuum-size=50M; apt-get clean
rm -f tiles/.git/index.lock
git -C tiles reflog expire --expire=now --all
git -C tiles prune --expire=now
systemctl start cmap-runner
```

This keeps the current map but removes the server's old versions of the tiles. Check with `df -h /`.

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

## Deploy mods

`deploy-mods.py` uploads the newest jar of each of our mods in `dist/` to the Minecraft server over FTP and removes their older versions there. Other mods are not touched.

1. Put the FTP password in `.env` after `FTP_PASSWORD=`. Git ignores this file.
2. Check what it would do: `python deploy-mods.py --dry-run`
3. Upload: `python deploy-mods.py`, then restart the Minecraft server.

It also sends the `/rules` text and the tips. Edit them in `server-config/`, one tip per line, and run it again; no restart is needed for those. The server's old copy is kept in `server-config/backup/`. Edits made directly on the server are replaced.

`build-mods.ps1` runs it automatically after building, once the password is set. To leave a mod off the server, add it to `SKIP_MODS` in `.env`.

## Data

The tiles repo holds:

- `<dimension>/tile_<x>_<z>.png`: 512×512 heatmap tiles, 16 shades from light gray to black
- `players.json`: each player's last position
- `logs/<dimension>/<UTC date>.csv`: every recorded position (`timestamp,player_name,x,z`)

## Heatmap shades

A block gets one shade darker each time a position is recorded on it. Unvisited blocks are transparent.

![The 16 heatmap shades, from light gray to black](docs/heatmap-palette.png)

Gray values: 235, 232, 226, 217, 207, 194, 181, 166, 149, 131, 112, 92, 71, 48, 25, 0. The steps are small at first, so lightly walked areas stay light, and larger towards black. To change them, edit `HEATMAP_SCALES` in `cmap/update_map.py`. Blocks already drawn keep their color until visited again.

## Archived maps

**STIER v1** is a finished map from [yuan-miranda/tiles](https://github.com/yuan-miranda/tiles). `setup.sh` downloads it to `cmap/archives/stier-v1`. It is read-only: it takes no new positions and cannot be deleted from the website.

## Player inventories

The mod sends each player's inventory, ender chest and main statistics: items within a second of changing, statistics every 30 seconds, and all of it when the player leaves. An open card on the map updates by itself. Players who are offline are read from the files Minecraft saves: at every start and every 5 minutes it sends those that changed, so nothing stays old after a crash or a stop. `/cmap inventories` (admins) sends everyone's again right away. Click a player's head on the map to see the inventory and ender chest. They are public to anyone who can open the map.

`setup.sh` runs `cmap/get_textures.py`, which downloads the Minecraft client from Mojang to make the item pictures.

**Played at least**, in the menu and the player list, hides everyone with less play time, on the map and in the list. Type a number with m, h or d, like `30m`, `5h` or `2d`.

## Home warnings

With Simple TPA homes, an online player gets a bold red chat message when someone else comes within 64 blocks of one of their homes, measured flat. It repeats only after the visitor has gone more than 70 blocks away and come back.

Press **[Ignore]** on a warning to stop hearing about that player at that home, and **[Unignore]** to undo it. The commands are `/home ignore <player> <home>`, `/home unignore <player> <home>` and `/home ignored`.

Players in the same clan (from `clan-mod`) do not trigger warnings for each other. Spectators, creative players and operators never trigger them.

Right-click a home on the web map to delete it. This needs the delete password (see Delete a map), and the Minecraft server removes the home within about 30 seconds, or when it is next running.

## STIER v1 recap

On STIER v1 a **Recap** button opens `/recap/`, a card for every player with inventory and stats. Its data is not in this repo: run `recap/build.py`, then `recap/export_cards.py`, and unzip `stier-v1-cards.zip` into `cmap/inventories/` on the server. Everything in it is public.

## Layouts

Right-click the map (on touch, the ⋮ button) and choose **Layout**: Status bar or No boxes. Each has its own version for phones, and the browser remembers the choice. The controls grow with the window, so they stay readable on a 4K screen.

To add one, describe its groups in `LAYOUTS` in `cmap/main.js` and place them in `cmap/styles.css`.

## Delete a map

Right-click the map and choose **Delete Map**. It removes the selected server's tiles, players and CSV logs in every dimension. The database keeps its history.

The password is `qqqq` until you set your own on the server:

```bash
echo "your-password" > /etc/cmap-secret
```

## Lock a map

Maps in `LOCKED` in `cmap/servers.py` ask for a password before showing anything: tiles, players, homes, pins and inventories. The database download needs it too, since it holds every map. A browser stays unlocked for 30 days, or until a password changes.

- A locked map stays shut until you set your own password in `/etc/cmap-secret` (see Delete a map).
- That password can also delete things. To let people only view, give them a second one:

```bash
echo "another-password" > /etc/cmap-view-secret
```

- Make the tiles repo **private** on GitHub (Settings → General → Danger Zone). The lock does not cover what is there.

## Privacy and security

- If the tiles repo is public, so are the player names, positions and times in it, even for a locked map.
- The API has no authentication. Anyone who can reach the server can send positions, and can download the database when no map is locked.
