// Close zoom changes magnification while the lens travels one block per wheel notch.
function closeZoomWeight(scale) {
  const t=clamp((scale-10)/14,0,1);
  return t*t*(3-2*t);
}
// The world-space camera pose uses the full window as a stable reference.
function referenceFocal(scale=zoom) {
  const step=1/Math.log(1.18), transition=24;
  const closeDistance=6+step*Math.log(72/Math.max(scale,transition));
  const distance=closeDistance+step*Math.max(0,transition/scale-1);
  // Calibrate the overview lens once. Orbit pitch rotates the camera around its target.
  const referencePitch=25*Math.PI/180;
  return Math.max(Math.SQRT2*scale*distance, innerWidth, innerHeight/(0.7*Math.tan(referencePitch)));
}

function perspectiveFocal(scale=zoom) {
  const reference=referenceFocal(scale);
  if(style!=="angled" || archive.enabled) return reference;
  const halfAngle=Math.atan(innerHeight/(2*reference))+15*Math.PI/180;
  return height/(2*Math.tan(halfAngle));
}

// Preserve the target and lens when terrain forces the camera farther back.
let clearanceKey="", clearanceMinimum=0;
function cameraDistance(scale=zoom) {
  const requested=referenceFocal(scale)/(Math.SQRT2*scale);
  if(angleGround===null || archive.enabled || style!=="angled") return requested;
  const key=[world,x,z,camera.bearing,camera.pitch,angleGround,geometryVersion,requested].join("/");
  if(key!==clearanceKey) {
    clearanceKey=key;
    clearanceMinimum=requested;
    const pitch=camera.pitch*Math.PI/180;
    const sin=Math.sin(pitch), run=Math.cos(pitch)/Math.SQRT2;
    const clearance=4;
    // Walk beyond the requested camera until there is room above saved terrain.
    for(let distance=requested;distance<=clearanceMinimum+2 && distance<requested+256;distance+=1) {
      const bx=x+camera.dx*run*distance, bz=z+camera.dz*run*distance;
      for(const [dx,dz] of [[0,0],[1,0],[-1,0],[0,1],[0,-1]]) {
        const elevation=savedHeight(bx+dx,bz+dz);
        if(elevation!==null && elevation+clearance>angleGround+1+sin*distance) {
          clearanceMinimum=Math.max(clearanceMinimum,distance+1);
          break;
        }
      }
    }
  }
  return clearanceMinimum;
}

function screenZoom(scale=zoom) {
  if(style!=="angled" || archive.enabled) return scale;
  return perspectiveFocal(scale)/(Math.SQRT2*cameraDistance(scale));
}

function zoomAt(multiplier, px, py, endX=px, endY=py) {
  const next=clamp(zoom*multiplier,minZoom(),72);
  // A pinch may pan and zoom together. Keep that pan, even when zoom is centered.
  const before=offset(px,py), after=offset(px,py,next), end=offset(endX,endY,next);
  const weight=style==="angled"?1-closeZoomWeight(Math.min(zoom,next)):1;
  move(x+(before.x-after.x)*weight+after.x-end.x,
       z+(before.z-after.z)*weight+after.z-end.z,next,true);
}

