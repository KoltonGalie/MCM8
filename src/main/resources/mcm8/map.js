'use strict';

const $ = id => document.getElementById(id);
const canvas = document.querySelector('canvas');
MCM8Signs.install(canvas);
const ctx = canvas.getContext('2d');
const icons = {spawn:'⚑', base:'⌂', portal:'◈', town:'▦', landmark:'★', player:'👤'};
const layerNames = {spawn:'World spawn', base:'Bases', portal:'Portals', town:'Towns',
    landmark:'Landmarks', player:'Players', heads:'Player heads'};
const layers = new Set(Object.keys(layerNames));
const date = value => new Date(value).toLocaleString();
const state = {
    dimensions:[], dimension:0, x:0, z:0, zoom:4, angled:false, camera:MCM8Camera.pose(), lod:0, pins:[], players:[],
    following:null, history:false, at:null, compare:null, archive:null, auth:null,
    terrain:new Map(), reference:new Map(), viewport:null
};
let timer, frame, playback, terrainRequest, requestNumber = 0, playersBusy = false;
const tileCache = new Map();
let stampView = '', terrainStamps = [], stampBusy = false, stampUnsupported = false;

for (const [id, name] of Object.entries(layerNames)) {
    const input = document.createElement('input');
    input.type = 'checkbox';
    input.checked = true;
    input.onchange = () => {
        if (input.checked) layers.add(id);
        else layers.delete(id);
        if (id !== 'heads') $('pinCard').hidden = true;
        draw();
    };
    const label = document.createElement('label');
    label.append(input, name);
    $('layers').append(label);
}

function project(x, z, elevation = 0) {
    const dx=x-state.x, dz=z-state.z;
    const [u,v]=state.angled ? state.camera.project(dx,dz,elevation) : [dx,dz];
    return [canvas.clientWidth/2+u*state.zoom,canvas.clientHeight/2+v*state.zoom];
}

function unproject(x,y) {
    const u=(x-canvas.clientWidth/2)/state.zoom, v=(y-canvas.clientHeight/2)/state.zoom;
    const [dx,dz]=state.angled ? state.camera.inverse(u,v) : [u,v];
    return [state.x+dx,state.z+dz];
}

function face(points, color) {
    ctx.beginPath();
    ctx.moveTo(...points[0]);
    for (let i = 1; i < points.length; i++) ctx.lineTo(...points[i]);
    ctx.closePath();
    ctx.fillStyle = color;
    ctx.fill();
}

function shade(rgb, brightness) {
    const channel = shift => Math.max(0, Math.min(255, Math.round(((rgb >> shift) & 255) * brightness)));
    return 'rgb(' + channel(16) + ',' + channel(8) + ',' + channel(0) + ')';
}

// Per column, faces arrive from the highest saved block down. Empty columns are valid.
function blockColumns(faces,palette,faceStates,backFaces) {
  if (!Array.isArray(faces) || faces.length % 4 || faces.length > 131072) return null;
  const columns = Array.from({length:256}, () => []);
  for (let i = 0; i < faces.length; i += 4) {
    const p = faces[i];
    if (!Number.isInteger(p) || p < 0 || p > 255) return null;
    const key = palette?.[faceStates?.[i/4]];
    columns[p].push(faces[i+1], faces[i+2] | ((backFaces?.[i/4] & 3)<<11), faces[i+3], typeof key === "string" ? key : null);
  }
  return columns;
}

function cells(tiles, step) {
    const result = new Map();
    for (const tile of tiles.values()) {
        for (let p = 0; p < 256; p++) {
            const rgb = tile.colors[p];
            const blocks = state.angled && state.zoom >= 14 && !state.history ? tile.columns?.[p] : null;
            if (rgb === 0 && !blocks?.length) continue;
            const x = tile.x * 16 * step + (p & 15) * step;
            const z = tile.z * 16 * step + (p >> 4) * step;
            result.set(x + ',' + z, {x,z,y:tile.heights[p],rgb,blocks,signs:tile.signs,column:p,signature:tile.signatures?.[p]});
        }
    }
    return result;
}

function draw() {
    if (frame) return;
    frame = requestAnimationFrame(drawFrame);
}

