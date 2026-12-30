// =====================================================================
// CONSTANTS
// =====================================================================

const TILE_SIZE = 512;
const MIN_ZOOM = -10; // each step below 0 halves the scale
const MAX_ZOOM = 6;
const ZOOM_STEP = 0.1; // the zoom always comes to rest on a multiple of this
const RESOLUTION = 131072; // only sets where 0, 0 sits in Leaflet's coordinates; not a map limit
const CENTER = Object.freeze({ x: RESOLUTION / 2, y: -RESOLUTION / 2 });
const OFFLINE_THRESHOLD_S = 60;
const POLL_INTERVAL_MS = 3_000;
const EDGE_MARGIN = 64;

// Lines on the map: around the area with tiles, around each tile, or the same for 16x16 chunks
const GRID_LABELS = {
    'outline': 'Outline',
    'grid': 'Grid',
    'chunk-outline': 'Chunks (outline)',
    'chunk-grid': 'Chunks (grid)',
    'none': 'None',
};
const CHUNK_SIZE = 16;

// The mouse cursor over the map: CSS cursor -> name in the menu
const CURSOR_LABELS = {
    'crosshair': 'Crosshair',
    'default': 'Arrow',
    'pointer': 'Hand',
    'grab': 'Grab',
    'cell': 'Plus',
};

// How the controls are arranged. Each group is [its classes in styles.css, then the ids of what it holds];
// "wide" is for computers, tablets and phones held sideways, "phone" for windows up to 600px wide.
const LAYOUTS = {
    'bare': {
        label: 'No boxes',
        wide: [['shade'], ['g-bare g-bl', 'worldBtn', 'coords', 'dims'], ['g-bare g-br', 'scaleBar'], ['g-bare g-tr', 'recapBtn', 'playerPanelToggle', 'menuBtn']],
        phone: [['shade'], ['g-bare g-top', 'worldBtn', 'playerPanelToggle', 'menuBtn'], ['g-bare g-bl', 'coords', 'dims', 'dimDots'], ['g-tl g-recap', 'recapBtn']],
    },
    'bar': {
        label: 'Status bar',
        wide: [['g-bar', 'worldBtn', 'dims', 'coords', 'playerPanelToggle', 'menuBtn'], ['g-tr', 'recapBtn']],
        phone: [['g-sheet', 'sheetGrab', 'coords', 'playerPanelToggle', 'dims', 'worldMenu', 'sheetActions'], ['g-tr', 'recapBtn']],
    },
};

const PLAYER_VISIBILITY_MODES = ['all', 'followed-only', 'indicator-only', 'marker-only', 'none'];
const PLAYER_VISIBILITY_LABELS = {
    'all': 'All',
    'followed-only': 'Followed Only',
    'indicator-only': 'Indicator Only',
    'marker-only': 'Marker Only',
    'none': 'None',
};

// =====================================================================
// STATE
// =====================================================================

let map, tileLayer;
let intervalId = null;
let tileVersions = new Map(); // tile path -> version, for tiles that exist
let pendingFollowDimensionSwitch = false;
let gridMode = localStorage.getItem('gridMode') || (localStorage.getItem('tileOutlinesEnabled') === 'true' ? 'grid' : 'none');
let mapCursor = localStorage.getItem('mapCursor');
if (!(mapCursor in CURSOR_LABELS)) mapCursor = 'crosshair';
document.body.classList.toggle('dark', localStorage.getItem('theme') !== 'light'); // before anything is drawn
let playerVisibility = localStorage.getItem('playerVisibility') || 'none';
let followedPlayer = localStorage.getItem('followedPlayer') || null; // the selected player
let cameraFocus = localStorage.getItem('cameraFocus') === 'true'; // the map stays on them
let centerOnce = false; // jump to them once after selecting

const playerMarkers = {};
const edgeIndicatorEls = {};
const playerIconCache = new Map();
const fetchingAvatars = new Set();
const resolvedAvatarUrls = new Map();

let playerPopupOutsideHandler = null;

let layout = localStorage.getItem('layout');
if (!(layout in LAYOUTS)) layout = 'bare';
const phoneScreen = window.matchMedia('(max-width: 600px)');
const touchScreen = window.matchMedia('(pointer: coarse)');
let worlds = []; // [{ name, status }], status: open, locked, unlocked or finished
let barHeight = 0; // what the status bar covers of the map

// =====================================================================
// UTILITIES
// =====================================================================

function getCurrentDimension() {
    return localStorage.getItem('dimensionType') || 'overworld';
}

// Finished maps: shown under their own title, and cannot be deleted
const ARCHIVE_LABELS = { 'stier-v1': 'STIER v1' };

function getCurrentServer() {
    return localStorage.getItem('serverName') || 'default';
}

/** Folder in the tiles repo; the default server lives at the top. */
function getServerPrefix() {
    const server = getCurrentServer();
    return server === 'default' ? '' : `${server}/`;
}

/** Reads which worlds there are, and whether they are locked. */
async function loadWorlds() {
    try {
        const res = await fetch('/api/servers?status=true');
        // an older app.py answers with only the names
        if (res.ok) worlds = (await res.json()).map(w => typeof w === 'string' ? { name: w, status: 'open' } : w);
    } catch { }
    if (!worlds.length) worlds = [{ name: 'default', status: 'open' }];
}

function worldLabel(name) {
    return ARCHIVE_LABELS[name] ?? name;
}

async function initServerSelector() {
    await loadWorlds();
    if (!worlds.some(w => w.name === getCurrentServer())) localStorage.removeItem('serverName');

    const select = document.getElementById('serverName');
    select.replaceChildren(...worlds.map(({ name }) => new Option(worldLabel(name), name)));
    select.value = getCurrentServer();
    select.addEventListener('change', () => {
        localStorage.setItem('serverName', select.value);
        document.getElementById('dimensionType').dispatchEvent(new Event('change')); // rebuilds the map
    });
}

function isOnlineByTimestamp(last_seen) {
    return !!last_seen && (Date.now() / 1000 - last_seen) <= OFFLINE_THRESHOLD_S;
}

// "Played at least" in the player list: only players with that much play time are shown
let playedFilter = localStorage.getItem('playedFilter') || '';
let playtimes = {}; // seconds played, for the players whose statistics the mod has sent
let playtimesServer = null;

/** "30m", "5h" or "2d" in seconds, 0 for nothing, NaN for anything else. */
function parseDuration(text) {
    if (!text.trim()) return 0;
    const match = /^\s*(\d+(?:\.\d+)?)\s*([mhd])\s*$/i.exec(text);
    return match ? match[1] * { m: 60, h: 3600, d: 86400 }[match[2].toLowerCase()] : NaN;
}

function formatDuration(seconds) {
    if (seconds < 3600) return `${Math.floor(seconds / 60)}m`;
    if (seconds < 86400) return `${Math.floor(seconds / 3600)}h`;
    return `${Math.floor(seconds / 8640) / 10}d`;
}

/** Whether a player has played long enough. While the selected player is one of the others, they still show. */
function passesPlayedFilter(name) {
    const least = parseDuration(playedFilter);
    return !least || name === followedPlayer || playtimes[name] >= least;
}

/** Reads the play times, only while they are used. */
async function loadPlaytimes() {
    const server = getCurrentServer();
    if (server !== playtimesServer) { playtimes = {}; playtimesServer = null; }
    if (!playedFilter || lockedServer) return;
    try {
        const res = await fetch(`/api/playtimes?server=${server}`);
        if (!res.ok || server !== getCurrentServer()) return;
        playtimes = await res.json();
        playtimesServer = server;
    } catch { return; }
    applyPlayerVisibility();
    updatePlayerPanel();
}

/** The filter can be typed in the player list and in the menu. */
function initPlayedFilter() {
    const inputs = [...document.querySelectorAll('.played-at-least input')];
    for (const input of inputs) {
        input.value = playedFilter;
        input.addEventListener('input', () => {
            const seconds = parseDuration(input.value), wrong = Number.isNaN(seconds);
            input.parentElement.classList.toggle('wrong', wrong);
            if (wrong) return; // keeps the last one while typing
            playedFilter = seconds ? input.value.trim() : '';
            localStorage.setItem('playedFilter', playedFilter);
            for (const other of inputs) {
                if (other === input) continue;
                other.value = playedFilter;
                other.parentElement.classList.remove('wrong');
            }
            applyPlayerVisibility();
            updatePlayerPanel();
            if (playedFilter && playtimesServer !== getCurrentServer()) loadPlaytimes();
        });
    }
    loadPlaytimes();
    setInterval(loadPlaytimes, 30000); // the mod sends new ones this often
}

/** Offline players are painted together by offlineHeads. Everyone else, and whoever is selected, has a marker. */
function isPainted(name) {
    return name !== followedPlayer && !playerMarkers[name]?.online;
}

/** Returns true when a player marker should be on the map given the current visibility mode. */
function shouldShowMarker(name) {
    return !isPainted(name) && isShown(name);
}

/** Returns true when a player's head should be visible given the current visibility mode. */
function isShown(name) {
    if (!passesPlayedFilter(name)) return false;
    const v = playerVisibility;
    return v === 'all' || v === 'marker-only' || (v === 'followed-only' && followedPlayer === name);
}

/** Returns true when a player edge indicator should be visible given the current visibility mode. Offline players have none, unless selected. */
function shouldShowIndicator(name) {
    if (isPainted(name) || !passesPlayedFilter(name)) return false;
    const v = playerVisibility;
    return v === 'all' || v === 'indicator-only' || (v === 'followed-only' && followedPlayer === name);
}

/** Shows a floating element at (x, y), clamped so it stays fully within the viewport. */
function positionFloatingElement(el, x, y, margin = 8) {
    el.style.left = '0px';
    el.style.top = '0px';
    el.classList.remove('hidden');
    const { width, height } = el.getBoundingClientRect();
    el.style.left = `${Math.max(margin, Math.min(x, window.innerWidth - width - margin))}px`;
    el.style.top = `${Math.max(margin, Math.min(y, window.innerHeight - height - margin))}px`;
}

/** Copies text. navigator.clipboard only exists on HTTPS or localhost, so fall back for plain HTTP. */
function copyText(text) {
    // some browsers refuse the clipboard API; the old way below still works there
    if (navigator.clipboard) return navigator.clipboard.writeText(text).catch(() => copyWithTextarea(text));
    copyWithTextarea(text);
}

function copyWithTextarea(text) {
    const area = document.createElement('textarea');
    area.value = text;
    document.body.appendChild(area);
    area.select();
    document.execCommand('copy');
    area.remove();
}

// =====================================================================
// AVATAR & ICON
// =====================================================================

async function fetchBedrockHeadUrl(tag) {
    try {
        const res = await fetch(`/api/playerHeads?tag=${encodeURIComponent(tag)}`);
        if (!res.ok) return null;

        const { url } = await res.json();
        return url;
    } catch {
        return null;
    }
}

async function fetchAvatarAsync(playerName) {
    if (fetchingAvatars.has(playerName)) return;
    fetchingAvatars.add(playerName);

    const isBedrock = playerName.startsWith('.');
    const lookupName = isBedrock ? playerName.slice(1) : playerName;
    const javaUrl = `https://mc-heads.net/avatar/${encodeURIComponent(lookupName)}/16`;

    try {
        if (isBedrock) {
            const bedrockUrl = await fetchBedrockHeadUrl(lookupName);
            // remember a miss too, or it is looked up again on every poll
            resolvedAvatarUrls.set(playerName, bedrockUrl ?? 'images/Player.png');
        } else {
            resolvedAvatarUrls.set(playerName, javaUrl);
        }
    } catch {
        if (!isBedrock) resolvedAvatarUrls.set(playerName, javaUrl);
    }

    fetchingAvatars.delete(playerName);

    // Bust icon cache entries for this player, then refresh all related UI
    for (const key of playerIconCache.keys()) {
        if (key.startsWith(playerName + '|')) playerIconCache.delete(key);
    }
    if (playerMarkers[playerName]) refreshPlayerMarkerAppearance(playerName);
    const newUrl = resolvedAvatarUrls.get(playerName);
    if (newUrl) document.querySelectorAll(`img[alt="${playerName}"]`).forEach(img => (img.src = newUrl));
}

function getPlayerAvatarUrl(playerName) {
    const lookupName = playerName.startsWith('.') ? playerName.slice(1) : playerName;
    if (playerName.startsWith('.')) {
        const cached = resolvedAvatarUrls.get(playerName);
        if (cached) return cached;
        fetchAvatarAsync(playerName);
        return 'images/Player.png';
    }

    return `https://mc-heads.net/avatar/${encodeURIComponent(lookupName)}/16`;
}

function makeLeafletIcon(url, extraClass = '') {
    return L.icon({ iconUrl: url, iconSize: [16, 16], iconAnchor: [8, 8], className: `map-icon${extraClass}` });
}

function makePlayerIcon(playerName, { online = true, followed = false } = {}) {
    const key = `${playerName}|${online ? 1 : 0}|${followed ? 1 : 0}`;
    if (!playerIconCache.has(key)) {
        playerIconCache.set(key, makeLeafletIcon(
            getPlayerAvatarUrl(playerName),
            `${online ? ' player-online' : ' player-offline'}${followed ? ' player-followed' : ''}`
        ));
    }
    return playerIconCache.get(key);
}

const compassIcon = makeLeafletIcon('images/Compass.png');

// Pins on STIER v1 that open the 3D map (served at /3d/, a single BlueMap map called "stier").
// Add an entry to pin a base, for example:
//   { map: 'stier', name: 'Main town', x: 240, z: -1460, distance: 500 },
// x and z are block coordinates; distance is how far the camera starts from them.
const BUILDS_3D = [];

// Red pins on the players' /home spots, named like "Steve's base"
let homeLayer = null;
let homesShown = localStorage.getItem('homesShown') === 'true';
let focusedHomesOnly = localStorage.getItem('focusedHomesOnly') === 'true'; // only the selected player's

