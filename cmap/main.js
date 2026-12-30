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
let gridMode = localStorage.getItem('gridMode') || (localStorage.getItem('tileOutlinesEnabled') === 'true' ? 'grid' : 'outline');
let mapCursor = localStorage.getItem('mapCursor');
if (!(mapCursor in CURSOR_LABELS)) mapCursor = 'crosshair';
document.body.classList.toggle('dark', localStorage.getItem('theme') === 'dark'); // before anything is drawn
let playerVisibility = localStorage.getItem('playerVisibility') || 'all';
let followedPlayer = localStorage.getItem('followedPlayer') || null; // the selected player
let cameraFocus = localStorage.getItem('cameraFocus') === 'true'; // the map stays on them
let centerOnce = false; // jump to them once after selecting

const playerMarkers = {};
const edgeIndicatorEls = {};
const playerIconCache = new Map();
const fetchingAvatars = new Set();
const resolvedAvatarUrls = new Map();

let playerPopupOutsideHandler = null;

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

async function initServerSelector() {
    let servers = ['default'];
    try {
        const res = await fetch('/api/servers');
        if (res.ok) servers = await res.json();
    } catch { }
    if (!servers.includes(getCurrentServer())) localStorage.removeItem('serverName');

    const select = document.getElementById('serverName');
    select.replaceChildren(...servers.map(name => new Option(ARCHIVE_LABELS[name] ?? name, name)));
    select.value = getCurrentServer();
    select.hidden = servers.length < 2;
    const showRecapButton = () => { document.getElementById('recapBtn').hidden = select.value !== 'stier-v1'; };
    showRecapButton();
    select.addEventListener('change', () => {
        showRecapButton();
        localStorage.setItem('serverName', select.value);
        document.getElementById('dimensionType').dispatchEvent(new Event('change')); // rebuilds the map
    });
}

function isOnlineByTimestamp(last_seen) {
    return !!last_seen && (Date.now() / 1000 - last_seen) <= OFFLINE_THRESHOLD_S;
}

/** Returns true when a player marker should be visible given the current visibility mode. */
function shouldShowMarker(name) {
    const v = playerVisibility;
    return v === 'all' || v === 'marker-only' || (v === 'followed-only' && followedPlayer === name);
}

/** Returns true when a player edge indicator should be visible given the current visibility mode. */
function shouldShowIndicator(name) {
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
            `${online ? '' : ' player-offline'}${followed ? ' player-followed' : ''}`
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
let homesShown = localStorage.getItem('homesShown') !== 'false';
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
    return L.divIcon({ className: 'map-icon pin-3d home-pin', html: '<span></span>', iconSize: [16, 16], iconAnchor: [8, 8] });
}