function drawFrame() {
    frame = null;
    MCM8Signs.begin();
    const ratio = Math.min(2, window.devicePixelRatio || 1), w = canvas.clientWidth, h = canvas.clientHeight;
    const width = Math.round(w * ratio), height = Math.round(h * ratio);
    if (canvas.width !== width || canvas.height !== height) {
        canvas.width = width;
        canvas.height = height;
    }
    ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
    ctx.clearRect(0, 0, w, h);
    const step = 2 ** state.lod, grid = cells(state.terrain, step);
    const older = state.history && state.compare !== null ? cells(state.reference, step) : null;
    const ordered = [...grid.values()];
    const camera=state.camera;
    const fallbackBase=ordered[Math.floor(ordered.length/2)]?.y ?? 0;
    if (state.angled) ordered.sort((a,b)=>camera.depth(a.x-b.x,a.z-b.z));
    const lookup = (x,z) => grid.get(x + ',' + z);
    const ground = (x,z) => lookup(Math.floor(x / step) * step, Math.floor(z / step) * step)?.y;
    const base = ground(state.x,state.z) ?? fallbackBase;
    const size = step * state.zoom;
    const layered=state.angled && state.zoom>=12 && !state.history && step===1;
    const view3d={zoom:state.zoom,width:w,height:h,redraw:draw,project:(x,z,y)=>project(x,z,y-base)};
    const entries=[];
    if (layered) {
        for (const p of state.players) {
            if (!layers.has('player') || p.dimension!==state.dimensions[state.dimension]?.id || !Number.isFinite(p.activity?.y)) continue;
            const y=p.activity.y-1;
            entries.push({x:p.x,z:p.z,y,paint:()=>MCM8Players.draw(ctx,p,...project(p.x,p.z,y-base),state.zoom,camera,draw,layers.has('heads'))});
        }
        for (const m of globalThis.MCM8Layers?.mobs?.(state.dimension) || [])
            entries.push({x:m.x,z:m.z,y:m.y-1,paint:()=>MCM8Layers.paintMob(ctx,view3d,{...m,y:m.y-1})});
    }
    const actors=MCM8Players.actors(entries,camera,lookup);
    for (const cell of ordered) {
        const group=actors.at(cell.x,cell.z);
        const {x,z,y,rgb} = cell, east = lookup(x+step,z)?.y ?? y, south = lookup(x,z+step)?.y ?? y;
        const west = lookup(x - step,z)?.y ?? y, north = lookup(x,z - step)?.y ?? y;
        const light = Math.max(.78, Math.min(1.20, 1 + (west - east + north - south) / (22 * step)));
        const old = older?.get(x + ',' + z);
        const highlight = older && !old ? '#65c8ffa8'
            : old && (old.y !== y || old.rgb !== rgb || old.signature !== cell.signature) ? '#ffbe57ba' : null;
        const top = y - base;
        const a = project(x,z,top);
        if (!state.angled) {
            ctx.fillStyle = shade(rgb,light);
            ctx.fillRect(a[0],a[1],size + .2,size + .2);
            if (highlight) { ctx.fillStyle = highlight; ctx.fillRect(a[0],a[1],size + .2,size + .2); }
            continue;
        }
        if (cell.blocks) {
            for (let i = cell.blocks.length - 4; i >= 0; i -= 4) {
                MCM8Players.paintUntil(group,cell.blocks[i]);
                const by=cell.blocks[i]-base, flags=cell.blocks[i+1], color=cell.blocks[i+2];
                const [px,py]=project(x,z,by), lightAt=by===top ? light : 1;
                const sign=cell.signs?.[cell.blocks[i]*256+cell.column];
                if(sign) { MCM8Signs.draw(ctx,cell.blocks[i+3],sign,(dx,dz,dy)=>project(x+dx,z+dz,by+dy));continue; }
                if (MCM8Textures.paint(ctx,cell.blocks[i+3],flags,color,px,py,size,camera,lightAt,draw)) continue;
                const rise=state.zoom*camera.rise;
                const wall=rise*MCM8Camera.blockHeight(cell.blocks[i+3]);
                camera.solid(ctx,flags,px,py+rise-wall,size,wall,wall,shade(color,lightAt),shade(color,.70),shade(color,.83));
            }
            MCM8Players.paintUntil(group,Infinity);
            continue;
        }
        // Surface-only data cannot expose a cavern underneath this column.
        while(group?.length && group[0].y<y-.01) group.shift();
        const rise=state.zoom*camera.rise;
        const xWall=rise*(y-(camera.dx>0 ? east : west)), zWall=rise*(y-(camera.dz>0 ? south : north));
        camera.solid(ctx,MCM8Camera.allFaces,...a,size,xWall,zWall,shade(rgb,light),shade(rgb,.70*light),shade(rgb,.83*light));
        if (highlight) camera.solid(ctx,1,...a,size,0,0,highlight);
        MCM8Players.paintUntil(group,Infinity);
    }
    if (older) {
        for (const {x,z,y} of older.values()) {
            if (grid.has(x + ',' + z)) continue;
            const before = y - base;
            face([project(x,z,before),project(x+step,z,before),project(x+step,z+step,before),project(x,z+step,before)],'#aa7dc8ac');
        }
    }
    globalThis.MCM8Layers?.render(ctx,{dim:state.dimension,history:state.history,layeredMobs:layered,zoom:state.zoom,width:w,height:h,
        corners:[[0,0],[w,0],[w,h],[0,h]].map(([x,y])=>unproject(x,y)),ground,
        project:(x,z,y)=>project(x,z,(y ?? base)-base),redraw:draw});
    renderMarkers(ground,base,layered);
}

