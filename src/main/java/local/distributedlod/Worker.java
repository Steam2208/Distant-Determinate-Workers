package local.distributedlod;

import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ServerLevelWrapper_neoforge;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import java.nio.file.*;
import java.util.*;

/** Isolated headless process. One full chunk per cycle, bounded requests and publication cancellation. */
final class Worker {
    static Path mailbox;
    static int ticks, generated;
    static final int MAX_CHUNKS=Integer.getInteger("dlod.worker.maxChunks",4096);
    static void started(MinecraftServer server) {
        if(MAX_CHUNKS<1||MAX_CHUNKS>65536)throw new IllegalArgumentException("dlod.worker.maxChunks");
        mailbox=LabRuntime.mode.mailbox();
        try {Files.createDirectories(mailbox);}catch(Exception e){throw new RuntimeException(e);}
        LabRuntime.LOG.info("DLOD_WORKER_WAITING mailbox={} maxChunks={}",mailbox,MAX_CHUNKS);
    }
    static void tick(MinecraftServer server) {
        if(++ticks%20!=0||mailbox==null)return;
        Path file=null;String id=null;
        try {
            // Consume at most eight cancellation markers per cycle, never scan arbitrary paths.
            try(var cancellations=Files.list(mailbox)) {
                for(var cancel:cancellations.filter(p->p.getFileName().toString().endsWith(".cancel")).limit(8).toList()) {
                    String token=cancel.getFileName().toString().replace(".cancel","");UUID.fromString(token);
                    cleanupCancelled(token);
                }
            }
            try(var jobs=Files.list(mailbox)) {
                file=jobs.filter(p->p.getFileName().toString().endsWith(".job")).sorted().findFirst().orElse(null);
            }
            if(file==null)return;
            id=file.getFileName().toString().replace(".job","");UUID.fromString(id);
            Path output=mailbox.resolve(id+".bin");if(Files.exists(output))return;
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>256)throw new IllegalArgumentException("worker request size/type");
            String[] request=Files.readString(file).trim().split(",");
            if(request.length!=3||!request[0].equals(Protocol.PROFILE))throw new IllegalArgumentException("worker profile");
            int x=Integer.parseInt(request[1]),z=Integer.parseInt(request[2]);
            if(!Protocol.validCoordinates(x,z))throw new IllegalArgumentException("worker coordinate bounds");
            if(generated>=MAX_CHUNKS)throw new IllegalStateException("worker session chunk budget exhausted");
            long started=System.nanoTime();
            var level=server.overworld();
            var chunk=level.getChunkSource().getChunk(x,z,ChunkStatus.FULL,true);
            generated++;
            if(cancelled(id)){cleanupCancelled(id);return;}
            var wrapper=ServerLevelWrapper_neoforge.getWrapper(level);
            var wrapped=new ChunkWrapper_neoforge(chunk,wrapper);
            int min=level.getMinBuildHeight(),height=level.getHeight();
            var columns=new ArrayList<List<Protocol.Run>>(256);
            var pos=new BlockPos.MutableBlockPos();
            for(int lx=0;lx<16;lx++) {
                if(cancelled(id)){cleanupCancelled(id);return;}
                for(int lz=0;lz<16;lz++) {
                    var col=new ArrayList<Protocol.Run>();
                    Protocol.Run last=null;
                    for(int y=min+height-1;y>=min;y--) {
                        pos.set(x*16+lx,y,z*16+lz);
                        String block=wrapped.getBlockState(lx,y,lz).getSerialString();
                        String biome=wrapped.getBiome(lx,y,lz).getSerialString();
                        int bl=level.getBrightness(LightLayer.BLOCK,pos),sl=level.getBrightness(LightLayer.SKY,pos);
                        if(last!=null&&last.block().equals(block)&&last.biome().equals(biome)&&last.blockLight()==bl&&last.skyLight()==sl)
                            last=new Protocol.Run(y-min,last.top(),bl,sl,block,biome);
                        else {if(last!=null)col.add(last);last=new Protocol.Run(y-min,y-min+1,bl,sl,block,biome);}
                    }
                    col.add(last);columns.add(List.copyOf(col));
                }
            }
            byte[] bytes=Protocol.encode(new Protocol.Chunk(x,z,min,height,List.copyOf(columns)));
            if(cancelled(id)){cleanupCancelled(id);return;}
            Path temp=mailbox.resolve(id+".part");Files.write(temp,bytes,StandardOpenOption.CREATE_NEW);Files.move(temp,output,StandardCopyOption.ATOMIC_MOVE);
            Files.delete(file);
            LabRuntime.LOG.info("DLOD_WORKER_DONE {},{} bytes={} ms={} heapMiB={} generated={}",x,z,bytes.length,(System.nanoTime()-started)/1_000_000,(Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())/1048576,generated);
        } catch(Exception error) {
            LabRuntime.LOG.error("DLOD_WORKER_FAILED",error);
            if(id!=null&&file!=null)try {
                if(cancelled(id)){cleanupCancelled(id);return;}
                Path failed=mailbox.resolve(id+".error");
                if(!Files.exists(failed))Files.writeString(failed,"worker-generation-failed",StandardOpenOption.CREATE_NEW);
                // A failed request must not permanently block every subsequent job.
                if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))Files.delete(file);
            }catch(Exception reporting){LabRuntime.LOG.error("DLOD_WORKER_REPORT_FAILED",reporting);}
        }
    }
    private static boolean cancelled(String id) {return Files.isRegularFile(mailbox.resolve(id+".cancel"),LinkOption.NOFOLLOW_LINKS);}
    private static void cleanupCancelled(String id)throws java.io.IOException {
        UUID.fromString(id);
        for(String suffix:List.of(".job",".bin",".part",".error",".cancel")) {
            Path path=mailbox.resolve(id+suffix);
            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))Files.delete(path);
        }
    }
}
