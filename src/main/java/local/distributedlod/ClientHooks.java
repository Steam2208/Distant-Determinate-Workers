package local.distributedlod;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.common.wrappers.WrapperFactory_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper_neoforge;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import java.nio.file.*;
import java.util.*;

final class ClientHooks {
    static final boolean worker=LabRuntime.mode.contributing();
    static final Path mailbox=LabRuntime.mode.mailbox();
    static final ArrayDeque<LabRuntime.Wire> imports=new ArrayDeque<>();
    static final Set<UUID> imported=new LinkedHashSet<>();
    static final Set<UUID> queued=new HashSet<>();
    static boolean dynamic;
    static LabRuntime.Wire task;
    static int ticks;
    static boolean applying;
    static UUID processingToken;
    static long session;
    static void register(){NeoForge.EVENT_BUS.addListener(ClientHooks::tick);}
    static void receive(LabRuntime.Wire p) {
        try {
            if(!p.profile().equals(Protocol.PROFILE)){LabRuntime.LOG.warn("DLOD_PROFILE_MISMATCH");return;}
            if(p.kind()==LabRuntime.HELLO) {
                cancelTask();
                imports.clear();imported.clear();queued.clear();applying=false;processingToken=null;session++;
                dynamic=p.checksum().startsWith("dynamic:");
                com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.set(com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiGeneratorPlan.DISABLED);
                com.seibel.distanthorizons.core.config.Config.Common.MultiThreading.numberOfThreads.set(1);
                com.seibel.distanthorizons.core.config.Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.set(64);
                PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.READY,p.token(),worker?"worker":"viewer",new byte[0]));
                LabRuntime.LOG.info("DLOD_HANDSHAKE role={}",worker?"worker":"viewer");
            } else if(p.kind()==LabRuntime.TASK&&worker) {
                String[] xy=p.checksum().split(",");if(xy.length!=2)throw new IllegalArgumentException("task coordinates");
                int x=Integer.parseInt(xy[0]),z=Integer.parseInt(xy[1]);
                if(!Protocol.validCoordinates(x,z)||(!dynamic&&(x<Protocol.TARGET_X||x>=Protocol.TARGET_X+4||z<Protocol.TARGET_Z||z>=Protocol.TARGET_Z+4)))throw new IllegalArgumentException("task region");
                if(task!=null) {
                    if(task.token().equals(p.token()))return;
                    PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.FAIL,p.token(),"worker-busy",new byte[0]));return;
                }
                Files.createDirectories(mailbox);
                Path target=mailbox.resolve(p.token()+".job"),temp=mailbox.resolve(p.token()+".request-part");
                Files.writeString(temp,Protocol.PROFILE+","+x+","+z,StandardOpenOption.CREATE_NEW);Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE);
                task=p;LabRuntime.LOG.info("DLOD_CLIENT_TASK {} {},{}",p.token(),x,z);
            } else if(p.kind()==LabRuntime.CANCEL&&worker&&task!=null&&task.token().equals(p.token())) {
                cancelTask();
            } else if(p.kind()==LabRuntime.IMPORT) {
                if(imported.contains(p.token())) {
                    var previous=Protocol.decode(p.data());
                    if(!Protocol.digest(p.data()).equals(p.checksum()))throw new IllegalArgumentException("duplicate checksum");
                    PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.ACK,p.token(),"imported:"+previous.x()+","+previous.z(),new byte[0]));return;
                }
                if(queued.contains(p.token()))return;
                if(imports.size()>=32)throw new IllegalStateException("import queue limit");
                if(!Protocol.digest(p.data()).equals(p.checksum()))throw new IllegalArgumentException("import checksum");
                imports.add(p);queued.add(p.token());
            }
        } catch(Exception e){LabRuntime.LOG.error("DLOD_CLIENT_RECEIVE_FAILED",e);}
    }
    /** Cancel only our active UUID request; a reconnect must not leave the old job running. */
    static void cancelTask() {
        var previous=task;
        if(previous==null)return;
        try {Files.writeString(mailbox.resolve(previous.token()+".cancel"),"cancel",StandardOpenOption.CREATE_NEW);}
        catch(FileAlreadyExistsException ignored) { /* Cancellation is idempotent. */ }
        catch(Exception error) {LabRuntime.LOG.error("DLOD_CANCEL_PUBLICATION_FAILED {}",previous.token(),error);}
        finally {task=null;}
    }
    static void tick(ClientTickEvent.Post e) {
        var mc=Minecraft.getInstance();
        try {
            Path control=Path.of("dlod-control.txt");
            if(Files.isRegularFile(control)) {
                String cmd=Files.readString(control).trim();Files.delete(control);
                if(cmd.equals("screenshot"))net.minecraft.client.Screenshot.grab(mc.gameDirectory,mc.getMainRenderTarget(),text->LabRuntime.LOG.info("DLOD_SCREENSHOT {}",text.getString()));
                if(cmd.equals("stop"))mc.stop();
                if(cmd.equals("probe-target")||cmd.equals("replay-target"))LabChecks.control(cmd);
            }
        }catch(Exception ex){LabRuntime.LOG.error("DLOD_CONTROL_FAILED",ex);}
        if(mc.level==null||mc.getConnection()==null){
            if(task!=null||!imports.isEmpty()||applying)session++;
            cancelTask();imports.clear();imported.clear();queued.clear();applying=false;processingToken=null;return;
        }
        if(++ticks%20!=0)return;
        try {
            if(task!=null) {
                Path failed=mailbox.resolve(task.token()+".error");
                if(Files.isRegularFile(failed,LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(failed);
                    PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.FAIL,task.token(),"worker-generation-failed",new byte[0]));task=null;return;
                }
                Path output=mailbox.resolve(task.token()+".bin");
                if(Files.isRegularFile(output,LinkOption.NOFOLLOW_LINKS)) {
                    byte[] data;
                    try(var input=Files.newInputStream(output)) {data=input.readNBytes(Protocol.MAX_COMPRESSED+1);}
                    if(data.length>Protocol.MAX_COMPRESSED)throw new IllegalArgumentException("worker result size");
                    Protocol.decode(data);
                    PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.RESULT,task.token(),Protocol.digest(data),data));
                    Files.delete(output);task=null;
                }
            }
        }catch(Exception ex){
            // A mailbox error must never clear an unrelated asynchronous DH import.
            LabRuntime.LOG.error("DLOD_WORKER_POLL_FAILED",ex);
            var failed=task;cancelTask();
            if(failed!=null)try {
                PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.FAIL,failed.token(),"worker-result-unreadable",new byte[0]));
            }catch(Exception reporting){LabRuntime.LOG.error("DLOD_WORKER_FAILURE_REPORT_FAILED",reporting);}
        }
        try {
            if(!applying&&!imports.isEmpty()&&DhApi.Delayed.worldProxy!=null&&SharedApi.getAbstractDhWorld()!=null) {
                var p=imports.peek();
                var wrapper=ClientLevelWrapper_neoforge.getWrapper(mc.level);
                var level=SharedApi.getAbstractDhWorld().getLevel(wrapper);
                if(level==null)return;
                imports.remove();processingToken=p.token();
                var c=Protocol.decode(p.data());
                if(c.minY()!=mc.level.getMinBuildHeight()||c.height()!=mc.level.getHeight())throw new IllegalArgumentException("height mismatch");
                var data=DhImportData.create(c,
                        name->WrapperFactory_neoforge.INSTANCE.deserializeBlockStateWrapper(name,wrapper),
                        name->WrapperFactory_neoforge.INSTANCE.deserializeBiomeWrapper(name,wrapper));
                applying=true;long epoch=session;
                // DH owns merge/propagation. SURFACE is deliberately below real LIGHT data.
                level.updateDataSourcesAsync(data).whenComplete((v,error)->mc.execute(()->{
                    if(epoch!=session)return;
                    applying=false;processingToken=null;queued.remove(p.token());
                    if(error!=null){LabRuntime.LOG.error("DLOD_IMPORT_FAILED",error);return;}
                    imported.add(p.token());
                    while(imported.size()>4096)imported.remove(imported.iterator().next());
                    LabRuntime.LOG.info("DLOD_IMPORTED {},{} columns=256 preliminaryStep=SURFACE digest={}",c.x(),c.z(),p.checksum());
                    if(mc.getConnection()!=null)PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.ACK,p.token(),"imported:"+c.x()+","+c.z(),new byte[0]));
                }));
            }
        }catch(Exception ex){
            LabRuntime.LOG.error("DLOD_CLIENT_TICK_FAILED",ex);
            if(processingToken!=null)queued.remove(processingToken);
            processingToken=null;applying=false;
        }
    }
}
