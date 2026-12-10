"use strict";
globalThis.MCM8Layers = (() => {
  const root=document.getElementById("live-map-layers");
  const bits={claims:1,mobs:2,craft:4};
  const names={claims:"FTB claims",mobs:"Mobs",craft:"Moving structures"};
  const status=root?.querySelector("small");
  let mask=0, last=null, signature="", drawn=[], controller, timer, next=0, generation=0;
  const pref=k=>"mcm8.map.layer."+k;
  function invalidate() {
    generation++;controller?.abort();controller=null;clearTimeout(timer);
    signature="";drawn=[];next=0;last?.redraw();
  }
  async function controls() {
    if(!root) return;
    try {
      const r=await fetch("./layers",{cache:"no-store"});
      if(!r.ok) return;
      const capabilities=await r.json();
      for(const [key,bit] of Object.entries(bits)) {
        const input=document.createElement("input");input.type="checkbox";
        input.disabled=capabilities[key]!==true;
        try {input.checked=!input.disabled && localStorage.getItem(pref(key))==="on";} catch {}
        if(input.checked) mask|=bit;
        const label=document.createElement("label");
        label.append(input,document.createTextNode(names[key]+(input.disabled?" (unavailable)":"")));
        root.insertBefore(label,status);
        input.addEventListener("change",()=>{
          mask=input.checked ? mask|bit : mask&~bit;
          try {localStorage.setItem(pref(key),input.checked?"on":"off");} catch {}
          invalidate();
        });
      }
      root.hidden=false;last?.redraw();
    } catch {}
  }
  controls();

  function queue(v) {
    if(!mask || v.history || v.dim<0 || document.hidden) {
      if(signature || controller) invalidate();
      if(status) status.textContent="";
      return;
    }
    const a=v.corners.map(c=>Math.floor(c[0]/256)),b=v.corners.map(c=>Math.floor(c[1]/256));
    const x0=Math.min(...a), x1=Math.max(...a),z0=Math.min(...b),z1=Math.max(...b);
    if((x1-x0+1)*(z1-z0+1)>25) {
      if(signature) invalidate();
      if(status) status.textContent="Zoom in to see the selected layers.";
      return;
    }
    const key=[v.dim,mask,x0,z0,x1,z1].join("/");
    if(key!==signature) {
      invalidate();signature=key;
    }
    if(controller || Date.now()<next) return;
    const serial=generation, request=controller=new AbortController(), selected=mask;
    timer=setTimeout(async()=>{
      const jobs=[], results=[];
      for(let x=x0;x<=x1;x++)for(let z=z0;z<=z1;z++)jobs.push([x,z]);
      let failed=false;
      async function worker() {
        while(jobs.length && !request.signal.aborted) {
          const [x,z]=jobs.shift();
          try {
            const reply=await fetch("./layers/"+[v.dim,x,z,selected].join("/"),{signal:request.signal,cache:"no-store"});
            if(!reply.ok) throw Error("Layer unavailable");
            results.push(await reply.json());
          } catch {failed=true;}
        }
      }
      await Promise.all([worker(),worker()]);
      if(serial!==generation) return;
      controller=null;drawn=results;next=Date.now()+3500;
      if(status) status.textContent=failed?"Some layer data is unavailable.":"";
      last?.redraw();
      timer=setTimeout(()=>last?.redraw(),3600);
    },130);
  }

  const cssColor=rgb=>"#"+(rgb&0xffffff).toString(16).padStart(6,"0");
  function polygon(g,points,color,stroke) {
    g.beginPath();g.moveTo(...points[0]);for(const p of points.slice(1))g.lineTo(...p);g.closePath();
    g.fillStyle=color;g.fill();if(stroke){g.strokeStyle=stroke;g.stroke();}
  }
  function label(g,text,x,y) {
    g.font="600 12px system-ui";g.strokeStyle="#15251e";g.lineWidth=3;g.strokeText(text,x,y);
    g.fillStyle="#fff";g.fillText(text,x,y);g.lineWidth=1;
  }
  function mobs(dim) {
    return mask&2 && signature.startsWith(dim+"/") ? drawn.flatMap(tile=>tile.mobs) : [];
  }
  function paintMob(g,v,m) {
      const [x,y]=v.project(m.x,m.z,m.y);
      if(x< -12 || y< -12 || x>v.width+12 || y>v.height+12) return;
      if(v.zoom<3 || !globalThis.MCM8Textures?.mob(g,m.type,x,y,Math.min(20,8+v.zoom/2),v.redraw)) {
        g.beginPath();g.arc(x,y,3.5,0,Math.PI*2);g.fillStyle=cssColor(m.color);g.fill();g.strokeStyle="#15251e";g.stroke();
      }
      if(v.zoom>=12) label(g,m.label,x+10,y-2);
  }
  function render(g,v) {
    last=v;
    if(root) root.hidden=v.history || !root.querySelector("input");
    queue(v);
    if(!mask || v.history || !drawn.length) return;
    g.save();const teams=new Set();
    for(const tile of drawn) for(const c of (mask&1 ? tile.claims : [])) {
      const x=c.x*16,z=c.z*16, color=cssColor(c.color);
      const p=[[0,0],[16,0],[16,16],[0,16]].map(([dx,dz])=>v.project(x+dx,z+dz,v.ground(x+dx,z+dz)));
      g.setLineDash(c.forced?[5,3]:[]);polygon(g,p,color+"26",color);g.setLineDash([]);
      const center=v.project(x+8,z+8,v.ground(x+8,z+8));
      if(v.zoom>=4 && !teams.has(c.team) && center[0]>=0 && center[0]<v.width && center[1]>=0 && center[1]<v.height) {
        label(g,c.team+(c.forced?" · force-loaded":""),...center);teams.add(c.team);
      }
    }
    for(const tile of drawn) for(const c of (mask&4 ? tile.craft : [])) {
      const center=v.project(c.center.x,c.center.z,c.center.y);
      if(v.zoom>=3 && c.cells.length && c.basis.length===4) {
        const [o,bx,by,bz]=c.basis;
        function at(x,y,z) {
          const worldX=o.x+x*bx.x+y*by.x+z*bz.x, worldZ=o.z+x*bx.z+y*by.z+z*bz.z;
          return v.project(worldX,worldZ,o.y+x*bx.y+y*by.y+z*bz.y);
        }
        const cells=c.cells.map(s=>({s,a:at(s.x,s.y+1,s.z),b:at(s.x+1,s.y+1,s.z),
          d:at(s.x,s.y+1,s.z+1),end:at(s.x+1,s.y+1,s.z+1)})).sort((u,w)=>u.a[1]-w.a[1]);
        for(const {s,a,b,d,end} of cells) {
          if(!globalThis.MCM8Textures?.top(g,s.state,s.rgb,a,b,d,v.redraw)) polygon(g,[a,b,end,d],cssColor(s.rgb));
        }
      } else {g.fillStyle="#f4c873";g.fillRect(center[0]-4,center[1]-4,8,8);}
      label(g,c.name,center[0]+6,center[1]-4);
    }
    if(!v.layeredMobs) for(const m of mobs(v.dim)) paintMob(g,v,m);
    g.restore();
  }
  document.addEventListener("visibilitychange",()=>{invalidate();});
  return {render,mobs,paintMob};
})();