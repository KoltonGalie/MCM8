// A tab owns one short-lived camera. Background tabs and historical playback do not broadcast.
const cameraBytes=crypto.getRandomValues(new Uint8Array(16));
const cameraHex=Array.from(cameraBytes,b=>b.toString(16).padStart(2,"0")).join("");
const cameraId=[cameraHex.slice(0,8),cameraHex.slice(8,12),cameraHex.slice(12,16),cameraHex.slice(16,20),cameraHex.slice(20)].join("-");
function currentDronePose(exact=false) {
  if(archive.enabled || !worlds[world]) return null;
  const pose=[worlds[world].id,Math.round(x),Math.round(z),exact?camera.bearing.toFixed(4):Math.round(camera.bearing),style==="angled"?(exact?camera.pitch.toFixed(4):Math.round(camera.pitch)):90];
  if(style==="angled"){
    if(angleGround===null || !focal || !zoom)return null;
    const distance=perspectiveFocal()/(Math.SQRT2*zoom), tilt=camera.pitch*Math.PI/180;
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
      const f=image.height/(2*Math.tan(35*Math.PI/180));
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
