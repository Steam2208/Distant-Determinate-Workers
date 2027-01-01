package local.distributedlod;

import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.transformers.LodDataBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import java.util.*;

/** Actual client conversion path, synthetic terrain and mock registry wrappers; no renderer. */
public final class DhImportTest {
    static int checks;
    static void check(boolean condition,String label){if(!condition)throw new AssertionError(label);checks++;}
    static void test(int cx,int cz,int minY)throws Exception {
        var columns=new ArrayList<List<Protocol.Run>>();
        for(int x=0;x<16;x++)for(int z=0;z<16;z++) {
            int surface=65+x*3+z;
            columns.add(List.of(new Protocol.Run(surface,384,0,15,"minecraft:air","minecraft:plains"),
                    new Protocol.Run(0,surface,0,0,"minecraft:stone","minecraft:plains")));
        }
        var chunk=Protocol.decode(Protocol.encode(new Protocol.Chunk(cx,cz,minY,384,columns)));
        var air=DhMergeTest.stub(IBlockStateWrapper.class,"minecraft:air");
        var stone=DhMergeTest.stub(IBlockStateWrapper.class,"minecraft:stone");
        var biome=DhMergeTest.stub(IBiomeWrapper.class,"minecraft:plains");
        var imported=DhImportData.create(chunk,name->name.equals("minecraft:air")?air:stone,name->biome);
        check(!imported.isEmpty,"imported source marked non-empty");
        check(Boolean.TRUE.equals(imported.applyToParent),"imported source marked for parent aggregation");
        int ox=Math.floorMod(cx,4)*16,oz=Math.floorMod(cz,4)*16;
        for(int x=0;x<64;x++)for(int z=0;z<64;z++) {
            var actual=imported.getColumnAtRelPos(x,z);
            boolean inside=x>=ox&&x<ox+16&&z>=oz&&z<oz+16;
            if(!inside){check(actual==null||actual.isEmpty(),"neighbor contaminated");continue;}
            int surface=65+(x-ox)*3+(z-oz);
            check(actual!=null&&actual.size()==2,"two complete vertical runs");
            check(FullDataPointUtil.getBottomY(actual.getLong(0))==surface,"air relative bottom");
            check(FullDataPointUtil.getHeight(actual.getLong(0))==384-surface,"air height");
            check(FullDataPointUtil.getBottomY(actual.getLong(1))==0,"stone relative bottom");
            check(FullDataPointUtil.getHeight(actual.getLong(1))==surface,"stone height / x-z order");
            // Compare to DH's converter for absolute public API data with the dimension offset.
            var nativeData=FullDataSourceV2.createEmpty(DhSectionPos.encode((byte)6,0,0));
            var absolute=new ArrayList<DhApiTerrainDataPoint>();
            absolute.add(DhApiTerrainDataPoint.create((byte)0,0,15,minY+surface,minY+384,air,biome));
            absolute.add(DhApiTerrainDataPoint.create((byte)0,0,0,minY,minY+surface,stone,biome));
            var expected=LodDataBuilder.convertApiDataPointListToPackedLongArray(absolute,nativeData,minY,true);
            check(actual.equals(expected),"relative client path differs from absolute DH conversion");
        }
    }
    public static void main(String[] args)throws Exception {
        // Minecraft registers this factory during startup. Here only registry wrappers are mocked.
        var testAir=DhMergeTest.stub(IBlockStateWrapper.class,"minecraft:air");
        var factory=(com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory)java.lang.reflect.Proxy.newProxyInstance(
                DhImportTest.class.getClassLoader(),new Class[]{com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory.class},
                (proxy,method,values)->{
                    if(method.getName().equals("getAirBlockStateWrapper"))return testAir;
                    if(method.getName().equals("getDelayedSetupComplete"))return true;
                    if(method.getReturnType()==boolean.class)return false;
                    return null;
                });
        com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector.INSTANCE.bind(
                com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory.class,factory);
        for(int[] coords:new int[][]{{0,0},{3,3},{4,4},{-1,-1},{-4,-5},{40,0}})
            for(int minY:new int[]{-64,0,64})test(coords[0],coords[1],minY);
        // Verify extractRuns clamps LodDataBuilder's exclusiveMaxBuildHeight+1 (385) top air run and preserves light.
        var built=FullDataSourceV2.createEmpty(DhSectionPos.encode((byte)6,0,0));
        var testBiome=DhMergeTest.stub(IBiomeWrapper.class,"minecraft:plains");
        int airId=built.mapping.addIfNotPresentAndGetId(testBiome,testAir);
        int stoneId=built.mapping.addIfNotPresentAndGetId(testBiome,DhMergeTest.stub(IBlockStateWrapper.class,"minecraft:stone"));
        var rawPoints=it.unimi.dsi.fastutil.longs.LongArrayList.of(
                FullDataPointUtil.encode(airId,265,120,(byte)0,(byte)15),
                FullDataPointUtil.encode(stoneId,120,0,(byte)4,(byte)7));
        var extracted=DhImportData.extractRuns(built.mapping,rawPoints,384);
        check(extracted.size()==2,"extractRuns count");
        check(extracted.get(0).top()==384&&extracted.get(0).bottom()==120&&extracted.get(0).skyLight()==15,"clamped top air run");
        check(extracted.get(1).top()==120&&extracted.get(1).bottom()==0&&extracted.get(1).blockLight()==4&&extracted.get(1).skyLight()==7,"preserved block/sky light");
        var roundTrip=Protocol.decode(Protocol.encode(new Protocol.Chunk(0,0,-64,384,Collections.nCopies(256,extracted))));
        var reimported=DhImportData.create(roundTrip,name->name.equals("minecraft:air")?testAir:DhMergeTest.stub(IBlockStateWrapper.class,name),name->testBiome);
        check(reimported.getColumnAtRelPos(0,0).size()==2,"reimported extracted column");
        var chunkA=Protocol.decode(Protocol.encode(new Protocol.Chunk(4,4,-64,384,Collections.nCopies(256,extracted))));
        var chunkB=Protocol.decode(Protocol.encode(new Protocol.Chunk(5,4,-64,384,Collections.nCopies(256,extracted))));
        var batched=DhImportData.createBatch(List.of(chunkA,chunkB),name->name.equals("minecraft:air")?testAir:DhMergeTest.stub(IBlockStateWrapper.class,name),name->testBiome);
        check(!batched.isEmpty&&batched.getColumnAtRelPos(0,0).size()==2&&batched.getColumnAtRelPos(16,0).size()==2,"batched section import populates multiple chunks");
        check(batched.getColumnAtRelPos(32,0)==null||batched.getColumnAtRelPos(32,0).isEmpty(),"batched section preserves untouched sibling chunks");
        for(byte secDetail:new byte[]{6,10}) {
            var secCols=Collections.nCopies(4096,extracted);
            var sec=Protocol.decodeSection(Protocol.encodeSection(new Protocol.Section(secDetail,1,-1,-64,384,Protocol.STEP_SURFACE,secCols)));
            var secImported=DhImportData.createSection(sec,name->name.equals("minecraft:air")?testAir:DhMergeTest.stub(IBlockStateWrapper.class,name),name->testBiome);
            check(!secImported.isEmpty&&Boolean.TRUE.equals(secImported.applyToParent),"imported native section marked non-empty at detail "+secDetail);
            check(secImported.getColumnAtRelPos(0,0).size()==2&&secImported.getColumnAtRelPos(63,63).size()==2,"imported native section populates all 64x64 columns at detail "+secDetail);
        }
        System.out.println("DH_IMPORT_TEST_PASS checks="+checks+" (actual DH/client converter; synthetic columns; not renderer or real-world terrain)");
    }
}