function renderMarkers(ground,base,layered) {
    MCM8Players.retain(state.players);
    const overlay = $('markers');
    const previous = new Map([...overlay.children].map(button => [button.dataset.key,button]));
    const dimension = state.dimensions[state.dimension]?.id;
    function marker(item, icon, handler) {
        const inTerrain=layered && icon==='player' && Number.isFinite(item.activity?.y);
        const elevation=inTerrain ? item.activity.y-1 : (ground(item.x,item.z) ?? base)+1;
        const [x,y] = project(item.x,item.z,elevation-base);
        if (x < 0 || x > canvas.clientWidth || y < 0 || y > canvas.clientHeight) return;
        const key = icon === 'player' ? 'player:'+item.name : 'pin:'+item.id;
        const button = previous.get(key) || document.createElement('button');
        previous.delete(key);
        button.style.left = x + 'px';
        button.style.top = y + 'px';
        button.title = [item.name,MCM8Players.details(item)].filter(Boolean).join(' · ');
        button.setAttribute('aria-label',item.name);
        const isPlayer=icon==='player';
        if (isPlayer && !inTerrain) MCM8Players.draw(ctx,item,x,y,state.zoom,state.angled ? state.camera : null,draw,layers.has('heads'));
        if (isPlayer) MCM8Players.nameTag(ctx,item,x,y,state.zoom,state.angled ? state.camera : null);
        const name = state.zoom >= 2.4 ? item.name : '';
        if (!isPlayer && button.dataset.content !== name) {
            button.dataset.content = name;
            button.replaceChildren(icons[icon] || icons.landmark);
            if (name) {
                const label = document.createElement('span');
                label.className = 'label';
                label.textContent = name;
                button.append(label);
            }
        }
        button.onclick = handler;
        if (!button.isConnected) {
            button.dataset.key = key;
            button.className = isPlayer ? 'marker player-target' : 'marker';
            overlay.append(button);
        }
    }
    if (!state.history) {
        for (const pin of state.pins) {
            if (pin.dimension === dimension && layers.has(pin.icon)) marker(pin,pin.icon,() => showPin(pin));
        }
        if (layers.has('player')) {
            for (const player of state.players) {
                if (player.dimension === dimension) marker(player,'player',() => jumpPlayer(player));
            }
        }
    }
    for (const button of previous.values()) button.remove();
}

function locationLink(x,z,dimension) {
    const url = new URL(location.href);
    url.search = '';
    url.hash = new URLSearchParams({dimension,x:+x.toFixed(3),z:+z.toFixed(3),
        zoom:+state.zoom.toFixed(2),rotation:+state.camera.bearing.toFixed(2),pitch:+state.camera.pitch.toFixed(2),view:state.angled ? 'angled' : '2d'});
    return url.href;
}

function showPin(pin) {
    $('pinName').textContent = pin.name;
    $('pinText').textContent = (pin.description ? pin.description + ' · ' : '') + Math.floor(pin.x) + ', ' + Math.floor(pin.z);
    $('pinUrl').value = locationLink(pin.x,pin.z,pin.dimension);
    $('pinCard').hidden = false;
}

function area() {
    const corners = [[0,0],[canvas.clientWidth,0],[0,canvas.clientHeight],[canvas.clientWidth,canvas.clientHeight]]
        .map(([x,y]) => unproject(x,y));
    const xs = corners.map(c => c[0]), zs = corners.map(c => c[1]);
    let lod = state.zoom < .95 ? 3 : state.zoom < 1.75 ? 2 : state.zoom < 3.4 ? 1 : 0;
    function bounds() {
        const span = 16 * 2 ** lod;
        const cap = Math.floor(29999984 / span);
        return [Math.max(-cap,Math.floor(Math.min(...xs) / span)-1), Math.max(-cap,Math.floor(Math.min(...zs) / span)-1),
            Math.min(cap,Math.floor(Math.max(...xs) / span)+1), Math.min(cap,Math.floor(Math.max(...zs) / span)+1)];
    }
    let box = bounds();
    while (lod < 3 && (box[2]-box[0]+1) * (box[3]-box[1]+1) > 105) {
        lod++;
        box = bounds();
    }
    const [left,top,right,bottom] = box, factor = 2 ** lod;
    const tiles = [];
    for (let z = top; z <= bottom; z++) {
        for (let x = left; x <= right; x++) tiles.push([x,z]);
    }
    tiles.sort((a,b) => distance(a) - distance(b));
    function distance([x,z]) {
        return Math.abs((x+.5)*16*factor-state.x) + Math.abs((z+.5)*16*factor-state.z);
    }
    const chunkBounds = [left*factor,top*factor,(right+1)*factor-1,(bottom+1)*factor-1];
    return {lod, tiles:tiles.slice(0,169), bounds:chunkBounds};
}

