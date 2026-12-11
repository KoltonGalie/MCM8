const trustedMaps=new Set(["https://koltongalie.net","https://admin.koltongalie.net"]);
const nonce=location.hash.slice(1);
let parentWindow=null;
window.addEventListener("message",e=>{
  if(e.source!==window.parent || !nonce || !trustedMaps.has(e.origin) || e.data?.nonce!==nonce || typeof e.data.view!=="string") return;
  if(parentWindow && parentWindow!==e.source)return;
  parentWindow=e.source;
  if(e.data.view!==view){view=e.data.view;picture.hidden=true;}
  e.source.postMessage({nonce,visible:!document.hidden},e.origin);
});
let view=new URLSearchParams(location.search).get("view");
const picture=document.querySelector("canvas"),status=document.querySelector("output");
async function poll(){
  let delay=130;
  if(!view){status.textContent="Open Drone View from the angled map to choose a location.";setTimeout(poll,500);return;}
  if(!document.hidden) try{
    const requested=view;
    const response=await fetch("/frame?"+encodeURIComponent(view),{headers:{"X-MCM8-Drone":"1"},cache:"no-store",signal:AbortSignal.timeout(1500)});
    if(response.status!==200) throw new Error();
    const image=await createImageBitmap(await response.blob());
    if(view===requested){picture.getContext("2d").drawImage(image,0,0,picture.width,picture.height);picture.hidden=false;}
    image.close();
    if(view===requested) status.textContent=(response.headers.get("X-Drone-Mode")==="terrain"?"Shader-safe terrain":"Game camera")+" · "+response.headers.get("X-Drone-Location");
  }catch{picture.hidden=true;status.textContent="Waiting for Minecraft. Join this dimension, stay within 64 blocks of the target, and enable /dronepreview on.";delay=650;}
  setTimeout(poll,document.hidden?1200:delay);
}
poll();