async function updateHomePins() {
    if (lockedServer) return;
    const target = map;
    let homes = [];
    try {
        const res = await fetch(`/api/homes?server=${encodeURIComponent(getCurrentServer())}&dimension=${getCurrentDimension()}`);
        if (!res.ok) return;
        homes = await res.json();
    } catch { return; } // keep the pins already shown
    if (target !== map) return; // the map was rebuilt while waiting

    if (!homesShown) homes = [];
    else if (focusedHomesOnly && followedPlayer) homes = homes.filter(h => h.owner === followedPlayer);

    const key = JSON.stringify(homes);
    if (homeLayer?.options.homesKey === key && target.hasLayer(homeLayer)) return;
    homeLayer?.remove();
    homeLayer = L.layerGroup([], { homesKey: key }).addTo(target);
    for (const home of homes) {
        const label = `${home.owner}'s ${home.name}`;
        const text = document.createElement('span'); // as text, so a name is never read as HTML
        text.textContent = label;
        L.marker([CENTER.y - home.z, CENTER.x + home.x], { icon: homeIcon(), title: label })
            .bindTooltip(text, { direction: 'top', offset: [0, -8] })
            .on('contextmenu', () => openDeleteHomeDialog(home, label))
            .addTo(homeLayer);
    }
}

/** Pins the saved builds on STIER v1, once the 3D render is on the server. */
async function add3dPins() {
    if (getCurrentServer() !== 'stier-v1' || getCurrentDimension() !== 'overworld') return;
    const target = map;
    try {
        if (!(await fetch('/3d/settings.json')).ok) return;
    } catch { return; }
    let saved = [];
    try {
        const res = await fetch(`/api/pins?server=${encodeURIComponent(getCurrentServer())}`);
        if (res.ok) saved = await res.json();
    } catch { /* the built-in pins still show */ }
    if (target !== map) return; // the map was rebuilt while waiting

    for (const pin of saved) addBuildPin(pinToBuild(pin), pin3dIcon(), target);
    for (const build of BUILDS_3D) addBuildPin(build, pin3dIcon(), target);
}

// map-icon sizes the dot like the compass at every zoom level
function pin3dIcon() {
    return L.divIcon({ className: 'map-icon pin-3d', html: '<span></span>', iconSize: [16, 16], iconAnchor: [8, 8] });
}

function pinToBuild({ id, name, x, z }) {
    return { id, map: 'stier', name, x, z, distance: 400 };
}

function homeIcon() {
    return L.divIcon({
        className: 'map-icon pin-3d home-pin', iconSize: [16, 16], iconAnchor: [8, 8],
        html: '<span><svg viewBox="0 0 24 24"><path d="m3 10 9-7 9 7v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1z" /></svg></span>',
    });
}

function openDeleteHomeDialog(home, label) {
    closeContextMenu();
    openPinDialog({
        title: `Delete ${label}? It is removed from the game.`, button: 'Delete', askName: false, busy: 'Deleting...',
        failed: 'Could not delete the home',
        send: (password) => postPins('/api/homes/delete', { server: getCurrentServer(), password, ...home }),
        onDone: () => alert('Sent. The home disappears once the Minecraft server has removed it, usually within 30 seconds.'),
    });
}

// The pinning password, kept only in this page: a reload or closing the tab forgets it
let pinPassword = '';

/**
 * The pin dialog, used to add and to delete. It asks for the password unless it was already typed.
 * send(password, name) returns the fetch response; onDone gets the parsed answer.
 */
function openPinDialog({ title, button, askName, busy, failed, send, onDone }) {
    const dialog = document.getElementById('pinDialog');
    const nameInput = document.getElementById('pinName');
    const passwordInput = document.getElementById('pinPassword');
    const status = document.getElementById('pinStatus');
    document.getElementById('pinTitle').textContent = title;
    document.getElementById('pinSubmit').textContent = button;
    nameInput.value = '';
    nameInput.required = askName;
    nameInput.style.display = askName ? '' : 'none';
    passwordInput.value = '';
    passwordInput.required = !pinPassword;
    passwordInput.style.display = pinPassword ? 'none' : '';
    status.textContent = '';
    document.getElementById('pinCancel').onclick = () => dialog.close();
    document.getElementById('pinForm').onsubmit = async (event) => {
        event.preventDefault();
        const password = pinPassword || passwordInput.value;
        status.textContent = busy;
        try {
            const res = await send(password, nameInput.value);
            if (!res.ok) {
                if (res.status === 403) {
                    pinPassword = '';
                    passwordInput.style.display = '';
                    passwordInput.required = true;
                    passwordInput.value = '';
                }
                status.textContent = res.status === 403 ? 'Wrong password' : failed;
                return;
            }
            pinPassword = password;
            onDone(await res.json());
            dialog.close();
        } catch {
            status.textContent = 'Could not reach the server';
        }
    };
    dialog.showModal();
}