function refresh() {
    clearTimeout(timer);
    timer = setTimeout(() => load().catch(() => {
        if (!state.history) $('status').value = 'The map is temporarily unavailable.';
    }),100);
}

async function fetchJson(path,signal,archive) {
    const headers = archive && state.auth ? {Authorization:state.auth} : {};
    const reply = await fetch(path,{signal,headers,cache:'no-store'});
    if (reply.status === 404) return null;
    if (!reply.ok) throw new Error('Request returned '+reply.status);
    return reply.json();
}

async function pollTerrain() {
    if (stampUnsupported || stampBusy || document.hidden || pointers.size || state.history || !state.dimensions.length) return;
    const bounds = area();
    if (bounds.lod !== 0) { stampView = ''; return; }
    const dimension = state.dimension;
    const limits = bounds.bounds.map((value,i) => Math.max(-1875000, Math.min(1875000, value + (i<2 ? -1 : 1))));
    const view = dimension + '/' + limits.join('/');
    const own = requestNumber;
    stampBusy = true;
    try {
        const next = await fetchJson('terrain-stamp/'+view,AbortSignal.timeout(2200),false);
        if (next === null) { stampUnsupported = true; return; }
        if (state.history || document.hidden || dimension !== state.dimension || own !== requestNumber) return;
        const left=limits[0]>>5, top=limits[1]>>5, width=(limits[2]>>5)-left+1;
        if (stampView === view && next.some((stamp,i) => terrainStamps[i] !== stamp)) {
            const changed = (x,z) => {
                const i = ((z>>5)-top)*width + (x>>5)-left;
                return terrainStamps[i] !== next[i];
            };
            for (const [x,z] of bounds.tiles) {
                for (const layer of ['tile','blocks']) {
                    const entry = tileCache.get(layer+'/'+dimension+'/'+x+'/'+z);
                    if (!entry) continue;
                    const halo = layer === 'blocks' ? 1 : 0;
                    let dirty = false;
                    for (const dx of [-halo,0,halo]) for (const dz of [-halo,0,halo]) dirty ||= changed(x+dx,z+dz);
                    entry.until = dirty ? 0 : Date.now()+7000;
                }
            }
            refresh();
        }
        stampView = view;
        terrainStamps = next;
    } catch {} finally { stampBusy = false; }
}

async function readTile(path,x,z,signal,archive) {
    const cached = tileCache.get(path);
    if (cached && cached.until > Date.now()) {
        tileCache.delete(path);
        tileCache.set(path,cached);
        return cached.data;
    }
    const tile = await fetchJson(path,signal,archive);
    signal.throwIfAborted();
    const data = tile ? {...tile,columns:blockColumns(tile.faces,tile.palette,tile.faceStates,tile.backFaces),x,z} : null;
    tileCache.delete(path);
    tileCache.set(path,{data,until:Date.now()+(archive ? 12000 : 7000)});
    if (tileCache.size > 420) tileCache.delete(tileCache.keys().next().value);
    return data;
}

function tilePath(dimension,lod,x,z,detail = false) {
    return lod ? 'overview/'+dimension+'/'+lod+'/'+x+'/'+z : (detail ? 'blocks/' : 'tile/')+dimension+'/'+x+'/'+z;
}

function cachedLiveTile(dimension,lod,x,z,detail) {
    const exact = tileCache.get(tilePath(dimension,lod,x,z,detail));
    if (exact?.data || (exact && (!detail || lod))) return exact.data;
    const surface = lod ? null : tileCache.get(tilePath(dimension,0,x,z,!detail))?.data;
    if (surface) return surface;
    const sources = [];
    for (const level of [0,1,2,3].filter(level=>level!==lod)
        .sort((a,b)=>Math.abs(a-lod)-Math.abs(b-lod) || a-b)) {
        const ratio=2**(lod-level), tiles=new Map();
        for (let cz=Math.floor(z*ratio); cz<Math.ceil((z+1)*ratio); cz++) {
            for (let cx=Math.floor(x*ratio); cx<Math.ceil((x+1)*ratio); cx++) {
                const tile=tileCache.get(tilePath(dimension,level,cx,cz))?.data ||
                    (level===0 ? tileCache.get(tilePath(dimension,0,cx,cz,true))?.data : null);
                if (tile) tiles.set(cx+'/'+cz,tile);
            }
        }
        if (tiles.size) sources.push({ratio,tiles});
    }
    if (!sources.length) return undefined;
    const colors = Array(256).fill(0), heights = Array(256).fill(0);
    for (let p=0; p<256; p++) {
        for (const {ratio,tiles} of sources) {
            const u=Math.floor((x*16+(p&15)+.5)*ratio), v=Math.floor((z*16+(p>>4)+.5)*ratio);
            const tile=tiles.get((u>>4)+'/'+(v>>4));
            if (!tile) continue;
            const i=(v&15)*16+(u&15);
            colors[p]=tile.colors[i];heights[p]=tile.heights[i];
            break;
        }
    }
    return {x,z,colors,heights};
}

