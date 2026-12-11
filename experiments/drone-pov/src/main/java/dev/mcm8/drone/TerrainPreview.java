package dev.mcm8.drone;

import java.awt.image.BufferedImage;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

/** An independent CPU preview for shader packs which own the game render pipeline. */
final class TerrainPreview {
    private static final int SIZE=33, HALF=SIZE/2, WIDTH=320, HEIGHT=180;
    record Material(int[] texture, boolean tinted) {}
    record Scene(Material[] blocks,int[] colors,double x,double y,double z,double yaw,double tilt,int sky) {}
    private final Map<TextureAtlasSprite,int[]> textures=new IdentityHashMap<>();

    Scene snapshot(Minecraft mc,double eyeX,double eyeY,double eyeZ,int targetX,double targetY,int targetZ,double yaw,double tilt) {
        int ox=targetX-HALF,oy=(int)Math.floor(targetY)-HALF,oz=targetZ-HALF;
        var blocks=new Material[SIZE*SIZE*SIZE];
        var colors=new int[blocks.length];
        var palette=new IdentityHashMap<BlockState,Material>();
        var pos=new BlockPos.MutableBlockPos();
        var level=mc.level;
        if(textures.size()>512) textures.clear();
        for(int z=0;z<SIZE;z++) for(int x=0;x<SIZE;x++) {
            var chunk=level.getChunkSource().getChunkNow((ox+x)>>4,(oz+z)>>4);
            if(chunk==null) continue;
            int columnTint=-1;
            for(int y=0;y<SIZE;y++){
                pos.set(ox+x,oy+y,oz+z);
                var state=chunk.getBlockState(pos);
                if(state.isAir() || (state.getRenderShape()!=RenderShape.MODEL && state.getFluidState().isEmpty())) continue;
                if(!state.isSolidRender(level,pos) && state.getCollisionShape(level,pos).isEmpty() && state.getFluidState().isEmpty()) continue;
                var material=palette.computeIfAbsent(state,block->{
                    var sprite=mc.getBlockRenderer().getBlockModel(block).getParticleIcon();
                    if(block.is(Blocks.WATER)) return new Material(null,true);
                    var texture=textures.computeIfAbsent(sprite,TerrainPreview::pixels);
                    return new Material(texture,mc.getBlockColors().getColor(block,level,pos,0)!=-1);
                });
                int idx=(y*SIZE+z)*SIZE+x;
                blocks[idx]=material;
                if(material.tinted) {
                    int tint=mc.getBlockColors().getColor(state,level,pos,0);
                    if(columnTint==-1 || tint!=-1) columnTint=tint;
                    colors[idx]=columnTint;
                } else colors[idx]=0xffffff;
            }
        }
        var sky=level.getSkyColor(new net.minecraft.world.phys.Vec3(eyeX,eyeY,eyeZ),1);
        return new Scene(blocks,colors,eyeX-ox,eyeY-oy,eyeZ-oz,Math.toRadians(yaw),Math.toRadians(tilt),
            net.minecraft.util.Mth.color((float)sky.x,(float)sky.y,(float)sky.z));
    }
    private static int[] pixels(TextureAtlasSprite sprite){
        int[] result=new int[256];
        for(int y=0;y<16;y++)for(int x=0;x<16;x++){
            int c=sprite.getPixelRGBA(0,x*sprite.contents().width()/16,y*sprite.contents().height()/16);
            result[y*16+x]=Integer.reverseBytes(c)>>>8;
        }
        return result;
    }
    static BufferedImage draw(Scene s) {
        int[] rgb=new int[WIDTH*HEIGHT];
        double sy=Math.sin(s.yaw),cy=Math.cos(s.yaw),sp=Math.sin(s.tilt),cp=Math.cos(s.tilt);
        double f=2*Math.tan(Math.toRadians(35))/HEIGHT;
        for(int v=0;v<HEIGHT;v++)for(int u=0;u<WIDTH;u++){
            double h=(u+.5-WIDTH*.5)*f,k=(HEIGHT*.5-v-.5)*f;
            rgb[v*WIDTH+u]=trace(s,-sy*(cp+sp*k)-cy*h,-sp+cp*k,cy*(cp+sp*k)-sy*h);
        }
        var image=new BufferedImage(WIDTH,HEIGHT,BufferedImage.TYPE_INT_RGB);
        image.setRGB(0,0,WIDTH,HEIGHT,rgb,0,WIDTH);
        return image;
    }
    private static double entry(double origin,double direction){
        if(Math.abs(direction)<1e-12)return origin>=0 && origin<SIZE?0:Double.POSITIVE_INFINITY;
        return ((direction>0?0:SIZE)-origin)/direction;
    }
    private static int trace(Scene s,double dx,double dy,double dz){
        double start=Math.max(0,Math.max(entry(s.x,dx),Math.max(entry(s.y,dy),entry(s.z,dz))));
        if(!Double.isFinite(start)) return s.sky;
        start+=1e-7;
        int x=(int)Math.floor(s.x+dx*start),y=(int)Math.floor(s.y+dy*start),z=(int)Math.floor(s.z+dz*start);
        if(x<0||x>=SIZE||y<0||y>=SIZE||z<0||z>=SIZE)return s.sky;
        int sx=dx<0?-1:1,sy=dy<0?-1:1,sz=dz<0?-1:1;
        double ix=1/Math.max(1e-12,Math.abs(dx)),iy=1/Math.max(1e-12,Math.abs(dy)),iz=1/Math.max(1e-12,Math.abs(dz));
        double tx=(sx>0?x+1-s.x:s.x-x)*ix,ty=(sy>0?y+1-s.y:s.y-y)*iy,tz=(sz>0?z+1-s.z:s.z-z)*iz;
        for(;;){
            double t;int face;
            if(tx<ty && tx<tz){x+=sx;t=tx;tx+=ix;face=0;}
            else if(ty<tz){y+=sy;t=ty;ty+=iy;face=1;}
            else{z+=sz;t=tz;tz+=iz;face=2;}
            if(x<0||x>=SIZE||y<0||y>=SIZE||z<0||z>=SIZE)return s.sky;
            int index=(y*SIZE+z)*SIZE+x;var m=s.blocks[index];if(m==null)continue;
            int u=(int)Math.floor((face==0?s.z+dz*t:s.x+dx*t)*16)&15;
            int v=(int)Math.floor((face==1?s.z+dz*t:-s.y-dy*t)*16)&15;
            int c=m.texture==null?0xffffff:m.texture[v*16+u], tint=s.colors[index];
            double light=face==1?1:face==0?.82:.7;
            int r=(int)((c>>16&255)*(tint>>16&255)*light/255);
            int g=(int)((c>>8&255)*(tint>>8&255)*light/255);
            return r<<16|g<<8|(int)((c&255)*(tint&255)*light/255);
        }
    }
}
