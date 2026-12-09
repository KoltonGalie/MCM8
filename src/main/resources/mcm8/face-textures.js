"use strict";
// Map coordinates are X east and Z south. A clockwise quarter-turn maps east to viewer south.
globalThis.MCM8Camera = (() => {
  function rotate(x,z,turn) {
    switch (turn & 3) {
      case 1: return [-z,x];
      case 2: return [-x,-z];
      case 3: return [z,-x];
      default: return [x,z];
    }
  }
  function origin(x,z,step,t) {
    return [x+(t===2 || t===3 ? step : 0), z+(t===1 || t===2 ? step : 0)];
  }
  function depth(x,z,t) { const [u,v]=rotate(x,z,t); return u+v; }
  function flags(raw,t) {
    const east=2,south=4,west=2048,north=4096;
    return (raw & 2041) | (raw & [east,north,west,south][t] ? 2 : 0)
                        | (raw & [south,east,north,west][t] ? 4 : 0);
  }
  function heading(yaw,angled,turn,tilt) {
    const a=yaw*Math.PI/180;
    const [u,v]=rotate(-Math.sin(a),Math.cos(a),angled?turn:0);
    return angled ? Math.atan2((u+v)*tilt,u-v) : Math.atan2(v,u);
  }
  const readTurn = degrees => [0,90,180,270].indexOf(Number(degrees)) < 0 ? 0 : Number(degrees)/90;
  return {rotate,origin,depth,flags,heading,readTurn};
})();

