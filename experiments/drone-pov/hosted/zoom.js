// Close zoom changes magnification while the lens travels one block per wheel notch.
function closeZoomWeight(scale) {
  const t=clamp((scale-10)/14,0,1);
  return t*t*(3-2*t);
}
function perspectiveFocal(scale=zoom) {
  // Distance is measured in blocks. Resizing a pane changes its field of
  // view, while the physical drone stays at the same world coordinates.
  const step=1/Math.log(1.18), transition=24;
  const closeDistance=6+step*Math.log(72/Math.max(scale,transition));
  const distance=closeDistance+step*Math.max(0,transition/scale-1);
  return Math.SQRT2*scale*distance;
}

function zoomAt(multiplier, px, py, endX=px, endY=py) {
  const next=clamp(zoom*multiplier,minZoom(),72);
  // A pinch may pan and zoom together. Keep that pan, even when zoom is centered.
  const before=offset(px,py), after=offset(px,py,next), end=offset(endX,endY,next);
  const weight=style==="angled"?1-closeZoomWeight(Math.min(zoom,next)):1;
  move(x+(before.x-after.x)*weight+after.x-end.x,
       z+(before.z-after.z)*weight+after.z-end.z,next,true);
}

