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
  // The toggle only applies to single-finger drags. Mouse buttons keep their own actions.
  function gestures(canvas,button,api) {
    const points=new Map();
    let touchOrbit=true, movedCamera=false;
    button.setAttribute("aria-pressed","true");
    button.title="Choose whether one finger rotates or pans. With a mouse, left-drag pans and right-drag rotates or tilts.";
    button.onclick=()=>{
      touchOrbit=!touchOrbit;
      button.setAttribute("aria-pressed",String(touchOrbit));
    };
    const summary=()=>{
      const [a,b]=points.values();
      return b ? {x:(a.x+b.x)/2,y:(a.y+b.y)/2,span:Math.hypot(a.x-b.x,a.y-b.y)} : a;
    };
    canvas.addEventListener("contextmenu",e=>{if(api.angled()) e.preventDefault();});
    canvas.addEventListener("pointerdown",e=>{
      if(points.size>=2 || (e.button!==0 && !(api.angled() && e.button===2))) return;
      const orbit=e.button===2 || (e.pointerType==="touch" && touchOrbit);
      points.set(e.pointerId,{x:e.clientX,y:e.clientY,orbit});
      canvas.setPointerCapture(e.pointerId);
    });
    canvas.addEventListener("pointermove",e=>{
      const point=points.get(e.pointerId);
      if(!point) {api.hover?.(e);return;}
      const a=summary();
      points.set(e.pointerId,{x:e.clientX,y:e.clientY,orbit:point.orbit});
      const b=summary();
      if(points.size===1 && api.angled() && point.orbit) {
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
  function blockHeight(state) {
    const snow = /^minecraft:snow\[layers=([1-8])\]$/.exec(state);
    return snow ? Number(snow[1]) / 8 : 1;
  }
  return {pose,gestures,blockHeight,allFaces:1|2|4|2048|4096};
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
  function porous(key) {
    if (!key) return false;
    if (/leaves|glass|water|ice/.test(key)) return true;
    if (!catalog) return false;
    const id=layoutFor(key);
    return !!catalog.planes?.[id] || !!catalog.heights?.[id];
  }
  const equipmentCache=new Map();
  function equipment(kind,key,redraw) {
    if (!catalog) {if (!loading && Date.now()>=retry) load(redraw);return null;}
    const layers=catalog[kind]?.[key];
    if (!Array.isArray(layers) || !layers.length) return null;
    const id=kind+"/"+key;
    if (equipmentCache.has(id)) return equipmentCache.get(id);
    const sheet=kind==="armor";
    if ((sheet && layers.length!==8) || layers.some(n=>!Number.isInteger(n) || n<1 || n>slots)) return null;
    const image=document.createElement("canvas");
    image.width=sheet?64:16;image.height=sheet?32:16;
    const g=image.getContext("2d");
    layers.forEach((slot,i)=>g.drawImage(sprite("gear"+slot,0,[slot],0xffffff,1),
      sheet?(i%4)*16:0,sheet?(i>>2)*16:0));
    if (equipmentCache.size>=128) equipmentCache.delete(equipmentCache.keys().next().value);
    equipmentCache.set(id,image);
    return image;
  }
  function heldBlock(key) {
    const variants=catalog?.blocks?.[key];
    if (!variants) return null;
    const id=variants[""] ?? Object.values(variants)[0], faces=catalog.layouts[id];
    if (!faces || faces.some(face=>!face.length)) return null;
    return faces.map((face,i)=>sprite(id,i,face,0xffffff,1));
  }
  function handPose(key,left,block) {
    const i=catalog?.handPoses?.[key]?.[left?1:0];
    const pose=catalog?.poses?.[i];
    if (pose?.length===12 && pose.every(Number.isFinite)) return pose;
    if (catalog?.handPoses) return [0,0,0, 0,0,0, 1,1,1, 0,0,0];
    // Conventional display presets for texture indexes built before 0.3.21.
    return block ? [75,45,0, 0,2.5,0, .375,.375,.375, 0,0,0]
                 : [0,0,0, 0,3,1, .55,.55,.55, 0,0,0];
  }
  return {paint,top,mob,porous,equipment,heldBlock,handPose};
})();
globalThis.MCM8Players = (() => {
  const skins=new Map();
  const flatCamera=MCM8Camera.pose(-45,45);
  let fallback, plainSkin;

  function loadSkin(url,redraw) {
    if (!/^https:\/\/textures\.minecraft\.net\/texture\/[a-f0-9]{32,128}$/.test(url || "")) return null;
    const old=skins.get(url);
    if (old && (!old.failed || Date.now()-old.failed<60000)) return old.image;
    if (skins.size>=64) skins.delete(skins.keys().next().value);
    const entry={image:null}; skins.set(url,entry);
    const image=new Image();
    image.crossOrigin="anonymous"; image.referrerPolicy="no-referrer";
    image.onload=()=>{
      if (skins.get(url)!==entry) return;
      if (image.width===64 && [32,64].includes(image.height)) {
        entry.image=image;
        if (image.height===64) {
          const probe=document.createElement("canvas").getContext("2d",{willReadFrequently:true});
          probe.drawImage(image,0,0);
          entry.slim=[20,24,29].every(y=>!probe.getImageData(54,y,1,1).data[3]);
        }
      } else entry.failed=Date.now();
      redraw();
    };
    image.onerror=()=>{entry.failed=Date.now();};
    image.src=url;
    return null;
  }

  function retain(players) {
    const urls=new Set(players.map(player=>player.skin));
    for (const url of skins.keys()) if (!urls.has(url)) skins.delete(url);
  }

  function defaultFace() {
    if (fallback) return fallback;
    fallback=document.createElement("canvas");
    fallback.width=fallback.height=8;
    const face=fallback.getContext("2d");
    face.fillStyle="#ae8566"; face.fillRect(0,0,8,8);
    face.fillStyle="#443729"; face.fillRect(0,0,8,2); face.fillRect(0,2,1,2); face.fillRect(7,2,1,2);
    face.fillStyle="#20272b"; face.fillRect(1,4,2,1); face.fillRect(5,4,2,1);
    face.fillStyle="#715044"; face.fillRect(3,6,2,1);
    return fallback;
  }

  function drawModel(g,skin,slim,yaw,px,py,zoom,camera,redraw,activity={}) {
    const legacy=skin.height===32;
    const arm=slim ? 3 : 4;
    let radians=yaw*Math.PI/180, cos=Math.cos(radians), sin=Math.sin(radians);
    const wave=Math.sin(performance.now()/145);
    let armAngle=0, seated=0, material=null, fabric=skin, blockFaces=null;
    const horizontal=Math.max(.9,Math.min(2.6,zoom*.044))*1.16, vertical=Math.SQRT2*Math.cos(Math.PI/6)/.43;
    const faces=[];
    function point(x,y,z) {
      if (armAngle) {
        const dy=y-22, swing=Math.sin(armAngle), bend=Math.cos(armAngle);
        y=22+dy*bend+z*swing; z=z*bend-dy*swing;
      }
      y+=seated;
      const wx=cos*x-sin*z, wz=sin*x+cos*z;
      const [u,v]=camera.project(wx,wz,y*vertical);
      return [px+u*horizontal,py+v*horizontal,camera.depth(wx,wz)+y*vertical*camera.heightDepth];
    }
    function box(x,y,z,w,h,d,u,v,layer=0,mirror=false,project=point) {
      const x0=x-layer, x1=x+w+layer, y0=y-layer, y1=y+h+layer, z0=z-layer, z1=z+d+layer;
      const a=project(x0,y1,z0), b=project(x1,y1,z0), c=project(x1,y1,z1), e=project(x0,y1,z1);
      const lowA=project(x0,y0,z0), lowB=project(x1,y0,z0), lowC=project(x1,y0,z1), lowE=project(x0,y0,z1);
      function face(dir,s,t,sw,sh,origin,right,down,shade,flip=false) {
        const [ax,ay]=origin, [ux,uy,ud]=right, [vx,vy,vd]=down;
        if ((ux-ax)*(vy-ay)-(uy-ay)*(vx-ax)<=0) return;
        faces.push({s,t,sw,sh,ax,ay,ux:(ux-ax)/sw,uy:(uy-ay)/sw,vx:(vx-ax)/sh,vy:(vy-ay)/sh,
          depth:(ud+vd)/2,shade,flip,material,fabric:blockFaces?.[dir] || fabric,tile:!!blockFaces});
      }
      face(0,u+d,v,w,d,a,b,e,"none",mirror);
      if (blockFaces) face(0,0,0,w,d,lowE,lowC,lowA,"brightness(.7)");
      face(2,u+d,v+d,w,h,e,c,lowE,"none",mirror);
      face(4,u+2*d+w,v+d,w,h,b,a,lowB,"brightness(.84)",mirror);
      face(1,mirror ? u : u+d+w,v+d,d,h,c,b,lowC,"brightness(.77)",mirror);
      face(3,mirror ? u+d+w : u,v+d,d,h,a,e,lowA,"brightness(.77)",mirror);
    }
    function part(x,y,w,h,u,v,outerU,outerV,mirror=false) {
      box(x,y,-2,w,h,4,u,v,0,mirror);
      if (!legacy) box(x,y,-2,w,h,4,outerU,outerV,.22);
    }
    function solid(color,x,y,z,w,h,d) {
      material=color; box(x,y,z,w,h,d,0,0); material=null;
    }
    if (activity.boat) {
      cos=Math.cos(activity.boatYaw*Math.PI/180); sin=Math.sin(activity.boatYaw*Math.PI/180);
      solid("#98724a",-10,0,-13,20,2,26);
      for (const side of [-1,1]) {
        const edge=side<0 ? -11 : 9;
        solid("#a38156",edge,1,-14,2,5,28);
        const stroke=activity.paddles & (side<0 ? 1 : 2) ? 5*wave : 0;
        solid("#765638",side*12-1,3,stroke-3,2,2,10);
        solid("#bd9a68",side*13-2,2,stroke+5,4,2,6);
      }
      solid("#93704d",-10,1,12,20,5,2); solid("#93704d",-10,1,-14,20,5,2);
      cos=Math.cos(radians);sin=Math.sin(radians);seated=-5;
    }
    const armor=activity.armor || [];
    function wear(slot,x,y,z,w,h,d,u,v,inflate,mirror=false,project=point) {
      const id=armor[slot];
      if (!id) return;
      const [ns,path]=id.split(":");
      const base=path?.replace(/_(helmet|chestplate|leggings|boots)$/,"").replace(/^golden$/,"gold");
      const keys=activity.armorLayers?.[slot] ?? [ns+":textures/models/armor/"+base+"_layer_"+(slot===1?2:1)+".png"];
      for (const key of keys) {
        fabric=MCM8Textures.equipment("armor",key,redraw);
        if (fabric) box(x,y,z,w,h,d,u,v,inflate,mirror,project);
      }
      fabric=skin;
    }
    function held(id,x,left) {
      const image=MCM8Textures.equipment("items",id,redraw);
      blockFaces=image ? null : MCM8Textures.heldBlock(id);
      if (!image && !blockFaces) return;
      const pose=MCM8Textures.handPose(id,left,!!blockFaces), sign=left?-1:1;
      // Minecraft applies T * Rxyz * S * rightRotation about the item model center.
      function rotation(i) {
        const angles=pose.slice(i,i+3).map((v,j)=>v*(j?sign:1)*Math.PI/180);
        const [sx,sy,sz]=angles.map(Math.sin),[cx,cy,cz]=angles.map(Math.cos);
        return (x,y,z)=>{
          const a=cz*x-sz*y,b=sz*x+cz*y,c=cy*z-sy*a;
          return [cy*a+sy*z,cx*b-sx*c,sx*b+cx*c];
        };
      }
      const rotate=rotation(0), rightRotate=rotation(9);
      function modelPoint(u,v,w) {
        const [a,b,c]=rightRotate(u,v,w);
        const [i,j,k]=rotate(a*pose[6],b*pose[7],c*pose[8]);
        // ItemInHandLayer's wrist basis, converted to map coordinates (Y up, Z forward).
        return point(x-i-sign*pose[3],12+k+pose[5],2+j+pose[4]);
      }
      if (blockFaces) {
        box(-8,-8,-8,16,16,16,0,0,0,false,modelPoint);
        blockFaces=null;
        return;
      }
      for (const offset of [-.5,0,.5]) {
        const corner=(u,v)=>modelPoint(u-8,8-v,offset);
        const a=corner(0,0),b=corner(16,0),d=corner(0,16);
        faces.push({s:0,t:0,sw:16,sh:16,ax:a[0],ay:a[1],ux:(b[0]-a[0])/16,uy:(b[1]-a[1])/16,
          vx:(d[0]-a[0])/16,vy:(d[1]-a[1])/16,depth:(b[2]+d[2])/2,shade:"none",fabric:image});
      }
    }
    if (!activity.boat) part(-4,0,4,12,0,16,0,32);
    if (!activity.boat) part(0,0,4,12,legacy?0:16,legacy?16:48,0,48,legacy);
    else { box(-4,10,-2,4,4,10,0,16); box(0,10,-2,4,4,10,legacy?0:16,legacy?16:48); }
    function hand(left) {
      const main=left===!!activity.leftHanded;
      const id=main ? activity.mainHand : activity.offHand;
      armAngle=activity.paddles ? .55+.3*wave : main && activity.swinging ? .85+.75*wave : id ? Math.PI/10 : 0;
      const pos=left ? 4 : -4-arm;
      part(pos,12,arm,12,left&&!legacy?32:40,left&&!legacy?48:16,left?48:40,left?48:32,left&&legacy);
      wear(2,pos-(slim ? .5 : 0),12,-2,4,12,4,40,16,1,left);
      if (id) held(id,pos+arm/2,left);
      armAngle=0;
    }
    hand(false);
    part(-4,12,8,12,16,16,16,32);
    hand(true);
    const turn=((activity.headYaw ?? yaw)-yaw)*Math.PI/180;
    const tilt=(activity.pitch ?? 0)*Math.PI/180;
    const headPoint=(x,y,z)=>{
      const up=(y-24)*Math.cos(tilt)-z*Math.sin(tilt);
      const forward=(y-24)*Math.sin(tilt)+z*Math.cos(tilt);
      return point(x*Math.cos(turn)-forward*Math.sin(turn),24+up,x*Math.sin(turn)+forward*Math.cos(turn));
    };
    box(-4,24,-4,8,8,8,0,0,0,false,headPoint);
    box(-4,24,-4,8,8,8,32,0,.28,false,headPoint);
    wear(3,-4,24,-4,8,8,8,0,0,1,false,headPoint);
    wear(2,-4,12,-2,8,12,4,16,16,1);
    wear(1,-4,12,-2,8,12,4,16,16,.5);
    for (const x of [-4,0]) for (const slot of [1,0]) {
      if (activity.boat) wear(slot,x,10,-2,4,4,10,0,16,slot===1?.5:1,x===0);
      else wear(slot,x,0,-2,4,12,4,0,16,slot===1?.5:1,x===0);
    }
    faces.sort((a,b)=>a.depth-b.depth);
    for (const f of faces) {
      g.save();
      g.transform(f.ux,f.uy,f.vx,f.vy,f.ax,f.ay);
      if (f.flip) {g.translate(f.sw,0);g.scale(-1,1);}
      g.filter=f.shade;
      if (f.material) {g.fillStyle=f.material;g.fillRect(0,0,f.sw,f.sh);}
      else if (f.tile) g.drawImage(f.fabric,0,0,f.sw,f.sh);
      else g.drawImage(f.fabric,f.s,f.t,f.sw,f.sh,0,0,f.sw,f.sh);
      g.restore();
    }
  }

  let animation;
  function animate(redraw) {
    if (!animation && !document.hidden) animation=setTimeout(()=>{animation=0;redraw();},160);
  }
  function details(p) {
    const a=p.activity;
    if (!a) return "";
    return [Number.isFinite(a.y) ? "Y "+Math.floor(a.y) : "",a.cover>1 ? a.cover+" below cover" : "",
      a.boat ? (a.paddles ? "Rowing " : "Riding ")+a.boat+" boat" : ""].filter(Boolean).join(" · ");
  }
  function draw(g,player,px,py,zoom,camera,redraw,showSkin=true) {
    const skin=showSkin ? loadSkin(player.skin,redraw) : null;
    g.save();
    g.imageSmoothingEnabled=false;
    if ((skin || player.activity) && zoom>=12 && showSkin) {
      if (!skin && !plainSkin) {
        plainSkin=document.createElement("canvas");plainSkin.width=64;plainSkin.height=32;
        const p=plainSkin.getContext("2d");p.fillStyle="#526e7d";p.fillRect(0,16,64,16);
        for (const dx of [0,8,16,24]) p.drawImage(defaultFace(),dx,8);
      }
      const yaw=player.activity?.bodyYaw ?? player.yaw ?? 0;
      drawModel(g,skin || plainSkin,skins.get(player.skin)?.slim,yaw,px,py,zoom,camera || flatCamera,redraw,player.activity);
      if (player.activity?.swinging || player.activity?.paddles) animate(redraw);
    } else if (showSkin) {
      if (skin) {
        g.drawImage(skin,8,8,8,8,px-10,py-20,20,20);
        g.drawImage(skin,40,8,8,8,px-10,py-20,20,20);
      } else g.drawImage(defaultFace(),px-10,py-20,20,20);
    } else {
      g.fillStyle="#ffdd8d";
      g.beginPath(); g.arc(px,py-5,5,0,Math.PI*2); g.fill();
    }
    g.restore();
  }
  function nameTag(g,player,px,py,zoom,camera) {
    g.save();
    g.font="600 13px system-ui"; g.textAlign="center"; g.textBaseline="top";
    g.strokeStyle="#17201c"; g.lineJoin="round"; g.lineWidth=3; g.fillStyle="#ffec9d";
    g.strokeText(player.name,px,py+4);
    g.fillText(player.name,px,py+4);
    if (player.activity?.cover>1 && (!camera || zoom<12)) {
      const depth='↓ Y '+Math.floor(player.activity.y);g.strokeText(depth,px,py+19);g.fillText(depth,px,py+19);
    }
    g.restore();
  }
  function jumpMenu(select,jump) {
    let latest=new Map();
    let names=[], active=null;
    select.addEventListener("change",()=>{
      const value=select.value;
      select.value="";
      if (value==="stop:") {jump(null,false);return;}
      const follow=value.startsWith("follow:");
      const player=latest.get(follow ? value.slice(7) : value);
      if (player) jump(player,follow);
    });
    return (players,following=null)=>{
      latest=new Map(players.filter(player=>typeof player.name==="string" &&
        Number.isFinite(player.x) && Number.isFinite(player.z)).map(player=>[player.name,player]));
      const next=[...latest.keys()].sort((a,b)=>a.localeCompare(b));
      if (active!==following || next.length!==names.length || next.some((name,i)=>name!==names[i])) {
        names=next;
        active=following;
        const group=(title,prefix)=>{
          const list=document.createElement("optgroup"); list.label=title;
          list.append(...names.map(name=>new Option(name,prefix+name)));
          return list;
        };
        select.replaceChildren(new Option(active ? "Following "+active : "Jump to player",""));
        if (active) select.add(new Option("Stop following","stop:"));
        if (names.length) select.append(group("Jump to",""),group("Follow","follow:"));
      }
      select.disabled=!names.length;
      for (const option of select.options) {
        const name=option.value.replace(/^follow:/, '');
        const member=latest.get(name);
        if (member) option.title=details(member);
      }
      const target=latest.get(following);
      const status=select.parentNode.querySelector('[data-player-details]');
      if (status) {const value=target ? details(target) : '';status.textContent=value;status.hidden=!value;}
    };
  }

  // Walk column boundaries along the orthographic sightline. The exposed-block
  // stream distinguishes a cave opening from the solid rock and roof around it.
  function behindTerrain(actor,camera,columnAt) {
    const dx=camera.dx,dz=camera.dz,dy=(camera.xy*dx+camera.zy*dz)/camera.rise;
    function blocked(height,side) {
      const x=actor.x+side*dz,z=actor.z-side*dx,y=actor.y+height;
      let cx=Math.floor(x),cz=Math.floor(z),t=0;
      for (let i=0;i<80;i++) {
        const tx=dx ? (cx+(dx>0?1:0)-x)/dx : Infinity;
        const tz=dz ? (cz+(dz>0?1:0)-z)/dz : Infinity;
        const end=Math.min(tx,tz);
        const c=columnAt(cx,cz);
        if (!c) return false;
        const low=y+t*dy, high=y+end*dy;
        const blocks=c.blocks;
        if (!blocks) {
          if (low<(c.height ?? c.y)-.01) return true;
        } else for (let n=0;n<blocks.length;n+=4) {
          const top=blocks[n];
          if (top<=low+.01 || top-1>=high-.01) continue;
          if (!MCM8Textures.porous(blocks[n+3])) return true;
        }
        if (tx<=tz) cx+=Math.sign(dx);
        if (tz<=tx) cz+=Math.sign(dz);
        t=end;
      }
      return false;
    }
    return blocked(1.7,0) && blocked(.8,.22) && blocked(.8,-.22) && blocked(.1,0);
  }
  function actors(entries,camera,columnAt) {
    const columns=new Map();
    for (const entry of entries) {
      if (behindTerrain(entry,camera,columnAt)) continue;
      const key=Math.floor(entry.x)+","+Math.floor(entry.z);
      if (!columns.has(key)) columns.set(key,[]);
      columns.get(key).push(entry);
    }
    for (const group of columns.values()) group.sort((a,b)=>a.y-b.y);
    return {at:(x,z)=>columns.size ? columns.get(x+","+z) : null};
  }
  function paintUntil(group,height) {
    while (group?.length && group[0].y<height) group.shift().paint();
  }
  return {draw,nameTag,retain,jumpMenu,details,actors,paintUntil};
})();