function postPins(path, body) {
    return fetch(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
}

function openAddPinDialog(x, z) {
    openPinDialog({
        title: `Add a 3D pin at ${x}, ${z}`, button: 'Add', askName: true, busy: 'Adding...', failed: 'Could not add the pin',
        send: (password, name) => postPins('/api/pins', { server: getCurrentServer(), password, name, x, z }),
        onDone: (pin) => addBuildPin(pinToBuild(pin), pin3dIcon(), map),
    });
}

function openDeletePinDialog(build, marker) {
    openPinDialog({
        title: `Delete the pin "${build.name}"?`, button: 'Delete', askName: false, busy: 'Deleting...', failed: 'Could not delete the pin',
        send: (password) => postPins('/api/pins/delete', { server: getCurrentServer(), password, id: build.id }),
        onDone: () => marker.remove(),
    });
}

/** A dot that opens a preview of the build where you click it, like the right-click menu. */
function addBuildPin(build, icon, target) {
    const marker = L.marker([CENTER.y - build.z, CENTER.x + build.x], { icon, title: build.name })
        .on('click', ({ originalEvent }) => openBuildPreview(build, originalEvent.clientX, originalEvent.clientY, marker))
        .addTo(target);
}

let closeBuildPreview = () => { };

function openBuildPreview({ id: pinId, map: id, name, x, z, distance }, left, top, marker) {
    closeBuildPreview();
    closePlayerPopup();
    document.getElementById('contextMenu').classList.add('hidden');

    const url = `/3d/#${id}:${x}:80:${z}:${distance}:0:0.9:0:0:perspective`;
    const menu = document.getElementById('previewMenu');
    document.getElementById('previewName').textContent = name;
    // a new frame each time: changing the address of an old one would add to the browser history
    const frame = document.createElement('iframe');
    frame.title = `${name} preview`;
    frame.src = url;
    // only the picture: hide the viewer's toolbars
    frame.addEventListener('load', () => {
        const style = frame.contentDocument?.createElement('style');
        if (!style) return;
        style.textContent = '.control-bar, #zoom-buttons, .side-menu { display: none !important; }';
        frame.contentDocument.head.append(style);
    });
    document.getElementById('previewFrame').replaceChildren(frame);

    const target = map;
    const outside = (e) => { if (!menu.contains(e.target)) closeBuildPreview(); };
    closeBuildPreview = () => {
        menu.classList.add('hidden');
        document.getElementById('previewFrame').replaceChildren(); // stops the viewer
        document.removeEventListener('pointerdown', outside, true);
        target.off('zoomstart', closeBuildPreview);
        closeBuildPreview = () => { };
    };
    document.getElementById('previewVisitBtn').onclick = () => { window.open(url, '_blank', 'noopener'); closeBuildPreview(); };
    // only pins saved on the server can be deleted; the ones in BUILDS_3D are in the code
    const deleteBtn = document.getElementById('previewDeleteBtn');
    deleteBtn.style.display = document.getElementById('previewDeleteDivider').style.display = pinId ? '' : 'none';
    deleteBtn.onclick = () => { closeBuildPreview(); openDeletePinDialog({ id: pinId, name }, marker); };
    document.addEventListener('pointerdown', outside, true);
    target.on('zoomstart', closeBuildPreview);
    positionFloatingElement(menu, left, top);
}

// =====================================================================
// TILE MANAGEMENT
// =====================================================================

function tileKey(dimension, x, z) {
    return `${getServerPrefix()}${dimension}/tile_${x}_${z}.png`;
}

function tileUrl(key) {
    return `/tiles/${key}?v=${tileVersions.get(key)}`;
}

/** Asks which tiles exist and redraws only the ones that changed. */
async function refreshTiles() {
    const server = getCurrentServer(), dimension = getCurrentDimension();
    let tiles;
    try {
        const res = await fetch(`/api/tiles/${dimension}?server=${server}`);
        if (server === getCurrentServer()) setLocked(res.status === 401);
        if (!res.ok) return;
        tiles = await res.json();
    } catch { return; }
    if (server !== getCurrentServer() || dimension !== getCurrentDimension()) return;

    tileVersions = new Map(tiles.map(([x, z, version]) => [tileKey(dimension, x, z), version]));
    map?.getPane('tilePane')?.querySelectorAll('img[data-tile]').forEach(showTile);
    updateOverview();
    applyTileOutlineState();
}

/** Points a grid image at the current version of its tile, if the tile exists. */
function showTile(img) {
    const key = img.dataset.tile;
    if (!tileVersions.has(key)) return;
    const url = tileUrl(key);
    if (img.getAttribute('src') === url) return;
    img.style.display = 'block';
    img.src = url;
}
// Between two zoom levels Leaflet stretches the nearest one. This always takes the more detailed of the
// two and shrinks it, which stays sharp. Otherwise the same as Leaflet's own _setView.
const SharpGridLayer = L.GridLayer.extend({
    _setView(center, zoom, noPrune, noUpdate) {
        let tileZoom = Math.ceil(zoom - 1e-6);
        const { minZoom, maxZoom } = this.options;
        tileZoom = tileZoom > maxZoom || tileZoom < minZoom ? undefined : this._clampZoom(tileZoom);
        const tileZoomChanged = this.options.updateWhenZooming && tileZoom !== this._tileZoom;
        if (!noUpdate || tileZoomChanged) {
            this._tileZoom = tileZoom;
            this._abortLoading?.();
            this._updateLevels();
            this._resetGrid();
            if (tileZoom !== undefined) this._update(center);
            if (!noPrune) this._pruneTiles();
            this._noPrune = !!noPrune; // keeps the old tiles until the zoom ends
        }
        this._setZoomTransforms(center, zoom);
    },
});

const HeatmapTileLayer = SharpGridLayer.extend({
    options: {
        tileSize: TILE_SIZE,
        dimension: 'overworld',
        className: 'heatmap-grid',
        minZoom: -0.99, // from -1 the overview layer takes over
        minNativeZoom: 0,
        maxNativeZoom: 0,
    },
    createTile(coords, done) {
        const wrapper = document.createElement('div');
        wrapper.className = 'heatmap-tile-wrapper';
        wrapper.style.cssText = 'width:100%;height:100%;overflow:hidden;';
        const img = document.createElement('img');
        img.style.cssText = 'width:100%;height:100%;display:block;image-rendering:pixelated;';
        const tileX = coords.x - CENTER.x / TILE_SIZE;
        const tileZ = coords.y + CENTER.y / TILE_SIZE;
        img.dataset.tile = tileKey(this.options.dimension, tileX, tileZ);
        img.style.display = 'none'; // stays hidden until the tile exists
        img.onerror = () => { img.style.display = 'none'; };
        showTile(img);
        setTimeout(() => done(null, wrapper));
        wrapper.appendChild(img);
        return wrapper;
    },
});

function addTileLayer(dimension) {
    if (tileLayer) map.removeLayer(tileLayer);
    tileLayer = new HeatmapTileLayer({ dimension }).addTo(map);
    overviewLayer?.remove();
    overviewLayer = new OverviewLayer({ dimension })
        .on('tileunload', ({ tile }) => { tile.unloaded = true; })
        .addTo(map);
    applyTileOutlineState();
}

// Zoomed out past 0, each screen-sized canvas draws the tiles it covers, shrunk to their
// on-screen size. Only tiles in view are loaded, and no full-size copies are kept.
const MAX_SHRINK_JOBS = 8;
let shrinkJobs = 0;
const shrinkQueue = [];

function runShrinkQueue() {
    while (shrinkJobs < MAX_SHRINK_JOBS && shrinkQueue.length) {
        shrinkJobs++;
        shrinkQueue.shift()().finally(() => { shrinkJobs--; runShrinkQueue(); });
    }
}

/** Draws every tile under this canvas that is new or has changed since it was last drawn. */
function paintOverview(canvas, dimension) {
    const { coords, drawn } = canvas;
    const span = 2 ** -coords.z; // world tiles along each side
    const size = canvas.width / span; // canvas pixels per world tile
    const firstX = coords.x * span - CENTER.x / TILE_SIZE;
    const firstZ = coords.y * span + CENTER.y / TILE_SIZE;
    const root = `${getServerPrefix()}${dimension}/tile_`;
    // Go through the tiles that exist: far out, a canvas covers up to a million mostly empty spots
    for (const [key, version] of tileVersions) {
        if (!key.startsWith(root)) continue;
        const [x, z] = key.slice(root.length, -4).split('_').map(Number);
        const col = x - firstX, row = z - firstZ;
        if (col < 0 || row < 0 || col >= span || row >= span) continue;
        if (drawn.get(key) === version) continue;
        drawn.set(key, version);
        const url = tileUrl(key);
        shrinkQueue.push(async () => {
            if (canvas.unloaded || drawn.get(key) !== version) return;
            try {
                const res = await fetch(url);
                if (!res.ok) throw new Error(res.status);
                const bitmap = await createImageBitmap(await res.blob(),
                    { resizeWidth: size, resizeHeight: size, resizeQuality: 'high' });
                if (drawn.get(key) === version) {
                    const context = canvas.getContext('2d');
                    context.clearRect(col * size, row * size, size, size);
                    context.drawImage(bitmap, col * size, row * size);
                }
                bitmap.close();
            } catch {
                drawn.delete(key); // try again on the next refresh
            }
        });
    }
    runShrinkQueue();
}

const OverviewLayer = SharpGridLayer.extend({
    options: { tileSize: TILE_SIZE, dimension: 'overworld', minZoom: MIN_ZOOM, maxZoom: -1 },
    createTile(coords) {
        const canvas = document.createElement('canvas');
        canvas.className = 'overview-tile';
        canvas.width = canvas.height = Math.max(TILE_SIZE, 2 ** -coords.z); // at least 1px per world tile
        canvas.coords = coords;
        canvas.drawn = new Map();
        paintOverview(canvas, this.options.dimension);
        return canvas;
    },
});

let overviewLayer = null;

function updateOverview() {
    if (!overviewLayer) return;
    for (const { el } of Object.values(overviewLayer._tiles)) paintOverview(el, overviewLayer.options.dimension);
}
// Which of a tile's 32x32 chunks have anything drawn on them, read from the tile's image
const CHUNKS_PER_TILE = TILE_SIZE / CHUNK_SIZE;
const MAX_MASK_JOBS = 6;
const chunkMasks = new Map(); // tile path -> { url, mask }; the old mask stays until the new one is read
const maskQueue = new Map(); // tile path -> url
let maskJobs = 0;
let chunkRedraw = null;

function getChunkMask(key) {
    if (!tileVersions.has(key)) return null;
    const url = tileUrl(key), path = url.split('?')[0];
    const saved = chunkMasks.get(path);
    if (saved?.url !== url && maskQueue.get(path) !== url) {
        maskQueue.set(path, url);
        runMaskQueue();
    }
    return saved?.mask;
}

function runMaskQueue() {
    while (maskJobs < MAX_MASK_JOBS && maskQueue.size) {
        const [path, url] = maskQueue.entries().next().value;
        maskQueue.delete(path);
        const saved = chunkMasks.get(path) ?? {};
        chunkMasks.set(path, { url, mask: saved.mask });
        maskJobs++;
        readChunkMask(url)
            .then(mask => { chunkMasks.set(path, { url, mask }); })
            .catch(() => { chunkMasks.set(path, saved); }) // try again on the next refresh
            .finally(() => {
                maskJobs--;
                runMaskQueue();
                chunkRedraw ??= setTimeout(() => { chunkRedraw = null; chunkGridLayer?.redrawLines(); }, 150);
            });
    }
}

async function readChunkMask(url) {
    const res = await fetch(url);
    if (!res.ok) throw new Error(res.status);
    const bitmap = await createImageBitmap(await res.blob());
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = TILE_SIZE;
    const context = canvas.getContext('2d', { willReadFrequently: true });
    context.drawImage(bitmap, 0, 0);
    bitmap.close();
    const { data } = context.getImageData(0, 0, TILE_SIZE, TILE_SIZE);
    const mask = new Uint8Array(CHUNKS_PER_TILE ** 2);
    for (let i = 3, pixel = 0; i < data.length; i += 4, pixel++) {
        if (data[i]) mask[(pixel >> 13) * CHUNKS_PER_TILE + ((pixel & 511) >> 4)] = 1;
    }
    return mask;
}

/** Lines around the chunks that have something on them. */
const ChunkGridLayer = SharpGridLayer.extend({
    options: { tileSize: TILE_SIZE, minZoom: MIN_ZOOM, maxZoom: MAX_ZOOM, zIndex: 10, opacity: 0.25, className: 'chunk-lines' },
    createTile(coords) {
        const canvas = document.createElement('canvas');
        canvas.coords = coords;
        this.drawLines(canvas);
        return canvas;
    },
    redrawLines() {
        for (const { el } of Object.values(this._tiles)) this.drawLines(el);
    },
    drawLines(canvas) {
        const { x, y, z } = canvas.coords;
        // drawn at the size it has on the screen, so the lines are not blurred by shrinking
        const ratio = map.getZoomScale(map.getZoom(), z) * (window.devicePixelRatio || 1);
        const canvasSize = canvas.width = canvas.height = Math.round(TILE_SIZE * ratio); // this also clears it
        const thick = Math.max(1, Math.round(window.devicePixelRatio || 1));
        const context = canvas.getContext('2d');
        const boxes = gridMode === 'chunk-grid';
        const root = `${getServerPrefix()}${getCurrentDimension()}/tile_`;
        const size = CHUNK_SIZE * 2 ** z * canvasSize / TILE_SIZE; // canvas pixels per chunk
        // the canvas's corner and size in chunks
        const perCanvas = TILE_SIZE / CHUNK_SIZE / 2 ** z;
        const left = x * perCanvas - CENTER.x / CHUNK_SIZE, top = y * perCanvas + CENTER.y / CHUNK_SIZE;
        const firstX = Math.floor(left), lastX = Math.ceil(left + perCanvas) - 1;
        const firstZ = Math.floor(top), lastZ = Math.ceil(top + perCanvas) - 1;
        const tileOf = (chunk) => Math.floor(chunk / CHUNKS_PER_TILE);

        const masks = new Map();
        const maskAt = (tileX, tileZ) => {
            const id = `${tileX}_${tileZ}`;
            if (!masks.has(id)) masks.set(id, getChunkMask(`${root}${id}.png`));
            return masks.get(id);
        };
        const cell = (mask, chunkX, chunkZ) => mask ? mask[(chunkZ & 31) * CHUNKS_PER_TILE + (chunkX & 31)] : 0;

        // a chunk of 1 pixel or less: mark the pixels that have a line in them, all at once
        const image = size <= 1 ? context.createImageData(canvasSize, canvasSize) : null;
        const pixels = image && new Uint32Array(image.data.buffer);
        const pixel = (chunks) => Math.floor(chunks * size + 1e-6); // whole pixels keep the lines sharp
        const line = (px, pz, width, height) => {
            if (pixels) pixels[pz * canvasSize + px] = 0xff000000;
            else context.fillRect(px, pz, width, height);
        };

        // far out a canvas covers up to a million tiles, so go through the ones that exist instead
        const nearTiles = new Map(); // column -> rows
        const minX = tileOf(firstX), maxX = tileOf(lastX), minZ = tileOf(firstZ), maxZ = tileOf(lastZ);
        const addTile = (tileX, tileZ) => {
            if (tileX < minX || tileX > maxX || tileZ < minZ || tileZ > maxZ) return;
            if (!nearTiles.has(tileX)) nearTiles.set(tileX, new Set());
            nearTiles.get(tileX).add(tileZ);
        };
        if ((maxX - minX + 1) * (maxZ - minZ + 1) <= 256) {
            for (let tileX = minX; tileX <= maxX; tileX++) for (let tileZ = minZ; tileZ <= maxZ; tileZ++) addTile(tileX, tileZ);
        } else {
            for (const key of tileVersions.keys()) {
                if (!key.startsWith(root)) continue;
                const [tileX, tileZ] = key.slice(root.length, -4).split('_').map(Number);
                addTile(tileX, tileZ);
                addTile(tileX + 1, tileZ); // these draw its last lines
                addTile(tileX, tileZ + 1);
            }
        }

        for (const [tileX, rows] of nearTiles) {
            for (const tileZ of rows) {
                // each chunk draws its left and top side; the other two belong to the chunks after it
                const here = maskAt(tileX, tileZ), west = maskAt(tileX - 1, tileZ), north = maskAt(tileX, tileZ - 1);
                if (!here && !west && !north) continue;
                const startX = tileX * CHUNKS_PER_TILE, startZ = tileZ * CHUNKS_PER_TILE;
                for (let cz = Math.max(firstZ, startZ); cz <= Math.min(lastZ, startZ + CHUNKS_PER_TILE - 1); cz++) {
                    for (let cx = Math.max(firstX, startX); cx <= Math.min(lastX, startX + CHUNKS_PER_TILE - 1); cx++) {
                        const own = cell(here, cx, cz);
                        const before = cx === startX ? cell(west, cx - 1, cz) : cell(here, cx - 1, cz);
                        const above = cz === startZ ? cell(north, cx, cz - 1) : cell(here, cx, cz - 1);
                        const px = pixel(cx - left), pz = pixel(cz - top);
                        if (boxes ? own || before : own !== before) line(px, pz, thick, pixel(cz + 1 - top) - pz + thick);
                        if (boxes ? own || above : own !== above) line(px, pz, pixel(cx + 1 - left) - px + thick, thick);
                    }
                }
            }
        }
        if (image) context.putImageData(image, 0, 0);
    },
});
let chunkGridLayer = null;

// Lines around the tiles that exist. Grid: a box per tile. Outline: only the outer border.
let tileGridLayer = null;
let tileGridKeys = '';

function applyTileOutlineState() {
    if (!map) return;
    const mode = gridMode;
    if (mode.startsWith('chunk')) {
        tileGridLayer?.remove();
        tileGridLayer = null;
        if (chunkGridLayer && map.hasLayer(chunkGridLayer)) chunkGridLayer.redrawLines();
        else chunkGridLayer = new ChunkGridLayer().addTo(map);
        return;
    }
    chunkGridLayer?.remove();
    chunkGridLayer = null;
    if (mode === 'none') {
        tileGridLayer?.remove();
        tileGridLayer = null;
        return;
    }

    const root = `${getServerPrefix()}${getCurrentDimension()}/`;
    const keys = [...tileVersions.keys()].filter(key => key.startsWith(root)).sort();
    const state = `${mode}|${keys.join()}`;
    // nothing to redraw if the same lines are already on this map
    if (tileGridLayer && map.hasLayer(tileGridLayer) && state === tileGridKeys) return;

    const tiles = keys.map(key => key.match(/tile_(-?\d+)_(-?\d+)\.png$/).slice(1).map(Number));
    const exists = new Set(tiles.map(([x, z]) => `${x},${z}`));
    const lines = [];
    for (const [x, z] of tiles) {
        const west = CENTER.x + x * TILE_SIZE, east = west + TILE_SIZE;
        const north = CENTER.y - z * TILE_SIZE, south = north - TILE_SIZE;
        const sides = [
            [[[north, west], [north, east]], `${x},${z - 1}`],
            [[[south, west], [south, east]], `${x},${z + 1}`],
            [[[north, west], [south, west]], `${x - 1},${z}`],
            [[[north, east], [south, east]], `${x + 1},${z}`],
        ];
        for (const [line, neighbour] of sides) {
            if (mode === 'grid' || !exists.has(neighbour)) lines.push(line);
        }
    }

    tileGridLayer?.remove();
    tileGridKeys = state;
    tileGridLayer = L.polyline(lines, { interactive: false, color: '#000', opacity: 0.25, weight: 1, className: 'tile-lines' }).addTo(map);
}

/** The option after this one, back to the first after the last. */
function nextOption(options, current) {
    return options[(options.indexOf(current) + 1) % options.length];
}

function cycleGridMode() {
    gridMode = nextOption(Object.keys(GRID_LABELS), gridMode);
    localStorage.setItem('gridMode', gridMode);
    applyTileOutlineState();
}

// =====================================================================
// MAP SETUP & COORDINATES
// =====================================================================

// Glides to the new zoom level around the mouse. A single notch of the wheel is one step (0.1);
// the faster it is turned, the more each notch counts.
let wheelZoom = null;

function zoomWithWheel(e) {
    e.preventDefault();
    const now = performance.now();
    if (!wheelZoom) {
        map.stop();
        wheelZoom = { map, goal: map.getZoom(), from: map.getZoom(), last: 0, frameAt: now };
        map._moveStart(true, false);
        wheelZoom.frame = requestAnimationFrame(glideZoom);
    }
    const pixels = e.deltaY * (e.deltaMode === 1 ? 33 : e.deltaMode === 2 ? 300 : 1);
    const pause = now - Math.max(wheelZoom.last, lastWheelAt);
    const speed = 0.1 + 0.4 * Math.max(0, Math.min(1, (250 - pause) / 200)); // zoom levels per notch
    wheelZoom.last = lastWheelAt = now;
    wheelZoom.goal = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, wheelZoom.goal - Math.max(-1, Math.min(1, pixels / 100)) * speed));
    wheelZoom.mouse = map.mouseEventToContainerPoint(e);
    wheelZoom.anchor = map.containerPointToLatLng(wheelZoom.mouse); // stays under the mouse
}
let lastWheelAt = 0;

/** Where the glide comes to rest: the nearest step, but never back where it started. */
function wheelRest({ goal, from }) {
    let rest = Math.round(goal / ZOOM_STEP);
    const start = Math.round(from / ZOOM_STEP);
    if (rest === start) rest += Math.sign(goal - from);
    return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, Math.round(rest) / Math.round(1 / ZOOM_STEP)));
}

function moveWheelZoom(zoom) {
    const offset = wheelZoom.mouse.subtract(map.getSize().divideBy(2));
    const center = map.unproject(map.project(wheelZoom.anchor, zoom).subtract(offset), zoom);
    map._move(center, zoom, { pinch: true }); // as when pinching: tiles in between are only stretched
}

function glideZoom(now) {
    if (!wheelZoom) return;
    if (wheelZoom.map !== map) { wheelZoom = null; return; } // the map was rebuilt
    const rest = wheelRest(wheelZoom), current = map.getZoom();
    const share = 1 - Math.exp(-Math.max(0, now - wheelZoom.frameAt) / 60);
    wheelZoom.frameAt = now;
    if (Math.abs(rest - current) < 0.004) { endWheelZoom(); return; }
    moveWheelZoom(current + (rest - current) * share);
    wheelZoom.frame = requestAnimationFrame(glideZoom);
}

function endWheelZoom() {
    if (!wheelZoom) return;
    cancelAnimationFrame(wheelZoom.frame);
    if (wheelZoom.map === map) {
        moveWheelZoom(wheelRest(wheelZoom));
        wheelZoom = null;
        map._moveEnd(true);
    }
    wheelZoom = null;
}