function openDeleteHomeDialog(home, label) {
    document.getElementById('contextMenu').classList.add('hidden');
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

    map.on('mousemove', ({ latlng }) => setCoordinateDisplayFromLatLng(latlng));
    map.on('moveend zoomend', () => {
        const c = map.getCenter();
        localStorage.setItem('mapLat', c.lat);
        localStorage.setItem('mapLng', c.lng);
        localStorage.setItem('mapZoom', map.getZoom());
        updateAllEdgeIndicators();
    });
    map.on('move zoom', updateAllEdgeIndicators);
    map.on('move zoom zoomend resize', () => placePlayerCard());
    // glide along with the head while Leaflet animates a zoom
    map.on('zoomanim', ({ center, zoom }) => placePlayerCard({ center, zoom }));
    const showZoom = () => {
        document.getElementById('zoomDisplay').textContent = (Math.round(map.getZoom() * 10) / 10 || 0).toFixed(1); // || 0: no "-0.0"
        document.body.classList.toggle('zoomed-out', map.getZoom() < 0);
        // Map icons are 16px, and 2px smaller for each level below 0 down to 4px, so they don't hide the trails
        document.documentElement.style.setProperty('--icon-size', `${Math.max(4, 16 + 2 * Math.min(map.getZoom(), 0))}px`);
    };
    map.on('zoom zoomend', showZoom);
    map.on('zoomend', () => chunkGridLayer?.redrawLines());
    map.getContainer().addEventListener('wheel', zoomWithWheel, { passive: false });
    map.on('mousedown unload', endWheelZoom);
    showZoom();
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

function addPlayerMarker(icon, y, x, playerName) {
    const marker = L.marker([y, x]).addTo(map);
    if (icon) marker.setIcon(icon);
    marker._cmap_title = playerName;
    marker.on('add', () => applyMarkerTitle(marker, playerName));
    applyMarkerTitle(marker, playerName);
    marker.on('click', (e) => {
        L.DomEvent.stopPropagation(e);
        focusPlayer(playerName, { jump: false }); // clicking a head selects it
        closePlayerPopup();
        openPlayerPopup(playerName);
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
        const { marker } = playerMarkers[name];
        if (shouldShowMarker(name)) {
            if (map && !map.hasLayer(marker)) marker.addTo(map);
        } else {
            if (map && map.hasLayer(marker)) marker.remove();
        }
        if (!shouldShowIndicator(name)) edgeIndicatorEls[name]?.classList.add('hidden');
    }
    updateAllEdgeIndicators();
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
    if (map) setCoordinateDisplayFromLatLng(map.getCenter());
    updatePlayerPanelToggleIcon();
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
    const icon = makePlayerIcon(name, { online: entry.online, followed: followedPlayer === name });
    if (entry.marker.options.icon !== icon) entry.marker.setIcon(icon); // setIcon rebuilds the element
    applyMarkerTitle(entry.marker, name);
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
        if (shouldShowMarker(playerName) && !map.hasLayer(entry.marker)) entry.marker.addTo(map);
        entry.marker.setLatLng([mapY, mapX]);
        if (entry.online !== online) setMarkerOnline(playerName, online);
    } else {
        const marker = addPlayerMarker(makePlayerIcon(playerName, { online }), mapY, mapX, playerName);
        if (!shouldShowMarker(playerName)) marker.remove();
        playerMarkers[playerName] = { marker, online, mc_x, mc_z, dimension, last_seen, playerName };
    }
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
    updatePlayerPanel();
    updateAllEdgeIndicators();
    showFollowedCard();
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

function updateEdgeIndicator(name) {
    const entry = playerMarkers[name];
    if (!entry) { removeEdgeIndicator(name); return; }
    if (entry.dimension && entry.dimension !== getCurrentDimension()) { removeEdgeIndicator(name); return; }
    if (!shouldShowIndicator(name)) { edgeIndicatorEls[name]?.classList.add('hidden'); return; }

    const mapEl = document.getElementById('map');
    const W = mapEl.clientWidth, H = getVisibleViewportHeight();
    const pt = map.latLngToContainerPoint(entry.marker.getLatLng());
    const pad = 24;
    const onScreen = pt.x >= pad && pt.x <= W - pad && pt.y >= pad && pt.y <= H - pad;
    if (onScreen) { edgeIndicatorEls[name]?.classList.add('hidden'); return; }

    const el = getOrCreateEdgeEl(name);
    el.classList.remove('hidden');
    el.classList.toggle('offline', !entry.online);

    const cx = W / 2, cy = H / 2;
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
    el.style.left = `${Math.round(ex - 10)}px`;
    el.style.top = `${Math.round(ey - 10)}px`;
}

function updateAllEdgeIndicators() {
    for (const name of Object.keys(playerMarkers)) updateEdgeIndicator(name);
}

// =====================================================================
// PLAYER PANEL
// =====================================================================

function updatePlayerPanelToggleIcon() {
    const img = document.getElementById('playerPanelToggle').querySelector('img');
    img.src = followedPlayer ? getPlayerAvatarUrl(followedPlayer) : 'images/Player.png';
    img.alt = followedPlayer ?? 'Players';
}

function updatePlayerPanel() {
    const list = document.getElementById('playerPanelList');
    const countEl = document.getElementById('playerPanelCount');
    const names = Object.keys(playerMarkers);
    const online = names.filter(n => playerMarkers[n].online).length;
    countEl.textContent = `${online}/${names.length}`;
    updatePlayerPanelToggleIcon();

    if (!names.length) {
        list.innerHTML = '<div class="player-panel-empty">No players loaded</div>';
        return;
    }

    names.sort((a, b) =>
        (playerMarkers[a].online ? 0 : 1) - (playerMarkers[b].online ? 0 : 1) || a.localeCompare(b)
    );

    const currentDim = getCurrentDimension();
    list.innerHTML = names.map(name => {
        const entry = playerMarkers[name];
        const isFollowed = followedPlayer === name;
        const diffDim = entry.dimension && entry.dimension !== currentDim;
        return `<div class="player-panel-item${isFollowed ? ' followed' : ''}${!entry.online ? ' offline' : ''}" data-name="${name}">
            <img class="player-panel-avatar${entry.online ? '' : ' player-offline'}${isFollowed ? ' player-followed' : ''}"
                src="${getPlayerAvatarUrl(name)}" alt="${name}">
            <span class="player-panel-name">${name}</span>
            ${isFollowed ? '<span class="player-panel-following">Selected</span>' : ''}
            ${diffDim ? `<span class="player-panel-dim">${entry.dimension.replace('the_', '')}</span>` : ''}
        </div>`;
    }).join('');

    list.querySelectorAll('.player-panel-item').forEach(el => {
        el.addEventListener('click', () => {
            const name = el.dataset.name;
            if (playerVisibility === 'indicator-only' || playerVisibility === 'none') return;
            followedPlayer === name ? unfollowPlayer() : focusPlayer(name);
        });
    });
}

function togglePlayerPanel() {
    document.getElementById('playerPanelDropdown').classList.toggle('hidden');
}

// =====================================================================
// PLAYER POPUP
// =====================================================================

// The card is either opened by clicking a head (popupPlayer), or is the small
// inventory that stays beside the followed player. Both stick to the head.
let popupPlayer = null;
let cardLoadedAt = 0;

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
    // phones keep the full card in the middle of the screen
    if (!mini && window.matchMedia('(max-width: 600px)').matches) {
        popup.style.transform = '';
        return;
    }

    const zoom = zoomTo ? zoomTo.zoom : map.getZoom();
    const scale = Math.max(0.55, Math.min(1 + zoom * 0.15, 1.3));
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

/** Shows the followed player's small inventory unless a card was clicked open. */
function showFollowedCard() {
    if (popupPlayer || !followedPlayer || !playerMarkers[followedPlayer]) return;
    const popup = document.getElementById('playerPopup');
    const same = popup.classList.contains('mini') && popup.dataset.player === followedPlayer;
    if (same && Date.now() - cardLoadedAt < 10000) return; // refreshed every 10 seconds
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

/** Adds the inventory and ender chest beside the popup, if the mod has sent them. */
async function showPopupInventory(name) {
    const popup = document.getElementById('playerPopup');
    const bag = document.getElementById('playerPopupItems');
    const ender = document.getElementById('playerPopupEnder');
    // a refresh of the same card keeps the old items up until the new ones arrive
    if (popup.dataset.player !== name) {
        popup.classList.remove('with-items');
        bag.replaceChildren();
        ender.replaceChildren();
    }
    popup.dataset.player = name;
    cardLoadedAt = Date.now();
    placePlayerCard();

    let snapshot;
    try {
        const res = await fetch(`/api/inventory?server=${getCurrentServer()}&player=${encodeURIComponent(name)}`);
        if (!res.ok) return;
        snapshot = await res.json();
    } catch { return; }
    if (popup.dataset.player !== name || popup.classList.contains('hidden')) return; // closed or replaced meanwhile

    // the three inventory rows, then the hotbar
    const heading = (text, items) => {
        const node = document.createElement('div');
        node.className = 'inv-label';
        node.textContent = `${text} (${items.filter(Boolean).length})`;
        return node;
    };
    bag.replaceChildren();
    ender.replaceChildren();
    bag.append(heading('Inventory', snapshot.inventory), inventoryGrid(snapshot.inventory.slice(9)), inventoryGrid(snapshot.inventory.slice(0, 9)));
    // armour and offhand sit under the ender chest, level with the hotbar
    ender.append(heading('Ender chest', snapshot.ender), inventoryGrid(snapshot.ender), inventoryGrid(snapshot.worn));
    popup.classList.add('with-items');
    placePlayerCard();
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
    document.getElementById('playerPopupCoords').textContent = `x: ${entry.mc_x}  z: ${entry.mc_z}`;

    const followBtn = document.getElementById('playerPopupFollowBtn');
    followBtn.textContent = followedPlayer === name ? 'Unselect' : 'Select';
    followBtn.onclick = () => {
        followedPlayer === name ? unfollowPlayer() : focusPlayer(name);
        closePlayerPopup();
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

/** Covers the map of a locked world, and asks for the password the first time. */
function setLocked(locked) {
    const server = getCurrentServer();
    document.getElementById('lockScreen').classList.toggle('hidden', !locked);
    if (!locked) { lockedServer = null; return; }
    if (lockedServer === server) return;
    lockedServer = server;
    closeContextMenu();
    openUnlockDialog();
}

function openUnlockDialog() {
    const server = getCurrentServer();
    const dialog = document.getElementById('unlockDialog'), status = document.getElementById('unlockStatus');
    const password = document.getElementById('unlockPassword');
    document.getElementById('unlockName').textContent = ARCHIVE_LABELS[server] ?? server;
    password.value = '';
    status.textContent = '';
    document.getElementById('unlockCancel').onclick = () => dialog.close();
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
        dialog.close();
        document.getElementById('dimensionType').dispatchEvent(new Event('change')); // loads the map
    };
    if (!dialog.open) dialog.showModal();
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

/** Writes the current state beside each toggle. */
function refreshContextToggles() {
    const set = (id, text) => { document.getElementById(id).querySelector('.ctx-value').textContent = text; };
    // more than two options: also which one it is, like "Grid (2/4)"
    const setOption = (id, labels, options, current) => set(id, `${labels[current]} (${options.indexOf(current) + 1}/${options.length})`);
    setOption('toggleTileOutlinesBtn', GRID_LABELS, Object.keys(GRID_LABELS), gridMode);
    setOption('cursorBtn', CURSOR_LABELS, Object.keys(CURSOR_LABELS), mapCursor);
    const dark = document.body.classList.contains('dark');
    set('themeBtn', dark ? 'Dark' : 'Light');
    document.getElementById('solidTrailsLabel').textContent = dark ? 'Solid White' : 'Solid Black';
    set('solidTrailsBtn', document.body.classList.contains('solid-trails') ? 'On' : 'Off');
    setOption('playerVisibilityBtn', PLAYER_VISIBILITY_LABELS, PLAYER_VISIBILITY_MODES, playerVisibility);
    set('toggleHomesBtn', homesShown ? 'On' : 'Off');
    document.getElementById('focusedHomesBtn').style.display = homesShown ? '' : 'none';
    set('focusPlayerBtn', cameraFocus ? 'On' : 'Off');
    set('focusedHomesBtn', focusedHomesOnly ? 'On' : 'Off');
}

function createMapContextMenu(e) {
    if (e.target.closest('.home-pin')) { e.preventDefault(); return; } // homes have their own dialog
    e.preventDefault();
    closeBuildPreview();
    closePlayerPopup();

    const latlng = map?.mouseEventToLatLng(e);
    const mc_x = Math.floor((latlng?.lng ?? CENTER.x) - CENTER.x);
    const mc_z = Math.floor(CENTER.y - (latlng?.lat ?? CENTER.y));
    const tileX = Math.floor(mc_x / TILE_SIZE);
    const tileY = Math.floor(mc_z / TILE_SIZE);
    const menu = document.getElementById('contextMenu');

    document.getElementById('copyCoordinatesBtn').querySelector('.ctx-value').textContent = `${mc_x}, ${mc_z}`;
    document.getElementById('copyTileBtn').querySelector('.ctx-value').textContent = `${tileX} ${tileY}`;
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
        cameraFocus = !cameraFocus;
        localStorage.setItem('cameraFocus', String(cameraFocus));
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
    document.getElementById('screenshotRow').style.display = 'filter' in CanvasRenderingContext2D.prototype ? '' : 'none';
    document.getElementById('screenshotAreaBtn').onclick = () => { close(); screenshotArea(); };
    document.getElementById('screenshotScreenBtn').onclick = () => { close(); screenshotScreen(); };
    document.getElementById('cursorBtn').onclick = () => { cycleCursor(); refreshContextToggles(); };
    document.getElementById('themeBtn').onclick = () => { toggleTheme(); refreshContextToggles(); };
    document.getElementById('playerVisibilityBtn').onclick = () => { cyclePlayerVisibility(); refreshContextToggles(); };
    refreshContextToggles();

    positionFloatingElement(menu, e.clientX ?? 0, e.clientY ?? 0);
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

    document.getElementById('playerPanelToggle').addEventListener('click', e => {
        e.stopPropagation();
        togglePlayerPanel();
    });

    document.addEventListener('click', e => {
        if (!document.getElementById('playerPanel').contains(e.target)) {
            document.getElementById('playerPanelDropdown').classList.add('hidden');
        }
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
    initEventListeners();
    document.getElementById('lockOpenBtn').onclick = openUnlockDialog;
    initDimensionSelector(); // triggers first map load + player fetch
    applyTileOutlineState();
    applyPlayerVisibility();
    startInterval();
});