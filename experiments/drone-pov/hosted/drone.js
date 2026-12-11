// A tab owns one short-lived camera. Background tabs and historical playback do not broadcast.
const cameraBytes=crypto.getRandomValues(new Uint8Array(16));
const cameraHex=Array.from(cameraBytes,b=>b.toString(16).padStart(2,"0")).join("");
const cameraId=[cameraHex.slice(0,8),cameraHex.slice(8,12),cameraHex.slice(12,16),cameraHex.slice(16,20),cameraHex.slice(20)].join("-");
const previewOrigin="http://127.0.0.1:18963";
let previewWindow=null, previewNonce="", previewSeen=0;
function currentDronePose() {
  if(archive.enabled || !worlds[world]) return null;
  const pose=[worlds[world].id,Math.round(x),Math.round(z),Math.round(camera.bearing),style==="angled"?Math.round(camera.pitch):90];
  if(style==="angled"){
    if(angleGround===null || !focal || !zoom)return null;
    const distance=focal/(Math.SQRT2*zoom), tilt=camera.pitch*Math.PI/180;
    const run=distance*Math.cos(tilt)/Math.SQRT2;
    const lens=[x+camera.dx*run,angleGround+distance*Math.sin(tilt),z+camera.dz*run];
    if(lens.some(v=>!Number.isFinite(v)) || Math.abs(lens[1])>8192)return null;
    pose.push(...lens.map(v=>v.toFixed(3)));
  }
  return pose.join(",");
}
function syncPreview() {
  if(!previewWindow || previewWindow.closed) return;
  const pose=currentDronePose();
  previewWindow.postMessage({nonce:previewNonce,view:pose?pose+","+cameraId:""},previewOrigin);
}
window.addEventListener("message",e=>{
  if(e.origin===previewOrigin && e.source===previewWindow && e.data?.nonce===previewNonce)
    { previewSeen=e.data.visible?Date.now():0; element("drone-help").hidden=true; }
});
setInterval(syncPreview,500);
let mapHiddenAt=document.hidden?0:Date.now();
function signalMapCamera() {
  const pose=currentDronePose();
  if(!pose || (document.hidden && Date.now()-Math.max(mapHiddenAt,previewSeen)>60000)) return;
  fetch("./camera",{headers:{"X-MCM8-Camera":cameraId+","+pose},cache:"no-store",keepalive:true,
    signal:AbortSignal.timeout(1800)}).catch(()=>{});
}
document.addEventListener("visibilitychange",()=>{mapHiddenAt=Date.now();signalMapCamera();});
setInterval(signalMapCamera,2000);
element("drone-preview")?.addEventListener("click",()=>{
  if(!element("drone-panel").hidden){closeDrone();return;}
  element("drone-panel").hidden=false;
  element("drone-preview").setAttribute("aria-expanded","true");
  selectDroneSource();
});
element("drone-source").addEventListener("change",selectDroneSource);
function selectDroneSource(){
  previewWindow=null;previewSeen=0;
  element("drone-feed").replaceChildren();
  const local=element("drone-source").value==="local";
  element("drone-scene").hidden=local;
  element("scene-info").hidden=local;
  element("drone-help").hidden=!local;
  if(!local){paintServerDrone();return;}
  const pose=currentDronePose();if(!pose)return;
  previewNonce=crypto.randomUUID();
  const frame=document.createElement("iframe");
  frame.title="Local Minecraft drone footage";
  frame.allow="local-network-access; loopback-network";
  frame.src=previewOrigin+"/?"+new URLSearchParams({view:pose+","+cameraId})+"#"+previewNonce;
  element("drone-panel").hidden=false;
  element("drone-help").hidden=false;
  element("drone-feed").replaceChildren(frame);
  previewWindow=frame.contentWindow;
  element("drone-preview").setAttribute("aria-expanded","true");
}
function closeDrone(){
  previewWindow=null;previewNonce="";previewSeen=0;
  element("drone-feed").replaceChildren();
  element("drone-panel").hidden=true;
  element("drone-preview").setAttribute("aria-expanded","false");
  element("drone-preview").focus();
}
element("drone-close").addEventListener("click",closeDrone);

