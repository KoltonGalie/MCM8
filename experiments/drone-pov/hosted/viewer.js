"use strict";
globalThis.MCM8Signs = (() => {
  let hits=[], press=null;
  function polygon(g,points,color) {
    g.beginPath();g.moveTo(...points[0].slice(0,2));
    for(const p of points.slice(1)) g.lineTo(p[0],p[1]);
    g.closePath();g.fillStyle=color;g.fill();
  }
  function draw(g,state,sign,project,interactive=true) {
    const facing=/facing=(north|south|east|west)/.exec(state)?.[1];
    const rotation=Number(/rotation=(\d+)/.exec(state)?.[1] || 0);
    const angle=({south:0,west:90,north:180,east:270}[facing] ?? rotation*22.5)*Math.PI/180;
    const nx=-Math.sin(angle),nz=Math.cos(angle),wall=state.includes("wall_"),hanging=state.includes("hanging_sign");
    const pos=(u,h,n=0)=>project(.5+u*nz+(n-(wall&&!hanging?.42:0))*nx,
        .5-u*nx+(n-(wall&&!hanging?.42:0))*nz,h-1);
    const top=hanging?.74:.94, bottom=hanging?.22:.44;
    if(!wall && !hanging) polygon(g,[pos(-.045,bottom),pos(.045,bottom),pos(.045,0),pos(-.045,0)],"#705037");
    if(hanging) for(const u of [-.33,.33]) polygon(g,[pos(u-.02,1),pos(u+.02,1),pos(u+.02,top),pos(u-.02,top)],"#66665f");
    const left=pos(-.48,top),right=pos(.48,top),low=pos(-.48,bottom);
    const front=(right[0]-left[0])*(low[1]-left[1])-(right[1]-left[1])*(low[0]-left[0])>=0;
    const dir=front?1:-1;
    const points=[pos(-dir*.48,top,dir*.045),pos(dir*.48,top,dir*.045),
      pos(dir*.48,bottom,dir*.045),pos(-dir*.48,bottom,dir*.045)];
    polygon(g,[pos(-.48,top,-.045),pos(.48,top,-.045),pos(.48,top,.045),pos(-.48,top,.045)],"#e0bd82");
    polygon(g,points,"#bb945d");
    const lines=front?sign.front:sign.back;
    const [a,b,,d]=points;
    g.save(); g.transform((b[0]-a[0])/128,(b[1]-a[1])/128,(d[0]-a[0])/64,(d[1]-a[1])/64,a[0],a[1]);
    g.fillStyle="#20180f";g.font="bold 13px sans-serif";g.textAlign="center";g.textBaseline="middle";
    lines.forEach((text,i)=>g.fillText(text,64,8+i*16,120));g.restore();
    if(interactive && (sign.front.some(Boolean)||sign.back.some(Boolean))) hits.push({points,sign,front});
  }
  function install(canvas) {
    canvas.addEventListener("pointerdown",e=>{press=e.button===0?[e.clientX,e.clientY]:null;});
    canvas.addEventListener("click",e=>{
      if(!press || Math.hypot(e.clientX-press[0],e.clientY-press[1])>5) return;
      const r=canvas.getBoundingClientRect(),x=e.clientX-r.left,y=e.clientY-r.top;
      const hit=hits.findLast(({points})=>points.every((p,i)=>{
        const q=points[(i+1)%4];return (q[0]-p[0])*(y-p[1])-(q[1]-p[1])*(x-p[0])>=0;
      }));
      if(!hit) return;
      const dialog=document.createElement("dialog");
      for(const side of hit.front?["front","back"]:["back","front"]) {
        if(!hit.sign[side].some(Boolean)) continue;
        const title=document.createElement("strong"),text=document.createElement("pre");
        title.textContent=side==="front"?"Sign · Front":"Sign · Back";
        text.textContent=hit.sign[side].join("\n"); dialog.append(title,text);
      }
      const close=document.createElement("button");close.textContent="Close";close.onclick=()=>dialog.close();
      dialog.append(close); document.body.append(dialog);dialog.onclose=()=>dialog.remove();dialog.showModal();
    });
  }
  return {install,draw,begin:()=>{hits=[];}};
})();
"use strict";

const element = id => document.getElementById(id);
const canvas = element("terrain");
MCM8Signs.install(canvas);
const context = canvas.getContext("2d", {alpha: false});
const dimension = element("dimension");
const readout = element("coordinates");
const status = element("status");
const distanceLimit = 29999984;
const tileSize = 16;
const historyOverview = 3;
const maxOverview = 9;
const cacheLimit = 384;
const cache = new Map();
const pending = new Map();
let worlds = [];
let players = [];
let queue = [];
let width, height;
let world = 0;
let x = 0, z = 0, zoom = 7;
let frame = 0;
let visible = [];
let focusTiles = [];

// Read saved terrain at the finest resolution available for this point.
function savedHeight(bx,bz) {
  for(let level=0;level<=maxOverview;level++) {
    const step=1<<level, span=step*tileSize;
    const cx=Math.floor(bx/span), cz=Math.floor(bz/span);
    const key=viewKey(world,level,cx,cz);
    const index=Math.floor((bz-cz*span)/step)*tileSize+Math.floor((bx-cx*span)/step);
    const terrain=cache.get(level===0?"blocks:"+key:key)?.terrain;
    const surface=terrain?.colors[index] ? terrain : cache.get(key)?.terrain;
    if(surface?.colors[index]) return surface.heights[index];
  }
  return null;
}

// Rank chunks by their projected terrain, including hills above the map center.
function detailPatch() {
  if(style!=="angled" || archive.enabled || zoom<5 || closeGeometry() || lod>4) return [];
  const centerX=Math.floor(x/tileSize), centerZ=Math.floor(z/tileSize);
  const shallow=clamp((35-camera.pitch)/15,0,1);
  const centerHeight=savedHeight(x,z);
  const nearby=[[-48,0],[48,0],[0,-48],[0,48]]
    .map(([dx,dz])=>savedHeight(x+dx,z+dz) ?? centerHeight);
  const relief=centerHeight===null ? 0 : Math.max(...nearby.map(h=>Math.abs(h-centerHeight)));
  const budget=Math.min(112,Math.round(32+32*shallow+48*clamp((zoom-8)/8,0,1)+32*clamp(relief/36,0,1)));
  const radius=Math.ceil(Math.sqrt(budget))+2;
  const candidates=[];
  for(let dz=-radius;dz<=radius;dz++) for(let dx=-radius;dx<=radius;dx++) {
    const cx=centerX+dx, cz=centerZ+dz;
    let score=Infinity, nearestDepth=Infinity, rightDepth=Infinity, leftDepth=Infinity;
    for(const [sx,sz] of [[8,8],[2,2],[2,14],[14,2],[14,14]]) {
      const bx=cx*tileSize+sx, bz=cz*tileSize+sz;
      const rise=(savedHeight(bx,bz) ?? angleGround ?? 0)-(angleGround ?? 0);
      const [px,py,factor,depth]=project(bx,bz,rise);
      if(factor<=0) continue;
      const u=(px-width/2)/width, v=(py-height/2)/height;
      // A chunk can cross the screen edge even if all sample points are outside.
      const reach=Math.min(.4, tileSize*lensZoom*factor/Math.min(width,height));
      if(depth>=.015 && Math.abs(u)<=.5+reach && Math.abs(v)<=.5+reach) {
        nearestDepth=Math.min(nearestDepth,depth);
        if(u>=.2 && u<=.5+reach*.5) rightDepth=Math.min(rightDepth,depth);
        if(u<=-.2 && u>=-.5-reach*.5) leftDepth=Math.min(leftDepth,depth);
      }
      score=Math.min(score,Math.max(0,Math.abs(u)-.45)**2+Math.max(0,Math.abs(v)-.45)**2
        +.15*(u*u+v*v)+.002*(dx*dx+dz*dz));
    }
    const center=Math.abs(dx)<=1 && Math.abs(dz)<=1;
    candidates.push({cx,cz,score:center ? -1 : score,nearestDepth,rightDepth,leftDepth,center});
  }
  const selected=new Set(candidates.filter(c=>c.center));
  const nearest=candidates.filter(c=>!c.center && Number.isFinite(c.nearestDepth))
    .sort((a,b)=>a.nearestDepth-b.nearestDepth || a.score-b.score);
  for(const side of ["leftDepth","rightDepth"]) {
    const edge=nearest.filter(c=>Number.isFinite(c[side])).sort((a,b)=>a[side]-b[side]);
    for(const chunk of edge.slice(0,Math.floor(budget/4))) selected.add(chunk);
  }
  for(const chunk of nearest.slice(0,Math.floor(budget/4))) selected.add(chunk);
  candidates.sort((a,b)=>a.score-b.score);
  for(const chunk of candidates) {
    if(selected.size===budget) break;
    selected.add(chunk);
  }
  return [...selected].map(({cx,cz})=>{
    const key=viewKey(world,0,cx,cz);
    return {cx,cz,key,requestKey:"blocks:"+key,path:`blocks/${world}/${cx}/${cz}`};
  });
}
let lod = 0;
let incomplete = false;
let failed = false;
let copyTimer;
const query = new URLSearchParams(location.search);
let camera=MCM8Camera.pose(query.get("rotation"),query.get("pitch"));
let sortedBearing=null, angleColumns=new Map();
let style = query.get("view") === "angled" ? "angled" : "flat";
let geometryVersion = 0, angleKey = "", angleCells = [], angleGround = null;
const historyPanel = element("history-panel");
const historyButton = element("history-toggle");
const archive = {
  enabled: !!historyPanel && query.get("mode") === "history",
  at: /^\d{1,16}$/.test(query.get("at") ?? "") ? Number(query.get("at")) : null,
  reference: null, compare: false, playing: false,
  tiles: new Map(), points: [], info: null, error: "",
  key: "", timer: 0, request: null,
};
const deltaColors = {new: "#82ecb0", changed: "#ffd37b", missing: "#f19bbb"};
// Previews cover only the current live viewport and are never stored as fetched terrain.
const previews = new Map();
let zoomTimer = 0;
let cameraMoving = false;
let cameraTimer = 0;
let viewportTimer = 0;
let tileBatchActive = false;
let tileBatchUnsupported = false;
function closeGeometry() {
  return style === "angled" && !archive.enabled && lod === 0 && screenZoom() >= 10;
}