function createMapInstance() {
    const savedLat = parseFloat(localStorage.getItem('mapLat')) || CENTER.y;
    const savedLng = parseFloat(localStorage.getItem('mapLng')) || CENTER.x;
    const savedZoom = parseFloat(localStorage.getItem('mapZoom')) || 0;

    map = L.map('map', {
        crs: L.CRS.Simple,
        minZoom: MIN_ZOOM, maxZoom: MAX_ZOOM,
        zoomSnap: ZOOM_STEP, zoomDelta: 1,
        scrollWheelZoom: false, // see zoomWithWheel
        zoomControl: false,
        attributionControl: false,
    }).setView([savedLat, savedLng], savedZoom);

    map.on('mousemove', ({ latlng }) => { if (!touchScreen.matches) setCoordinateDisplayFromLatLng(latlng); });
    // no mouse: the coordinates are those of the crosshair in the middle
    map.on('move', () => { if (touchScreen.matches && !syncCoordinateDisplayToFollowed()) setCoordinateDisplayFromLatLng(map.getCenter()); });
    map.on('moveend zoomend', () => {
        const c = map.getCenter();
        localStorage.setItem('mapLat', c.lat);
        localStorage.setItem('mapLng', c.lng);
        localStorage.setItem('mapZoom', map.getZoom());
        updateAllEdgeIndicators();
    });
    map.on('move zoom', updateAllEdgeIndicators);
    map.on('move zoom moveend zoomend resize', updateCrosshair);
    map.on('move zoom zoomend resize', () => placePlayerCard());
    // glide along with the head while Leaflet animates a zoom
    map.on('zoomanim', ({ center, zoom }) => placePlayerCard({ center, zoom }));
    const showZoom = () => {
        document.getElementById('zoomDisplay').textContent = (Math.round(map.getZoom() * 10) / 10 || 0).toFixed(1); // || 0: no "-0.0"
        document.body.classList.toggle('zoomed-out', map.getZoom() < 0);
        // Map icons are 16px, and 2px smaller for each level below 0 down to 4px, so they don't hide the trails
        // Players online are half as large again. All of them grow with the controls on large screens.
        const size = Math.max(4, 16 + 2 * Math.min(map.getZoom(), 0)) * remSize() / 16;
        if (size !== iconSize || !map.getContainer().style.getPropertyValue('--icon-size')) {
            iconSize = size;
            map.getContainer().style.setProperty('--icon-size', `${size}px`);
            map.getContainer().style.setProperty('--head-size', `${size * 1.5}px`);
        }
        document.body.classList.toggle('tiny-heads', map.getZoom() < -4);
        showScaleBar();
    };
    map.on('zoom zoomend resize', showZoom);
    map.on('zoomend', groupHeads);
    map.on('zoomend', () => chunkGridLayer?.redrawLines());
    map.getContainer().addEventListener('wheel', zoomWithWheel, { passive: false });
    map.on('mousedown unload', endWheelZoom);
    showZoom();
    map.createPane('offlineHeads').style.zIndex = 590; // under the markers
    offlineHeads = new OfflineHeads().addTo(map);
}

/** A round number of blocks, and a line that long. Only the "No boxes" layout shows it. */
function showScaleBar() {
    const pixels = 2 ** map.getZoom(); // per block
    const most = 6 * remSize() / pixels;
    const step = 10 ** Math.floor(Math.log10(most));
    const blocks = Math.max(1, [5, 2, 1].find(n => n * step <= most) * step);
    const bar = document.getElementById('scaleBar');
    bar.querySelector('span').textContent = `${blocks.toLocaleString('en')} block${blocks === 1 ? '' : 's'}`;
    bar.querySelector('i').style.width = `${blocks * pixels}px`;
}

function setCoordinateDisplay(mc_x, mc_z) {
    document.getElementById('x').textContent = mc_x;
    document.getElementById('z').textContent = mc_z;
    document.getElementById('tileX').textContent = Math.floor(mc_x / TILE_SIZE);
    document.getElementById('tileY').textContent = Math.floor(mc_z / TILE_SIZE);
}

function setCoordinateDisplayFromLatLng({ lng, lat }) {
    setCoordinateDisplay(Math.floor(lng - CENTER.x), Math.floor(CENTER.y - lat));
}

function syncCoordinateDisplayToFollowed() {
    if (!followedPlayer || !cameraFocus) return false;
    const entry = playerMarkers[followedPlayer];
    if (!entry) return false;
    setCoordinateDisplay(entry.mc_x, entry.mc_z);
    return true;
}

function centerToOrigin() {
    if (map) map.setView([CENTER.y, CENTER.x], map.getZoom(), { animate: true });
}

function applyMarkerTitle(marker, title) {
    if (title && marker._icon) marker._icon.title = title;
}

function addMarker(icon, y, x, title, text = '') {
    const marker = L.marker([y, x]).addTo(map);
    if (icon) marker.setIcon(icon);
    marker.bindPopup(text || `${x}, ${y}`);
    marker._cmap_title = title;
    marker.on('add', () => applyMarkerTitle(marker, title));
    applyMarkerTitle(marker, title);
    return marker;
}

function makePlayerMarker(icon, y, x, playerName) {
    const marker = L.marker([y, x], { icon });
    marker._cmap_title = playerName;
    marker.on('add', () => applyMarkerTitle(marker, playerName));
    marker.on('click', (e) => {
        L.DomEvent.stopPropagation(e);
        selectFromMap(playerName);
    });
    return marker;
}

// =====================================================================
// PLAYER VISIBILITY
// =====================================================================

function applyPlayerVisibility() {
    // Modes that can't show followed players must clear the follow state first
    if (followedPlayer && (playerVisibility === 'indicator-only' || playerVisibility === 'none')) {
        unfollowPlayer({ reapplyVisibility: false });
    }
    for (const name of Object.keys(playerMarkers)) {
        syncMarkerOnMap(name);
        if (!shouldShowIndicator(name)) edgeIndicatorEls[name]?.classList.add('hidden');
    }
    updateAllEdgeIndicators();
    groupHeads();
    offlineHeads?.refresh();
}

/** The touch crosshair gets out of the way while the selected player's head is under it. */
function updateCrosshair() {
    const marker = playerMarkers[followedPlayer]?.marker;
    const covering = !!marker && !!map?.hasLayer(marker)
        && map.latLngToContainerPoint(marker.getLatLng()).distanceTo(map.getSize().divideBy(2)) < 1.75 * remSize();
    document.querySelector('.crosshair').classList.toggle('covering', covering);
}

/** Puts a player's marker on the map or takes it off. */
function syncMarkerOnMap(name) {
    const { marker, dimension } = playerMarkers[name];
    if (!map) return;
    const wanted = shouldShowMarker(name) && dimension === getCurrentDimension();
    if (wanted !== map.hasLayer(marker)) {
        if (wanted) marker.addTo(map);
        else marker.remove();
    }
    if (name === followedPlayer) updateCrosshair();
}

function cyclePlayerVisibility() {
    playerVisibility = nextOption(PLAYER_VISIBILITY_MODES, playerVisibility);
    localStorage.setItem('playerVisibility', playerVisibility);
    applyPlayerVisibility();
}

// =====================================================================
// PLAYER FOLLOW
// =====================================================================

function switchDimension(dimension) {
    const select = document.getElementById('dimensionType');
    if (!select || !dimension || select.value === dimension) return false;
    pendingFollowDimensionSwitch = true;
    select.value = dimension;
    select.dispatchEvent(new Event('change'));
    return true;
}

function syncFollowedPlayerView(animate = true) {
    if (!map || !followedPlayer || !(cameraFocus || centerOnce)) return;
    const entry = playerMarkers[followedPlayer];
    if (!entry) return;
    syncCoordinateDisplayToFollowed();
    const currentDim = getCurrentDimension();
    if (entry.dimension && entry.dimension !== currentDim) {
        if (!pendingFollowDimensionSwitch) switchDimension(entry.dimension);
        return;
    }
    centerOnce = false;
    const target = entry.marker.getLatLng();
    if (!map.getCenter().equals(target)) map.setView(target, map.getZoom(), { animate });
}

function focusPlayer(name, { jump = true } = {}) {
    const entry = playerMarkers[name];
    if (!entry) return;
    const previous = followedPlayer;
    followedPlayer = name;
    localStorage.setItem('followedPlayer', name);
    if (previous !== name) updateHomePins();
    if (previous && previous !== name) refreshPlayerMarkerAppearance(previous);
    refreshPlayerMarkerAppearance(name);
    groupHeads();
    syncCoordinateDisplayToFollowed();
    if (playerVisibility === 'followed-only') applyPlayerVisibility();
    updatePlayerPanel();
    centerOnce = jump;
    if (jump && entry.dimension && entry.dimension !== getCurrentDimension()) {
        switchDimension(entry.dimension);
    } else {
        syncFollowedPlayerView(true);
    }
}

/**
 * Stops following the current player.
 * Pass `reapplyVisibility: false` when called from within applyPlayerVisibility to prevent recursion.
 */
function unfollowPlayer({ reapplyVisibility = true } = {}) {
    if (!followedPlayer) return;
    const name = followedPlayer;
    followedPlayer = null;
    localStorage.removeItem('followedPlayer');
    updateHomePins();
    refreshPlayerMarkerAppearance(name);
    updateCrosshair();
    groupHeads();
    if (playedFilter && reapplyVisibility) applyPlayerVisibility(); // the filter may hide them now
    if (map) setCoordinateDisplayFromLatLng(map.getCenter());
    updatePlayerPanel();
    if (reapplyVisibility && playerVisibility === 'followed-only') applyPlayerVisibility();
    if (!popupPlayer) closePlayerPopup(); // drops the small inventory
}

// =====================================================================
// PLAYER MARKERS
// =====================================================================

function refreshPlayerMarkerAppearance(name) {
    const entry = playerMarkers[name];
    if (!entry) return;
    syncMarkerOnMap(name);
    offlineHeads?.refresh();
    if (isPainted(name)) { entry.marker.unbindTooltip(); return; }
    const icon = makePlayerIcon(name, { online: entry.online, followed: followedPlayer === name });
    if (entry.marker.options.icon !== icon) entry.marker.setIcon(icon); // setIcon rebuilds the element
    applyMarkerTitle(entry.marker, name);
    // names under the players online; the selected player's goes above the head, clear of their inventory
    const side = followedPlayer === name ? 'top' : entry.online ? 'bottom' : null;
    const tooltip = entry.marker.getTooltip();
    if ((tooltip?.options.direction ?? null) === side) return;
    entry.marker.unbindTooltip();
    if (!side) return;
    const text = document.createElement('span'); // as text, so a name is never read as HTML
    text.textContent = name;
    const className = side === 'top' ? 'head-name above' : 'head-name';
    entry.marker.bindTooltip(text, { permanent: true, direction: side, className, offset: [0, 0], opacity: 1 });
}

let iconSize = 16; // of map icons, see showZoom
let offlineHeads = null;

/**
 * The heads of the offline players, painted on one canvas: hundreds of separate images
 * made the map crawl. Leaflet's canvas renderer moves and stretches it along with the map.
 */
const OfflineHeads = L.Canvas.extend({
    options: { pane: 'offlineHeads', padding: 0.3 },

    onAdd() {
        L.Canvas.prototype.onAdd.call(this);
        this._container.style.pointerEvents = 'none';
        this.on('update', this.paint, this); // the canvas was moved or stretched, and is empty again
        this._map.on('click', this._click, this);
        this._map.on('mousemove', this._hover, this);
        this.refresh();
    },

    onRemove() {
        this._map.off('click', this._click, this);
        this._map.off('mousemove', this._hover, this);
        this.off('update', this.paint, this);
        if (this._frame) cancelAnimationFrame(this._frame);
        L.Canvas.prototype.onRemove.call(this);
    },

    names() {
        const dimension = getCurrentDimension();
        return Object.keys(playerMarkers).filter(name => isPainted(name) && playerMarkers[name].dimension === dimension && isShown(name));
    },

    /** Paints again, at most once per frame. */
    refresh() {
        this._frame ??= requestAnimationFrame(() => {
            this._frame = null;
            if (this._map && !this._map._animatingZoom) this._update();
        });
    },

    /** Leaflet calls this when the canvas has to cover another part of the map. */
    _update() {
        this._shown = this.names();
        this._container.style.display = this._shown.length ? '' : 'none';
        if (this._shown.length) {
            L.Canvas.prototype._update.call(this);
        } else {
            L.Renderer.prototype._update.call(this); // still has to know where it is
            this._heads = [];
        }
    },

    paint() {
        if (!this._ctx || !this._bounds || !this._shown) return;
        const ctx = this._ctx, { min, max } = this._bounds, size = Math.max(1, Math.round(iconSize));
        this._heads = [];
        ctx.imageSmoothingEnabled = false;
        ctx.globalAlpha = 0.55;
        for (const name of this._shown) {
            const { x, y } = this._map.latLngToLayerPoint(playerMarkers[name].marker.getLatLng());
            if (x < min.x - size || x > max.x + size || y < min.y - size || y > max.y + size) continue;
            this._heads.push({ name, x, y });
            const head = this._greyHead(getPlayerAvatarUrl(name));
            if (head) ctx.drawImage(head, Math.round(x - size / 2), Math.round(y - size / 2), size, size);
        }
        ctx.globalAlpha = 1;
    },

    /** A grey copy of a player's head, or null until it has loaded. */
    _greyHead(url) {
        if (!greyHeads.has(url)) {
            greyHeads.set(url, null);
            loadCaptureImage(url).then(img => {
                if (!img) return;
                const copy = document.createElement('canvas');
                copy.width = copy.height = 16;
                const ctx = copy.getContext('2d');
                ctx.imageSmoothingEnabled = false;
                ctx.filter = 'grayscale(1)';
                ctx.drawImage(img, 0, 0, 16, 16);
                greyHeads.set(url, copy);
                offlineHeads?.refresh();
            });
        }
        return greyHeads.get(url);
    },

    /** The head under the pointer; the last one painted is on top. */
    _headAt(layerPoint) {
        const reach = Math.max(iconSize / 2, touchScreen.matches ? 14 : 4);
        return this._heads?.findLast(({ x, y }) => Math.abs(x - layerPoint.x) <= reach && Math.abs(y - layerPoint.y) <= reach)?.name;
    },

    _click(e) {
        const name = this._headAt(e.layerPoint);
        if (name) selectFromMap(name);
    },

    _hover(e) {
        const name = this._headAt(e.layerPoint) ?? '';
        if (name === this._hovered) return;
        this._hovered = name;
        this._map.getContainer().title = name;
        this._map.getContainer().style.cursor = name ? 'pointer' : mapCursor;
    },
});
const greyHeads = new Map(); // address -> grey copy