function paintServerDrone(){
  const out=element("drone-scene"), info=element("scene-info");
  if(!out || out.hidden || element("drone-panel").hidden || document.hidden)return;
  const w=Math.min(480,Math.max(1,Math.round(width))),h=Math.max(1,Math.round(w*height/Math.max(1,width)));
  if(out.width!==w || out.height!==h){out.width=w;out.height=h;}
  const g=out.getContext("2d");
  g.fillStyle="#9fb9c8";g.fillRect(0,0,w,h);
  if(style!=="angled" || !closeGeometry() || archive.enabled || angleGround===null){
    info.textContent="Use the live Angled map and zoom in for saved block detail.";return;
  }
  const target=angleColumns.get(Math.floor(x)+","+Math.floor(z));
  if(!target?.blocks?.length){info.textContent="Waiting for saved terrain at this location.";return;}
  const lens=currentDronePose()?.split(",").slice(5).map(Number);
  if(lens?.length!==3){info.textContent="Camera outside the map range.";return;}
  const [ex,ey,ez]=lens, a=(45+camera.bearing)*Math.PI/180,t=camera.pitch*Math.PI/180;
  const sn=Math.sin(a),cs=Math.cos(a),ct=Math.cos(t),st=Math.sin(t);
  const length=perspectiveFocal()*w/Math.max(1,width);
  const depth=(bx,bz,by)=>-(bx-ex)*sn*ct-(bz-ez)*cs*ct-(by-ey)*st;
  const point=(bx,bz,by)=>{
    const [px,py,scale]=project(bx,bz,by-angleGround);
    return [px*w/width,py*h/height,scale*zoom*w/width];
  };
  const entries=[];
  for(const cell of angleCells){
    if(!cell.blocks)continue;
    const bx=cell.x,bz=cell.z;
    for(let i=0;i<cell.blocks.length;i+=4){
      const by=cell.blocks[i],zbuf=depth(bx+.5,bz+.5,by-.5);
      if(zbuf<1.5 || zbuf>224)continue;
      const [px,py]=point(bx+.5,bz+.5,by-.5),pad=2*length/zbuf;
      if(px< -pad || py< -pad || px>w+pad || py>h+pad)continue;
      let visible=(ex>bx+1?2:ex<bx?2048:0)|(ez>bz+1?4:ez<bz?4096:0)|(ey>by?1:0);
      entries.push({zbuf,cell,i,visible});
    }
  }
  function actor(obj,player){
    const by=player?obj.activity?.y:obj.y;
    if(!Number.isFinite(by))return;
    const zbuf=depth(obj.x,obj.z,by);
    if(zbuf>1 && zbuf<=224)entries.push({zbuf,obj,by,player});
  }
  for(const obj of players)if(obj.dimension===worlds[world]?.id)actor(obj,true);
  for(const mob of globalThis.MCM8Layers?.mobs?.(world)||[])actor(mob,false);
  entries.sort((a,b)=>b.zbuf-a.zbuf);
  for(const entry of entries){
    if(entry.obj){
      const o=entry.obj,[px,py,scale]=point(o.x,o.z,entry.by);
      if(entry.player)MCM8Players.draw(g,o,px,py,Math.max(10,scale),camera,scheduleRender,true,scale/Math.max(10,scale));
      else MCM8Layers.paintMob(g,{zoom:scale,width:w,height:h,project:point,redraw:scheduleRender},o);
    }else{
      const {cell:c,i,visible}=entry,by=c.blocks[i];
      const project=(dx,dz,dy)=>point(c.x+dx,c.z+dz,by+dy);
      const sign=c.signs?.[by*256+c.column];
      if(sign){MCM8Signs.draw(g,c.blocks[i+3],sign,project,false);continue;}
      MCM8Textures.paintBlock(g,c.blocks[i+3],c.blocks[i+1]&visible,c.blocks[i+2],project,camera,1,scheduleRender);
    }
  }
  info.textContent="Saved blocks Â· live visible players and enabled mob layers";
}

setInterval(paintServerDrone,500);

