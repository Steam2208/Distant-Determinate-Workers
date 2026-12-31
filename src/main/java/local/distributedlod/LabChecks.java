package local.distributedlod;

import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper_neoforge;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import net.minecraft.client.Minecraft;
import java.nio.file.*;
import java.util.*;

/** Disposable local-lab probes, not a production network API. */
final class LabChecks {
    static void control(String command) throws Exception {
        if(command.equals("replay-target")) {
            byte[] bytes=Files.readAllBytes(Path.of("../coordinator/dlod-cache/40_0.bin"));
            ClientHooks.receive(LabRuntime.message(LabRuntime.IMPORT,UUID.randomUUID(),Protocol.digest(bytes),bytes));
            LabRuntime.LOG.info("DLOD_LAB_REPLAY_QUEUED 40,0 local-test-only=true");
        }
        if(!command.equals("probe-target"))return;
        var mc=Minecraft.getInstance();
        if(mc.level==null)throw new IllegalStateException("no client world");
        var world=SharedApi.getAbstractDhWorld();
        var level=world.getLevel(ClientLevelWrapper_neoforge.getWrapper(mc.level));
        long pos=DhSectionPos.encode((byte)6,10,0);
        LabRuntime.LOG.info("DLOD_LAB_PROBE_REQUESTED");
        level.getFullDataProvider().getAsync(pos).whenComplete((data,error)->{
            if(error!=null){LabRuntime.LOG.error("DLOD_LAB_PROBE_FAILED",error);return;}
            if(data==null){LabRuntime.LOG.warn("DLOD_LAB_PROBE_MISSING");return;}
            var steps=new TreeMap<Byte,Integer>();
            for(int x=0;x<16;x++)for(int z=0;z<16;z++) {
                byte step=data.columnGenerationSteps.getByte(FullDataSourceV2.relativePosToIndex(x,z));
                steps.merge(step,1,Integer::sum);
            }
            var column=data.getApiDataPointColumn(4,4);
            String marker=column.stream().filter(p->p.blockStateWrapper.getSerialString().contains("gold_block")).map(Object::toString).findFirst().orElse("absent");
            String top=column.stream().filter(p->!p.blockStateWrapper.getSerialString().contains("minecraft:air")).map(Object::toString).findFirst().orElse("none");
            LabRuntime.LOG.info("DLOD_LAB_PROBE chunk=40,0 stages={} gold={} top={} camera={},{},{} rotation={},{}",steps,marker,top,mc.player.getX(),mc.player.getY(),mc.player.getZ(),mc.player.getYRot(),mc.player.getXRot());
        }).exceptionally(error->{LabRuntime.LOG.error("DLOD_LAB_CALLBACK_FAILED",error);return null;});
    }
}
