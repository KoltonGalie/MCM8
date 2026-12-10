package dev.modreloader.client;

import dev.modreloader.catalog.ModUpload;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;

final class ClientUploads {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("mcm8-mod-upload").factory());
    private static Transfer active;

    private static final class Transfer {
        final UUID id = UUID.randomUUID();
        final ClientPacketListener connection;
        final Consumer<String> progress;
        final BiConsumer<String, Boolean> done;
        Path file, workspace;
        int size, sent, percent = -1;
        long last = System.nanoTime();
        Transfer(ClientPacketListener connection,Consumer<String> progress,BiConsumer<String,Boolean> done) {
            this.connection=connection; this.progress=progress; this.done=done;
        }
    }
    private ClientUploads() {}
    static boolean available(Minecraft mc) {
        var net=mc.getConnection();
        return mc.player!=null && mc.player.hasPermissions(1) && mc.getSingleplayerServer()==null && net!=null
                && net.hasChannel(ModUpload.Begin.TYPE) && net.hasChannel(ModUpload.Block.TYPE) && net.hasChannel(ModUpload.Reply.TYPE);
    }
    static void send(Minecraft mc,dev.modreloader.catalog.ModCatalog catalog,String project,Consumer<String> progress,BiConsumer<String,Boolean> done) {
        if (!available(mc) || active!=null) { done.accept("Connect as an operator to a compatible server, then try again.",true);return; }
        var t=new Transfer(mc.getConnection(),progress,done);
        active=t;
        progress.accept("Downloading and verifying the server JAR…");
        IO.execute(() -> {
            try {
                var release=catalog.latestFile(project);
                if (release.size()>ModUpload.MAX || !dev.modreloader.catalog.InstallFiles.isJarName(release.name()))
                    throw new IOException("Unsupported server JAR name or size.");
                t.workspace=Files.createTempDirectory("mcm8-upload-");
                Path file=t.workspace.resolve(release.name());
                t.file=file;
                catalog.download(release,file);
                long bytes=Files.size(file);
                if (bytes<1 || bytes>ModUpload.MAX) throw new IOException("Upload limit is 128 MiB.");
                var hash=MessageDigest.getInstance("SHA-256");
                try (var in=new java.security.DigestInputStream(Files.newInputStream(file),hash)) { in.transferTo(OutputStream.nullOutputStream()); }
                var start=new ModUpload.Begin(t.id,file.getFileName().toString(),(int)bytes,HexFormat.of().formatHex(hash.digest()));
                mc.execute(() -> {
                    if (!current(mc,t)) return;
                    t.file=file; t.size=(int)bytes; t.last=System.nanoTime(); t.connection.send(start);
                });
            } catch (Exception e) { mc.execute(() -> finish(t,"Upload stopped: "+e.getMessage(),true)); }
        });
    }
    static void receive(ModUpload.Reply reply, Connection net) {
        var mc=Minecraft.getInstance();
        var t=active;
        if (t==null || !current(mc,t) || t.connection.getConnection()!=net || !t.id.equals(reply.id())) return;
        t.last=System.nanoTime();
        if (reply.next()<0) { finish(t,reply.message(),reply.next()!=-1);return; }
        if (t.file==null || reply.next()!=t.sent || t.sent>=t.size) { finish(t,"Unexpected server upload offset.",true);return; }
        int offset=t.sent;
        t.sent+=Math.min(ModUpload.BLOCK,t.size-offset);
        int percent=(int)(100L*offset/t.size);
        if (percent!=t.percent) { t.percent=percent;t.progress.accept("Sending "+t.file.getFileName()+" · "+percent+"%"); }
        byte[] bytes=new byte[t.sent-offset];
        IO.execute(() -> {
            try (var file=FileChannel.open(t.file,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
                file.position(offset);
                var buffer=ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) if (file.read(buffer)<0) throw new EOFException("The local JAR changed.");
                mc.execute(() -> { if (current(mc,t)) t.connection.send(new ModUpload.Block(t.id,offset,bytes)); });
            } catch (Exception e) { mc.execute(() -> finish(t,"Upload stopped: "+e.getMessage(),true)); }
        });
    }
    private static boolean current(Minecraft mc,Transfer t) { return active==t && mc.getConnection()==t.connection; }
    static void tick(Minecraft mc) {
        var t=active;
        if (t!=null && (!current(mc,t) || System.nanoTime()-t.last>TimeUnit.SECONDS.toNanos(60)))
            finish(t,"The upload timed out or the connection closed. You can retry.",true);
    }
    private static void finish(Transfer t,String message,boolean error) {
        if (active==t) {
            active=null;
            IO.execute(()->{
                try {
                    if (t.file!=null) Files.deleteIfExists(t.file);
                    if (t.workspace!=null) Files.deleteIfExists(t.workspace);
                } catch (IOException ignored) {}
            });
            t.done.accept(message,error);
        }
    }
}
