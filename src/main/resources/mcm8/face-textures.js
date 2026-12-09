"use strict";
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
      if (image.width % size || image.height % size || image.width*image.height > 8192*size*size)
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
          const layers=[0,1,2].map(dir=>[...new Set(ids.flatMap(i=>catalog.layouts[i]?.[dir] || []))]);
          combinations.set(signature,catalog.layouts.push(layers)-1);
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

  function paint(g, key, flags, rgb, px, py, half, slope, rise, light, redraw) {
    if (!key) return false;
    if (!catalog) {
      if (!loading && Date.now()>=retry) load(redraw);
      return false;
    }
    const id=layoutFor(key), faces=catalog.layouts[id];
    if (!faces || directions.some((mask,i) => (flags & mask) && !faces[i]?.length)) return false;
    g.save();
    g.imageSmoothingEnabled=false;
    // The PNG's U axis points north on east faces, east on south faces and east on the top.
    function draw(dir,brightness,a,b,c,d,tx,ty) {
      const image=sprite(id,dir,faces[dir],rgb,brightness);
      g.save(); g.transform(a/size,b/size,c/size,d/size,tx,ty);
      g.drawImage(image,0,0); g.restore();
    }
    if (flags&2) draw(1,.66,half,-slope,0,rise,px,py+2*slope);
    if (flags&4) draw(2,.83,half,slope,0,rise,px-half,py+slope);
    if (flags&1) draw(0,light,half,slope,-half,slope,px,py);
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