async function load() {
    if (!state.dimensions.length) return;
    const own = ++requestNumber;
    const dimension = state.dimension, view = area(), archive = state.history;
    terrainRequest?.abort();
    terrainRequest = new AbortController();
    const signal = terrainRequest.signal;
    const current = () => own === requestNumber && !signal.aborted && state.history === archive && state.dimension === dimension;
    if (archive) {
        let info;
        try { info = await fetchJson('history/timeline/'+dimension+'/'+view.bounds.join('/'),signal,true); }
        catch { if (current()) unavailableHistory(); return; }
        if (!current()) return;
        if (!info) { unavailableHistory(); return; }
        applyTimeline(info);
    }
    const at = state.at, compare = state.compare, fresh = new Map(), reference = new Map();
    const {lod,tiles} = view,detail=state.angled && state.zoom>=14 && lod===0;
    const viewport = [dimension,lod,archive ? at : 'live',compare].join('/');
    const sameView = viewport === state.viewport;
    const previous = sameView ? state.terrain : new Map();
    state.lod = lod;
    state.viewport = viewport;
    if (!archive) {
        for (const [x,z] of tiles) {
            const key=x+'/'+z;
            const cached=cachedLiveTile(dimension,lod,x,z,detail);
            const tile=cached===undefined ? previous.get(key) : cached;
            if (tile) fresh.set(key,tile);
        }
        state.terrain = new Map(fresh);
        draw();
    } else if (!sameView) {
        state.terrain = new Map();
        state.reference = new Map();
        draw();
    }
    let failure = false;
    for (let i = 0; i < tiles.length; i += 5) {
        await Promise.all(tiles.slice(i,i+5).map(async ([x,z]) => {
            const suffix = x+'/'+z;
            const prefix = archive ? 'history/tile/'+dimension+'/'+lod+'/' : null;
            const path = archive ? prefix+at+'/'+suffix : tilePath(dimension,lod,x,z,detail);
            try {
                let tile = await readTile(path,x,z,signal,archive);
                if (!archive && detail && !tile)
                    tile = await readTile(tilePath(dimension,lod,x,z),x,z,signal,false);
                if (tile) fresh.set(suffix,tile);
                else fresh.delete(suffix);
                if (archive && compare !== null) {
                    const other = await readTile(prefix+compare+'/'+suffix,x,z,signal,true);
                    if (other) reference.set(suffix,other);
                }
            } catch (error) { if (error.name !== 'AbortError') failure = true; }
        }));
        if (!current()) return;
        if (!archive || i < 15 && (fresh.size || reference.size)) {
            state.terrain = new Map(fresh);
            state.reference = new Map(reference);
            draw();
        }
    }
    if (!current()) return;
    state.terrain = fresh;
    state.reference = reference;
    $('status').value = fresh.size
        ? failure ? 'Some terrain could not be read' : archive && compare !== null && !reference.size ? 'No retained comparison terrain here' : ''
        : failure ? 'Terrain could not be read' : archive ? 'No retained terrain here at this time' : 'No saved terrain here';
    $('status').hidden = !$('status').value;
    draw();
}

function move(x,z) {
    state.x = Math.max(-29999984,Math.min(29999984,x));
    state.z = Math.max(-29999984,Math.min(29999984,z));
    $('x').value = Math.round(state.x);
    $('z').value = Math.round(state.z);
    draw();
    refresh();
}

function zoom(amount) {
    state.zoom = Math.max(.56,Math.min(24,state.zoom*amount));
    draw();
    refresh();
}

function choose(index,x,z) {
    const dimension = state.dimensions[index];
    if (!dimension) return;
    state.dimension = index;
    $('dimension').value = index;
    $('pinCard').hidden = true;
    state.terrain.clear();
    state.reference.clear();
    move(x ?? dimension.x,z ?? dimension.z);
}

function view(angled) {
    state.angled = angled;
    $('rotation').hidden=!angled;
    $('flat').setAttribute('aria-pressed',!angled);
    $('angled').setAttribute('aria-pressed',angled);
    draw();
    refresh();
}

function jumpPlayer(player) {
    const index = state.dimensions.findIndex(d => d.id === player.dimension);
    if (index !== -1 && index !== state.dimension) choose(index,player.x,player.z);
    else move(player.x,player.z);
}

const updateJumpMenu=MCM8Players.jumpMenu($('jump-player'),(player,follow)=>{
    state.following=follow ? player.name : null;
    if (player) jumpPlayer(player);
    renderPlayers(true);
});

