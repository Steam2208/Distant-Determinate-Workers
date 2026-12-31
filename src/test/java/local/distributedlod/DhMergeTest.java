package local.distributedlod;

import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.enums.config.EDhApiWorldCompressionMode;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.lang.reflect.Proxy;

/** Executes actual DH merge code; only block/biome wrappers are test doubles. */
public final class DhMergeTest {
    static int checks;
    static void check(boolean b,String label){if(!b)throw new AssertionError(label);checks++;}
    @SuppressWarnings("unchecked")
    static <T>T stub(Class<T> type,String name){
        return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},(p,m,a)->{
            if(m.getName().equals("getSerialString")||m.getName().equals("getName")||m.getName().equals("toString"))return name;
            if(m.getName().equals("hashCode"))return name.hashCode();
            if(m.getName().equals("equals"))return p==a[0];
            if(m.getReturnType()==boolean.class)return false;
            if(m.getReturnType()==int.class)return 0;
            if(m.getReturnType()==byte.class)return (byte)0;
            if(m.getReturnType()==float.class)return 0f;
            return null;
        });
    }
    static void column(FullDataSourceV2 d,int x,int z,int height,EDhApiWorldGenerationStep step)throws Exception{
        int id=d.mapping.addIfNotPresentAndGetId(stub(IBiomeWrapper.class,"test:biome"),stub(IBlockStateWrapper.class,"test:block"));
        d.setSingleColumn(LongArrayList.of(FullDataPointUtil.encode(id,height,0,(byte)0,(byte)15)),x,z,step,EDhApiWorldCompressionMode.MERGE_SAME_BLOCKS);
    }
    static int height(FullDataSourceV2 d,int x,int z){return FullDataPointUtil.getHeight(d.getColumnAtRelPos(x,z).getLong(0));}
    public static void main(String[] args)throws Exception {
        long pos=DhSectionPos.encode((byte)6,0,0);
        var target=FullDataSourceV2.createEmpty(pos);
        var preliminary=FullDataSourceV2.createEmpty(pos);
        column(target,0,0,120,EDhApiWorldGenerationStep.LIGHT);
        column(preliminary,0,0,80,EDhApiWorldGenerationStep.SURFACE);
        column(preliminary,1,0,90,EDhApiWorldGenerationStep.SURFACE);
        target.updateFromDataSource(preliminary);
        check(height(target,0,0)==120,"late preliminary overwrote real column");
        check(height(target,1,0)==90,"missing neighbor not filled");
        var real=FullDataSourceV2.createEmpty(pos);
        column(real,1,0,140,EDhApiWorldGenerationStep.LIGHT);
        target.updateFromDataSource(real);
        check(height(target,1,0)==140,"real did not replace preliminary");
        target.updateFromDataSource(preliminary);
        check(height(target,1,0)==140,"repeat preliminary overwrote real");
        var coarse=FullDataSourceV2.createEmpty(DhSectionPos.encode((byte)7,0,0));
        coarse.updateFromDataSource(target);
        check(coarse.getColumnAtRelPos(0,0)!=null,"parent aggregation empty");
        System.out.println("DH_MERGE_TEST_PASS checks="+checks+" (actual FullDataSourceV2; mock wrappers; not a rendering/restart test)");
    }
}