// Shared by the built-in map and the hosted viewer. Atlas slots are signed and one-based.
globalThis.MCM8Textures = (() => {
  const size = 16, directions = [1,2,4];
  const states = new Map(), sprites = new Map();
  let catalog, pixels, stride, slots, loading = false, retry = 0;

  async function load(redraw) {
    loading = true;
    try {
      const response = await fetch("./texture-index.json");
      if (!response.ok) throw Error("No texture pack");
      const index = await response.json();
      if (index.version !== 1 || !/^texture-atlas-[a-f0-9]{64}\.png$/.test(index.atlas) ||
          !index.blocks || !Array.isArray(index.layouts)) throw Error("Unknown atlas");
      const image = new Image();
      image.src = "./" + index.atlas;
      await image.decode();
      if (image.width % size || image.height % size || image.width*image.height > 16384*size*size)
        throw Error("Invalid atlas dimensions");
      const canvas = document.createElement("canvas");
      canvas.width = image.width; canvas.height = image.height;
      const g = canvas.getContext("2d");
      g.drawImage(image,0,0);
      pixels = g.getImageData(0,0,canvas.width,canvas.height).data;
      stride = canvas.width; slots = pixels.length / (4*size*size);
      catalog = index;
      redraw();
    } catch { retry = Date.now()+60000; }
    finally { loading = false; }
  }

  const combinations=new Map();
  function matches(rule, props) {
    return Object.entries(rule).every(([key,value]) => {
      if (key==="OR" || key==="AND") return Array.isArray(value) && (key==="OR"
        ? value.some(r=>matches(r,props)) : value.every(r=>matches(r,props)));
      const values=String(value), neg=values.startsWith("!");
      return neg !== (neg ? values.slice(1) : values).split("|").includes(props.get(key));
    });
  }

  function layoutFor(key) {
    if (states.has(key)) return states.get(key);
    const split = key.indexOf("[");
    const id = split < 0 ? key : key.slice(0,split);
    const variants = catalog.blocks[id];
    let result = -1;
    const properties = new Set(split < 0 ? [] : key.slice(split+1,-1).split(","));
    if (variants) {
      for (const [selector,layout] of Object.entries(variants)) {
        if (!selector || selector.split(",").every(p => properties.has(p))) { result = layout; break; }
      }
    }
    const parts = catalog.multipart?.[id];
    if (parts && result < 0) {
      const props = new Map([...properties].map(p=>p.split("=")));
      const ids = [...new Set(parts.filter(([when])=>matches(when,props)).map(([,id])=>id))];
      if(ids.length===1) result=ids[0];
      else if(ids.length) {
        const signature=ids.join(",");
        if(!combinations.has(signature) && combinations.size<4096) {
          const layers=[0,1,2,3,4].map(dir=>[...new Set(ids.flatMap(i=>catalog.layouts[i]?.[dir] || []))]);
          const combined = catalog.layouts.push(layers)-1;
          if (ids.every(i=>catalog.planes?.[i])) {
            catalog.planes[combined] = ids.flatMap(i=>catalog.planes[i]);
          }
          combinations.set(signature,combined);
        }
        result=combinations.get(signature) ?? ids[0];
      }
    }
    if (states.size >= 4096) states.clear();
    states.set(key,result);
    return result;
  }

  function sprite(layout, direction, layers, rgb, brightness) {
    const shade = Math.round(Math.max(.25,Math.min(1.5,brightness))*32);
    const tint = layers.some(slot=>slot < 0) ? rgb : 0;
    const key = layout+"/"+direction+"/"+tint+"/"+shade;
    if (sprites.has(key)) return sprites.get(key);
    const canvas = document.createElement("canvas");
    canvas.width = canvas.height = size;
    const g = canvas.getContext("2d"), image = g.createImageData(size,size), dst = image.data;
    for (const signed of layers) {
      const slot = Math.abs(signed)-1;
      if (!Number.isInteger(slot) || slot < 0 || slot >= slots) continue;
      const sx = (slot % (stride/size))*size, sy = Math.floor(slot/(stride/size))*size;
      const multipliers = [16,8,0].map(shift => shade/32 * (signed<0 ? ((rgb>>shift)&255)/255 : 1));
      for (let y=0;y<size;y++) for (let x=0;x<size;x++) {
        const src = 4*((sy+y)*stride+sx+x), out=4*(y*size+x);
        const alpha=pixels[src+3]/255;
        if (!alpha) continue;
        const back=dst[out+3]/255*(1-alpha), total=alpha+back;
        for (let c=0;c<3;c++) dst[out+c]=(pixels[src+c]*multipliers[c]*alpha+dst[out+c]*back)/total;
        dst[out+3]=total*255;
      }
    }
    g.putImageData(image,0,0);
    if (sprites.size>=768) sprites.delete(sprites.keys().next().value);
    sprites.set(key,canvas);
    return canvas;
  }

  // Both viewers use fixed projection angles. Cache the visible, depth-ordered faces per layout and angle.
  const projectedModels = new Map();
  function modelFaces(id, slope, rise, turn) {
    const key = id + "/" + turn + "/" + slope.toFixed(5) + "/" + rise.toFixed(5);
    if (projectedModels.has(key)) return projectedModels.get(key);
    const visible = [];
    for (const [slot, ax,ay,az, bx,by,bz, dx,dy,dz] of catalog.planes[id]) {
      const [ox,oz]=MCM8Camera.origin(0,0,16,turn);
      const project = (x,y,z) => {
        const [u,v]=MCM8Camera.rotate(x-ox,z-oz,turn);
        return [(u-v)/16, ((u+v)*slope+(16-y)*rise)/16];
      };
      const [x,y] = project(ax,ay,az), [u,v] = project(bx,by,bz), [s,t] = project(dx,dy,dz);
      const ux=u-x, uy=v-y, vx=s-x, vy=t-y;
      if (ux*vy-uy*vx <= 1e-8) continue;
      const depth=MCM8Camera.depth(bx+dx,bz+dz,turn)+(by+dy)*2*slope/rise;
      visible.push({slot,x,y,ux,uy,vx,vy,depth});
    }
    visible.sort((a,b)=>a.depth-b.depth);
    if (projectedModels.size>=2048) projectedModels.clear();
    projectedModels.set(key,visible);
    return visible;
  }

  function paint(g, key, flags, rgb, px, py, half, slope, rise, light, redraw, turn=0) {
    if (!key) return false;
    if (!catalog) {
      if (!loading && Date.now()>=retry) load(redraw);
      return false;
    }
    const id=layoutFor(key), faces=catalog.layouts[id];
    if (catalog.planes?.[id]) {
      g.save();
      g.imageSmoothingEnabled=false;
      for (const f of modelFaces(id,slope/half,rise/half,turn)) {
        const image=sprite("plane"+f.slot,0,[f.slot],rgb,light);
        g.save();
        g.transform(f.ux*half/size,f.uy*half/size,f.vx*half/size,f.vy*half/size,px+f.x*half,py+f.y*half);
        g.drawImage(image,0,0);
        g.restore();
      }
      g.restore();
      return true;
    }
    const sides=[0,[1,4,3,2][turn],[2,1,4,3][turn]];
    if (!faces || directions.some((mask,i) => (flags & mask) && !faces[sides[i]]?.length)) return false;
    const span = catalog.heights?.[id];
    if (span) {
      py += (1-span[1]/16)*rise;
      rise *= (span[1]-span[0])/16;
    }
    g.save();
    g.imageSmoothingEnabled=false;
    // The PNG's U axis points north on east faces, east on south faces and east on the top.
    function draw(dir,brightness,a,b,c,d,tx,ty) {
      const image=sprite(id,dir,faces[dir],rgb,brightness);
      g.save(); g.transform(a/size,b/size,c/size,d/size,tx,ty);
      g.drawImage(image,0,0); g.restore();
    }
    if (flags&2) draw(sides[1],.66,half,-slope,0,rise,px,py+2*slope);
    if (flags&4) draw(sides[2],.83,half,slope,0,rise,px-half,py+slope);
    if (flags&1) {
      const [ux,uz]=MCM8Camera.rotate(1,0,turn), [vx,vz]=MCM8Camera.rotate(0,1,turn);
      const [ox,oz]=MCM8Camera.origin(0,0,1,turn);
      const [u,v]=MCM8Camera.rotate(-ox,-oz,turn);
      draw(0,light,(ux-uz)*half,(ux+uz)*slope,(vx-vz)*half,(vx+vz)*slope,px+(u-v)*half,py+(u+v)*slope);
    }
    g.restore();
    return true;
  }
  function top(g,key,rgb,a,b,d,redraw) {
    if(!catalog) {if(!loading && Date.now()>=retry) load(redraw); return false;}
    const id=layoutFor(key), layers=catalog.layouts[id]?.[0];
    if(!layers?.length) return false;
    g.save(); g.imageSmoothingEnabled=false;
    g.transform((b[0]-a[0])/size,(b[1]-a[1])/size,(d[0]-a[0])/size,(d[1]-a[1])/size,...a);
    g.drawImage(sprite(id,0,layers,rgb,1),0,0);g.restore();return true;
  }
  function mob(g,type,x,y,width,redraw) {
    if(!catalog) {if(!loading && Date.now()>=retry) load(redraw);return false;}
    const slot=catalog.icons?.[type];
    if(!Number.isInteger(slot) || slot<=0 || slot>slots) return false;
    g.imageSmoothingEnabled=false;
    g.drawImage(sprite("icon"+slot,0,[slot],0xffffff,1),x-width/2,y-width/2,width,width);
    return true;
  }
  return {paint,top,mob};
})();