package dev.mcm8.drone;

import java.awt.image.BufferedImage;
import com.mojang.blaze3d.pipeline.*;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.*;
import net.minecraft.client.renderer.*;
import org.joml.*;

public final class CameraPass extends Camera {
    private static TextureTarget buffer;
    private static final ThreadLocal<TextureTarget> ACTIVE=new ThreadLocal<>();
    public static RenderTarget output(){return ACTIVE.get();}
    static BufferedImage capture(Minecraft mc,double x,double y,double z,float yaw,float pitch) {
        var main=mc.getMainRenderTarget();
        if(buffer==null) buffer=new TextureTarget(640,360,true,Minecraft.ON_OSX);
        var camera=new CameraPass();
        var delta=mc.getTimer();
        camera.setup(mc.level,mc.player,true,false,delta.getGameTimeDeltaPartialTick(true));
        camera.setRotation(yaw,pitch,0);
        camera.setPosition(x,y,z);
        var projection=new Matrix4f().perspective((float)java.lang.Math.toRadians(70),640f/360,.05f,256f);
        var view=new Matrix4f().rotation(camera.rotation().conjugate(new Quaternionf()));
        var renderer=mc.gameRenderer;
        RenderSystem.backupProjectionMatrix();
        mc.getProfiler().push("mcm8_drone");
        ACTIVE.set(buffer);
        try {
            buffer.clear(Minecraft.ON_OSX);
            buffer.bindWrite(true);
            renderer.resetProjectionMatrix(projection);
            mc.levelRenderer.prepareCullFrustum(camera.getPosition(),view,projection);
            mc.levelRenderer.renderLevel(delta,false,camera,renderer,renderer.lightTexture(),view,projection);
            try(var pixels=Screenshot.takeScreenshot(buffer)) {
                int[] colors=pixels.getPixelsRGBA();
                for(int i=0;i<colors.length;i++){
                    int c=colors[i];colors[i]=((c&255)<<16)|(c&0xff00)|((c>>16)&255);
                }
                var frame=new BufferedImage(640,360,BufferedImage.TYPE_INT_RGB);
                frame.setRGB(0,0,640,360,colors,0,640);
                return frame;
            }
        } finally {
            ACTIVE.remove();
            RenderSystem.restoreProjectionMatrix();
            main.bindWrite(true);
            mc.getProfiler().pop();
        }
    }
    static void release(){if(buffer!=null){buffer.destroyBuffers();buffer=null;}}
}