function displayedTile(tile) {
  if (archive.enabled) return archive.tiles.get(tile.key);
  const blocks = cache.get("blocks:" + tile.key);
  if (closeGeometry() && blocks?.terrain) return blocks;
  const surface = cache.get(tile.key);
  if (surface?.terrain) return surface;
  if (blocks?.terrain) return blocks;
  if (surface && !surface.error || blocks && !blocks.error) return null;
  return previews.get(tile.key);
}

const clamp = (number, min, max) => Math.max(min, Math.min(max, number));
const detailZoom = () => Math.max(2.5, Math.sqrt(width * height / 14500));
const overviewLimit = () => archive.enabled ? historyOverview : maxOverview;
const minZoom = () => detailZoom() / (9.5 * 2 ** (overviewLimit() - historyOverview));
const dimensionKey = id => Array.from(new TextEncoder().encode(id ?? ""), byte => byte.toString(16).padStart(2, "0")).join("");
const viewKey = (index, level, cx, cz) => `${index}/${level}/${cx}/${cz}`;
const loadingLabel = () => {
  if (archive.enabled) {
    if (archive.error) return archive.error;
    if (!archive.info) return "Loading saved snapshots…";
    if (!archive.tiles.size) return "No retained terrain here at this time.";
    return incomplete ? "Zoom in to load more of the visible area." : "";
  }
  const loaded = visible.some(tile => !!displayedTile(tile)?.terrain);
  const loading = visible.some(tile => !cache.has(tile.requestKey) && !tile.error);
  if (loading) return loaded ? "" : "Loading saved terrain…";
  if (failed) return "Some terrain could not load.";
  if (!loaded) return "No saved terrain here.";
  if (incomplete) return "Zoom in to load more of the visible area.";
  if (visible.some(tile => displayedTile(tile)?.terrain?.hasDistantHorizons))
    return "Distant Horizons terrain is shown at lower detail.";
  if (visible.some(tile => displayedTile(tile)?.terrain?.hasCoverage))
    return "Muted areas are saved chunks awaiting detailed map rendering.";
  return "";
};

function viewURL() {
  const url = new URL(location.href);
  url.searchParams.set("world", worlds[world]?.id ?? "");
  url.searchParams.set("x", Math.round(x));
  url.searchParams.set("z", Math.round(z));
  url.searchParams.set("zoom", zoom.toFixed(5));
  if (camera.bearing) url.searchParams.set("rotation",+camera.bearing.toFixed(2)); else url.searchParams.delete("rotation");
  if (camera.pitch!==30) url.searchParams.set("pitch",+camera.pitch.toFixed(2)); else url.searchParams.delete("pitch");
  url.searchParams.set("view", style === "angled" ? "angled" : "2d");
  if (archive.enabled) {
    url.searchParams.set("mode", "history");
    if (archive.at !== null) url.searchParams.set("at", archive.at);
    else url.searchParams.delete("at");
  } else {
    url.searchParams.delete("mode");
    url.searchParams.delete("at");
  }
  return url;
}

function updateCoordinates(cursor, syncFields = false) {
  const projected = cursor && point(cursor.x, cursor.y);
  readout.textContent = projected ? `X ${Math.floor(projected.x)} · Z ${Math.floor(projected.z)}` :
    `X ${Math.round(x)} · Z ${Math.round(z)}`;
  if (syncFields && document.activeElement !== element("x")) element("x").value = Math.round(x);
  if (syncFields && document.activeElement !== element("z")) element("z").value = Math.round(z);
}

function offset(screenX, screenY, scale = zoom) {
  const projectedScale=screenZoom(scale);
  const u = (screenX - width / 2) / projectedScale;
  const v = (screenY - height / 2) / projectedScale;
  if (style !== "angled") return {x:u,z:v};
  const [dx,dz]=camera.groundAt(u,v,projectedScale,perspectiveFocal(scale));
  return {x:dx,z:dz};
}

function point(screenX, screenY) {
  const delta = offset(screenX, screenY);
  return {x:x + delta.x, z:z + delta.z};
}

let focal = 0, liveLensProjection=false, lensCos=1, lensSin=0, lensFocal=1;
// Close zoom changes magnification while the lens travels one block per wheel notch.
function closeZoomWeight(scale) {
  const t=clamp((scale-10)/14,0,1);
  return t*t*(3-2*t);
}
// The world-space camera pose uses the full window as a stable reference.
function referenceFocal(scale=zoom) {
  const step=1/Math.log(1.18), transition=24;
  const closeDistance=6+step*Math.log(72/Math.max(scale,transition));
  const distance=closeDistance+step*Math.max(0,transition/scale-1);
  // Calibrate the overview lens once. Orbit pitch rotates the camera around its target.
  const referencePitch=25*Math.PI/180;
  return Math.max(Math.SQRT2*scale*distance, innerWidth, innerHeight/(0.7*Math.tan(referencePitch)));
}

function perspectiveFocal(scale=zoom) {
  const reference=referenceFocal(scale);
  if(style!=="angled" || archive.enabled) return reference;
  const halfAngle=Math.atan(innerHeight/(2*reference))+15*Math.PI/180;
  return height/(2*Math.tan(halfAngle));
}

// Preserve the target and lens when terrain forces the camera farther back.
let clearanceKey="", clearanceMinimum=0;
function cameraDistance(scale=zoom) {
  const requested=referenceFocal(scale)/(Math.SQRT2*scale);
  if(angleGround===null || archive.enabled || style!=="angled") return requested;
  const key=[world,x,z,camera.bearing,camera.pitch,angleGround,geometryVersion,requested].join("/");
  if(key!==clearanceKey) {
    clearanceKey=key;
    clearanceMinimum=requested;
    const pitch=camera.pitch*Math.PI/180;
    const sin=Math.sin(pitch), run=Math.cos(pitch)/Math.SQRT2;
    const clearance=4;
    // Walk beyond the requested camera until there is room above saved terrain.
    for(let distance=requested;distance<=clearanceMinimum+2 && distance<requested+256;distance+=1) {
      const bx=x+camera.dx*run*distance, bz=z+camera.dz*run*distance;
      for(const [dx,dz] of [[0,0],[1,0],[-1,0],[0,1],[0,-1]]) {
        const elevation=savedHeight(bx+dx,bz+dz);
        if(elevation!==null && elevation+clearance>angleGround+1+sin*distance) {
          clearanceMinimum=Math.max(clearanceMinimum,distance+1);
          break;
        }
      }
    }
  }
  return clearanceMinimum;
}

function screenZoom(scale=zoom) {
  if(style!=="angled" || archive.enabled) return scale;
  return perspectiveFocal(scale)/(Math.SQRT2*cameraDistance(scale));
}

let lensZoom;
function updateMapLens() {
  liveLensProjection=style==="angled" && !archive.enabled;
  lensCos=Math.cos(camera.pitch*Math.PI/180);
  lensSin=Math.sin(camera.pitch*Math.PI/180);
  lensFocal=perspectiveFocal();
  lensZoom=screenZoom();
}

function project(blockX, blockZ, rise = 0) {
  const dx=blockX-x, dz=blockZ-z;
  if (style !== "angled") return [width/2+dx*zoom,height/2+dz*zoom,1];
  const [u,v]=camera.project(dx,dz,rise);
  if(liveLensProjection){
    const depth=1-(lensCos*(camera.dx*dx+camera.dz*dz)+Math.SQRT2*lensSin*rise)*lensZoom/lensFocal;
    const scale=1/(Math.abs(depth)<1e-8 ? (depth<0?-1e-8:1e-8) : depth);
    return [width/2+u*lensZoom*scale,height/2+v*lensZoom*scale,scale,depth];
  }
  const scale=camera.perspective(dx,dz,rise,zoom,perspectiveFocal());
  return [width/2+u*zoom*scale,height/2+v*zoom*scale,scale];
}