function renderPlayers(positions) {
    updateJumpMenu(state.history ? [] : state.players,state.following);
    $('playerNotice').dataset.positions = String(positions);
    $('playerNotice').textContent = positions
        ? state.players.length ? '' : 'No players are currently visible.'
        : 'Player locations are disabled.';
    $('players').replaceChildren(...state.players.map(player => {
        const item = document.createElement('li');
        item.className = 'row';
        const jump = document.createElement('button');
        jump.textContent = player.name;
        jump.title = player.name + ' · ' + player.dimension;
        jump.onclick = () => { state.following = null; jumpPlayer(player); renderPlayers(true); };
        const follow = document.createElement('button');
        follow.textContent = state.following === player.name ? 'Stop' : 'Follow';
        follow.setAttribute('aria-label',follow.textContent+' '+player.name);
        follow.onclick = () => {
            state.following = state.following === player.name ? null : player.name;
            if (state.following) jumpPlayer(player);
            renderPlayers(true);
        };
        item.append(jump,follow);
        return item;
    }));
}

let lastCount=null, nextCount=0;
async function updatePlayers() {
    if (playersBusy || state.history || document.hidden) return;
    playersBusy = true;
    try {
        const signal = AbortSignal.timeout(2500);
        const refreshCount=Date.now()>=nextCount;
        const [count,players] = await Promise.all([refreshCount ? fetchJson('online',signal,false) : lastCount,fetchJson('players',signal,false)]);
        if (refreshCount) {lastCount=count;nextCount=Date.now()+3000;}
        $('online').value = count ? count.online+' online' : '';
        const next = state.history || document.hidden || count?.positions===false ? [] : players || [];
        const changed = JSON.stringify(next) !== JSON.stringify(state.players);
        state.players = next;
        const followed = state.players.find(p => p.name === state.following);
        if (!followed) state.following = null;
        else if (followed.x!==state.x || followed.z!==state.z
            || followed.dimension !== state.dimensions[state.dimension]?.id) jumpPlayer(followed);
        if (changed || $('playerNotice').dataset.positions !== String(Boolean(count?.positions))) {
            renderPlayers(Boolean(count?.positions));
            draw();
        }
    } catch {
        state.following=null;
        state.players = [];
        renderPlayers(false);
        draw();
    } finally { playersBusy = false; }
}

function historyMode(enabled) {
    stopPlaying();
    terrainRequest?.abort();
    $('pinCard').hidden = true;
    state.history = enabled;
    updateJumpMenu([]);
    state.following = null;
    state.players = [];
    state.terrain.clear();
    state.reference.clear();
    $('live').setAttribute('aria-pressed',!enabled);
    $('history').setAttribute('aria-pressed',enabled);
    $('archive').hidden = !enabled;
    $('livePanel').hidden = enabled;
    if (enabled) {
        $('historyState').textContent = 'Loading history…';
        $('historyControls').hidden = true;
    } else {
        state.compare = null;
        $('compare').checked = false;
        $('compareTools').hidden = true;
        updatePlayers();
    }
    draw();
    refresh();
}

function unavailableHistory() {
    stopPlaying();
    state.terrain.clear();
    state.reference.clear();
    tileCache.clear();
    $('historyLogin').hidden = false;
    $('historyLogout').hidden = !state.auth;
    $('historyControls').hidden = true;
    $('historyState').textContent = 'History is private, disabled, or unavailable.';
    $('status').hidden = true;
    draw();
}

function dateInput(value) {
    const time = new Date(value);
    return new Date(value-time.getTimezoneOffset()*60000).toISOString().slice(0,19);
}

function dailyFor(info, at) {
    if (at === null) return undefined;
    const endOfDay = Math.floor(at / 86400000) * 86400000 + 86399999;
    return info.daily?.find(day => day.at === endOfDay);
}

function printTime(info, at) {
    const snapshot = dailyFor(info,at);
    return snapshot ? 'Daily snapshot · '+snapshot.date+' UTC' : date(at);
}

function seek(at) {
    if (!state.archive) return;
    const selected = dailyFor(state.archive,at)?.at ?? at;
    state.at = Math.min(state.archive.latest,Math.max(state.archive.started,selected));
    $('seek').value = state.at;
    $('clock').textContent = printTime(state.archive,state.at);
    refresh();
}

