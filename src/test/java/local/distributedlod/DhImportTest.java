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
        System.out.println("DH_IMPORT_TEST_PASS checks="+checks+" (actual DH/client converter; synthetic columns; not renderer or real-world terrain)");
    }
}