function terrainFace(points, color) {
  const near=.015;
  if(liveLensProjection && points.some(p=>p[3]<near)) {
    const clipped=[];
    for(let i=0;i<points.length;i++) {
      const a=points[i], b=points[(i+1)%points.length];
      if(a[3]>=near) clipped.push(a);
      if((a[3]>=near)===(b[3]>=near)) continue;
      const t=(near-a[3])/(b[3]-a[3]);
      clipped.push([(a[0]*a[3]*(1-t)+b[0]*b[3]*t)/near,
                    (a[1]*a[3]*(1-t)+b[1]*b[3]*t)/near]);
    }
    if(clipped.length<3) return;
    points=clipped;
  }
  context.fillStyle = color;
  context.beginPath();
  context.moveTo(points[0][0],points[0][1]);
  for (let i=1;i<points.length;i++) context.lineTo(points[i][0],points[i][1]);
  context.closePath();
  context.fill();
}

function drawSurfaceCell(cell, step) {
  const h=cell.height-angleGround, x=cell.x, z=cell.z;
  const a=project(x,z,h), b=project(x+step,z,h), c=project(x+step,z+step,h), d=project(x,z+step,h);
  const xLower=(camera.dx>0 ? cell.east : cell.west)-angleGround;
  const zLower=(camera.dz>0 ? cell.south : cell.north)-angleGround;
  if (xLower<h && camera.dx) {
    const side=camera.dx>0 ? x+step : x;
    terrainFace([camera.dx>0 ? b : a,camera.dx>0 ? c : d,
      project(side,z+step,xLower),project(side,z,xLower)],cell.xColor);
  }
  if (zLower<h && camera.dz) {
    const side=camera.dz>0 ? z+step : z;
    terrainFace([camera.dz>0 ? d : a,camera.dz>0 ? c : b,
      project(x+step,side,zLower),project(x,side,zLower)],cell.zColor);
  }
  terrainFace([a,b,c,d],cell.top);
}

function useStyle(next, remember = true) {
  style = next;
  element("rotate-left").hidden=element("rotate-right").hidden=element("orbit").hidden=next!=="angled";
  element("style-flat").setAttribute("aria-pressed", String(next === "flat"));
  element("style-angled").setAttribute("aria-pressed", String(next === "angled"));
  if (worlds.length) {
    frameTiles();
    if (remember) history.replaceState(null, "", viewURL());
  }
}

