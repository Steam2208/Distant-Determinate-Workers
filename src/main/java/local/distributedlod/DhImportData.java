package local.distributedlod;

import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import java.util.*;
import java.io.IOException;

/** Shared by the live client and offline DH conversion regressions. */
final class DhImportData {
    @FunctionalInterface interface Resolver<T> { T resolve(String name) throws IOException; }
    static FullDataSourceV2 create(Protocol.Chunk chunk, Resolver<IBlockStateWrapper> blocks,
            Resolver<IBiomeWrapper> biomes) throws IOException {
        long section=DhSectionPos.encode((byte)6,Math.floorDiv(chunk.x(),4),Math.floorDiv(chunk.z(),4));
        var data=FullDataSourceV2.createEmpty(section);
        int ox=Math.floorMod(chunk.x(),4)*16,oz=Math.floorMod(chunk.z(),4)*16;
        var blockCache=new HashMap<String,IBlockStateWrapper>();
        var biomeCache=new HashMap<String,IBiomeWrapper>();
        for(int x=0;x<16;x++)for(int z=0;z<16;z++) {
            var points=new ArrayList<DhApiTerrainDataPoint>();
            for(var run:chunk.columns().get(x*16+z)) {
                var block=blockCache.get(run.block());
                if(block==null){block=blocks.resolve(run.block());blockCache.put(run.block(),block);}
                var biome=biomeCache.get(run.biome());
                if(biome==null){biome=biomes.resolve(run.biome());biomeCache.put(run.biome(),biome);}
                // This internal DH entrypoint expects relative Y (its converter offset is zero),
                // unlike the public whole-chunk converter which subtracts chunk.bottomYBlockPos.
                points.add(DhApiTerrainDataPoint.create((byte)0,run.blockLight(),run.skyLight(),
                        run.bottom(),run.top(),block,biome));
            }
            data.setApiDataPointColumn(ox+x,oz+z,EDhApiWorldGenerationStep.SURFACE,points);
        }
        return data;
    }
    private DhImportData() {}
}