function applyTimeline(info) {
    state.archive = info;
    state.at ??= info.latest;
    state.at = dailyFor(info,state.at)?.at ?? state.at;
    state.compare = dailyFor(info,state.compare)?.at ?? state.compare;
    $('historyState').textContent = info.storagePaused ? 'Recording is paused because the archive cannot fit a complete checkpoint.'
        : !info.baselineComplete ? 'The first terrain scan is still running.'
        : state.at !== null && state.at < info.availableFrom ? 'This period has no retained data.' : '';
    $('historyLogin').hidden = true;
    $('historyLogout').hidden = !state.auth;
    $('historyControls').hidden = false;
    $('recorded').textContent = 'Recording began '+date(info.started) + '. Earliest retained activity '+date(info.availableFrom)+'.';
    const range = $('seek');
    range.min = info.started;
    range.max = info.latest;
    range.value = state.at;
    $('clock').textContent = printTime(info,state.at);
    const reference = dailyFor(info,state.compare);
    $('compareLabel').hidden = !reference;
    if (reference) $('compareLabel').textContent = printTime(info,reference.at);
    $('changes').replaceChildren(...info.changes.slice(-50).reverse().map(change => {
        const parts = [];
        if (change.baseline) parts.push(change.baseline+' baseline');
        if (change.explored) parts.push(change.explored+' newly mapped');
        if (change.changed) parts.push(change.changed+' changed');
        return eventButton(change.at,parts.join(' · '));
    }));
    if (!info.changes.length) $('changes').append(listText('No recorded terrain changes in this view.'));
    $('dailyPanel').hidden = !info.daily?.length;
    $('dailySnapshots').replaceChildren(...[...(info.daily || [])].reverse().map(day =>
        eventButton(day.at,day.date+' UTC',day.changed
            ? day.changed+(day.changed === 1 ? ' tile changed here' : ' tiles changed here')
            : 'No terrain changes here')));
    $('landmarkChanges').replaceChildren(...info.landmarks.slice(-50).reverse().map(({at,event}) => {
        const pin = event.after || event.before;
        const label = event.before && event.after && event.before.name !== event.after.name
            ? event.before.name+' → '+event.after.name : pin.name;
        return eventButton(at,event.action+' '+label);
    }));
    if (!info.landmarks.length) $('landmarkChanges').append(listText('No landmark changes in this view.'));
    $('next').disabled = nextEvent() === undefined;
}

function listText(text) {
    const item = document.createElement('li');
    item.textContent = text;
    return item;
}

function eventButton(at,label,subtitle = date(at)) {
    const row = document.createElement('li'), button = document.createElement('button');
    button.textContent = label;
    button.title = date(at);
    button.onclick = () => { stopPlaying(); seek(at); };
    const stamp = document.createElement('div');
    stamp.textContent = subtitle;
    row.append(button,stamp);
    return row;
}

function eventTimes(playAll) {
    const {changes,landmarks,daily = []} = state.archive;
    const snapshots = playAll ? daily : daily.filter((day,index) => day.changed > 0 || index === 0);
    return [...changes,...landmarks,...snapshots].map(event => event.at).sort((a,b) => a-b);
}

function nextEvent(playAll = false) {
    if (!state.archive) return undefined;
    return eventTimes(playAll).find(at => at > state.at);
}

function stopPlaying() {
    clearInterval(playback);
    playback = null;
    $('play').textContent = 'Play';
    $('play').setAttribute('aria-pressed',false);
}

function startPlaying() {
    stopPlaying();
    if (!state.archive) return;
    if (nextEvent(true) === undefined) {
        const first = eventTimes(true)[0];
        if (!Number.isFinite(first)) return;
        seek(first);
    }
    $('play').textContent = 'Pause';
    $('play').setAttribute('aria-pressed',true);
    playback = setInterval(() => {
        const at = nextEvent(true);
        if (at === undefined) stopPlaying();
        else seek(at);
    },2000 / +$('speed').value);
}