/** A click on a head on the map selects the player and opens their card. */
function selectFromMap(name) {
    focusPlayer(name, { jump: false });
    closePlayerPopup();
    openPlayerPopup(name);
}

let headGroups = null; // the badges of players standing close together
let headGroupsKey = '';

/** Replaces the heads that would cover each other by one badge. Zoomed in far, everyone is shown. */
function groupHeads() {
    if (!map) return;
    const zoom = map.getZoom(), near = 20 * remSize() / 16;
    const groups = [];
    if (zoom < 3) {
        for (const [name, { marker, online }] of Object.entries(playerMarkers)) {
            if (!online || name === followedPlayer || !map.hasLayer(marker)) continue;
            const at = map.project(marker.getLatLng(), zoom);
            const group = groups.find(g => g.at.distanceTo(at) < near);
            if (group) group.names.push(name);
            else groups.push({ at, names: [name] });
        }
    }
    const shown = groups.filter(g => g.names.length > 1);
    const grouped = new Set(shown.flatMap(g => g.names));
    for (const [name, { marker }] of Object.entries(playerMarkers)) {
        marker._icon?.classList.toggle('grouped', grouped.has(name));
        marker.getTooltip()?.getElement()?.classList.toggle('grouped', grouped.has(name));
    }

    const key = JSON.stringify([zoom, shown]);
    if (headGroups && map.hasLayer(headGroups) && key === headGroupsKey) return;
    headGroupsKey = key;
    headGroups?.remove();
    headGroups = L.layerGroup().addTo(map);
    for (const { names } of shown) {
        const badge = document.createElement('div');
        badge.append(...names.slice(0, 3).map(headImage), String(names.length));
        const bounds = L.latLngBounds(names.map(name => playerMarkers[name].marker.getLatLng()));
        L.marker(bounds.getCenter(), { icon: L.divIcon({ className: 'head-group', html: badge }), title: names.join(', ') })
            .on('click', () => map.setView(bounds.getCenter(), Math.min(3, Math.max(zoom + 1, map.getBoundsZoom(bounds.pad(0.5))))))
            .addTo(headGroups);
    }
}

function headImage(name) {
    const img = document.createElement('img');
    img.src = getPlayerAvatarUrl(name);
    img.alt = name;
    img.loading = 'lazy';
    return img;
}

function setMarkerOnline(name, online) {
    const entry = playerMarkers[name];
    if (!entry) return;
    entry.online = online;
    refreshPlayerMarkerAppearance(name);
    updateEdgeIndicator(name);
    updatePlayerPanel();
}

function updateOrAddPlayerMarker(playerName, dimension, mapX, mapY, mc_x, mc_z, online, last_seen) {
    const inCurrentDim = dimension === getCurrentDimension();
    let entry = playerMarkers[playerName];

    if (entry && entry.online === online && entry.last_seen === last_seen && entry.dimension === dimension
        && entry.mc_x === mc_x && entry.mc_z === mc_z) return; // most players, on every poll

    // Update mutable metadata on existing entry
    if (entry) Object.assign(entry, { dimension, last_seen, mc_x, mc_z });

    if (!inCurrentDim) {
        // Player is in a different dimension — track position but keep off the map
        if (!entry) {
            const marker = L.marker([mapY, mapX]);
            marker._cmap_title = playerName;
            marker.on('add', () => applyMarkerTitle(marker, playerName));
            marker.on('click', (e) => {
                L.DomEvent.stopPropagation(e);
                openPlayerPopup(playerName);
            });
            playerMarkers[playerName] = { marker, online, mc_x, mc_z, dimension, last_seen, playerName };
        } else if (entry.online !== online) {
            entry.online = online;
        }
        refreshPlayerMarkerAppearance(playerName);
        removeEdgeIndicator(playerName);
        return; // updatePlayerMarkers refreshes the panel once, after all players
    }

    // Player is in the current dimension
    if (entry) {
        const at = entry.marker.getLatLng();
        if (at.lat !== mapY || at.lng !== mapX) entry.marker.setLatLng([mapY, mapX]);
        if (entry.online !== online) setMarkerOnline(playerName, online);
    } else {
        const marker = makePlayerMarker(makePlayerIcon(playerName, { online }), mapY, mapX, playerName);
        playerMarkers[playerName] = { marker, online, mc_x, mc_z, dimension, last_seen, playerName };
    }
    syncMarkerOnMap(playerName);
    refreshPlayerMarkerAppearance(playerName);
    updateEdgeIndicator(playerName);
    if (playerName === followedPlayer) syncCoordinateDisplayToFollowed();
}

async function fetchPlayerData() {
    try {
        const server = getCurrentServer();
        const res = await fetch(`/api/players?server=${server}`);
        if (!res.ok) return null;
        const all = await res.json();
        if (server !== getCurrentServer()) return null; // switched while waiting
        // bots (bot_ names) are left off the map and the player list
        return all.filter(p => !p.player_name.toLowerCase().startsWith('bot_'))
            .map(p => ({ ...p, online: isOnlineByTimestamp(p.last_seen) }));
    } catch {
        return null;
    }
}

async function updatePlayerMarkers() {
    if (lockedServer) { updatePlayerPanel(); return; }
    const data = await fetchPlayerData();
    if (!data) return;
    for (const { player_name, x, z, dimension, online, last_seen } of data) {
        updateOrAddPlayerMarker(player_name, dimension, x + 0.5 + CENTER.x, CENTER.y - z - 0.5, x, z, online, last_seen); // +0.5: middle of the block
    }
    syncFollowedPlayerView(true);
    groupHeads();
    updatePlayerPanel();
    updateAllEdgeIndicators();
    showFollowedCard();
    const open = popupPlayer && playerMarkers[popupPlayer], place = document.querySelector('#playerPopupCoords span');
    if (open && place.textContent !== 'Copied!') {
        place.textContent = `${open.mc_x}, ${open.mc_z}`;
        document.getElementById('playerPopupBlock').setAttribute('class', `block ${open.dimension}`);
    }
    placePlayerCard();
}

// =====================================================================
// EDGE INDICATORS
// =====================================================================

function getOrCreateEdgeEl(name) {
    if (edgeIndicatorEls[name]) return edgeIndicatorEls[name];
    const el = document.createElement('div');
    el.className = 'edge-indicator';
    el.title = name;
    el.innerHTML = `<img class="edge-sprite" src="${getPlayerAvatarUrl(name)}" alt="${name}">`;
    el.addEventListener('click', () => focusPlayer(name));
    document.getElementById('edgeIndicators').appendChild(el);
    return (edgeIndicatorEls[name] = el);
}

function removeEdgeIndicator(name) {
    edgeIndicatorEls[name]?.remove();
    delete edgeIndicatorEls[name];
}

function getVisibleViewportHeight() {
    return window.visualViewport?.height ?? window.innerHeight;
}

/**
 * Places the head at the screen edge that points to a player who is out of view.
 * Called for everyone on every move of the map, so it reads no sizes of its own
 * and only moves the head with a transform: neither makes the browser lay out the page again.
 */
function updateEdgeIndicator(name, { W, H } = edgeArea()) {
    const entry = playerMarkers[name];
    if (!entry || (entry.dimension && entry.dimension !== getCurrentDimension())) { removeEdgeIndicator(name); return; }
    if (!shouldShowIndicator(name)) { edgeIndicatorEls[name]?.classList.add('hidden'); return; }

    const pt = map.latLngToContainerPoint(entry.marker.getLatLng());
    const pad = 24;
    const onScreen = pt.x >= pad && pt.x <= W - pad && pt.y >= pad && pt.y <= H - pad;
    if (onScreen) { edgeIndicatorEls[name]?.classList.add('hidden'); return; }

    const el = getOrCreateEdgeEl(name);
    el.classList.remove('hidden');
    el.classList.toggle('offline', !entry.online);

    const cx = W / 2, cy = (H - barHeight) / 2; // above the status bar
    const dx = pt.x - cx, dy = pt.y - cy;
    const halfW = cx - EDGE_MARGIN / 2, halfH = cy - EDGE_MARGIN;
    const absDx = Math.abs(dx), absDy = Math.abs(dy);
    let ex, ey;
    if (absDx < 0.001 && absDy < 0.001) {
        ex = cx; ey = EDGE_MARGIN;
    } else if (absDx === 0 || halfW / absDx >= halfH / absDy) {
        ey = cy + Math.sign(dy) * halfH;
        ex = cx + (absDy > 0.001 ? dx * (halfH / absDy) : 0);
    } else {
        ex = cx + Math.sign(dx) * halfW;
        ey = cy + (absDx > 0.001 ? dy * (halfW / absDx) : 0);
    }
    el.style.transform = `translate(${Math.round(ex - 10)}px, ${Math.round(ey - 10)}px)`;
}

function edgeArea() {
    return { W: map.getSize().x, H: getVisibleViewportHeight() };
}

function updateAllEdgeIndicators() {
    if (!map) return;
    const area = edgeArea();
    for (const name of Object.keys(playerMarkers)) updateEdgeIndicator(name, area);
}

// =====================================================================
// PLAYER PANEL
// =====================================================================

let shownHeads = '';
let shownRows = '';

/** The button: the selected player's head first, then others who are online, and how many there are. */
function updatePlayerToggle(online, total) {
    document.getElementById('playersOnline').textContent = online.length;
    document.getElementById('playersAll').textContent = total;
    const heads = [...new Set([followedPlayer, ...online].filter(name => playerMarkers[name]))].slice(0, 3);
    if (heads.join() === shownHeads) return;
    shownHeads = heads.join();
    const box = document.getElementById('playerHeads');
    if (heads.length) { box.replaceChildren(...heads.map(headImage)); return; }
    const nobody = new Image();
    nobody.src = 'images/Player.png';
    nobody.alt = '';
    box.replaceChildren(nobody);
}

function timeAgo(last_seen) {
    const minutes = Math.floor((Date.now() / 1000 - last_seen) / 60);
    if (!last_seen || !Number.isFinite(minutes)) return '';
    if (minutes < 60) return `${Math.max(1, minutes)} min ago`;
    if (minutes < 60 * 24) return `${Math.floor(minutes / 60)} h ago`;
    const days = Math.floor(minutes / 60 / 24);
    return days === 1 ? 'Yesterday' : `${days} days ago`;
}

function blockIcon(dimension) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', `block ${dimension}`);
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('role', 'img');
    svg.setAttribute('aria-label', dimensionLabel(dimension));
    svg.innerHTML = '<use href="#blockShape" />';
    return svg;
}

function playerRow(name) {
    const { online, mc_x, mc_z, dimension, last_seen } = playerMarkers[name];
    const row = document.createElement('button');
    row.type = 'button';
    row.className = `player-row${online ? '' : ' offline'}${name === followedPlayer ? ' followed' : ''}`;
    const text = document.createElement('span'), title = document.createElement('b'), place = document.createElement('small');
    title.textContent = name;
    place.textContent = `${mc_x}, ${mc_z}`;
    text.append(title, place);
    row.append(headImage(name), text);
    if (name === followedPlayer) {
        const tag = document.createElement('em');
        tag.textContent = cameraFocus ? 'Following' : 'Selected';
        row.append(tag);
    } else if (!online) {
        const seen = document.createElement('small');
        seen.textContent = playedFilter && name in playtimes ? formatDuration(playtimes[name]) : timeAgo(last_seen);
        row.append(seen);
    }
    if (dimension) row.append(blockIcon(dimension));
    row.onclick = () => {
        if (playerVisibility === 'indicator-only' || playerVisibility === 'none') {
            // players are hidden, so nobody can be selected: only go to where they are
            map.setView(playerMarkers[name].marker.getLatLng(), map.getZoom(), { animate: false });
            chooseDimension(dimension);
        } else {
            followedPlayer === name ? unfollowPlayer() : focusPlayer(name);
        }
        if (isPhone()) closePops(); // the list covers the map there
    };
    return row;
}

function updatePlayerPanel() {
    const names = Object.keys(playerMarkers).sort((a, b) => a.localeCompare(b));
    const online = names.filter(name => playerMarkers[name].online);
    updatePlayerToggle(online, names.length);
    if (document.getElementById('playerPanelDropdown').classList.contains('hidden')) return; // filled when it opens

    const search = document.getElementById('playerSearch').value.trim().toLowerCase();
    const matches = names.filter(name => name.toLowerCase().includes(search) && passesPlayedFilter(name));
    const list = document.getElementById('playerPanelList');
    // drawn again only when something in it changed
    const key = JSON.stringify([matches.map(name => { const p = playerMarkers[name]; return [name, p.online, p.mc_x, p.mc_z, p.dimension, p.last_seen, playedFilter && playtimes[name]]; }), followedPlayer, cameraFocus, lockedServer]);
    if (list.childElementCount && key === shownRows) return;
    shownRows = key;
    const rows = [];
    for (const [title, isOnline] of [['Online', true], ['Offline', false]]) {
        const part = matches.filter(name => playerMarkers[name].online === isOnline);
        if (!part.length) continue;
        if (isOnline) part.sort((a, b) => (b === followedPlayer) - (a === followedPlayer)); // the selected one first
        else part.sort((a, b) => (b === followedPlayer) - (a === followedPlayer) || (playerMarkers[b].last_seen ?? 0) - (playerMarkers[a].last_seen ?? 0));
        const heading = document.createElement('div');
        heading.className = 'player-section';
        heading.append(...[title, part.length].map(text => Object.assign(document.createElement('span'), { textContent: text })));
        rows.push(heading, ...part.map(playerRow));
    }
    if (!rows.length) {
        const empty = document.createElement('div');
        empty.className = 'player-empty';
        empty.textContent = lockedServer ? 'This world is locked' : names.length && playedFilter && !search ? 'Nobody has played that long' : names.length ? 'No player with that name' : 'No players yet';
        rows.push(empty);
    }
    const scrolled = list.scrollTop;
    list.replaceChildren(...rows);
    list.scrollTop = scrolled;
}

