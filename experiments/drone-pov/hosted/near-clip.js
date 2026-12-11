function clipQuad(g,points,image,color){
    // Clip against the lens before rasterizing. Divided screen coordinates
    // interpolate linearly only after multiplying them back by their depth.
    const near=.015;
    if(points.some(p=>p.length>3 && p[3]<near)){
      const uv=[[0,0],[1,0],[1,1],[0,1]];
      const poly=[];
      for(let i=0;i<4;i++){
        const j=(i+1)%4, a=points[i], b=points[j], ad=a[3], bd=b[3];
        if(ad>=near)poly.push([a[0],a[1],...uv[i]]);
        if((ad>=near)===(bd>=near))continue;
        const t=(near-ad)/(bd-ad);
        poly.push([(a[0]*ad*(1-t)+b[0]*bd*t)/near,(a[1]*ad*(1-t)+b[1]*bd*t)/near,
          uv[i][0]*(1-t)+uv[j][0]*t,uv[i][1]*(1-t)+uv[j][1]*t]);
      }
      for(let i=1;i+1<poly.length;i++){
        const [a,b,c]=[poly[0],poly[i],poly[i+1]];
        const bx=b[0]-a[0],by=b[1]-a[1],cx=c[0]-a[0],cy=c[1]-a[1];
        if(bx*cy-by*cx<=.001)continue;
        g.save();g.beginPath();g.moveTo(a[0],a[1]);g.lineTo(b[0],b[1]);g.lineTo(c[0],c[1]);g.closePath();
        if(!image){g.fillStyle=color;g.fill();}else{
          const u=b[2]-a[2],v=b[3]-a[3],w=c[2]-a[2],z=c[3]-a[3],det=u*z-v*w;
          if(Math.abs(det)>1e-9){
            const xx=(bx*z-cx*v)/det,xy=(by*z-cy*v)/det,yx=(cx*u-bx*w)/det,yy=(cy*u-by*w)/det;
            g.clip();g.imageSmoothingEnabled=false;
            g.transform(xx,xy,yx,yy,a[0]-xx*a[2]-yx*a[3],a[1]-xy*a[2]-yy*a[3]);g.drawImage(image,0,0,1,1);
          }
        }
        g.restore();
      }
      return;
    }
}