$('dimension').onchange = () => { state.following = null; choose(+$('dimension').value); };
$('locate').onsubmit = event => {
    event.preventDefault();
    state.following = null;
    move(+$('x').value,+$('z').value);
};
function orient(bearing,pitch) {
    state.camera=MCM8Camera.pose(state.camera.bearing+bearing,state.camera.pitch+pitch);
    draw();
}
$('turnLeft').onclick=()=>{orient(-90,0);refresh();};
$('turnRight').onclick=()=>{orient(90,0);refresh();};
$('flat').onclick = () => view(false);
$('angled').onclick = () => view(true);
$('plus').onclick = () => zoom(1.25);
$('minus').onclick = () => zoom(.8);
$('closePin').onclick = () => $('pinCard').hidden = true;
$('copyPin').onclick = async () => {
    $('pinUrl').select();
    try { await navigator.clipboard.writeText($('pinUrl').value); }
    catch { document.execCommand('copy'); }
};
$('history').onclick = () => historyMode(true);
$('live').onclick = () => historyMode(false);
$('seek').oninput = () => { stopPlaying(); seek(+$('seek').value); };
$('next').onclick = () => { const at = nextEvent(); if (at !== undefined) seek(at); };
$('play').onclick = () => playback ? stopPlaying() : startPlaying();
$('speed').onchange = () => { if (playback) startPlaying(); };
$('compare').onchange = () => {
    $('compareTools').hidden = !$('compare').checked;
    const change = state.archive?.changes.filter(entry => entry.from <= state.at && (entry.explored || entry.changed)).at(-1);
    const olderDay = state.archive?.daily?.filter(day => day.at < state.at).at(-1);
    const prior = change ? Math.max(state.archive.availableFrom,change.from - 1) : olderDay?.at ?? state.archive.availableFrom;
    state.compare = $('compare').checked ? prior : null;
    if (state.compare !== null) $('compareAt').value = dateInput(state.compare);
    refresh();
};
$('compareAt').onchange = () => {
    const at = new Date($('compareAt').value).getTime();
    if (Number.isFinite(at)) {
        state.compare = dailyFor(state.archive,at)?.at ?? at;
        $('compareAt').value = dateInput(state.compare);
        refresh();
    }
};
$('compareHere').onclick = () => { state.compare = state.at; $('compareAt').value = dateInput(state.at); refresh(); };
$('historyLogin').onclick = () => $('historyDialog').showModal();
$('historyLogout').onclick = () => { state.auth = null; unavailableHistory(); refresh(); };
$('cancelUnlock').onclick = () => $('historyDialog').close();
$('unlock').onsubmit = event => {
    event.preventDefault();
    const token = new TextEncoder().encode('historian:'+$('historyPassword').value);
    state.auth = 'Basic '+btoa(String.fromCharCode(...token));
    $('historyPassword').value = '';
    $('historyDialog').close();
    refresh();
};
canvas.addEventListener('wheel',event => { event.preventDefault(); zoom(event.deltaY < 0 ? 1.18 : .85); },{passive:false});
const pointers=MCM8Camera.gestures(canvas,$('orbit'),{
    angled:()=>state.angled,orient,finish:()=>{
        refresh();
        if (state.dimensions.length) history.replaceState(null,'',locationLink(state.x,state.z,state.dimensions[state.dimension].id));
    },
    pan:(a,b,factor)=>{
        state.following=null;
        const rect=canvas.getBoundingClientRect();
        const [ax,az]=unproject(a.x-rect.left,a.y-rect.top);
        state.zoom=Math.max(.56,Math.min(24,state.zoom*factor));
        const [bx,bz]=unproject(b.x-rect.left,b.y-rect.top);
        move(state.x+ax-bx,state.z+az-bz);
    }
});
window.addEventListener('resize',() => { draw(); refresh(); });
document.addEventListener('visibilitychange',() => {
    state.players = [];
    renderPlayers(false);
    draw();
    if (!document.hidden) { updatePlayers(); refresh(); }
});

async function metadata() {
    try { state.pins = await fetchJson('landmarks',AbortSignal.timeout(3000),false) || []; draw(); }
    catch { /* Keep the last landmarks during a network interruption. */ }
}

async function boot() {
    state.dimensions = await fetchJson('dimensions',AbortSignal.timeout(6000),false);
    for (const [index, dimension] of state.dimensions.entries()) $('dimension').add(new Option(dimension.id,index));
    const link = new URLSearchParams(location.hash ? location.hash.slice(1) : location.search);
    const dimension = Math.max(0,state.dimensions.findIndex(d => d.id === link.get('dimension')));
    const linked = key => link.has(key) && Number.isFinite(+link.get(key)) ? +link.get(key) : undefined;
    if (linked('zoom') !== undefined) state.zoom = Math.max(.56,Math.min(24,linked('zoom')));
    state.camera = MCM8Camera.pose(link.get('rotation'),link.get('pitch'));
    view(link.get('view') === 'angled');
    choose(dimension,linked('x'),linked('z'));
    metadata();
    updatePlayers();
    setInterval(updatePlayers,500);
    setInterval(pollTerrain,2500);
    pollTerrain();
    setInterval(() => {
        if (!document.hidden && !pointers.size && !playback) { if (!state.history) metadata(); refresh(); }
    },12000);
}

boot().catch(() => { $('status').value = 'Map unavailable'; });

// A tab owns one short-lived camera. Background tabs and historical playback do not broadcast.
const cameraBytes=crypto.getRandomValues(new Uint8Array(16));
const cameraHex=Array.from(cameraBytes,b=>b.toString(16).padStart(2,"0")).join("");
const cameraId=[cameraHex.slice(0,8),cameraHex.slice(8,12),cameraHex.slice(12,16),cameraHex.slice(16,20),cameraHex.slice(20)].join("-");
setInterval(()=>{
    if(document.hidden || state.history) return;
    const [dim,cx,cz,bearing,pitch]=[state.dimensions[state.dimension]?.id, state.x, state.z, state.camera.bearing, state.angled ? state.camera.pitch : 90];
    if(!dim) return;
    const view=[cameraId,dim,...[cx,cz,bearing,pitch].map(Math.round)].join(",");
    fetch("./camera",{headers:{"X-MCM8-Camera":view},cache:"no-store",signal:AbortSignal.timeout(1500)}).catch(()=>{});
},2000);
