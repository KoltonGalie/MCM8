"use strict";
globalThis.MCM8Signs = (() => {
  let hits=[], press=null;
  function polygon(g,points,color) {
    g.beginPath();g.moveTo(...points[0].slice(0,2));
    for(const p of points.slice(1)) g.lineTo(p[0],p[1]);
    g.closePath();g.fillStyle=color;g.fill();
  }
  function draw(g,state,sign,project) {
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
    if(sign.front.some(Boolean)||sign.back.some(Boolean)) hits.push({points,sign,front});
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