// =====================================================================
// LAYOUT
// =====================================================================

function remSize() {
    return parseFloat(getComputedStyle(document.documentElement).fontSize);
}

function isPhone() {
    return phoneScreen.matches;
}

function dimensionLabel(dimension) {
    return document.querySelector(`#dimensionType option[value="${dimension}"]`)?.textContent ?? dimension;
}

/** Groups the controls the way the chosen layout wants them on this size of screen. */
function applyLayout() {
    closePops();
    const { body } = document;
    body.dataset.layout = layout;
    body.classList.toggle('phone', isPhone());
    body.classList.toggle('touch', touchScreen.matches);

    const hud = document.getElementById('hud'), parts = document.getElementById('parts');
    const worldMenu = document.getElementById('worldMenu');
    for (const group of [...hud.children]) parts.append(...group.children); // back where they came from
    body.append(worldMenu);
    hud.replaceChildren(...LAYOUTS[layout][isPhone() ? 'phone' : 'wide'].map(([classes, ...ids]) => {
        const group = document.createElement('div');
        group.className = `g ${classes}`;
        group.append(...ids.map(id => document.getElementById(id)));
        return group;
    }));
    // the status bar's panel on a phone holds the list of worlds itself
    const inline = hud.contains(worldMenu);
    worldMenu.classList.toggle('inline', inline);
    worldMenu.classList.toggle('hidden', !inline);
    worldMenu.removeAttribute('style');

    barHeight = hud.querySelector('.g-bar, .g-sheet')?.offsetHeight ?? 0;
    showSelection();
    if (map) { updateAllEdgeIndicators(); placePlayerCard(); }
}

function cycleLayout() {
    layout = nextOption(Object.keys(LAYOUTS), layout);
    localStorage.setItem('layout', layout);
    applyLayout();
}

const WORLD_STATUS = {
    open: { text: 'Open to everyone', icon: '<circle cx="12" cy="12" r="10" /><path d="M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20" /><path d="M2 12h20" />' },
    locked: { text: 'Needs a password', icon: '<rect x="3" y="11" width="18" height="11" rx="2" /><path d="M7 11V7a5 5 0 0 1 10 0v4" />' },
    unlocked: { text: 'Unlocked in this browser', icon: '<rect x="3" y="11" width="18" height="11" rx="2" /><path d="M7 11V7a5 5 0 0 1 9.9-1" />' },
    finished: { text: 'Finished map', icon: '<path d="M5 22V4" /><path d="M5 4h13l-3 4.5L18 13H5" />' },
};

function lineIcon(shapes) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', 'ctx-icon');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    svg.innerHTML = shapes;
    return svg;
}

/** Shows the chosen world and dimension on the controls. */
function showSelection() {
    const server = getCurrentServer(), dimension = getCurrentDimension();
    const statusOf = ({ status }) => WORLD_STATUS[status] ?? WORLD_STATUS.open;
    const current = worlds.find(w => w.name === server) ?? { name: server, status: 'open' };

    document.querySelectorAll('.world-name').forEach(el => { el.textContent = worldLabel(server); });
    document.getElementById('worldBtn').title = `World: ${worldLabel(server)}`;
    document.querySelector('.world-icon').replaceChildren(lineIcon(statusOf(current).icon));
    document.getElementById('worldList').replaceChildren(...worlds.map(world => {
        const row = document.createElement('button');
        row.type = 'button';
        row.className = 'world-row';
        row.setAttribute('aria-current', String(world.name === server));
        const text = document.createElement('span'), title = document.createElement('b'), note = document.createElement('small');
        title.textContent = worldLabel(world.name);
        note.textContent = statusOf(world).text;
        text.append(title, note);
        row.append(lineIcon(statusOf(world).icon), text);
        if (world.name === server) row.append(lineIcon('<path d="M20 6 9 17l-5-5" />'));
        row.onclick = () => {
            closePops();
            if (world.name === getCurrentServer()) return;
            const select = document.getElementById('serverName');
            select.value = world.name;
            select.dispatchEvent(new Event('change'));
        };
        return row;
    }));
    document.getElementById('recapBtn').hidden = server !== 'stier-v1';

    const buttons = [...document.querySelectorAll('#dims button')];
    buttons.forEach((button, i) => {
        const chosen = button.dataset.dimension === dimension;
        button.setAttribute('aria-pressed', String(chosen));
        button.title = dimensionLabel(button.dataset.dimension);
        document.getElementById('dimDots').children[i].classList.toggle('on', chosen);
    });
    document.querySelector('.sub-world .block').setAttribute('class', `block ${dimension}`);
    scrollToDimension();
}

// ---- "No boxes" on a phone: the dimensions are a strip of large names to swipe

function dimensionStrip() {
    const dims = document.getElementById('dims');
    return layout === 'bare' && isPhone() && dims.offsetWidth ? dims : null;
}

function scrollToDimension() {
    const strip = dimensionStrip();
    if (!strip) return;
    const button = strip.querySelector('[aria-pressed="true"]');
    strip.scrollTo({ left: button.offsetLeft - strip.firstElementChild.offsetLeft, behavior: 'instant' });
}

function pickSwipedDimension() {
    const strip = dimensionStrip();
    if (!strip) return;
    const start = strip.firstElementChild.offsetLeft;
    const nearest = [...strip.children].reduce((a, b) =>
        Math.abs(b.offsetLeft - start - strip.scrollLeft) < Math.abs(a.offsetLeft - start - strip.scrollLeft) ? b : a);
    chooseDimension(nearest.dataset.dimension);
}

function chooseDimension(dimension) {
    if (dimension === getCurrentDimension()) return;
    const select = document.getElementById('dimensionType');
    select.value = dimension;
    select.dispatchEvent(new Event('change'));
}

// ---- panels that open from a button

const POPS = { worldMenu: 'worldBtn', playerPanelDropdown: 'playerPanelToggle' };

function closePops() {
    for (const [id, button] of Object.entries(POPS)) {
        const pop = document.getElementById(id);
        if (!pop.classList.contains('inline')) pop.classList.add('hidden');
        document.getElementById(button).setAttribute('aria-expanded', 'false');
    }
    document.querySelector('.g-sheet')?.classList.remove('open');
}

function togglePop(id) {
    const pop = document.getElementById(id), button = document.getElementById(POPS[id]);
    const open = pop.classList.contains('hidden');
    closeContextMenu();
    closeBuildPreview();
    if (popupPlayer) closePlayerPopup();
    closePops();
    if (!open) return;
    pop.classList.remove('hidden');
    button.setAttribute('aria-expanded', 'true');
    if (id === 'playerPanelDropdown') {
        document.getElementById('playerSearch').value = '';
        updatePlayerPanel();
        document.getElementById('playerPanelList').scrollTop = 0;
    }
    placePop(pop, button);
}

/** Puts a panel above or below its button, where there is more room. On phones styles.css places it. */
function placePop(pop, button) {
    pop.removeAttribute('style');
    if (isPhone()) return;
    const gap = 8;
    const from = button.getBoundingClientRect();
    const set = (styles) => { for (const [name, value] of Object.entries(styles)) pop.style[name] = `${Math.round(value)}px`; };
    const tallest = 36 * remSize();
    if (from.top + from.bottom < innerHeight) set({ top: from.bottom + gap, maxHeight: Math.min(innerHeight - from.bottom - 2 * gap, tallest) });
    else set({ bottom: innerHeight - from.top + gap, maxHeight: Math.min(from.top - 2 * gap, tallest) });
    const left = from.left + from.right > innerWidth ? from.right - pop.offsetWidth : from.left;
    set({ left: Math.max(gap, Math.min(left, innerWidth - pop.offsetWidth - gap)) });
}

/** The handle of a panel on a phone: a tap, or a swipe up or down. */
function onHandle(handle, { tap, up, down }) {
    let startY = 0, swiped = false;
    handle.addEventListener('pointerdown', (e) => { startY = e.clientY; swiped = false; handle.setPointerCapture(e.pointerId); });
    handle.addEventListener('pointerup', (e) => {
        const moved = e.clientY - startY;
        if (Math.abs(moved) <= 20) return; // a tap, which arrives as a click
        swiped = true;
        // after that click, or it would land on what is under a panel that just closed
        setTimeout(() => (moved < 0 ? up : down)?.(), 0);
    });
    handle.addEventListener('click', (e) => { e.stopPropagation(); if (!swiped) tap(); swiped = false; });
}

function initControls() {
    applyLayout();
    const byId = (id) => document.getElementById(id);
    for (const [id, button] of Object.entries(POPS)) {
        byId(button).addEventListener('click', (e) => { e.stopPropagation(); togglePop(id); });
        onHandle(byId(id).querySelector('.grab'), { tap: closePops, down: closePops });
    }
    onHandle(byId('contextMenu').querySelector('.grab'), { tap: closeContextMenu, down: closeContextMenu });
    onHandle(byId('playerPopup').querySelector('.grab'), { tap: closePlayerPopup, down: closePlayerPopup });
    const openSheet = (open) => {
        if (open) { closeContextMenu(); closePlayerPopup(); }
        byId('hud').querySelector('.g-sheet')?.classList.toggle('open', open);
    };
    const sheetIsOpen = () => !!byId('hud').querySelector('.g-sheet.open');
    onHandle(byId('sheetGrab'), { tap: () => openSheet(!sheetIsOpen()), up: () => openSheet(true), down: () => openSheet(false) });
    byId('coords').addEventListener('click', (e) => {
        if (!e.target.closest('.g-sheet')) return;
        e.stopPropagation();
        openSheet(!sheetIsOpen());
    });

    byId('dims').addEventListener('click', (e) => {
        const button = e.target.closest('button');
        if (button) chooseDimension(button.dataset.dimension);
    });
    let settled = null;
    byId('dims').addEventListener('scroll', () => { clearTimeout(settled); settled = setTimeout(pickSwipedDimension, 160); });

    byId('playerSearch').addEventListener('input', updatePlayerPanel);
    initPlayedFilter();
    initMiniToggle();
    byId('worldMenu').addEventListener('click', (e) => { if (e.target === byId('worldMenu')) closePops(); }); // beside the names
    byId('sheetGridBtn').onclick = cycleGridMode;
    byId('sheetShotBtn').onclick = () => { closePops(); screenshotScreen(); };
    byId('menuBtn').onclick = byId('sheetMoreBtn').onclick = () => { closePops(); openMenuFromButton(); };
    byId('otherWorldsBtn').onclick = (e) => {
        e.stopPropagation();
        if (byId('worldMenu').classList.contains('inline')) openSheet(true);
        else if (byId('worldMenu').classList.contains('hidden')) togglePop('worldMenu');
    };

    document.addEventListener('click', (e) => {
        if (!e.target.closest('.pop, .g-sheet')) closePops();
    });
    document.addEventListener('keydown', (e) => {
        if (e.key !== 'Escape') return;
        closePops();
        closeContextMenu();
        closePlayerPopup();
    });
    phoneScreen.addEventListener('change', applyLayout);
    touchScreen.addEventListener('change', applyLayout);
    let width = window.innerWidth; // the height alone changes when a phone's keyboard opens
    window.addEventListener('resize', () => { if (window.innerWidth !== width) { width = window.innerWidth; closePops(); } });
}

// =====================================================================
// PLAYER POPUP
// =====================================================================

// The card is either opened by clicking a head (popupPlayer), or is the small
// inventory that stays beside the followed player. Both stick to the head.
let popupPlayer = null;
let liveInventory = null; // the connection that brings the shown player's inventory

/** Keeps the card beside its player's head, scaled to the zoom. */
function placePlayerCard(zoomTo) {
    const popup = document.getElementById('playerPopup');
    if (popup.classList.contains('hidden')) return;
    const entry = playerMarkers[popup.dataset.player];
    const gone = !entry || !map.hasLayer(entry.marker);
    popup.style.visibility = gone ? 'hidden' : '';
    if (gone) return;

    popup.classList.toggle('zooming', !!zoomTo);
    const mini = popup.classList.contains('mini');
    // on phones the full card comes up from the bottom
    if (!mini && isPhone()) {
        popup.style.transform = '';
        return;
    }

    const zoom = zoomTo ? zoomTo.zoom : map.getZoom();
    // the small inventory shrinks with the map; the full card stays large enough to read
    const scale = mini ? Math.max(0.55, Math.min(1 + zoom * 0.15, 1.3)) : 1;
    const at = entry.marker.getLatLng();
    const size = map.getSize();
    const pt = zoomTo
        ? map.project(at, zoom).subtract(map.project(zoomTo.center, zoom)).add(size.divideBy(2))
        : map.latLngToContainerPoint(at);

    const width = popup.offsetWidth * scale, height = popup.offsetHeight * scale;
    const gap = 14;
    const left = pt.x + gap + width > size.x && pt.x - gap - width >= 0 ? pt.x - gap - width : pt.x + gap;
    let top = pt.y - 8;
    // while the head is on screen, keep the card from hanging off the top or bottom
    if (pt.y >= 0 && pt.y <= size.y) top = Math.max(8, Math.min(top, size.y - height - 8));
    popup.style.left = `${Math.round(left)}px`;
    popup.style.top = `${Math.round(top)}px`;
    popup.style.transform = `scale(${scale})`;
}

/** The button on the small inventory folds it away, and brings it back. */
function initMiniToggle() {
    const popup = document.getElementById('playerPopup');
    const button = document.getElementById('miniToggle');
    const show = (folded) => {
        popup.classList.toggle('folded', folded);
        button.title = folded ? 'Show inventory' : 'Hide inventory';
        button.setAttribute('aria-label', button.title);
    };
    show(localStorage.getItem('miniFolded') === 'true');
    button.addEventListener('click', (e) => {
        e.stopPropagation();
        const folded = !popup.classList.contains('folded');
        localStorage.setItem('miniFolded', String(folded));
        show(folded);
        placePlayerCard();
    });
}

