package local.distributedlod;

import java.nio.file.*;
import java.util.*;

/** Offline state-machine regressions. No game launch or modification of live lab files. */
public final class DynamicCoreTest {
    static int checks;
    static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); checks++; }
    interface Action { void run() throws Exception; }
    static void rejects(Action action, String label) throws Exception {
        try { action.run(); } catch (IllegalArgumentException | IllegalStateException | java.io.IOException expected) { checks++; return; }
        throw new AssertionError(label);
    }
    static DynamicPlanner planner(int radius, int pending) { return new DynamicPlanner(radius, pending, 128, 1000); }
    static byte[] fixture(int x, int z, int top) throws Exception {
        var col = List.of(new Protocol.Run(top,384,0,15,"minecraft:air","minecraft:plains"),
                new Protocol.Run(0,top,0,0,"minecraft:stone","minecraft:plains"));
        return Protocol.encode(new Protocol.Chunk(x,z,-64,384,Collections.nCopies(256,col)));
    }
    static void plannerTests() throws Exception {
        var p=planner(2,3); var origin=new DynamicPlanner.Focus(0,0);
        p.refresh(List.of(origin),0);
        check(p.pendingCount()==3,"pending bound");
        check(p.next(0).equals(new DynamicPlanner.Pos(0,0)),"nearest center");
        check(p.next(0).equals(new DynamicPlanner.Pos(-1,0)),"deterministic x tie");
        check(p.next(0).equals(new DynamicPlanner.Pos(0,-1)),"deterministic z tie");
        check(p.next(0)==null,"reservation window bound");
        p=planner(2,3); var seen=new HashSet<DynamicPlanner.Pos>();
        for(int i=0;i<30;i++) {
            p.refresh(List.of(origin),i);
            DynamicPlanner.Pos pos;
            while((pos=p.next(i))!=null) {check(seen.add(pos),"duplicate completed coordinate");p.complete(pos);}
        }
        check(seen.size()==25,"progress beyond bounded pending prefix");
        var retry=planner(1,16); retry.refresh(List.of(origin),0);var deferred=retry.next(0);retry.defer(deferred,0);
        retry.refresh(List.of(origin),999); var at999=new HashSet<DynamicPlanner.Pos>();DynamicPlanner.Pos pos;
        while((pos=retry.next(999))!=null){at999.add(pos);retry.complete(pos);}
        check(!at999.contains(deferred),"cooldown honored");
        retry.refresh(List.of(origin),1000);check(deferred.equals(retry.next(1000)),"cooldown expires");
        retry.release(deferred);retry.refresh(List.of(origin),1001);check(deferred.equals(retry.next(1001)),"released lease reusable");
        retry.refresh(List.of(new DynamicPlanner.Focus(-80,-90)),1002);
        check(!retry.wanted(deferred),"movement removes obsolete work");
        check(retry.next(1002).equals(new DynamicPlanner.Pos(-80,-90)),"negative player coordinate");
        retry.refresh(List.of(),1003);check(retry.pendingCount()==0&&!retry.wanted(new DynamicPlanner.Pos(-80,-90)),"disconnect clears demand");
        var a=planner(1,32);var b=planner(1,32);
        var f1=new DynamicPlanner.Focus(-4,0);var f2=new DynamicPlanner.Focus(4,0);
        a.refresh(List.of(f1,f2),0);b.refresh(List.of(f2,f1),0);
        for(int i=0;i<18;i++){var ap=a.next(0);var bp=b.next(0);check(ap.equals(bp),"player iteration order deterministic");a.complete(ap);b.complete(bp);}
        a=planner(1,32);a.refresh(List.of(new DynamicPlanner.Focus(DynamicPlanner.LIMIT,DynamicPlanner.LIMIT)),0);
        int corners=0;while((pos=a.next(0))!=null){check(DynamicPlanner.valid(pos.x(),pos.z()),"world bounds");a.complete(pos);corners++;}
        check(corners==4,"clipped world corner");
        a.refresh(List.of(new DynamicPlanner.Focus(Integer.MAX_VALUE,0)),0);check(a.next(0)==null,"invalid focus ignored");
        var bounded=new DynamicPlanner(2,3,3,1000);
        for(int i=0;i<300;i++){bounded.refresh(List.of(new DynamicPlanner.Focus(i*5,-i*5)),i);var item=bounded.next(i);bounded.complete(item);check(bounded.rememberedCount()<=3,"movement history bounded");}
        rejects(()->new DynamicPlanner(0,1,1,1000),"zero radius");
        rejects(()->new DynamicPlanner(33,1,1,1000),"radius cap");
        rejects(()->new DynamicPlanner(1,4097,65536,1000),"pending cap");
        rejects(()->new DynamicPlanner(1,2,1,1000),"remembered cap");
        rejects(()->new DynamicPlanner(1,1,1,999),"retry cap");
    }
    static void policyTests() {
        check(!RealChunkPolicy.blocksPreliminary(false,false,null),"absent chunk eligible");
        for(String status:List.of("empty","structure_starts","structure_references","biomes","noise","surface","carvers","features","initialize_light","light","spawn")) {
            check(!RealChunkPolicy.blocksPreliminary(false,true,"minecraft:"+status),"proto eligible "+status);
            check(RealChunkPolicy.blocksPreliminary(true,true,"minecraft:"+status),"loaded full wins "+status);
        }
        for(String status:List.of("full","minecraft:full","","mod:custom"))check(RealChunkPolicy.blocksPreliminary(false,true,status),"unknown/full fails closed");
        check(RealChunkPolicy.blocksPreliminary(false,true,null),"missing saved status fails closed");
    }
    static void deliveryTests() throws Exception {
        var state=new DeliveryState(2);var pos=new DynamicPlanner.Pos(-4,9);
        var pending=state.begin(pos,0);
        var firstState=state;
        rejects(()->firstState.begin(new DynamicPlanner.Pos(1,1),0),"only one unacked import");
        check(!state.acknowledge(UUID.randomUUID(),"imported:-4,9"),"wrong token ignored");
        check(!state.acknowledge(pending.token(),"imported:4,9"),"wrong coordinate ignored");
        check(state.retry(14999)==null,"no premature retry");
        var attempt=state.retry(15000);check(attempt.token().equals(pending.token())&&attempt.attempts()==2,"retry uses same token");
        check(state.acknowledge(pending.token(),"imported:-4,9"),"matching ACK");
        check(!state.eligible(pos,16000)&&state.pending()==null,"ACK suppresses repeated transfer");
        check(!state.acknowledge(pending.token(),"imported:-4,9"),"duplicate ACK harmless");
        state=new DeliveryState(2);pending=state.begin(pos,0);state.retry(15000);state.retry(30000);
        check(state.retry(45000)==null&&state.pending()==null,"three sends release blocked window");
        check(!state.eligible(pos,104999)&&state.eligible(pos,105000),"failed delivery cooldown");
        state.begin(new DynamicPlanner.Pos(3,3),50000);state.cancelPending();check(state.pending()==null,"movement cancels delivery window");
        for(int i=0;i<20;i++)state.skip(new DynamicPlanner.Pos(i,i));
        check(state.rememberedCount()<=4,"delivery history bounded");
    }
    static void storeTests() throws Exception {
        Path base=Files.createTempDirectory(Path.of("build"),"dynamic-core-test-");
        var pos=new DynamicPlanner.Pos(-1,5);byte[] data=fixture(-1,5,100);
        var store=new ChunkStore(base.resolve("good"),2,56000);
        check(store.get(pos)==null&&store.size()==0,"empty cache");
        store.put(pos,data);check(Arrays.equals(store.get(pos),data),"cache round trip");
        check(store.size()==1&&store.bytes()==data.length,"cache accounting");
        store.put(pos,data);check(store.size()==1,"idempotent same result");
        rejects(()->store.put(pos,fixture(-1,5,101)),"conflicting result never overwrites");
        check(Arrays.equals(store.get(pos),data),"original preserved after conflict");
        rejects(()->store.put(new DynamicPlanner.Pos(0,0),data),"coordinate mismatch");
        store.put(new DynamicPlanner.Pos(3,-7),fixture(3,-7,95));check(!store.hasCapacity(),"entry budget");
        rejects(()->store.put(new DynamicPlanner.Pos(4,4),fixture(4,4,90)),"budget enforced");
        var reopened=new ChunkStore(base.resolve("good"),2,56000);
        check(reopened.size()==2&&Arrays.equals(reopened.get(pos),data),"restart restores cache index");
        Path corrupt=base.resolve("corrupt/profile-"+Protocol.PROFILE);Files.createDirectories(corrupt);Files.write(corrupt.resolve("0_0.bin"),new byte[]{1,2,3});
        rejects(()->new ChunkStore(base.resolve("corrupt"),2,56000),"truncated cache fails closed");
        Path wrong=base.resolve("wrong/profile-"+Protocol.PROFILE);Files.createDirectories(wrong);Files.write(wrong.resolve("0_0.bin"),data);
        rejects(()->new ChunkStore(base.resolve("wrong"),2,56000),"cache filename mismatch");
        rejects(()->new ChunkStore(base,0,56000),"invalid cache count");
        rejects(()->new ChunkStore(base.resolve("good"),1,56000),"restart rejects lowered entry budget");
        var byteLimited=new ChunkStore(base.resolve("byte-limit"),10,Protocol.MAX_COMPRESSED);
        byteLimited.put(pos,data);
        check(!byteLimited.hasCapacity(),"reserve complete next packet within byte budget");
        rejects(()->byteLimited.put(new DynamicPlanner.Pos(2,2),fixture(2,2,99)),"byte budget pauses additions");
        System.out.println("DYNAMIC_TEST_EVIDENCE "+base.toAbsolutePath());
    }
    public static void main(String[] args) throws Exception {
        plannerTests();policyTests();deliveryTests();storeTests();
        System.out.println("DYNAMIC_CORE_TEST_PASS checks="+checks);
    }
}
