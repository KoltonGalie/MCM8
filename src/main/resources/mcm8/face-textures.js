"use strict";
// Orthographic camera. Bearing is relative to the original southeast-facing view.
globalThis.MCM8Camera = (() => {
  const radians = Math.PI / 180;
  const number = (value, fallback) => value == null || value === "" || !Number.isFinite(+value) ? fallback : +value;
  function pose(rotation, tilt) {
    const bearing = ((number(rotation,0) % 360) + 360) % 360;
    const pitch = Math.max(20, Math.min(75, number(tilt,30)));
    const angle = (45 + bearing) * radians;
    const clean = n => Math.abs(n) < 1e-10 ? 0 : n;
    const dx = clean(Math.SQRT2*Math.sin(angle)), dz = clean(Math.SQRT2*Math.cos(angle));
    const xx = dz, zx = -dx, xy = dx*Math.sin(pitch*radians), zy = dz*Math.sin(pitch*radians);
    const heightScale=.43/Math.cos(30*radians);
    const rise=heightScale*Math.cos(pitch*radians), heightDepth=heightScale*Math.tan(pitch*radians);
    const det = xx*zy-zx*xy;
    const project = (x,z,y=0) => [xx*x+zx*z,xy*x+zy*z-rise*y];
    const inverse = (u,v) => [(u*zy-v*zx)/det,(v*xx-u*xy)/det];
    // Face origin and U axis for top, east, south, west, north, in atlas order.
    const sides = [
      {mask:1,u:xx,v:xy,w:zx,h:zy,x:0,y:0},
      {mask:2,u:-zx,v:-zy,x:xx+zx,y:xy+zy},
      {mask:4,u:xx,v:xy,x:zx,y:zy},
      {mask:2048,u:zx,v:zy,x:0,y:0},
      {mask:4096,u:-xx,v:-xy,x:xx,y:xy}
    ];
    const xFace=dx>0 ? 1 : 3, zFace=dz>0 ? 2 : 4;
    const visible=[...(dx ? [xFace] : []), ...(dz ? [zFace] : []),0];
    function heading(yaw,angled) {
      const a=yaw*radians, x=-Math.sin(a), z=Math.cos(a);
      return angled ? Math.atan2(xy*x+zy*z,xx*x+zx*z) : Math.atan2(z,x);
    }
    function solid(g,flags,px,py,scale,xWall,zWall,top,xColor,zColor) {
      for (const dir of visible) {
        const f=sides[dir];
        if (!(flags & f.mask)) continue;
        const wall=dir===xFace ? xWall : zWall;
        if (dir && !(wall>0)) continue;
        const ax=px+f.x*scale, ay=py+f.y*scale, u=f.u*scale, v=f.v*scale;
        const w=dir ? 0 : f.w*scale, h=dir ? wall : f.h*scale;
        g.fillStyle=dir===0 ? top : dir===xFace ? xColor : zColor;
        g.beginPath(); g.moveTo(ax,ay); g.lineTo(ax+u,ay+v); g.lineTo(ax+u+w,ay+v+h);
        g.lineTo(ax+w,ay+h); g.closePath(); g.fill();
      }
    }
    return {bearing,pitch,xx,xy,zx,zy,dx,dz,rise,heightDepth,project,inverse,heading,sides,visible,solid,
      depth:(x,z)=>dx*x+dz*z};
  }
  // In Angled view a single drag orbits by default. Pan mode reverses the modifier.
  function gestures(canvas,button,api) {
    const points=new Map();
    let orbit=true, alternate=false, movedCamera=false;
    button.setAttribute("aria-pressed","true");
    button.title="Drag sideways to rotate and vertically to tilt. Turn Orbit off to pan.";
    button.onclick=()=>{orbit=!orbit;button.setAttribute("aria-pressed",String(orbit));};
    const summary=()=>{
      const [a,b]=points.values();
      return b ? {x:(a.x+b.x)/2,y:(a.y+b.y)/2,span:Math.hypot(a.x-b.x,a.y-b.y)} : a;
    };
    canvas.addEventListener("contextmenu",e=>{if(api.angled()) e.preventDefault();});
    canvas.addEventListener("pointerdown",e=>{
      if(points.size>=2 || (e.button!==0 && !(api.angled() && e.button===2))) return;
      if(!points.size) alternate=e.button===2 || e.shiftKey;
      points.set(e.pointerId,{x:e.clientX,y:e.clientY});
      canvas.setPointerCapture(e.pointerId);
    });
    canvas.addEventListener("pointermove",e=>{
      if(!points.has(e.pointerId)) {api.hover?.(e);return;}
      const a=summary();points.set(e.pointerId,{x:e.clientX,y:e.clientY});const b=summary();
      if(points.size===1 && api.angled() && orbit!==alternate) {
        api.orient((b.x-a.x)*.4,(a.y-b.y)*.25); movedCamera=true;
      } else api.pan(a,b,a.span>0 && b.span>0 ? b.span/a.span : 1);
    });
    const finish=e=>{
      if(!points.delete(e.pointerId)) return;
      if(!points.size && movedCamera) {movedCamera=false;api.finish();}
    };
    for(const name of ["pointerup","pointercancel","lostpointercapture"]) canvas.addEventListener(name,finish);
    canvas.addEventListener("keydown",e=>{
      if(!api.angled() || !e.shiftKey) return;
      const deltas={ArrowLeft:[-5,0],ArrowRight:[5,0],ArrowUp:[0,5],ArrowDown:[0,-5]};
      if(!Object.hasOwn(deltas,e.key)) return;
      e.preventDefault(); e.stopImmediatePropagation(); api.orient(...deltas[e.key]); api.finish();
    },true);
    return points;
  }
  return {pose,gestures,allFaces:1|2|4|2048|4096};
})();