/** Shows the followed player's small inventory unless a card was clicked open. */
function showFollowedCard() {
    if (popupPlayer || !followedPlayer || !playerMarkers[followedPlayer]) return;
    const popup = document.getElementById('playerPopup');
    const same = popup.classList.contains('mini') && popup.dataset.player === followedPlayer;
    if (same) return; // keeps itself up to date
    popup.classList.add('mini');
    if (!same) popup.classList.remove('with-items');
    popup.classList.remove('hidden');
    showPopupInventory(followedPlayer);
}

function closePlayerPopup() {
    popupPlayer = null;
    const popup = document.getElementById('playerPopup');
    popup.classList.add('hidden');
    popup.classList.remove('mini');
    stopLiveInventory();
    if (playerPopupOutsideHandler) {
        document.removeEventListener('click', playerPopupOutsideHandler);
        playerPopupOutsideHandler = null;
    }
    showFollowedCard();
}

function inventorySlot(item) {
    const slot = document.createElement('div');
    slot.className = item?.ench ? 'inv-slot enchanted' : 'inv-slot';
    if (!item) return slot;
    const img = document.createElement('img');
    img.src = `/textures/${encodeURIComponent(item.id)}.png`;
    img.alt = item.id.replaceAll('_', ' ');
    slot.append(img);
    if (item.n > 1) {
        const count = document.createElement('span');
        count.textContent = item.n;
        slot.append(count);
    }
    return slot;
}

function inventoryGrid(items) {
    const grid = document.createElement('div');
    grid.className = 'inv-grid';
    grid.append(...items.map(inventorySlot));
    return grid;
}

function stopLiveInventory() {
    liveInventory?.close();
    liveInventory = null;
}

/** Shows the inventory and ender chest on the card, if the mod has sent them, and every change to them right away. */
function showPopupInventory(name) {
    const popup = document.getElementById('playerPopup');
    if (popup.dataset.player !== name) {
        popup.classList.remove('with-items');
        document.getElementById('playerPopupItems').replaceChildren();
        document.getElementById('playerPopupEnder').replaceChildren();
    }
    popup.dataset.player = name;
    placePlayerCard();

    stopLiveInventory();
    const query = `server=${getCurrentServer()}&player=${encodeURIComponent(name)}`;
    const live = liveInventory = new EventSource(`/api/inventory/live?${query}`);
    live.onmessage = ({ data }) => { if (live === liveInventory) showSnapshot(JSON.parse(data)); };
    live.onerror = async () => {
        // it connects again by itself, unless the server refused: then at least show it once
        if (live.readyState !== EventSource.CLOSED || live !== liveInventory) return;
        try {
            const res = await fetch(`/api/inventory?${query}`);
            if (res.ok && live === liveInventory) showSnapshot(await res.json());
        } catch { }
    };
}

function showSnapshot(snapshot) {
    const popup = document.getElementById('playerPopup');
    const bag = document.getElementById('playerPopupItems');
    const ender = document.getElementById('playerPopupEnder');
    const heading = (text, items) => {
        const node = document.createElement('div');
        node.className = 'inv-label';
        node.append(`${text} (${items.filter(Boolean).length})`);
        return node;
    };
    // armour and offhand beside the title, the three inventory rows, then the hotbar
    const title = heading('Inventory', snapshot.inventory);
    title.append(inventoryGrid(snapshot.worn));
    bag.replaceChildren(title, inventoryGrid(snapshot.inventory.slice(9)), inventoryGrid(snapshot.inventory.slice(0, 9)));
    ender.replaceChildren(inventoryGrid(snapshot.ender));
    document.querySelector('#enderBtn span').textContent = `Ender chest (${snapshot.ender.filter(Boolean).length})`;
    showCardStats(snapshot.stats ?? {});
    popup.classList.add('with-items');
    placePlayerCard();
}

function showCardStats({ play_ticks, deaths, mob_kills, level }) {
    const hours = play_ticks / 72000; // 20 ticks a second
    const stats = [
        ['Played', play_ticks === undefined ? undefined : hours < 1 ? `${Math.floor(hours * 60)} min` : `${Math.floor(hours).toLocaleString('en')} h`],
        ['Deaths', deaths], ['Mobs', mob_kills], ['Level', level],
    ].filter(([, value]) => value !== undefined);
    document.getElementById('playerPopupStats').replaceChildren(...stats.map(([label, value]) => {
        const box = document.createElement('span'), number = document.createElement('b');
        number.textContent = value.toLocaleString('en');
        box.append(number, label);
        return box;
    }));
}

function openPlayerPopup(name) {
    const entry = playerMarkers[name];
    if (!entry) return;
    closePlayerPopup();
    popupPlayer = name;

    const popup = document.getElementById('playerPopup');
    popup.classList.remove('mini', 'with-items', 'hidden');
    popup.dataset.player = '';
    const avatar = document.getElementById('playerPopupAvatar');
    avatar.src = getPlayerAvatarUrl(name);
    avatar.alt = name;
    const nameEl = document.getElementById('playerPopupName');
    nameEl.textContent = name;
    nameEl.title = `${name} (click to copy)`;
    nameEl.onclick = async () => {
        await copyText(name);
        nameEl.textContent = 'Copied!';
        setTimeout(() => { if (nameEl.textContent === 'Copied!') nameEl.textContent = name; }, 900);
    };
    const coords = document.getElementById('playerPopupCoords');
    coords.querySelector('span').textContent = `${entry.mc_x}, ${entry.mc_z}`;
    coords.onclick = async () => {
        await copyText(`${entry.mc_x}, ${entry.mc_z}`);
        coords.querySelector('span').textContent = 'Copied!';
        setTimeout(() => { if (popupPlayer === name) coords.querySelector('span').textContent = `${entry.mc_x}, ${entry.mc_z}`; }, 900);
    };
    document.getElementById('playerPopupBlock').setAttribute('class', `block ${entry.dimension}`);

    // Follow: the map stays on them. Select: only marks them.
    const following = followedPlayer === name && cameraFocus;
    const followBtn = document.getElementById('playerPopupFollowBtn');
    followBtn.textContent = following ? 'Stop following' : 'Follow';
    followBtn.onclick = () => {
        setCameraFocus(!following);
        if (!following) focusPlayer(name);
        closePlayerPopup();
    };
    const selectBtn = document.getElementById('playerPopupSelectBtn');
    selectBtn.textContent = followedPlayer === name ? 'Unselect' : 'Select';
    selectBtn.onclick = () => {
        followedPlayer === name ? unfollowPlayer() : focusPlayer(name);
        closePlayerPopup();
    };
    const enderBtn = document.getElementById('enderBtn');
    enderBtn.onclick = () => {
        enderBtn.setAttribute('aria-expanded', String(enderBtn.getAttribute('aria-expanded') !== 'true'));
        placePlayerCard();
    };

    showPopupInventory(name);

    setTimeout(() => {
        playerPopupOutsideHandler = (e) => {
            if (!document.getElementById('playerPopup').contains(e.target)) closePlayerPopup();
        };
        document.addEventListener('click', playerPopupOutsideHandler);
    }, 0);
}

// =====================================================================
// CONTEXT MENU
// =====================================================================

// ---- locked worlds ----

let lockedServer = null; // the world shown as locked; its data is not asked for until it is unlocked

/** Covers the map of a locked world with the form that asks for its password. */
function setLocked(locked) {
    const server = getCurrentServer();
    document.getElementById('lockScreen').classList.toggle('hidden', !locked);
    const world = worlds.find(w => w.name === server);
    if (world && ['locked', 'unlocked'].includes(world.status) && (world.status === 'locked') !== locked) {
        world.status = locked ? 'locked' : 'unlocked';
        showSelection();
    }
    if (!locked) {
        lockedServer = null;
        if (playedFilter && playtimesServer !== server) loadPlaytimes(); // another world, or just unlocked
        return;
    }
    if (lockedServer === server) return;
    lockedServer = server;
    closeContextMenu();
    showUnlockForm();
}

function showUnlockForm() {
    const server = getCurrentServer();
    const status = document.getElementById('unlockStatus');
    const password = document.getElementById('unlockPassword');
    document.getElementById('unlockName').textContent = worldLabel(server);
    password.value = '';
    status.textContent = '';
    document.getElementById('unlockForm').onsubmit = async (event) => {
        event.preventDefault();
        status.textContent = 'Checking...';
        try {
            const res = await fetch('/api/unlock', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ server, password: password.value }),
            });
            if (!res.ok) {
                status.textContent = { 403: 'Wrong password', 409: 'No password has been set on the server yet', 429: 'Too many tries, wait a moment' }[res.status] ?? 'Could not unlock it';
                password.select();
                return;
            }
        } catch {
            status.textContent = 'Could not reach the server';
            return;
        }
        password.value = '';
        document.getElementById('dimensionType').dispatchEvent(new Event('change')); // loads the map
    };
    if (!touchScreen.matches) password.focus(); // on touch it would open the keyboard
}

function openDeleteDialog() {
    const server = getCurrentServer();
    const status = document.getElementById('deleteStatus');
    document.getElementById('deleteName').textContent = server;
    document.getElementById('deletePassword').value = '';
    status.textContent = '';
    document.getElementById('deleteCancel').onclick = () => document.getElementById('deleteDialog').close();
    document.getElementById('deleteForm').onsubmit = async (event) => {
        event.preventDefault();
        status.textContent = 'Checking...';
        try {
            const res = await fetch('/api/delete-map', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ server, password: document.getElementById('deletePassword').value }),
            });
            if (!res.ok) {
                status.textContent = res.status === 403 ? 'Wrong password' : 'Delete failed';
                return;
            }
        } catch {
            status.textContent = 'Could not reach the server';
            return;
        }
        status.textContent = 'Deleting...';
        setTimeout(() => location.reload(), 4000); // the runner deletes within a few seconds
    };
    document.getElementById('deleteDialog').showModal();
}

function closeContextMenu() {
    document.getElementById('contextMenu').classList.add('hidden');
    document.removeEventListener('click', closeContextMenuOutside);
}

// toggles leave the menu open, so only a click outside it closes it
function closeContextMenuOutside(e) {
    if (!document.getElementById('contextMenu').contains(e.target)) closeContextMenu();
}

function cycleCursor() {
    mapCursor = nextOption(Object.keys(CURSOR_LABELS), mapCursor);
    localStorage.setItem('mapCursor', mapCursor);
    document.getElementById('map').style.cursor = mapCursor;
}

function toggleTheme() {
    localStorage.setItem('theme', document.body.classList.toggle('dark') ? 'dark' : 'light');
}

function setCameraFocus(on) {
    cameraFocus = on;
    localStorage.setItem('cameraFocus', String(on));
    updatePlayerPanel();
}

/** Writes the current state beside each toggle. */
function refreshContextToggles() {
    const set = (id, text) => { document.getElementById(id).querySelector('.ctx-value').textContent = text; };
    const setSwitch = (id, on) => document.getElementById(id).setAttribute('aria-checked', String(on));
    // more than two options: also which one it is, like "Grid (2/4)"
    const setOption = (id, labels, options, current) => set(id, `${labels[current]} (${options.indexOf(current) + 1}/${options.length})`);
    setOption('toggleTileOutlinesBtn', GRID_LABELS, Object.keys(GRID_LABELS), gridMode);
    setOption('cursorBtn', CURSOR_LABELS, Object.keys(CURSOR_LABELS), mapCursor);
    const dark = document.body.classList.contains('dark');
    set('themeBtn', dark ? 'Dark' : 'Light');
    document.getElementById('solidTrailsLabel').textContent = dark ? 'Solid white' : 'Solid black';
    setSwitch('solidTrailsBtn', document.body.classList.contains('solid-trails'));
    setOption('playerVisibilityBtn', PLAYER_VISIBILITY_LABELS, PLAYER_VISIBILITY_MODES, playerVisibility);
    setSwitch('toggleHomesBtn', homesShown);
    document.getElementById('focusedHomesBtn').style.display = homesShown ? '' : 'none';
    setSwitch('focusPlayerBtn', cameraFocus);
    setSwitch('focusedHomesBtn', focusedHomesOnly);
    set('layoutBtn', `${LAYOUTS[layout].label} (${Object.keys(LAYOUTS).indexOf(layout) + 1}/${Object.keys(LAYOUTS).length})`);
}

function createMapContextMenu(e) {
    if (e.target.closest('.home-pin')) { e.preventDefault(); return; } // homes have their own dialog
    e.preventDefault();
    openMenu(map?.mouseEventToLatLng(e), e.clientX ?? 0, e.clientY ?? 0);
}

/** For touch: the menu for the spot under the crosshair, beside the button. */
function openMenuFromButton() {
    const { right, bottom } = document.getElementById('menuBtn').getBoundingClientRect();
    openMenu(map?.getCenter(), right, bottom);
}

