let lensZoom;
function updateMapLens() {
  liveLensProjection=style==="angled" && !archive.enabled;
  lensCos=Math.cos(camera.pitch*Math.PI/180);
  lensSin=Math.sin(camera.pitch*Math.PI/180);
  lensFocal=perspectiveFocal();
  lensZoom=screenZoom();
}

function project(blockX, blockZ, rise = 0) {
  const dx=blockX-x, dz=blockZ-z;
  if (style !== "angled") return [width/2+dx*zoom,height/2+dz*zoom,1];
  const [u,v]=camera.project(dx,dz,rise);
  if(liveLensProjection){
    const depth=1-(lensCos*(camera.dx*dx+camera.dz*dz)+Math.SQRT2*lensSin*rise)*lensZoom/lensFocal;
    const scale=1/(Math.abs(depth)<1e-8 ? (depth<0?-1e-8:1e-8) : depth);
    return [width/2+u*lensZoom*scale,height/2+v*lensZoom*scale,scale,depth];
  }
  const scale=camera.perspective(dx,dz,rise,zoom,perspectiveFocal());
  return [width/2+u*zoom*scale,height/2+v*zoom*scale,scale];
}