// Shared by the built-in map and the hosted viewer. Atlas slots are signed and one-based.
globalThis.MCM8Textures = (() => {
  const size = 16;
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

  // Camera-specific geometry is discarded on the next orbit. Sprites stay cached.
  const projectedModels = new Map();
  let modelCamera;
  function modelFaces(id, camera) {
    if (modelCamera !== camera) { projectedModels.clear(); modelCamera = camera; }
    if (projectedModels.has(id)) return projectedModels.get(id);
    const visible = [];
    for (const [slot, ax,ay,az, bx,by,bz, dx,dy,dz] of catalog.planes[id]) {
      const project = (x,y,z) => camera.project(x/16,z/16,(y-16)/16);
      const [x,y] = project(ax,ay,az), [u,v] = project(bx,by,bz), [s,t] = project(dx,dy,dz);
      const ux=u-x, uy=v-y, vx=s-x, vy=t-y;
      if (ux*vy-uy*vx <= 1e-8) continue;
      const depth=camera.depth(bx+dx,bz+dz)+(by+dy)*camera.heightDepth;
      visible.push({slot,x,y,ux,uy,vx,vy,depth});
    }
    visible.sort((a,b)=>a.depth-b.depth);
    projectedModels.set(id,visible);
    return visible;
  }

  function paint(g,key,flags,rgb,px,py,scale,camera,light,redraw) {
    if (!key) return false;
    if (!catalog) {
      if (!loading && Date.now()>=retry) load(redraw);
      return false;
    }
    const id=layoutFor(key), faces=catalog.layouts[id];
    if (catalog.planes?.[id]) {
      g.save(); g.imageSmoothingEnabled=false;
      for (const f of modelFaces(id,camera)) {
        const image=sprite("plane"+f.slot,0,[f.slot],rgb,light);
        g.save();
        g.transform(f.ux*scale/size,f.uy*scale/size,f.vx*scale/size,f.vy*scale/size,px+f.x*scale,py+f.y*scale);
        g.drawImage(image,0,0); g.restore();
      }
      g.restore();
      return true;
    }
    if (!faces || camera.visible.some(dir => (flags & camera.sides[dir].mask) && !faces[dir]?.length)) return false;
    const span = catalog.heights?.[id];
    let rise=camera.rise*scale;
    if (span) {
      py += (1-span[1]/16)*rise;
      rise *= (span[1]-span[0])/16;
    }
    for (const dir of camera.visible) {
      const f=camera.sides[dir];
      if (!(flags & f.mask)) continue;
      const image=sprite(id,dir,faces[dir],rgb,dir===0 ? light : dir%2 ? .66 : .83);
      g.save(); g.imageSmoothingEnabled=false;
      g.transform(f.u*scale/size,f.v*scale/size,dir ? 0 : f.w*scale/size,
        dir ? rise/size : f.h*scale/size,px+f.x*scale,py+f.y*scale);
      g.drawImage(image,0,0); g.restore();
    }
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