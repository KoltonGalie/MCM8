const view=new URLSearchParams(location.search).get("view");
const picture=document.querySelector("canvas"),status=document.querySelector("output");
async function poll(){
  let delay=130;
  if(!view){status.textContent="Open Drone View from the angled map to choose a location.";return;}
  if(!document.hidden) try{
    const response=await fetch("/frame?"+encodeURIComponent(view),{headers:{"X-MCM8-Drone":"1"},cache:"no-store",signal:AbortSignal.timeout(1500)});
    if(response.status!==200) throw new Error();
    const image=await createImageBitmap(await response.blob());
    picture.getContext("2d").drawImage(image,0,0);image.close();picture.hidden=false;
    status.textContent="Live · "+view.split(",").slice(0,3).join(" · ");
  }catch{picture.hidden=true;status.textContent="Waiting for Minecraft. Join this dimension, stay within 64 blocks of the target, and enable /dronepreview on.";delay=650;}
  setTimeout(poll,document.hidden?1200:delay);
}
poll();
