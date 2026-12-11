  function drawModel(g,skin,slim,yaw,px,py,zoom,camera,redraw,activity={},perspective=1,worldPoint=null) {
    const legacy=skin.height===32;
    const arm=slim ? 3 : 4;
    let radians=yaw*Math.PI/180, cos=Math.cos(radians), sin=Math.sin(radians);
    const wave=Math.sin(performance.now()/145);
    let armAngle=0, seated=0, material=null, fabric=skin, blockFaces=null;
    const horizontal=Math.max(.9,Math.min(2.6,zoom*.044))*1.16*perspective;
    const faces=[];
    function point(x,y,z) {
      if (armAngle) {
        const dy=y-22, swing=Math.sin(armAngle), bend=Math.cos(armAngle);
        y=22+dy*bend+z*swing; z=z*bend-dy*swing;
      }
      y+=seated;
      const wx=cos*x-sin*z, wz=sin*x+cos*z;
      if(worldPoint){
        const unit=.9375/16;
        const [sx,sy,,depth]=worldPoint(wx*unit,wz*unit,y*unit);
        return [sx,sy,camera.depth(wx,wz)+y*camera.heightDepth,depth];
      }
      const [u,v]=camera.project(wx,wz,y);
      return [px+u*horizontal,py+v*horizontal,camera.depth(wx,wz)+y*camera.heightDepth];
    }
    function box(x,y,z,w,h,d,u,v,layer=0,mirror=false,project=point) {
      const x0=x-layer, x1=x+w+layer, y0=y-layer, y1=y+h+layer, z0=z-layer, z1=z+d+layer;
      const a=project(x0,y1,z0), b=project(x1,y1,z0), c=project(x1,y1,z1), e=project(x0,y1,z1);
      const lowA=project(x0,y0,z0), lowB=project(x1,y0,z0), lowC=project(x1,y0,z1), lowE=project(x0,y0,z1);
      function face(dir,s,t,sw,sh,origin,right,down,shade,flip=false) {
        if(worldPoint && [origin,right,down].some(vertex=>vertex[3]<=.015))return;
        const [ax,ay]=origin, [ux,uy,ud]=right, [vx,vy,vd]=down;
        if ((ux-ax)*(vy-ay)-(uy-ay)*(vx-ax)<=0) return;
        faces.push({s,t,sw,sh,ax,ay,ux:(ux-ax)/sw,uy:(uy-ay)/sw,vx:(vx-ax)/sh,vy:(vy-ay)/sh,
          depth:(ud+vd)/2,shade,flip,material,fabric:blockFaces?.[dir] || fabric,tile:!!blockFaces});
      }
      face(0,u+d,v,w,d,a,b,e,"none",mirror);
      if (blockFaces) face(0,0,0,w,d,lowE,lowC,lowA,"brightness(.7)");
      face(2,u+d,v+d,w,h,e,c,lowE,"none",mirror);
      face(4,u+2*d+w,v+d,w,h,b,a,lowB,"brightness(.84)",mirror);
      face(1,mirror ? u : u+d+w,v+d,d,h,c,b,lowC,"brightness(.77)",mirror);
      face(3,mirror ? u+d+w : u,v+d,d,h,a,e,lowA,"brightness(.77)",mirror);
    }
    function part(x,y,w,h,u,v,outerU,outerV,mirror=false) {
      box(x,y,-2,w,h,4,u,v,0,mirror);
      if (!legacy) box(x,y,-2,w,h,4,outerU,outerV,.22);
    }
    function solid(color,x,y,z,w,h,d) {
      material=color; box(x,y,z,w,h,d,0,0); material=null;
    }
    if (activity.boat) {
      cos=Math.cos(activity.boatYaw*Math.PI/180); sin=Math.sin(activity.boatYaw*Math.PI/180);
      solid("#98724a",-10,0,-13,20,2,26);
      for (const side of [-1,1]) {
        const edge=side<0 ? -11 : 9;
        solid("#a38156",edge,1,-14,2,5,28);
        const stroke=activity.paddles & (side<0 ? 1 : 2) ? 5*wave : 0;
        solid("#765638",side*12-1,3,stroke-3,2,2,10);
        solid("#bd9a68",side*13-2,2,stroke+5,4,2,6);
      }
      solid("#93704d",-10,1,12,20,5,2); solid("#93704d",-10,1,-14,20,5,2);
      cos=Math.cos(radians);sin=Math.sin(radians);seated=-5;
    }
    const armor=activity.armor || [];
    function wear(slot,x,y,z,w,h,d,u,v,inflate,mirror=false,project=point) {
      const id=armor[slot];
      if (!id) return;
      const [ns,path]=id.split(":");
      const base=path?.replace(/_(helmet|chestplate|leggings|boots)$/,"").replace(/^golden$/,"gold");
      const keys=activity.armorLayers?.[slot] ?? [ns+":textures/models/armor/"+base+"_layer_"+(slot===1?2:1)+".png"];
      for (const key of keys) {
        fabric=MCM8Textures.equipment("armor",key,redraw);
        if (fabric) box(x,y,z,w,h,d,u,v,inflate,mirror,project);
      }
      fabric=skin;
    }
    function held(id,x,left) {
      const image=MCM8Textures.equipment("items",id,redraw);
      blockFaces=image ? null : MCM8Textures.heldBlock(id);
      if (!image && !blockFaces) return;
      const pose=MCM8Textures.handPose(id,left,!!blockFaces), sign=left?-1:1;
      // Minecraft applies T * Rxyz * S * rightRotation about the item model center.
      function rotation(i) {
        const angles=pose.slice(i,i+3).map((v,j)=>v*(j?sign:1)*Math.PI/180);
        const [sx,sy,sz]=angles.map(Math.sin),[cx,cy,cz]=angles.map(Math.cos);
        return (x,y,z)=>{
          const a=cz*x-sz*y,b=sz*x+cz*y,c=cy*z-sy*a;
          return [cy*a+sy*z,cx*b-sx*c,sx*b+cx*c];
        };
      }
      const rotate=rotation(0), rightRotate=rotation(9);
      function modelPoint(u,v,w) {
        const [a,b,c]=rightRotate(u,v,w);
        const [i,j,k]=rotate(a*pose[6],b*pose[7],c*pose[8]);
        // ItemInHandLayer's wrist basis, converted to map coordinates (Y up, Z forward).
        return point(x-i-sign*pose[3],12+k+pose[5],2+j+pose[4]);
      }
      if (blockFaces) {
        box(-8,-8,-8,16,16,16,0,0,0,false,modelPoint);
        blockFaces=null;
        return;
      }
      for (const offset of [-.5,0,.5]) {
        const corner=(u,v)=>modelPoint(u-8,8-v,offset);
        const a=corner(0,0),b=corner(16,0),d=corner(0,16);
        faces.push({s:0,t:0,sw:16,sh:16,ax:a[0],ay:a[1],ux:(b[0]-a[0])/16,uy:(b[1]-a[1])/16,
          vx:(d[0]-a[0])/16,vy:(d[1]-a[1])/16,depth:(b[2]+d[2])/2,shade:"none",fabric:image});
      }
    }
    if (!activity.boat) part(-4,0,4,12,0,16,0,32);
    if (!activity.boat) part(0,0,4,12,legacy?0:16,legacy?16:48,0,48,legacy);
    else { box(-4,10,-2,4,4,10,0,16); box(0,10,-2,4,4,10,legacy?0:16,legacy?16:48); }
    function hand(left) {
      const main=left===!!activity.leftHanded;
      const id=main ? activity.mainHand : activity.offHand;
      armAngle=activity.paddles ? .55+.3*wave : main && activity.swinging ? .85+.75*wave : id ? Math.PI/10 : 0;
      const pos=left ? 4 : -4-arm;
      part(pos,12,arm,12,left&&!legacy?32:40,left&&!legacy?48:16,left?48:40,left?48:32,left&&legacy);
      wear(2,pos-(slim ? .5 : 0),12,-2,4,12,4,40,16,1,left);
      if (id) held(id,pos+arm/2,left);
      armAngle=0;
    }
    hand(false);
    part(-4,12,8,12,16,16,16,32);
    hand(true);
    const turn=((activity.headYaw ?? yaw)-yaw)*Math.PI/180;
    const tilt=(activity.pitch ?? 0)*Math.PI/180;
    const headPoint=(x,y,z)=>{
      const up=(y-24)*Math.cos(tilt)-z*Math.sin(tilt);
      const forward=(y-24)*Math.sin(tilt)+z*Math.cos(tilt);
      return point(x*Math.cos(turn)-forward*Math.sin(turn),24+up,x*Math.sin(turn)+forward*Math.cos(turn));
    };
    box(-4,24,-4,8,8,8,0,0,0,false,headPoint);
    box(-4,24,-4,8,8,8,32,0,.28,false,headPoint);
    wear(3,-4,24,-4,8,8,8,0,0,1,false,headPoint);
    wear(2,-4,12,-2,8,12,4,16,16,1);
    wear(1,-4,12,-2,8,12,4,16,16,.5);
    for (const x of [-4,0]) for (const slot of [1,0]) {
      if (activity.boat) wear(slot,x,10,-2,4,4,10,0,16,slot===1?.5:1,x===0);
      else wear(slot,x,0,-2,4,12,4,0,16,slot===1?.5:1,x===0);
    }
    faces.sort((a,b)=>a.depth-b.depth);
    for (const f of faces) {
      g.save();
      g.transform(f.ux,f.uy,f.vx,f.vy,f.ax,f.ay);
      if (f.flip) {g.translate(f.sw,0);g.scale(-1,1);}
      g.filter=f.shade;
      if (f.material) {g.fillStyle=f.material;g.fillRect(0,0,f.sw,f.sh);}
      else if (f.tile) g.drawImage(f.fabric,0,0,f.sw,f.sh);
      else g.drawImage(f.fabric,f.s,f.t,f.sw,f.sh,0,0,f.sw,f.sh);
      g.restore();
    }
  }

  let animation;
  function animate(redraw) {
    if (!animation && !document.hidden) animation=setTimeout(()=>{animation=0;redraw();},160);
  }
  function details(p) {
    const a=p.activity;
    if (!a) return "";
    return [Number.isFinite(a.y) ? "Y "+Math.floor(a.y) : "",a.cover>1 ? a.cover+" below cover" : "",
      a.boat ? (a.paddles ? "Rowing " : "Riding ")+a.boat+" boat" : ""].filter(Boolean).join(" · ");
  }
  function draw(g,player,px,py,zoom,camera,redraw,showSkin=true,perspective=1,worldPoint=null) {
    const skin=showSkin ? loadSkin(player.skin,redraw) : null;
    g.save();
    g.imageSmoothingEnabled=false;
    if ((skin || player.activity) && zoom>=10 && showSkin) {
      if (!skin && !plainSkin) {
        plainSkin=document.createElement("canvas");plainSkin.width=64;plainSkin.height=32;
        const p=plainSkin.getContext("2d");p.fillStyle="#526e7d";p.fillRect(0,16,64,16);
        for (const dx of [0,8,16,24]) p.drawImage(defaultFace(),dx,8);
      }
      const yaw=player.activity?.bodyYaw ?? player.yaw ?? 0;
      drawModel(g,skin || plainSkin,skins.get(player.skin)?.slim,yaw,px,py,zoom,camera || flatCamera,redraw,player.activity,perspective,worldPoint);
      if (player.activity?.swinging || player.activity?.paddles) animate(redraw);
    } else if (showSkin) {
      const size=20*perspective;
      if (skin) {
        g.drawImage(skin,8,8,8,8,px-size/2,py-size,size,size);
        g.drawImage(skin,40,8,8,8,px-size/2,py-size,size,size);
      } else g.drawImage(defaultFace(),px-size/2,py-size,size,size);
    } else {
      g.fillStyle="#ffdd8d";
      g.beginPath(); g.arc(px,py-5,5,0,Math.PI*2); g.fill();
    }
    g.restore();
  }