function openMenu(latlng, left, top) {
    closeBuildPreview();
    closePlayerPopup();
    closePops();

    const mc_x = Math.floor((latlng?.lng ?? CENTER.x) - CENTER.x);
    const mc_z = Math.floor(CENTER.y - (latlng?.lat ?? CENTER.y));
    const tileX = Math.floor(mc_x / TILE_SIZE);
    const tileY = Math.floor(mc_z / TILE_SIZE);
    const menu = document.getElementById('contextMenu');

    document.getElementById('copyCoordinatesBtn').querySelector('.ctx-value').textContent = `${mc_x}, ${mc_z}`;
    document.getElementById('copyTileBtn').querySelector('.ctx-value').textContent = `${tileX}, ${tileY}`;
    const close = closeContextMenu;
    document.getElementById('copyCoordinatesBtn').onclick = () => { copyText(`${mc_x}, ${mc_z}`); close(); };
    document.getElementById('copyTileBtn').onclick = () => { copyText(`${tileX} ${tileY}`); close(); };
    document.getElementById('downloadDbBtn').onclick = () => {
        const link = document.createElement('a');
        link.href = '/api/coordinates.db';
        link.download = 'coordinates.db';
        document.body.appendChild(link);
        link.click();
        link.remove();
        close();
    };
    document.getElementById('deleteMapBtn').querySelector('.ctx-value').textContent = getCurrentServer();
    const deleteBtn = document.getElementById('deleteMapBtn');
    deleteBtn.style.display = deleteBtn.previousElementSibling.style.display = 'none'; // Delete Map is hidden for now
    document.getElementById('deleteMapBtn').onclick = () => { close(); openDeleteDialog(); };
    const solidBtn = document.getElementById('solidTrailsBtn');
    solidBtn.onclick = () => {
        localStorage.setItem('solidTrails', String(document.body.classList.toggle('solid-trails')));
        refreshContextToggles();
    };
    document.getElementById('focusPlayerBtn').onclick = () => {
        setCameraFocus(!cameraFocus);
        refreshContextToggles();
        syncFollowedPlayerView(true);
    };
    document.getElementById('focusedHomesBtn').onclick = () => {
        focusedHomesOnly = !focusedHomesOnly;
        localStorage.setItem('focusedHomesOnly', String(focusedHomesOnly));
        refreshContextToggles();
        updateHomePins();
    };
    document.getElementById('toggleHomesBtn').onclick = async () => {
        homesShown = !homesShown;
        localStorage.setItem('homesShown', String(homesShown));
        refreshContextToggles();
        await updateHomePins();
        refreshContextToggles();
    };
    const pinBtn = document.getElementById('addPinBtn');
    pinBtn.style.display = getCurrentServer() === 'stier-v1' && getCurrentDimension() === 'overworld' ? '' : 'none';
    pinBtn.onclick = () => { close(); openAddPinDialog(mc_x, mc_z); };
    document.getElementById('githubBtn').onclick = () => { window.open('https://github.com/yuan-miranda/cmap/', '_blank', 'noopener'); close(); };
    document.getElementById('centerBtn').onclick = () => { centerToOrigin(); close(); };
    document.getElementById('toggleTileOutlinesBtn').onclick = () => { cycleGridMode(); refreshContextToggles(); };
    // Safari cannot apply the theme's colors to a picture
    for (const id of ['screenshotAreaBtn', 'screenshotScreenBtn', 'sheetShotBtn']) {
        document.getElementById(id).style.display = 'filter' in CanvasRenderingContext2D.prototype ? '' : 'none';
    }
    document.getElementById('screenshotAreaBtn').onclick = () => { close(); screenshotArea(); };
    document.getElementById('screenshotScreenBtn').onclick = () => { close(); screenshotScreen(); };
    document.getElementById('layoutBtn').onclick = () => { cycleLayout(); refreshContextToggles(); };
    document.getElementById('cursorBtn').onclick = () => { cycleCursor(); refreshContextToggles(); };
    document.getElementById('themeBtn').onclick = () => { toggleTheme(); refreshContextToggles(); };
    document.getElementById('playerVisibilityBtn').onclick = () => { cyclePlayerVisibility(); refreshContextToggles(); };
    refreshContextToggles();

    positionFloatingElement(menu, left, top);
    menu.scrollTop = 0;
    setTimeout(() => document.addEventListener('click', closeContextMenuOutside), 0);
}

// =====================================================================
// SCREENSHOT
// =====================================================================

// The map is painted onto a canvas from the elements on the page, at the screen's own pixels, and saved
// as a PNG. Only these are painted, so the menu, selectors and buttons are never in the picture.
const CAPTURED = ['map', 'edgeIndicators', 'playerPopup'];
const captureImages = new Map(); // address -> a copy of an image from another site that a canvas may save

/** Images from other sites have to be loaded again in a way that lets the picture be saved. */
function loadCaptureImage(src) {
    if (!captureImages.has(src)) {
        const load = (url) => new Promise((resolve, reject) => {
            const img = new Image();
            img.crossOrigin = 'anonymous';
            img.onload = () => resolve(img);
            img.onerror = reject;
            img.src = url;
        });
        captureImages.set(src, load(src).catch(() => load('images/Player.png')).catch(() => null));
    }
    return captureImages.get(src);
}

/** Paints an element and what is in it, the way the browser shows it. */
function paintElement(context, el, copies, scale, alpha = 1, outerFilter = '') {
    const style = getComputedStyle(el);
    alpha *= parseFloat(style.opacity);
    if (style.display === 'none' || style.visibility === 'hidden' || alpha === 0) return;
    const filter = `${style.filter === 'none' ? '' : style.filter} ${outerFilter}`.trim();
    const rect = el.getBoundingClientRect();
    // on whole pixels, or tiles next to each other would show a seam
    const left = Math.round(rect.left * scale), top = Math.round(rect.top * scale);
    const width = Math.round(rect.right * scale) - left, height = Math.round(rect.bottom * scale) - top;
    context.globalAlpha = alpha;
    context.filter = filter || 'none';

    const radius = Math.min(style.borderTopLeftRadius.endsWith('%') ? width / 2 : parseFloat(style.borderTopLeftRadius) * scale, width / 2);
    const clear = 'rgba(0, 0, 0, 0)';
    if (style.backgroundColor !== clear && !(el instanceof SVGElement)) {
        context.fillStyle = style.backgroundColor;
        context.beginPath();
        context.roundRect(left, top, width, height, radius);
        context.fill();
    }
    const line = (size, color, offset) => { // offset: from the element's edge to the middle of the line
        context.lineWidth = size;
        context.strokeStyle = color;
        context.beginPath();
        context.roundRect(left - offset, top - offset, width + 2 * offset, height + 2 * offset, Math.max(0, radius + offset));
        context.stroke();
    };
    const border = parseFloat(style.borderTopWidth) * scale, outline = parseFloat(style.outlineWidth) * scale;
    if (border && style.borderTopStyle !== 'none') line(border, style.borderTopColor, -border / 2);
    if (outline && style.outlineStyle !== 'none') line(outline, style.outlineColor, outline / 2);

    if (el instanceof HTMLImageElement || el instanceof HTMLCanvasElement) {
        const source = copies.get(el) ?? el;
        const fullWidth = source.naturalWidth ?? source.width, fullHeight = source.naturalHeight ?? source.height;
        if (!fullWidth || !fullHeight || !width || !height) return;
        const fit = style.objectFit === 'cover' ? Math.max(width / fullWidth, height / fullHeight) : 0;
        const sourceWidth = fit ? width / fit : fullWidth, sourceHeight = fit ? height / fit : fullHeight;
        context.imageSmoothingEnabled = style.imageRendering !== 'pixelated';
        context.imageSmoothingQuality = 'high';
        context.drawImage(source, (fullWidth - sourceWidth) / 2, 0, sourceWidth, sourceHeight, left, top, width, height);
        return;
    }
    if (el instanceof SVGPathElement) {
        const { a, b, c, d, e, f } = el.getScreenCTM();
        const base = context.getTransform();
        context.transform(a * scale, b * scale, c * scale, d * scale, e * scale, f * scale);
        context.globalAlpha = alpha * parseFloat(style.strokeOpacity);
        context.strokeStyle = style.stroke;
        context.lineWidth = parseFloat(style.strokeWidth);
        if (style.stroke !== 'none') context.stroke(new Path2D(el.getAttribute('d')));
        context.setTransform(base);
        return;
    }

    const order = (child) => child.nodeType === Node.ELEMENT_NODE ? parseInt(getComputedStyle(child).zIndex) || 0 : 0;
    const children = [...el.childNodes].map(child => ({ child, z: order(child) })).sort((one, two) => one.z - two.z);
    for (const { child } of children) {
        if (child.nodeType === Node.ELEMENT_NODE) {
            paintElement(context, child, copies, scale, alpha, filter);
        } else if (child.nodeType === Node.TEXT_NODE && child.data.trim()) {
            const range = document.createRange();
            range.selectNodeContents(child);
            const box = range.getBoundingClientRect();
            context.globalAlpha = alpha;
            context.filter = filter || 'none';
            context.fillStyle = style.color;
            context.font = `${style.fontWeight} ${parseFloat(style.fontSize) * scale}px ${style.fontFamily}`;
            const { fontBoundingBoxAscent: up, fontBoundingBoxDescent: down } = context.measureText(child.data);
            context.fillText(child.data.trim(), box.left * scale, (box.top + box.height / 2) * scale + (up - down) / 2);
        }
    }
}

/** Saves a part of the screen, given in page pixels, as a PNG. */
async function saveScreenshot({ left, top, width, height }) {
    const roots = CAPTURED.map(id => document.getElementById(id));
    const foreign = roots.flatMap(root => [...root.querySelectorAll('img')])
        .filter(img => img.src && new URL(img.src).origin !== location.origin);
    const copies = new Map(await Promise.all(foreign.map(async img => [img, await loadCaptureImage(img.src)])));

    const scale = window.devicePixelRatio || 1;
    const canvas = document.createElement('canvas');
    canvas.width = Math.round(width * scale);
    canvas.height = Math.round(height * scale);
    const context = canvas.getContext('2d');
    context.translate(-Math.round(left * scale), -Math.round(top * scale));
    for (const root of roots) paintElement(context, root, copies, scale);

    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
    if (!blob) return;
    const now = new Date();
    const time = new Date(now - now.getTimezoneOffset() * 60_000).toISOString().slice(0, 19).replace('T', '_').replaceAll(':', '-');
    const link = document.createElement('a');
    link.href = URL.createObjectURL(blob);
    link.download = `cmap_${getCurrentDimension()}_${time}.png`;
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 60_000);
}

function screenshotScreen() {
    return saveScreenshot({ left: 0, top: 0, width: window.innerWidth, height: window.innerHeight });
}

/** Lets the user drag a box, then saves what is in it. */
function screenshotArea() {
    const overlay = document.getElementById('captureOverlay'), box = document.getElementById('captureBox');
    let start = null, area = null;
    const stop = () => {
        overlay.classList.add('hidden');
        box.classList.add('hidden');
        overlay.onpointerdown = overlay.onpointermove = overlay.onpointerup = overlay.onpointercancel = overlay.oncontextmenu = null;
        document.removeEventListener('keydown', onKey, true);
    };
    const onKey = (e) => { if (e.key === 'Escape') stop(); };
    overlay.onpointerdown = (e) => {
        if (e.button !== 0) return;
        overlay.setPointerCapture(e.pointerId);
        start = { x: e.clientX, y: e.clientY };
    };
    overlay.onpointermove = (e) => {
        if (!start) return;
        const x = Math.max(0, Math.min(e.clientX, window.innerWidth)), y = Math.max(0, Math.min(e.clientY, window.innerHeight));
        area = { left: Math.min(start.x, x), top: Math.min(start.y, y), width: Math.abs(x - start.x), height: Math.abs(y - start.y) };
        box.classList.remove('hidden');
        for (const side of ['left', 'top', 'width', 'height']) box.style[side] = `${area[side]}px`;
        const scale = window.devicePixelRatio || 1;
        document.getElementById('captureSize').textContent = `${Math.round(area.width * scale)} × ${Math.round(area.height * scale)}`;
    };
    overlay.onpointerup = () => {
        stop();
        if (area && area.width >= 4 && area.height >= 4) saveScreenshot(area);
    };
    overlay.onpointercancel = stop;
    overlay.oncontextmenu = (e) => { e.preventDefault(); stop(); };
    document.addEventListener('keydown', onKey, true);
    overlay.classList.remove('hidden');
}

// =====================================================================
// DIMENSION SELECTOR & POLLING
// =====================================================================

function initDimensionSelector() {
    const select = document.getElementById('dimensionType');
    select.addEventListener('change', async () => {
        if (map) {
            const c = map.getCenter();
            localStorage.setItem('mapLat', c.lat);
            localStorage.setItem('mapLng', c.lng);
            localStorage.setItem('mapZoom', map.getZoom());
            map.remove();
        }
        // Tear down all per-dimension state
        for (const k of Object.keys(edgeIndicatorEls)) { edgeIndicatorEls[k].remove(); delete edgeIndicatorEls[k]; }
        for (const k of Object.keys(playerMarkers)) delete playerMarkers[k];

        localStorage.setItem('dimensionType', select.value);
        showSelection();
        createMapInstance();
        addTileLayer(select.value);
        await refreshTiles();
        setCoordinateDisplayFromLatLng(map.getCenter());
        addMarker(compassIcon, CENTER.y, CENTER.x, 'spawn', '0, 0');
        add3dPins();
        updateHomePins();
        await updatePlayerMarkers();
        syncFollowedPlayerView(true);
        pendingFollowDimensionSwitch = false;
    });
    const saved = localStorage.getItem('dimensionType');
    if (saved) select.value = saved;
    select.dispatchEvent(new Event('change'));
}

function startInterval() {
    if (!intervalId) intervalId = setInterval(async () => {
        await refreshTiles();
        await updatePlayerMarkers();
        await updateHomePins();
    }, POLL_INTERVAL_MS);
}

function stopInterval() {
    clearInterval(intervalId);
    intervalId = null;
}

// =====================================================================
// EVENT LISTENERS
// =====================================================================

function initEventListeners() {
    const mapEl = document.getElementById('map');
    mapEl.style.cursor = mapCursor;
    mapEl.addEventListener('mousedown', e => { if (e.button === 0) { mapEl.style.cursor = 'grabbing'; stopInterval(); } });
    mapEl.addEventListener('mouseup', e => { if (e.button === 0) { mapEl.style.cursor = mapCursor; startInterval(); } });
    mapEl.addEventListener('contextmenu', createMapContextMenu);

    document.addEventListener('keydown', e => {
        if (!['INPUT', 'SELECT'].includes(e.target.tagName) && e.key.toLowerCase() === 'c') centerToOrigin();
    });

    if (window.visualViewport) {
        window.visualViewport.addEventListener('resize', updateAllEdgeIndicators);
        window.visualViewport.addEventListener('scroll', updateAllEdgeIndicators);
    }
}

// =====================================================================
// INIT
// =====================================================================

document.addEventListener('DOMContentLoaded', async () => {
    await initServerSelector();
    document.body.classList.toggle('solid-trails', localStorage.getItem('solidTrails') === 'true');
    initControls();
    initEventListeners();
    initDimensionSelector(); // triggers first map load + player fetch
    applyTileOutlineState();
    applyPlayerVisibility();
    startInterval();
});