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
    record Pose(String dimension,int x,int z,int bearing,int pitch,String session,net.minecraft.world.phys.Vec3 lens) {}
    record Demand(Pose pose,long when) {}
    record Frame(Demand demand,byte[] bytes,boolean terrain) {}
    private volatile Demand demand;
    private volatile Frame frame;
    private volatile boolean enabled;
    private final AtomicBoolean encoding=new AtomicBoolean();
    private final ExecutorService encoder=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Drone JPEG").factory());
    private HttpServer server;
    private volatile String location="No camera request yet";
    private volatile long lastVisible;
    private long nextLease;
    private final java.net.http.HttpClient relay=java.net.http.HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(2)).build();
    private final AtomicBoolean renewing=new AtomicBoolean();
    private void renew(Minecraft mc,Pose p,long now){
        if(p.session.isEmpty() || now<nextLease || now-lastVisible>60_000_000_000L) return;
        var server=mc.getCurrentServer();
        if(server==null || !server.ip.toLowerCase(Locale.ROOT).matches("(?:goofy-sux|mc)\\.koltongalie\\.net(?::(?:25565|25569))?"))return;
        if(!renewing.compareAndSet(false,true))return;
        nextLease=now+2_000_000_000L;
        String view=String.join(",",p.session,p.dimension,""+p.x,""+p.z,""+p.bearing,""+p.pitch);
        if(p.lens!=null)view+=","+p.lens.x+","+p.lens.y+","+p.lens.z;
        var request=java.net.http.HttpRequest.newBuilder(URI.create("https://koltongalie.net/map/camera"))
            .timeout(java.time.Duration.ofSeconds(3)).header("X-MCM8-Camera",view).GET().build();
        relay.sendAsync(request,java.net.http.HttpResponse.BodyHandlers.discarding()).whenComplete((r,e)->renewing.set(false));
    }
    private long lastPass;
    private final TerrainPreview terrain=new TerrainPreview();
    private final java.util.function.BooleanSupplier shaders=shaderState();
    private static java.util.function.BooleanSupplier shaderState(){
        if(!net.neoforged.fml.ModList.get().isLoaded("iris")) return ()->false;
        try {
            var api=Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            var instance=api.getMethod("getInstance").invoke(null);
            var check=api.getMethod("isShaderPackInUse");
            return ()->{try{return (boolean)check.invoke(instance);}catch(ReflectiveOperationException e){return true;}};
        }catch(ReflectiveOperationException | LinkageError unavailable){return ()->true;}
    }
    private net.minecraft.client.multiplayer.ClientPacketListener connection;

    public record Lens(double x,double y,double z,float yaw,float pitch) {}
    private static DronePreview instance;
    public static Lens appliedLens;
    private Lens lens;
    private Demand pilotJob;
    private boolean pilot;
    private long lastReadback;
    public static Lens pilotLens(){return instance==null?null:instance.lens;}
    public static void capturePilotFrame(){
        if(instance!=null && appliedLens!=null && appliedLens==instance.lens)instance.readPilot();
        appliedLens=null;
    }
    private void readPilot(){
        var mc=Minecraft.getInstance();
        var job=pilotJob;
        long now=System.nanoTime();
        if(job==null || mc.screen!=null || mc.getOverlay()!=null || encoding.get() || now-lastReadback<250_000_000L)return;
        lastReadback=now;
        try(var pixels=net.minecraft.client.Screenshot.takeScreenshot(mc.getMainRenderTarget())){
            int w=pixels.getWidth(),h=pixels.getHeight();
            var scaled=new java.awt.image.BufferedImage(640,Math.max(1,640*h/w),java.awt.image.BufferedImage.TYPE_INT_RGB);
            for(int y=0;y<scaled.getHeight();y++)for(int x=0;x<640;x++){
                int c=pixels.getPixelRGBA(x*w/640,y*h/scaled.getHeight());
                scaled.setRGB(x,y,Integer.reverseBytes(c)>>>8);
            }
            encoding.set(true);
            encoder.execute(()->{
                try(var out=new ByteArrayOutputStream()){
                    ImageIO.write(scaled,"jpg",out);
                    if(enabled && demand!=null && demand.pose.equals(job.pose))frame=new Frame(job,out.toByteArray(),false);
                }catch(IOException ignored){frame=null;}finally{encoding.set(false);}
            });
        }
    }
    public DronePreview(){
        instance=this;
        NeoForge.EVENT_BUS.addListener(RenderHandEvent.class,e->{if(lens!=null)e.setCanceled(true);});
        NeoForge.EVENT_BUS.addListener(RegisterClientCommandsEvent.class,e->e.getDispatcher().register(
            Commands.literal("dronepreview").then(Commands.literal("on").executes(c->{pilot=false;start();return 1;}))
                .then(Commands.literal("pilot").executes(c->{start();pilot=enabled;c.getSource().sendSuccess(()->Component.literal("Drone camera mode. Open Drone View to use this client as the camera. /dronepreview on restores the independent preview."),false);return 1;}))
                .then(Commands.literal("locate").executes(c->{c.getSource().sendSuccess(()->Component.literal(location),false);return 1;}))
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
                        ex.getResponseHeaders().set("Content-Security-Policy","default-src 'self'; style-src 'unsafe-inline'; frame-ancestors https://koltongalie.net https://admin.koltongalie.net");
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
        enabled=false;pilot=false;lens=null;appliedLens=null;pilotJob=null; demand=null;frame=null;connection=null;lastVisible=0;location="Drone preview off";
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
                if((a.length!=5 && a.length!=6 && a.length!=9)||!a[0].matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))throw new IllegalArgumentException();
                String id=a.length>=6?UUID.fromString(a[a.length-1]).toString():"";
                var lens=a.length==9?new net.minecraft.world.phys.Vec3(Double.parseDouble(a[5]),Double.parseDouble(a[6]),Double.parseDouble(a[7])):null;
                if(lens!=null && (!Double.isFinite(lens.x) || !Double.isFinite(lens.y) || !Double.isFinite(lens.z)
                    || Math.abs(lens.x)>29999984 || Math.abs(lens.z)>29999984 || Math.abs(lens.y)>8192)) throw new IllegalArgumentException();
                pose=new Pose(a[0],Integer.parseInt(a[1]),Integer.parseInt(a[2]),Integer.parseInt(a[3]),Integer.parseInt(a[4]),id,lens);
                if(Math.abs((long)pose.x)>29999984||Math.abs((long)pose.z)>29999984||pose.pitch<15||pose.pitch>90||pose.bearing<0||pose.bearing>360)throw new IllegalArgumentException();
            }catch(IllegalArgumentException e){ex.sendResponseHeaders(400,-1);return;}
            long now=System.nanoTime();lastVisible=now;demand=new Demand(pose,now);
            var image=frame;
            ex.getResponseHeaders().set("Cache-Control","no-store");
            if(image==null || !image.demand.pose.equals(pose) || now-image.demand.when>1_000_000_000L){
                ex.sendResponseHeaders(204,-1);return;
            }
            ex.getResponseHeaders().set("X-Drone-Location",location);
            ex.getResponseHeaders().set("X-Drone-Mode",image.terrain?"terrain":"game");
            ex.getResponseHeaders().set("Content-Type","image/jpeg");
            ex.sendResponseHeaders(200,image.bytes.length);ex.getResponseBody().write(image.bytes);
        }
    }
    private void render(){
        appliedLens=null;lens=null;pilotJob=null;
        if(!enabled)return;
        var mc=Minecraft.getInstance();
        if(mc.level==null || mc.player==null || mc.getConnection()!=connection){stop();return;}
        var job=demand;
        long now=System.nanoTime();
        if(job!=null)renew(mc,job.pose,now);
        if(job==null||now-job.when>1_000_000_000L||(!pilot && (now-lastPass<125_000_000L||encoding.get())))return;
        var p=job.pose;
        if(!mc.level.dimension().location().toString().equals(p.dimension)||
            Math.hypot(mc.player.getX()-p.x,mc.player.getZ()-p.z)>64){frame=null;return;}
        var chunk=mc.level.getChunkSource().getChunkNow(p.x>>4,p.z>>4);
        if(chunk==null){frame=null;return;}
        double yaw=Math.toRadians(45+p.bearing),tilt=Math.toRadians(p.pitch);
        double x=p.lens!=null?p.lens.x:p.x+.5+Math.round(5*Math.sin(yaw)*Math.cos(tilt)),z=p.lens!=null?p.lens.z:p.z+.5+Math.round(5*Math.cos(yaw)*Math.cos(tilt));

        var eye=mc.level.getChunkSource().getChunkNow(net.minecraft.util.Mth.floor(x)>>4,net.minecraft.util.Mth.floor(z)>>4);
        if(eye==null){frame=null;return;}
        double y=eye.getHeight(Heightmap.Types.MOTION_BLOCKING,net.minecraft.util.Mth.floor(x)&15,net.minecraft.util.Mth.floor(z)&15)+3+4*Math.sin(tilt);
        if(p.lens!=null)y=p.lens.y;
        var droneParts=mc.level.getEntitiesOfClass(net.minecraft.world.entity.Display.BlockDisplay.class,
            new net.minecraft.world.phys.AABB(x-.9,y-1,z-.9,x+.9,y+1,z+.9));
        boolean received=droneParts.stream().anyMatch(part->Math.abs(part.getX()-(x-.28))<.05 && Math.abs(part.getZ()-(z-.23))<.05);
        location=String.format(Locale.ROOT,"Drone at X %.1f, Y %.1f, Z %.1f (%s)",x,y,z,received?"model received":"waiting for server model");
        boolean safe=shaders.getAsBoolean();
        if(!pilot && safe && now-lastPass<500_000_000L)return;
        double targetY=chunk.getHeight(Heightmap.Types.MOTION_BLOCKING,p.x&15,p.z&15)+.5;
        double vx=p.x+.5-x,vz=p.z+.5-z;
        float direction=(float)(Math.hypot(vx,vz)<.01?135-p.bearing:Math.toDegrees(Math.atan2(-vx,vz)));
        float look=(float)Math.toDegrees(Math.atan2(y-targetY,Math.hypot(vx,vz)));
        if(p.lens!=null){direction=135-p.bearing;look=p.pitch;}
        if(pilot){if(mc.screen==null && mc.getOverlay()==null){lens=new Lens(x,y,z,direction,look);pilotJob=job;}return;}
        lastPass=now;
        try {
            var scene=safe?terrain.snapshot(mc,x,y,z,p.x,targetY,p.z,direction,look):null;
            var pixels=safe?null:CameraPass.capture(mc,x,y,z,direction,look);
            encoding.set(true);
            encoder.execute(()->{
                try(var out=new ByteArrayOutputStream()){
                    ImageIO.write(safe?TerrainPreview.draw(scene):pixels,"jpg",out);
                    if(enabled && demand!=null && demand.pose.equals(p))frame=new Frame(job,out.toByteArray(),safe);
                }catch(IOException ignored){frame=null;}finally{encoding.set(false);}
            });
        }catch(RuntimeException failure){
            stop();mc.player.displayClientMessage(Component.literal("Drone preview stopped after a rendering error."),false);
            com.mojang.logging.LogUtils.getLogger().warn("Drone preview render failed",failure);
        }
    }
}