function scheduleRender() {
  if (frame) return;
  frame = requestAnimationFrame(() => {
    frame = 0;
    draw();
  });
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

function tileTerrain(data) {
  if (!Array.isArray(data.colors) || data.colors.length !== 256 ||
      !Array.isArray(data.heights) || data.heights.length !== 256) return null;
  const image = document.createElement("canvas");
  image.width = image.height = tileSize;
  const tile = image.getContext("2d");
  const pixels = tile.createImageData(tileSize, tileSize);
  for (let index = 0; index < data.colors.length; index++) {
    const rgb = data.colors[index];
    if (!rgb) continue;
    const north = index >= 16 ? data.heights[index - 16] : data.heights[index];
    const west = index % 16 ? data.heights[index - 1] : data.heights[index];
    const shade = clamp(1 + (data.heights[index] - (north + west) / 2) * .035, .72, 1.24);
    pixels.data.set([((rgb >> 16) & 255) * shade, ((rgb >> 8) & 255) * shade,
      (rgb & 255) * shade, 255], index * 4);
  }
  tile.putImageData(pixels, 0, 0);
  return {image, signs:data.signs, colors:data.colors, heights:data.heights, hasCoverage:data.hasCoverage === true, hasDistantHorizons:data.hasDistantHorizons === true, columns:blockColumns(data.faces,data.palette,data.faceStates,data.backFaces),
    materials:typeof data.materials === "string" && data.materials.length === 256 ? data.materials : null};
}

// Resample already-cached terrain across a detail boundary in either direction.
function previewTile(tile) {
  const levels = [];
  for (let level = 0; level <= maxOverview; level++) {
    if (level === lod || lod - level > 2) continue;
    const ratio = 2 ** (lod - level);
    const left = Math.floor(tile.cx * ratio), top = Math.floor(tile.cz * ratio);
    const cols = Math.ceil((tile.cx + 1) * ratio) - left;
    const rows = Math.ceil((tile.cz + 1) * ratio) - top;
    const sources = [];
    for (let row = 0; row < rows; row++) {
      for (let col = 0; col < cols; col++) {
        const key = viewKey(world, level, left + col, top + row);
        sources.push(cache.get(key)?.terrain ?? cache.get("blocks:" + key)?.terrain);
      }
    }
    if (sources.some(Boolean)) levels.push({level, ratio, left, top, cols, sources});
  }
  if (!levels.length) return null;
  levels.sort((a, b) => Math.abs(a.level - lod) - Math.abs(b.level - lod) || a.level - b.level);
  const colors = Array(256).fill(0), heights = Array(256).fill(0);
  for (let index = 0; index < 256; index++) {
    for (const {ratio, left, top, cols, sources} of levels) {
      const sx = Math.floor((tile.cx * 16 + index % 16 + .5) * ratio);
      const sz = Math.floor((tile.cz * 16 + (index >> 4) + .5) * ratio);
      const source = sources[(Math.floor(sz / 16) - top) * cols + Math.floor(sx / 16) - left];
      if (!source) continue;
      const sample = (sz & 15) * 16 + (sx & 15);
      colors[index] = source.colors[sample];
      heights[index] = source.heights[sample];
      break;
    }
  }
  return {terrain:tileTerrain({colors, heights})};
}

function drawFlat() {
  const unit = zoom * (tileSize << lod);
  const left = width / 2 - x * zoom, top = height / 2 - z * zoom;
  context.strokeStyle = "#22342b";
  context.lineWidth = 1;
  context.beginPath();
  for (let p = (left % unit + unit) % unit; p < width; p += unit) {
    context.moveTo(p, 0); context.lineTo(p, height);
  }
  for (let p = (top % unit + unit) % unit; p < height; p += unit) {
    context.moveTo(0, p); context.lineTo(width, p);
  }
  context.stroke();
  context.imageSmoothingEnabled = false;
  for (const tile of visible) {
    const current = displayedTile(tile);
    const image = current?.terrain?.image;
    const dx = tile.cx * unit + left, dy = tile.cz * unit + top;
    if (image) {
      const right = Math.round(dx + unit), bottom = Math.round(dy + unit);
      context.drawImage(image, Math.round(dx), Math.round(dy), right - Math.round(dx), bottom - Math.round(dy));
    }
    if (current?.delta) {
      context.fillStyle = deltaColors[current.delta] + "55";
      context.fillRect(dx, dy, unit, unit);
      context.strokeStyle = deltaColors[current.delta];
      context.strokeRect(dx, dy, unit, unit);
    }
  }
}

function shade(rgb, level) {
  return `rgb(${((rgb >> 16) & 255)*level},${((rgb >> 8) & 255)*level},${(rgb & 255)*level})`;
}

function compareColor(rgb, delta) {
  const highlight = parseInt(deltaColors[delta].slice(1), 16);
  const blend = shift => Math.round(((rgb >> shift) & 255) * .55 + ((highlight >> shift) & 255) * .45);
  return `rgb(${blend(16)} ${blend(8)} ${blend(0)})`;
}

function angledScene() {
  const detailed=closeGeometry();
  const key = geometryVersion + ":" + detailed + ":" + focusTiles.map(tile=>tile.key).join(";") + ":" + visible.map(tile => tile.key).sort().join(";");
  if (key === angleKey && angleGround !== null) return;
  angleKey = key;
  sortedBearing=null;
  const geometry = angleColumns = new Map();
  const step = 1 << lod;
  const span = tileSize << lod;
  angleCells = [];
  const patches=focusTiles.filter(t=>cache.get(t.requestKey)?.terrain?.columns);
  const covered=new Set(patches.map(t=>t.cx+","+t.cz));
  for (const tile of [...visible,...patches]) {
    const patch=patches.includes(tile);
    const current=patch ? cache.get(tile.requestKey) : displayedTile(tile);
    const cellStep=patch ? 1 : step, tileSpan=cellStep*tileSize;
    const terrain = current?.terrain;
    if (!terrain) continue;
    for (let index=0; index<256; index++) {
      const rgb = terrain.colors[index];
      const blocks = (patch || detailed) ? terrain.columns?.[index] : null;
      if (!rgb && !blocks?.length) continue;
      const bx = tile.cx*tileSpan + (index%tileSize)*cellStep, bz = tile.cz*tileSpan + (index>>4)*cellStep;
      if(!patch && covered.has(Math.floor(bx/tileSize)+","+Math.floor(bz/tileSize))) continue;
      const green = (rgb >> 8) & 255;
      const material = terrain.materials?.[index] ?? (green > (rgb >> 16)*1.16 && green > (rgb & 255)*1.2 ? "g" : ".");
      const cell = {x:bx, z:bz, step:cellStep, height:terrain.heights[index], signs:terrain.signs, column:index, rgb, material, blocks, delta:current.delta};
      geometry.set(`${bx},${bz}`, cell);
      angleCells.push(cell);
    }
  }
  for (const cell of angleCells) {
    const step=cell.step;
    cell.east = geometry.get(`${cell.x+step},${cell.z}`)?.height ?? cell.height;
    cell.south = geometry.get(`${cell.x},${cell.z+step}`)?.height ?? cell.height;
    const north = cell.north = geometry.get(`${cell.x},${cell.z-step}`)?.height ?? cell.height;
    const west = cell.west = geometry.get(`${cell.x-step},${cell.z}`)?.height ?? cell.height;
    const relief = clamp((2*cell.height - north - west) * .055 / step, -.28, .17);
    cell.light = 1 + relief;
    cell.top = cell.delta ? compareColor(cell.rgb, cell.delta) : shade(cell.rgb, 1 + relief);
    cell.xColor = shade(cell.rgb, .66);
    cell.zColor = shade(cell.rgb, .83);
  }
  if(angleGround===null && angleCells.length) angleGround=angleCells[angleCells.length>>1].height;

}

function drawAngled() {
  const zoom=lensZoom;
  angledScene();
  if (sortedBearing!==camera.bearing) {
    angleCells.sort((a,b)=>camera.depth(a.x-b.x,a.z-b.z));
    sortedBearing=camera.bearing;
  }
  const step=1<<lod, maxScale=zoom*step*1.7;
  const loX=maxScale*(Math.min(0,camera.xx)+Math.min(0,camera.zx)), hiX=loX+maxScale*(Math.abs(camera.xx)+Math.abs(camera.zx));
  const loY=maxScale*(Math.min(0,camera.xy)+Math.min(0,camera.zy)), hiY=loY+maxScale*(Math.abs(camera.xy)+Math.abs(camera.zy));
  const entries=[];
  if (!archive.enabled && zoom>=10 && lod===0) {
    const projectActor=(x,z,y)=>project(x,z,y-angleGround);
    for (const p of players) {
      if (p.dimension!==worlds[world]?.id || !Number.isFinite(p.activity?.y)) continue;
      const y=p.activity.y-1;
      entries.push({x:p.x,z:p.z,y,paint:()=>{
        const [px,py,factor,depth]=projectActor(p.x,p.z,y);
        if(liveLensProjection && depth<=.015)return;
        const modelPoint=liveLensProjection?(dx,dz,dy)=>projectActor(p.x+dx,p.z+dz,y+dy):null;
        MCM8Players.draw(context,p,px,py,zoom,camera,scheduleRender,true,factor,modelPoint);
      }});
    }
    const view={zoom,width,height,redraw:scheduleRender,project:projectActor};
    for (const m of globalThis.MCM8Layers?.mobs?.(world) || [])
      entries.push({x:m.x,z:m.z,y:m.y-1,paint:()=>MCM8Layers.paintMob(context,view,{...m,y:m.y-1})});
  }
  const actors=MCM8Players.actors(entries,camera,(x,z)=>angleColumns.get(x+','+z));
  for (const cell of angleCells) {
    const group=actors.at(cell.x,cell.z);
    const [px,py,factor]=project(cell.x,cell.z,cell.height-angleGround);
    const step=cell.step;
    const scale=zoom*step*factor, rise=zoom*camera.rise*factor;
    if (cell.blocks) {
      for (let i=cell.blocks.length-4; i>=0; i-=4) {
        const y=cell.blocks[i], flags=cell.blocks[i+1], rgb=cell.blocks[i+2];
        MCM8Players.paintUntil(group,y);
        const [bx,by,blockFactor,depth]=project(cell.x,cell.z,y-angleGround);
        const radius=liveLensProjection?2.5*zoom/lensFocal:0;
        if(liveLensProjection && depth+radius<.015)continue;
        const margin=liveLensProjection?(depth<=radius?Infinity:zoom*4/(depth-radius)):zoom*5;
        if (bx < -margin || bx > width+margin || by < -margin || by > height+margin) continue;
        const point=(dx,dz,dy)=>project(cell.x+dx,cell.z+dz,y-angleGround+dy);
        const sign=cell.signs?.[y*256+cell.column];
        if(sign) { if(liveLensProjection && depth<=.015)continue; MCM8Signs.draw(context,cell.blocks[i+3],sign,point); continue; }
        MCM8Textures.paintBlock(context,cell.blocks[i+3],flags,rgb,point,camera,
          y===cell.height ? cell.light : 1,scheduleRender);
      }
      MCM8Players.paintUntil(group,Infinity);
      continue;
    }
    if (factor<=0 || px+hiX<0 || px+loX>width) continue;
    while(group?.length && group[0].y<cell.height-.01) group.shift();
    const xWall=(cell.height-(camera.dx>0 ? cell.east : cell.west))*rise;
    const zWall=(cell.height-(camera.dz>0 ? cell.south : cell.north))*rise;
    if (py+hiY+Math.max(0,xWall,zWall)<0 || py+loY>height) continue;
    drawSurfaceCell(cell,step);
    if (!cameraMoving && lod===0 && zoom>8 && factor<2 && !cell.delta) topDetail(px,py,scale,cell,cell.material);
    MCM8Players.paintUntil(group,Infinity);
  }
}

function topDetail(px,py,scale,cell,material) {
  const variant=(Math.imul(cell.x,31)^Math.imul(cell.z,73)^cell.x>>>3)&3;
  context.save();
  context.globalAlpha=clamp((zoom-8)/13,0,1);
  context.imageSmoothingEnabled=false;
  // mapArt's 32x16 sprite already contains a 2:1 diamond. Undo it before projecting.
  context.transform(camera.xx*scale,camera.xy*scale,camera.zx*scale,camera.zy*scale,px,py);
  context.transform(1/32,-1/32,1/16,1/16,-.5,.5);
  context.drawImage(mapArt.topTexture(material,variant),0,0);
  context.restore();
}

function draw() {
  if(style==="angled" && !archive.enabled) angleGround=savedHeight(x,z) ?? angleGround;
  updateMapLens();
  const zoom=lensZoom;
  MCM8Signs.begin();
  const step = 1 << lod;
  const span = tileSize << lod;
  const ratio = Math.min(devicePixelRatio || 1, 2);
  const pixelWidth = Math.round(width * ratio), pixelHeight = Math.round(height * ratio);
  if (canvas.width !== pixelWidth || canvas.height !== pixelHeight) {
    canvas.width = pixelWidth;
    canvas.height = pixelHeight;
  }
  context.setTransform(ratio, 0, 0, ratio, 0, 0);
  context.fillStyle = "#111c18";
  context.fillRect(0, 0, width, height);
  if(liveLensProjection && !element("drone-panel").hidden) invalidateOldCameraFrame();
  if (style === "angled") drawAngled();
  else drawFlat();
  if (archive.enabled && style === "angled") {
    for (const tile of visible) {
      if (archive.tiles.get(tile.key)?.delta !== "missing") continue;
      const corners = [[0,0],[span,0],[span,span],[0,span]].map(([dx,dz]) => project(tile.cx*span+dx,tile.cz*span+dz));
      context.beginPath();
      corners.forEach(([px,py], index) => index ? context.lineTo(px,py) : context.moveTo(px,py));
      context.closePath();
      context.strokeStyle = deltaColors.missing;
      context.stroke();
    }
  }
  globalThis.MCM8Layers?.render(context,{dim:world,history:archive.enabled,layeredMobs:style==='angled' && zoom>=10 && lod===0,zoom,width,height,
    corners:[[0,0],[width,0],[width,height],[0,height]].map(([sx,sy])=>{const p=point(sx,sy);return [p.x,p.z];}),
    ground:(bx,bz)=>{
      const cx=Math.floor(bx/span),cz=Math.floor(bz/span);
      return displayedTile({key:viewKey(world,lod,cx,cz)})?.terrain?.heights[
        Math.floor((bz-cz*span)/step)*tileSize+Math.floor((bx-cx*span)/step)];
    },project:(bx,bz,y)=>project(bx,bz,angleGround==null || y==null ? 0 : y-angleGround),redraw:scheduleRender});
  for (const player of archive.enabled ? [] : players) {
    if (player.dimension !== worlds[world]?.id || !Number.isFinite(player.x) || !Number.isFinite(player.z)) continue;
    const layered=style==='angled' && zoom>=10 && lod===0 && Number.isFinite(player.activity?.y);
    const cx = Math.floor(player.x/span), cz = Math.floor(player.z/span);
    const ground = displayedTile({key:viewKey(world,lod,cx,cz)})?.terrain?.heights[
      Math.floor((player.z-cz*span)/step)*tileSize+Math.floor((player.x-cx*span)/step)];
    const y=layered ? player.activity.y-1 : ground;
    const [px,py,factor]=project(player.x,player.z,y==null || angleGround==null ? 0 : y-angleGround);
    if (factor<=0 || px < 0 || px > width || py < 0 || py > height) continue;
    if (!layered) MCM8Players.draw(context,player,px,py,zoom,style==="angled" ? camera : null,scheduleRender,true,factor);
    MCM8Players.nameTag(context,player,px,py,zoom,style==="angled" ? camera : null);
  }
  status.value = loadingLabel();
}

function frameTiles(minimumLod = 0) {
  const zoom=screenZoom();
  const nextLod = clamp(Math.ceil(Math.log2(detailZoom() / (1.2 * zoom))), 0, overviewLimit());
  lod = Math.max(nextLod, typeof minimumLod === "number" ? minimumLod : 0);
  const corners = [point(0,0), point(0,height), point(width,0), point(width,height)];
  // Extrude the camera footprint vertically. A treetop or cliff can enter the frame
  // even when its chunk centre and every ground-plane corner are off screen.
  let low=-24, high=24;
  if(style==="angled" && !archive.enabled) {
    if(angleGround!==null) for(const cell of angleCells) {
      if(Math.abs(cell.x-x)>96 || Math.abs(cell.z-z)>96) continue;
      low=Math.min(low,cell.height-angleGround-4);
      high=Math.max(high,cell.height-angleGround+4);
    }
    for(const sx of [0,width]) for(const sy of [0,height])
      for(const factor of [.6,1.7]) for(const h of [low,high]) {
        const [dx,dz]=camera.inverse((sx-width/2)/(zoom*factor),(sy-height/2)/(zoom*factor)+camera.rise*h);
        corners.push({x:x+dx,z:z+dz});
      }
  }
  function bounds(span) {
    return [
      Math.floor(Math.min(...corners.map(p => p.x)) / span),
      Math.floor(Math.max(...corners.map(p => p.x)) / span),
      Math.floor(Math.min(...corners.map(p => p.z)) / span),
      Math.floor(Math.max(...corners.map(p => p.z)) / span),
    ];
  }
  let span = tileSize << lod;
  let [minX,maxX,minZ,maxZ] = bounds(span);
  while (!archive.enabled && lod < overviewLimit() && (maxX-minX+1)*(maxZ-minZ+1) > 512) {
    span = tileSize << ++lod;
    [minX,maxX,minZ,maxZ] = bounds(span);
  }
  const half = span / 2;
  const list = [];
  const wide = lod > historyOverview ? dimensionKey(worlds[world]?.id) : "";
  for (let cx = minX; cx <= maxX; cx++) {
    for (let cz = minZ; cz <= maxZ; cz++) {
      if (style === "angled" && !archive.enabled) {
        // Bound the entire raised chunk, including the camera's scale clamp.
        const [u,v]=camera.project(cx*span+half-x,cz*span+half-z);
        const ru=half*(Math.abs(camera.xx)+Math.abs(camera.zx));
        const rv=half*(Math.abs(camera.xy)+Math.abs(camera.zy));
        const cached=cache.get(viewKey(world,lod,cx,cz))?.terrain;
        const lo=cached && angleGround!==null ? Math.min(...cached.heights)-angleGround-12 : low;
        const hi=cached && angleGround!==null ? Math.max(...cached.heights)-angleGround+2 : high;
        const dx=cx*span+half-x, dz=cz*span+half-z;
        const far=camera.perspective(dx-Math.sign(camera.dx)*half,dz-Math.sign(camera.dz)*half,lo,zoom,perspectiveFocal());
        const limitX=width/(2*zoom*far), limitY=height/(2*zoom*far);
        if(u-ru>limitX || u+ru< -limitX || v-rv-camera.rise*hi>limitY || v+rv-camera.rise*lo< -limitY) continue;
      }
      const key = viewKey(world, lod, cx, cz);
      const requestKey = closeGeometry() ? "blocks:" + key : key;
      const old = archive.enabled ? null : cache.get(requestKey);
      if (old) {
        cache.delete(requestKey);
        cache.set(requestKey, old);
      }
      const path = wide ? "wide/" + [wide,lod,cx,cz].join("/") : lod ? `overview/${key}` : `tile/${world}/${cx}/${cz}`;
      list.push({cx, cz, key, requestKey, surfacePath:path, path:closeGeometry() ? `blocks/${world}/${cx}/${cz}` : path, distance: (cx * span + half - x) ** 2 + (cz * span + half - z) ** 2});
    }
  }
  if (!archive.enabled && list.length > 120 && lod < overviewLimit()) return frameTiles(lod+1);
  list.sort((a, b) => a.distance - b.distance);
  incomplete = list.length > 120;
  visible = list.slice(0, 120);
  updateMapLens();
  focusTiles=detailPatch();
  const wantedRequests = new Set([...visible,...focusTiles].flatMap(tile => [tile.key, tile.requestKey]));
  const kept = new Set([...pending].filter(([key]) => wantedRequests.has(key)).map(([,request]) => request));
  for (const request of new Set(pending.values())) if (!kept.has(request)) request.abort();
  if (archive.enabled) {
    queue = [];
    scheduleRender();
    requestArchive();
    return;
  }
  const wanted = new Set(visible.map(tile => tile.key));
  for (const key of previews.keys()) if (!wanted.has(key)) previews.delete(key);
  for (const tile of visible) {
    const exact=cache.get(tile.key), detail=cache.get(tile.requestKey);
    if (exact?.terrain || detail?.terrain || exact && !exact.error || detail && !detail.error || previews.has(tile.key)) continue;
    const preview=previewTile(tile);
    if (preview) { previews.set(tile.key,preview); geometryVersion++; }
  }
  const now = Date.now();
  failed = false;
  const surfaces = closeGeometry() ? visible.map(tile => ({
    ...tile, requestKey:tile.key, path:tile.surfacePath
  })) : [];
  queue = [...surfaces, ...visible, ...focusTiles].filter(tile => {
    const item = cache.get(tile.requestKey);
    tile.error = item?.error && item.until > now;
    if (tile.error) failed = true;
    return !item || item.until <= now;
  });
  scheduleRender();
  fetchTiles();
}

function storeTile(key, terrain, error = false) {
  if (!error) previews.delete(key);
  cache.delete(key);
  cache.set(key, {terrain, until: Date.now() + (error ? 4000 : terrain ? 60000 : 15000), error});
  while (cache.size > cacheLimit) cache.delete(cache.keys().next().value);
  geometryVersion++;
}

let stampView = "", terrainStamps = [], stampBusy = false, stampUnsupported = false;

async function pollTerrain() {
  if (stampUnsupported || stampBusy || document.hidden || pointers.size || archive.enabled || !visible.length
      || lod !== 0 || visible[0].path.startsWith("overview/")) return;
  const tiles = visible, dimension = world;
  const xs = tiles.map(tile => tile.cx), zs = tiles.map(tile => tile.cz);
  const bounds = [Math.min(...xs)-1,Math.min(...zs)-1,Math.max(...xs)+1,Math.max(...zs)+1];
  if (bounds[2]-bounds[0]>64 || bounds[3]-bounds[1]>64) return;
  const view = dimension+"/"+bounds.join("/");
  stampBusy = true;
  try {
    const response = await fetch("./terrain-stamp/"+view,{cache:"no-store",signal:AbortSignal.timeout(2200)});
    if (response.status===404) { stampUnsupported=true; return; }
    if (!response.ok) return;
    const next=await response.json();
    if (tiles!==visible || dimension!==world || archive.enabled || document.hidden) return;
    if (stampView===view && next.some((stamp,i)=>stamp!==terrainStamps[i])) {
      const left=bounds[0]>>5, top=bounds[1]>>5, width=(bounds[2]>>5)-left+1;
      const dirty=(x,z)=>{
        const i=((z>>5)-top)*width+(x>>5)-left;
        return terrainStamps[i]!==next[i];
      };
      for (const tile of tiles) {
        for (const key of new Set([tile.key,tile.requestKey])) {
          const entry=cache.get(key);
          if (!entry || entry.error) continue;
          const halo=key.startsWith("blocks:") ? 1 : 0;
          let changed=false;
          for(const dx of [-halo,0,halo]) for(const dz of [-halo,0,halo]) changed ||= dirty(tile.cx+dx,tile.cz+dz);
          entry.until = changed ? 0 : Math.max(entry.until,Date.now()+7000);
        }
      }
      frameTiles();
    }
    stampView=view;terrainStamps=next;
  } catch {} finally { stampBusy=false; }
}

async function fetchTileBatch() {
  const request = new AbortController();
  const tiles = [];
  const limit = visible.some(tile => displayedTile(tile)?.terrain) ? 16 : 4;
  while (tiles.length < limit && queue.length && !queue[0].path.startsWith("blocks/")) {
    const tile = queue.shift();
    if (pending.has(tile.requestKey) || cache.get(tile.requestKey)?.until > Date.now()) continue;
    pending.set(tile.requestKey, request);
    tiles.push(tile);
  }
  if (!tiles.length) return;
  tileBatchActive = true;
  try {
    const params = new URLSearchParams();
    for (const tile of tiles) params.append("tile", tile.path);
    const response = await fetch("./tiles?" + params, {
      signal: AbortSignal.any([request.signal, AbortSignal.timeout(9000)])
    });
    if (response.status === 404 || response.status === 405) {
      tileBatchUnsupported = true;
      queue.unshift(...tiles.filter(tile => visible.includes(tile)));
      return;
    }
    if (!response.ok) throw new Error("Tile batch unavailable");
    const results = await response.json();
    for (const tile of tiles) {
      const data = results[tile.path];
      const terrain = data && tileTerrain(data);
      if (data === null || terrain) storeTile(tile.requestKey, terrain);
      else failTile(tile);
    }
  } catch (error) {
    if (error.name !== "AbortError") for (const tile of tiles) failTile(tile);
  } finally {
    for (const tile of tiles) pending.delete(tile.requestKey);
    tileBatchActive = false;
    scheduleRender();
    fetchTiles();
  }
}

function failTile(tile) {
  const cached = cache.get(tile.requestKey);
  storeTile(tile.requestKey, cached?.terrain ?? null, true);
  if (visible.includes(tile)) failed = true;
}

function fetchTiles() {
  if (archive.enabled || zoomTimer || tileBatchActive) return;
  if (!tileBatchUnsupported && queue.length && !queue[0].path.startsWith("blocks/")) {
    if (pending.size === 0) fetchTileBatch();
    return;
  }
  while (pending.size < 4 && queue.length) {
    const tile = queue.shift();
    const {requestKey} = tile;
    if (pending.has(requestKey) || cache.get(requestKey)?.until > Date.now()) continue;
    const request = new AbortController();
    pending.set(requestKey, request);
    fetch("./" + tile.path, {signal: AbortSignal.any([request.signal, AbortSignal.timeout(9000)])}).then(async response => {
      if (response.status === 404 && requestKey !== tile.key) {
        const surface = cache.get(tile.key);
        if (surface && surface.until > Date.now()) { storeTile(requestKey,surface.terrain,surface.error); return; }
        response = await fetch("./" + tile.path.replace("blocks/","tile/"), {signal:request.signal});
      }
      if (response.status === 404) storeTile(requestKey, null);
      else if (response.ok) {
        const terrain=tileTerrain(await response.json());
        if (!terrain) throw new Error("Invalid terrain tile");
        storeTile(requestKey,terrain);
      }
      else throw new Error("Tile unavailable");
    }).catch(error => {
      if (error.name === "AbortError") return;
      failTile(tile);
    }).finally(() => {
      pending.delete(requestKey);
      scheduleRender();
      fetchTiles();
    });
  }
}

function renderDuringMotion() {
  cameraMoving = true;
  clearTimeout(cameraTimer);
  cameraTimer = setTimeout(() => { cameraMoving = false; scheduleRender(); }, 140);
  if (!viewportTimer) viewportTimer = setTimeout(() => {
    viewportTimer = 0;
    frameTiles();
  }, 95);
  scheduleRender();
}

function move(nextX, nextZ, nextZoom = zoom, inMotion = false) {
  x = clamp(nextX, -distanceLimit, distanceLimit);
  z = clamp(nextZ, -distanceLimit, distanceLimit);
  const previousZoom = zoom;
  zoom = clamp(nextZoom, minZoom(), 72);
  if (zoom !== previousZoom && !archive.enabled) {
    clearTimeout(zoomTimer);
    zoomTimer = setTimeout(() => { zoomTimer = 0; fetchTiles(); }, 90);
  }
  updateCoordinates(null, true);
  if (!worlds.length) scheduleRender();
  else if (inMotion) renderDuringMotion();
  else frameTiles();
}

function zoomAt(multiplier, px, py, endX=px, endY=py) {
  const next=clamp(zoom*multiplier,minZoom(),72);
  // A pinch may pan and zoom together. Keep that pan, even when zoom is centered.
  const before=offset(px,py), after=offset(px,py,next), end=offset(endX,endY,next);
  const weight=style==="angled"?1-closeZoomWeight(Math.min(zoom,next)):1;
  move(x+(before.x-after.x)*weight+after.x-end.x,
       z+(before.z-after.z)*weight+after.z-end.z,next,true);
}

function changeWorld(index, targetX, targetZ, targetZoom) {
  if (!worlds[index]) return;
  element("rotate-left").disabled=element("rotate-right").disabled=element("orbit").disabled=false;
  for (const request of pending.values()) request.abort();
  angleGround = null;
  world = index;
  dimension.value = String(index);
  move(targetX ?? worlds[world].x, targetZ ?? worlds[world].z, targetZoom ?? zoom);
}

function resize() {
  width = canvas.clientWidth;
  height = canvas.clientHeight;
  focal = Math.hypot(width,height)*1.35;
  move(x, z);
}

function orient(bearing,pitch) {
  if (!worlds.length) return;
  const next=MCM8Camera.pose(camera.bearing+bearing,camera.pitch+pitch);
  if(next.bearing===camera.bearing && next.pitch===camera.pitch) return;
  camera=next;
  renderDuringMotion();
}
function finishOrbit() {
  if (!worlds.length) return;
  clearTimeout(viewportTimer);
  viewportTimer=0;
  frameTiles();
  history.replaceState(null,"",viewURL());
}
const pointers=MCM8Camera.gestures(canvas,element("orbit"),{
  angled:()=>style==="angled" && worlds.length>0, orient, finish:finishOrbit,
  hover:e=>updateCoordinates({x:e.clientX,y:e.clientY}),
  pan:(a,b,factor)=>{
    if (following && factor===1) stopFollowing();
    if (!worlds.length) return;
    zoomAt(factor,a.x,a.y,b.x,b.y);
  }
});
canvas.addEventListener("pointerleave", () => updateCoordinates());
canvas.addEventListener("wheel", event => {
  event.preventDefault();
  zoomAt(event.deltaY < 0 ? 1.18 : 1 / 1.18, event.clientX, event.clientY);
}, {passive: false});
canvas.addEventListener("keydown", event => {
  const step = 72;
  const moves = {ArrowLeft: [-step, 0], ArrowRight: [step, 0], ArrowUp: [0, -step], ArrowDown: [0, step]};
  if (Object.hasOwn(moves, event.key)) {
    event.preventDefault();
    stopFollowing();
    const delta = offset(width/2+moves[event.key][0],height/2+moves[event.key][1]);
    move(x + delta.x, z + delta.z);
  } else if (event.key === "+" || event.key === "=" || event.key === "-") {
    event.preventDefault();
    zoomAt(event.key === "-" ? .8 : 1.25, width / 2, height / 2);
  }
});
dimension.addEventListener("change", () => {stopFollowing();changeWorld(Number(dimension.value));});
element("style-flat").addEventListener("click", () => useStyle("flat"));
function rotateView(delta) {
  orient(delta*90,0); finishOrbit();
}
element("rotate-left").addEventListener("click",()=>rotateView(-1));
element("rotate-right").addEventListener("click",()=>rotateView(1));
element("style-angled").addEventListener("click", () => useStyle("angled"));
element("locate").addEventListener("submit", event => {
  event.preventDefault();
  stopFollowing();
  move(Number(element("x").value), Number(element("z").value));
});
element("home").addEventListener("click", () => {stopFollowing();changeWorld(world);});
element("plus").addEventListener("click", () => zoomAt(1.25, width / 2, height / 2));
element("minus").addEventListener("click", () => zoomAt(.8, width / 2, height / 2));
element("share").addEventListener("click", async () => {
  const link = viewURL().href;
  try {
    await navigator.clipboard.writeText(link);
    element("share").textContent = "Link copied";
    clearTimeout(copyTimer);
    copyTimer = setTimeout(() => { element("share").textContent = "Copy view link"; }, 1800);
  } catch {
    window.prompt("Copy this map view link", link);
  }
});

let following=null;
function centerPlayer(player) {
  const index=worlds.findIndex(entry=>entry.id===player.dimension);
  if (index<0) return;
  if (index===world) move(player.x,player.z);
  else changeWorld(index,player.x,player.z);
}

function stopFollowing() {
  following=null;
  updateJumpMenu(players);
}
const updateJumpMenu=MCM8Players.jumpMenu(element("jump-player"),(player,follow)=>{
  following=follow ? player.name : null;
  if (player) centerPlayer(player);
  updateJumpMenu(players,following);
  history.replaceState(null,"",viewURL());
});

let playerRequest, lastOnline=null, nextOnline=0;
function clearPlayers() {
  playerRequest?.abort();
  playerRequest = null;
  players = [];
  stopFollowing();
  MCM8Players.retain(players);
  element("player-status").hidden = true;
  scheduleRender();
}

async function updatePlayers() {
  if (playerRequest || archive.enabled || document.hidden) return;
  const request = playerRequest = new AbortController();
  const timeout = setTimeout(() => request.abort(), 3500);
  const read = path => fetch("./" + path, {signal:request.signal, cache:"no-store"})
    .then(response => response.ok ? response.json() : null).catch(() => null);
  try {
    const refreshCount=Date.now()>=nextOnline;
    const [info, positions] = await Promise.all([refreshCount ? read("online") : lastOnline, read("players")]);
    if (playerRequest !== request || archive.enabled || document.hidden) return;
    if (refreshCount) { lastOnline=info;nextOnline=Date.now()+3000; }
    const next = Array.isArray(positions) && info?.positions !== false ? positions : [];
    if (JSON.stringify(players) !== JSON.stringify(next)) {
      players = next;
      const target=next.find(player=>player.name===following);
      if (!target) following=null;
      else if (target.x!==x || target.z!==z || target.dimension!==worlds[world]?.id) centerPlayer(target);
      updateJumpMenu(players,following);
      MCM8Players.retain(players);
      scheduleRender();
    }
    const notice = element("player-status");
    const count = Number.isInteger(info?.online) ? info.online + " online" : "";
    const description = info?.positions === false ? "Locations off"
      : !Array.isArray(positions) ? "Locations unavailable"
      : next.length ? next.length + " visible" : "No visible players";
    notice.textContent = [count, description].filter(Boolean).join(" · ");
    notice.hidden = false;
  } finally {
    clearTimeout(timeout);
    if (playerRequest === request) playerRequest = null;
  }
}

document.addEventListener("visibilitychange", () => {
  if (document.hidden) clearPlayers();
  else if (worlds.length) updatePlayers();
});

const historyDate = new Intl.DateTimeFormat(undefined, {dateStyle: "medium", timeStyle: "medium"});
const formatDate = at => historyDate.format(new Date(at));
const historyIndex = () => Math.max(0, archive.points.findLastIndex(at => at <= archive.info?.at));
const eventsAt = info => [...new Set([...info.changes, ...info.landmarks].map(event => event.at))].sort((a,b) => a-b);

function stopPlayback() {
  archive.playing = false;
  if (historyPanel) element("history-play").setAttribute("aria-pressed", "false");
  if (historyPanel) element("history-play").textContent = "Play";
}

function seekArchive(at) {
  archive.at = at;
  archive.key = "";
  if (worlds.length) requestArchive();
}

function showHistory(enabled) {
  archive.enabled = enabled;
  stopPlayback();
  archive.request?.abort();
  clearTimeout(archive.timer);
  archive.key = "";
  archive.tiles.clear();
  previews.clear();
  geometryVersion++;
  angleGround = null;
  historyPanel.hidden = !enabled;
  historyButton.setAttribute("aria-pressed", String(enabled));
  historyButton.textContent = enabled ? "Back to live" : "History";
  if (enabled) {
    clearPlayers();
    archive.info = null;
    archive.error = "";
    for (const request of pending.values()) request.abort();
    element("history-controls").hidden = true;
    element("history-status").textContent = "Loading saved snapshots…";
  } else {
    updatePlayers();
  }
  if (worlds.length) {
    move(x, z);
  }
}

function requestArchive() {
  const level = lod;
  const coordinates = visible.map(tile => `${tile.cx},${tile.cz}`).sort().join(";");
  if (!coordinates) return;
  const info = archive.info;
  const previous = info ? eventsAt(info).filter(at => at < (archive.at ?? info.end)).at(-1) ?? info.start : null;
  const compare = archive.compare ? archive.reference ?? previous : null;
  const params = new URLSearchParams({world: worlds[world].id, coordinates, lod: level});
  if (archive.at !== null) params.set("at", archive.at);
  if (compare !== null) params.set("compare", compare);
  const key = params.toString();
  if (archive.key === key) return;
  archive.key = key;
  clearTimeout(archive.timer);
  archive.request?.abort();
  const request = new AbortController();
  archive.request = request;
  archive.timer = setTimeout(async () => {
    try {
      const response = await fetch("./history?" + key, {signal: request.signal, cache: "no-store"});
      if (response.status === 401) throw new Error("Sign in again to view terrain history.");
      if (!response.ok) throw new Error("Terrain history is temporarily unavailable.");
      const data = await response.json();
      if (request.signal.aborted) return;
      archive.tiles = new Map(data.tiles.map(([cx, cz, tile, delta]) =>
        [viewKey(world, level, cx, cz), {terrain: tile && tileTerrain(tile), delta}]));
      archive.info = data;
      archive.error = "";
      archive.points = [...new Set([data.start, ...data.changes.map(item => item.at),
        ...data.landmarks.map(item => item.at), data.at, data.end])].sort((a, b) => a - b);
      geometryVersion++;
      angleGround = null;
      renderHistory();
      scheduleRender();
      if (archive.playing) {
        const next = eventsAt(data).find(at => at > data.at);
        if (next === undefined) stopPlayback();
        else archive.timer = setTimeout(() => { if (archive.playing) seekArchive(next); }, 800);
      }
    } catch (error) {
      if (request.signal.aborted) return;
      archive.key = "";
      archive.error = error.message;
      archive.info = null;
      archive.tiles.clear();
      geometryVersion++;
      element("history-status").textContent = archive.error;
      element("history-controls").hidden = true;
      stopPlayback();
      scheduleRender();
    }
  }, 110);
}

function renderHistory() {
  const info = archive.info;
  const index = historyIndex();
  const shown = element("history-time");
  shown.dateTime = new Date(info.at).toISOString();
  shown.textContent = formatDate(info.at);
  element("history-controls").hidden = false;
  element("history-status").textContent = !info.baseline ? "The first terrain scan is still running." :
    info.compare !== null ? "Compared with " + formatDate(info.compare) : "Snapshots reflect saved terrain.";
  element("history-seek").max = archive.points.length - 1;
  element("history-seek").value = index;
  element("history-prev").disabled = index === 0;
  element("history-next").disabled = index === archive.points.length - 1;
  element("history-legend").hidden = info.compare === null;
  const entries = info.changes.map(item => ({at: item.at, label: [
    item.baseline && `${item.baseline} baseline`, item.explored && `${item.explored} explored`,
    item.changed && `${item.changed} changed`,
  ].filter(Boolean).join(" · ")}));
  entries.push(...info.landmarks.map(item => ({at: item.at, label: `Landmark ${item.action} · ${item.label}`})));
  entries.sort((a,b) => b.at - a.at);
  const rows = entries.slice(0, 40).map(item => {
    const row = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = formatDate(item.at) + " · " + item.label;
    button.onclick = () => { stopPlayback(); seekArchive(item.at); };
    row.append(button);
    return row;
  });
  if (!rows.length) {
    const empty = document.createElement("li");
    empty.textContent = "No recorded changes in this view.";
    rows.push(empty);
  }
  element("history-events").replaceChildren(...rows);
}

if (historyPanel) {
  const seek = at => { stopPlayback(); seekArchive(at); };
  historyButton.onclick = () => showHistory(!archive.enabled);
  element("history-first").onclick = () => seek(archive.points[0]);
  element("history-latest").onclick = () => seek(null);
  element("history-prev").onclick = () => seek(archive.points[historyIndex() - 1]);
  element("history-next").onclick = () => seek(archive.points[historyIndex() + 1]);
  element("history-seek").oninput = event => seek(archive.points[Number(event.target.value)]);
  element("history-play").onclick = () => {
    if (archive.playing) return stopPlayback();
    archive.playing = true;
    element("history-play").setAttribute("aria-pressed", "true");
    element("history-play").textContent = "Pause";
    seekArchive(eventsAt(archive.info).find(at => at > archive.info.at) ?? archive.points[0]);
  };
  element("history-compare").onclick = () => {
    stopPlayback();
    archive.compare = archive.reference !== null || !archive.compare;
    archive.reference = null;
    element("history-compare").setAttribute("aria-pressed", String(archive.compare));
    element("history-reference").setAttribute("aria-pressed", "false");
    seekArchive(archive.at);
  };
  element("history-reference").onclick = () => {
    stopPlayback();
    archive.reference = archive.info.at;
    archive.compare = true;
    element("history-compare").setAttribute("aria-pressed", "false");
    element("history-reference").setAttribute("aria-pressed", "true");
    seekArchive(archive.at);
  };
  if (archive.enabled) showHistory(true);
} else {
  const link = element("history-link");
  if (link) link.addEventListener("click", () => {
    const destination = new URL(link.href);
    destination.search = viewURL().search;
    destination.searchParams.set("mode", "history");
    link.href = destination;
  });
}

window.addEventListener("resize", resize);
useStyle(style, false);
resize();
fetch("./dimensions").then(response => {
  if (!response.ok) throw new Error("Dimensions unavailable");
  return response.json();
}).then(values => {
  if (!Array.isArray(values) || !values.length) throw new Error("No dimensions");
  worlds = values;
  const labels = {"minecraft:overworld": "Overworld", "minecraft:the_nether": "Nether",
    "minecraft:the_end": "The End"};
  worlds.forEach((entry, index) => dimension.add(new Option(labels[entry.id] ?? entry.id, index)));
  const selected = Math.max(0, worlds.findIndex(entry => entry.id === query.get("world")));
  const parameter = key => query.has(key) && Number.isFinite(Number(query.get(key))) ? Number(query.get(key)) : undefined;
  changeWorld(selected, parameter("x"), parameter("z"), parameter("zoom") ?? Math.max(7, detailZoom()));
  updatePlayers();
  setInterval(updatePlayers, 500);
  setInterval(pollTerrain, 2500);
  pollTerrain();
  setInterval(() => {
    if (!document.hidden && !pointers.size) {
      if (archive.enabled) {
        if (archive.at === null && !archive.playing) {
          archive.key = "";
          requestArchive();
        }
      } else {
        frameTiles();
      }
    }
  }, 12000);
}).catch(() => { status.value = "Minecraft map data is unavailable."; });

// A tab owns one short-lived camera. Background tabs and historical playback do not broadcast.
const cameraBytes=crypto.getRandomValues(new Uint8Array(16));
const cameraHex=Array.from(cameraBytes,b=>b.toString(16).padStart(2,"0")).join("");
const cameraId=[cameraHex.slice(0,8),cameraHex.slice(8,12),cameraHex.slice(12,16),cameraHex.slice(16,20),cameraHex.slice(20)].join("-");
function currentDronePose(exact=false) {
  if(archive.enabled || !worlds[world]) return null;
  const pose=[worlds[world].id,Math.round(x),Math.round(z),exact?camera.bearing.toFixed(4):Math.round(camera.bearing),style==="angled"?(exact?camera.pitch.toFixed(4):Math.round(camera.pitch)):90];
  if(style==="angled"){
    if(angleGround===null || !focal || !zoom)return null;
    const distance=cameraDistance(), tilt=camera.pitch*Math.PI/180;
    const run=distance*Math.cos(tilt)/Math.SQRT2;
    const lens=[x+camera.dx*run,angleGround+1+distance*Math.sin(tilt),z+camera.dz*run];
    if(lens.some(v=>!Number.isFinite(v)) || Math.abs(lens[1])>8192)return null;
    pose.push(...lens.map(v=>v.toFixed(3)));
  }
  return pose.join(",");
}

function signalMapCamera() {
  const pose=currentDronePose();
  if(!pose || document.hidden) return;
  fetch("./camera",{headers:{"X-MCM8-Camera":cameraId+","+pose},cache:"no-store",keepalive:true,
    signal:AbortSignal.timeout(1800)}).catch(()=>{});
}
document.addEventListener("visibilitychange",signalMapCamera);
setInterval(signalMapCamera,2000);
const paneDivider=element("pane-divider"), layoutSelect=element("drone-layout");
const panePrefs={layout:"stacked",stacked:50,side:50};
try {
  const saved=JSON.parse(localStorage.getItem("mcm8-drone-panes")||"{}");
  if(saved.layout==="side") panePrefs.layout="side";
  for(const mode of ["stacked","side"])
    if(Number.isFinite(saved[mode])) panePrefs[mode]=clamp(saved[mode],20,80);
} catch {}
function savePanes(){
  try { localStorage.setItem("mcm8-drone-panes",JSON.stringify(panePrefs)); } catch {}
}
let paneFrame=0;
function arrangePanes(){
  const mode=panePrefs.layout, share=panePrefs[mode], body=document.body;
  body.dataset.droneLayout=mode;
  body.style.setProperty("--map-fr",share+"fr");
  body.style.setProperty("--feed-fr",(100-share)+"fr");
  layoutSelect.value=mode;
  paneDivider.setAttribute("aria-orientation",mode==="side"?"vertical":"horizontal");
  paneDivider.setAttribute("aria-valuenow",Math.round(share));
  paneDivider.setAttribute("aria-valuetext",Math.round(share)+"% map");
  if(!paneFrame && !element("drone-panel").hidden) paneFrame=requestAnimationFrame(()=>{
    paneFrame=0;resize();
  });
}
arrangePanes();
layoutSelect.addEventListener("change",()=>{panePrefs.layout=layoutSelect.value;arrangePanes();savePanes();});
function setShare(n){panePrefs[panePrefs.layout]=clamp(n,20,80);arrangePanes();}
paneDivider.addEventListener("pointerdown",e=>{
  if(!e.isPrimary || e.button!==0)return;
  paneDivider.setPointerCapture(e.pointerId);paneDivider.focus();
});
paneDivider.addEventListener("pointermove",e=>{
  if(!paneDivider.hasPointerCapture(e.pointerId))return;
  const side=panePrefs.layout==="side", rect=document.body.getBoundingClientRect();
  const gap=side?paneDivider.offsetWidth:paneDivider.offsetHeight;
  const pointer=side?e.clientX-rect.left:e.clientY-rect.top;
  setShare(100*(pointer-gap/2)/Math.max(1,(side?rect.width:rect.height)-gap));
});
paneDivider.addEventListener("lostpointercapture",savePanes);
paneDivider.addEventListener("dblclick",()=>{setShare(50);savePanes();});
paneDivider.addEventListener("keydown",e=>{
  const side=panePrefs.layout==="side";
  const step=e.key===(side?"ArrowRight":"ArrowDown")?5:e.key===(side?"ArrowLeft":"ArrowUp")?-5:0;
  if(!step && e.key!=="Home")return;
  e.preventDefault();setShare(step?panePrefs[panePrefs.layout]+step:50);savePanes();
});
element("drone-preview")?.addEventListener("click",()=>{
  if(!element("drone-panel").hidden){closeDrone();return;}
  element("drone-panel").hidden=false;
  resize();
  element("drone-preview").setAttribute("aria-expanded","true");
  element("scene-info").textContent="Connecting to camera...";
  element("drone-scene").getContext("2d").clearRect(0,0,element("drone-scene").width,element("drone-scene").height);
  renderDuringMotion();
});
function closeDrone(){
  delete element("drone-scene").dataset.lens;
  element("drone-panel").hidden=true;
  resize();
  element("drone-preview").setAttribute("aria-expanded","false");
  element("drone-preview").focus();
  renderDuringMotion();
}
element("drone-close").addEventListener("click",closeDrone);

let footageBusy=false;
function invalidateOldCameraFrame(){
  const out=element("drone-scene");
  if(!out.dataset.lens)return;
  if(out.dataset.lens===currentDronePose(true) && out.dataset.viewport===width+","+height)return;
  out.getContext("2d").clearRect(0,0,out.width,out.height);
  delete out.dataset.lens;
  element("scene-info").textContent="Updating camera view...";
}
function cameraActive(){return !document.hidden && !element("drone-panel").hidden;}
setInterval(async()=>{
  if(footageBusy || !cameraActive())return;
  const pose=currentDronePose(true), info=element("scene-info"), out=element("drone-scene"), g=out.getContext("2d");
  if(!pose || pose.split(",").length!==8){info.textContent="Choose live Angled view to use the camera.";g.clearRect(0,0,out.width,out.height);return;}
  footageBusy=true;
  try{
    const r=await fetch("./drone-frame",{headers:{"X-MCM8-View":pose+","+cameraId},cache:"no-store",signal:AbortSignal.timeout(3200)});
    if(!cameraActive() || pose!==currentDronePose(true))return;
    if(r.status===202 && out.dataset.lens===pose){
      info.textContent="Last frame · waiting for the camera";return;
    }
    if(r.status!==200){out.dataset.lens="";info.textContent=(await r.text()).slice(0,120);g.clearRect(0,0,out.width,out.height);return;}
    const image=await createImageBitmap(await r.blob());
    try{
      if(!cameraActive() || pose!==currentDronePose(true))return;
      const w=Math.min(image.width,Math.max(480,Math.round(out.clientWidth*(window.devicePixelRatio||1)))),h=Math.max(1,Math.round(w*height/Math.max(1,width)));
      if(out.width!==w||out.height!==h){out.width=w;out.height=h;}
      const f=image.height/(2*Math.tan(50*Math.PI/180));
      const ratio=w*perspectiveFocal()/(width*f);
      const dw=image.width*ratio,dh=image.height*ratio;
      g.fillStyle="#101a16";g.fillRect(0,0,w,h);
      g.drawImage(image,(w-dw)/2,(h-dh)/2,dw,dh);
      out.dataset.viewport=width+","+height;out.dataset.lens=pose;info.textContent="Live camera";
    }finally{image.close();}
  }catch{if(cameraActive()){info.textContent="Camera connection interrupted";g.clearRect(0,0,out.width,out.height);}}
  finally{footageBusy=false;}
},400);

element("drone-center").addEventListener("click",async()=>{
  const cam=await fetch("./drone-position",{cache:"no-store"}).then(r=>r.ok?r.json():null).catch(()=>null);
  if(!cam){element("scene-info").textContent="Camera position unavailable";return;}
  stopFollowing();
  const index=worlds.findIndex(w=>w.id===cam.dimension);
  if(index<0)return;
  changeWorld(index,cam.x,cam.z,Math.max(32,zoom));
});
