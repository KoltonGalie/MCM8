package dev.mcm8.drone;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.*;
import net.neoforged.neoforge.common.NeoForge;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;

@Mod(value="dronepreview",dist=Dist.CLIENT)
public final class DronePreview {
    record Pose(String dimension,int x,int z,int bearing,int pitch) {}
    record Demand(Pose pose,long when) {}
    record Frame(Demand demand,byte[] bytes) {}
    private volatile Demand demand;
    private volatile Frame frame;
    private volatile boolean enabled;
    private final AtomicBoolean encoding=new AtomicBoolean();
    private final ExecutorService encoder=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Drone JPEG").factory());
    private HttpServer server;
    private long lastPass;
    private net.minecraft.client.multiplayer.ClientPacketListener connection;

    public DronePreview(){
        NeoForge.EVENT_BUS.addListener(RegisterClientCommandsEvent.class,e->e.getDispatcher().register(
            Commands.literal("dronepreview").then(Commands.literal("on").executes(c->{start();return 1;}))
                .then(Commands.literal("off").executes(c->{stop();return 1;}))));
        NeoForge.EVENT_BUS.addListener(RenderFrameEvent.Pre.class,e->render());
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class,e->stop());
    }
    private void start(){
        var mc=Minecraft.getInstance();
        if(enabled || mc.player==null)return;
        try{
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",18963),4);
            server.createContext("/frame",this::frameRequest);
            server.createContext("/",ex->{
                try(ex){
                    String path=ex.getRequestURI().getPath();
                    if(!local(ex) || !(path.equals("/") || path.equals("/preview.js"))){ex.sendResponseHeaders(403,-1);return;}
                    boolean js=path.endsWith(".js");
                    try(var file=DronePreview.class.getResourceAsStream(js?"/preview.js":"/preview.html")){
                        byte[] bytes=file.readAllBytes();
                        ex.getResponseHeaders().set("Content-Type",js?"application/javascript":"text/html; charset=utf-8");
                        ex.getResponseHeaders().set("Content-Security-Policy","default-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'");
                        ex.getResponseHeaders().set("Cache-Control","no-store");
                        ex.sendResponseHeaders(200,bytes.length);ex.getResponseBody().write(bytes);
                    }
                }
            });
            server.start();connection=mc.getConnection();enabled=true;
            mc.player.displayClientMessage(Component.literal("Drone preview on. Use /dronepreview off to stop."),false);
        }catch(IOException ex){mc.player.displayClientMessage(Component.literal("Drone preview could not open its local port."),false);}
    }
    private void stop(){
        enabled=false; demand=null;frame=null;connection=null;
        if(server!=null){server.stop(0);server=null;}
        CameraPass.release();
    }
    private static boolean local(HttpExchange ex) {
        return "127.0.0.1:18963".equals(ex.getRequestHeaders().getFirst("Host")) && "GET".equals(ex.getRequestMethod());
    }
    private void frameRequest(HttpExchange ex)throws IOException{
        try(ex){
            if(!enabled || !local(ex) || !"1".equals(ex.getRequestHeaders().getFirst("X-MCM8-Drone"))
                || ex.getRequestHeaders().containsKey("Origin") || !"/frame".equals(ex.getRequestURI().getPath())){
                ex.sendResponseHeaders(403,-1);return;
            }
            String raw=ex.getRequestURI().getRawQuery();
            if(raw==null||raw.length()>220){ex.sendResponseHeaders(400,-1);return;}
            Pose pose;
            try{
                String[] a=URLDecoder.decode(raw,StandardCharsets.UTF_8).split(",",-1);
                if(a.length!=5||!a[0].matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))throw new IllegalArgumentException();
                pose=new Pose(a[0],Integer.parseInt(a[1]),Integer.parseInt(a[2]),Integer.parseInt(a[3]),Integer.parseInt(a[4]));
                if(Math.abs((long)pose.x)>29999984||Math.abs((long)pose.z)>29999984||pose.pitch<15||pose.pitch>90||pose.bearing<0||pose.bearing>360)throw new IllegalArgumentException();
            }catch(IllegalArgumentException e){ex.sendResponseHeaders(400,-1);return;}
            long now=System.nanoTime();demand=new Demand(pose,now);
            var image=frame;
            ex.getResponseHeaders().set("Cache-Control","no-store");
            if(image==null || !image.demand.pose.equals(pose) || now-image.demand.when>1_000_000_000L){
                ex.sendResponseHeaders(204,-1);return;
            }
            ex.getResponseHeaders().set("Content-Type","image/jpeg");
            ex.sendResponseHeaders(200,image.bytes.length);ex.getResponseBody().write(image.bytes);
        }
    }
    private void render(){
        if(!enabled)return;
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || mc.getConnection()!=connection){stop();return;}
        var job=demand;
        long now=System.nanoTime();
        if(job==null||now-job.when>1_000_000_000L||now-lastPass<125_000_000L||encoding.get())return;
        var p=job.pose;
        if(!mc.level.dimension().location().toString().equals(p.dimension)||
            Math.hypot(mc.player.getX()-p.x,mc.player.getZ()-p.z)>64){frame=null;return;}
        var chunk=mc.level.getChunkSource().getChunkNow(p.x>>4,p.z>>4);
        if(chunk==null){frame=null;return;}
        double yaw=Math.toRadians(45+p.bearing),tilt=Math.toRadians(p.pitch);
        double x=p.x+.5+5*Math.sin(yaw)*Math.cos(tilt),z=p.z+.5+5*Math.cos(yaw)*Math.cos(tilt);
        var eye=mc.level.getChunkSource().getChunkNow(net.minecraft.util.Mth.floor(x)>>4,net.minecraft.util.Mth.floor(z)>>4);
        if(eye==null){frame=null;return;}
        double y=eye.getHeight(Heightmap.Types.MOTION_BLOCKING,net.minecraft.util.Mth.floor(x)&15,net.minecraft.util.Mth.floor(z)&15)+3+4*Math.sin(tilt);
        lastPass=now;
        try {
            var pixels=CameraPass.capture(mc,x,y,z,(float)(135-p.bearing),p.pitch);
            encoding.set(true);
            encoder.execute(()->{
                try(var out=new ByteArrayOutputStream()){
                    ImageIO.write(pixels,"jpg",out);
                    if(enabled && demand!=null && demand.pose.equals(p))frame=new Frame(job,out.toByteArray());
                }catch(IOException ignored){frame=null;}finally{encoding.set(false);}
            });
        }catch(RuntimeException failure){
            stop();mc.player.displayClientMessage(Component.literal("Drone preview stopped after a rendering error."),false);
            com.mojang.logging.LogUtils.getLogger().warn("Drone preview render failed",failure);
        }
    }
}
