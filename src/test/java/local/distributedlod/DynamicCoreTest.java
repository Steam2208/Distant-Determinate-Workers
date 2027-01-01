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
        rejects(()->new DynamicPlanner(513,1,1,1000),"radius cap");
        rejects(()->new DynamicPlanner(1,4097,65536,1000),"pending cap");
        rejects(()->new DynamicPlanner(1,2,1,1000),"remembered cap");
        rejects(()->new DynamicPlanner(1,1,1,999),"retry cap");
        var large=new DynamicPlanner(512,256,65536,60000);
        large.refresh(List.of(new DynamicPlanner.Focus(0,0),new DynamicPlanner.Focus(100,-100)),0);
        check(large.pendingCount()==256,"512-radius planner fills pending via concentric rings");
        check(large.next(0).equals(new DynamicPlanner.Pos(0,0)),"512-radius nearest center");
        check(large.wanted(new DynamicPlanner.Pos(512,512))&&!large.wanted(new DynamicPlanner.Pos(613,0)),"512-radius bounds");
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
        var win=new DeliveryState(16,4);
        var w1=win.begin(new DynamicPlanner.Pos(1,0),0);var w2=win.begin(new DynamicPlanner.Pos(2,0),0);
        check(win.hasSlot()&&win.inFlightCount()==2,"multi-window accepts multiple in-flight imports");
        win.begin(new DynamicPlanner.Pos(3,0),0);win.begin(new DynamicPlanner.Pos(4,0),0);
        check(!win.hasSlot(),"window full at limit 4");
        rejects(()->win.begin(new DynamicPlanner.Pos(5,0),0),"multi-window rejects 5th");
        check(win.acknowledge(w2.token(),"imported:2,0")&&win.hasSlot()&&win.inFlightCount()==3,"out-of-order ACK frees window slot");
        win.cancelOutOfRange(q->q.x()>=3);
        check(win.inFlightCount()==2&&win.eligible(w1.pos(),1),"out-of-range cancellation removes only leaving entries");
        var upgradeState=new DeliveryState(16,4);var upPos=new DynamicPlanner.Pos(7,7);
        check(upgradeState.isUnseen(upPos),"new coordinate reported unseen");
        var sDeliv=upgradeState.begin(upPos,Protocol.STEP_SURFACE,0);
        check(upgradeState.acknowledge(sDeliv.token(),"imported:7,7"),"surface ACK");
        check(!upgradeState.isUnseen(upPos),"acknowledged surface no longer unseen");
        check(!upgradeState.eligible(upPos,Protocol.STEP_SURFACE,1),"same surface step suppressed after ACK");
        check(upgradeState.eligible(upPos,Protocol.STEP_FEATURES,1),"upgraded FEATURES step re-eligible after surface ACK");
        var fDeliv=upgradeState.begin(upPos,Protocol.STEP_FEATURES,2);
        check(upgradeState.acknowledge(fDeliv.token(),"imported:7,7"),"features ACK");
        check(!upgradeState.eligible(upPos,Protocol.STEP_FEATURES,3),"FEATURES step suppressed after ACK");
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
        var byteLimited=new ChunkStore(base.resolve("byte-limit"),10,Protocol.MAX_CHUNK_COMPRESSED);
        byteLimited.put(pos,data);
        check(!byteLimited.hasCapacity(),"reserve complete next packet within byte budget");
        rejects(()->byteLimited.put(new DynamicPlanner.Pos(2,2),fixture(2,2,99)),"byte budget pauses additions");
        check(byteLimited.remove(pos)&&!byteLimited.contains(pos)&&byteLimited.size()==0&&byteLimited.bytes()==0,"explicit remove clears cache entry and reclaims budget");
        check(!byteLimited.remove(pos),"duplicate remove returns false");
        byteLimited.put(pos,fixture(-1,5,102));
        check(byteLimited.contains(pos)&&byteLimited.size()==1,"removed coordinate can accept new payload");
        check(byteLimited.memoryBytes()==byteLimited.bytes()&&byteLimited.memoryEntries()==1,"RAM buffer tracks hot entry");
        var staged=new ChunkStore(base.resolve("two-pass"),4,100_000);
        var up=new DynamicPlanner.Pos(9,9);
        byte[] sData=Protocol.encode(new Protocol.Chunk(9,9,-64,384,Collections.nCopies(256,
                List.of(new Protocol.Run(80,384,0,15,"minecraft:air","minecraft:plains"),
                        new Protocol.Run(0,80,0,0,"minecraft:stone","minecraft:plains"))),Protocol.STEP_SURFACE));
        byte[] fData=fixture(9,9,110);
        staged.put(up,sData);
        check(staged.step(up)==Protocol.STEP_SURFACE&&Arrays.equals(staged.get(up),sData),"surface step cached");
        staged.put(up,fData);
        check(staged.step(up)==Protocol.STEP_FEATURES&&staged.size()==1&&Arrays.equals(staged.get(up),fData),"FEATURES upgrades SURFACE in place");
        rejects(()->staged.put(up,sData),"cannot downgrade FEATURES back to SURFACE");
        var reopenedTwoPass=new ChunkStore(base.resolve("two-pass"),4,100_000);
        check(reopenedTwoPass.step(up)==Protocol.STEP_FEATURES&&Arrays.equals(reopenedTwoPass.get(up),fData),"reopened store restores upgraded step");
        System.out.println("DYNAMIC_TEST_EVIDENCE "+base.toAbsolutePath());
    }
    static void sectionTests() throws Exception {
        Path base=Files.createTempDirectory(Path.of("build"),"section-core-test-");
        var colSurf=List.of(new Protocol.Run(90,384,0,15,"minecraft:air","minecraft:plains"),
                new Protocol.Run(0,90,0,0,"minecraft:stone","minecraft:plains"));
        var colFeat=List.of(new Protocol.Run(110,384,0,15,"minecraft:air","minecraft:plains"),
                new Protocol.Run(0,110,0,0,"minecraft:stone","minecraft:plains"));
        byte[] sSurf=Protocol.encodeSection(new Protocol.Section((byte)6,0,0,-64,384,Protocol.STEP_SURFACE,Collections.nCopies(4096,colSurf)));
        byte[] sFeat=Protocol.encodeSection(new Protocol.Section((byte)6,0,0,-64,384,Protocol.STEP_FEATURES,Collections.nCopies(4096,colFeat)));
        var key=new SectionStore.Key((byte)6,0,0);
        var store=new SectionStore(base.resolve("sec-store"),8,10_000_000);
        store.put(key,sSurf);
        check(store.step(key)==Protocol.STEP_SURFACE&&Arrays.equals(store.get(key),sSurf),"section store caches surface");
        store.put(key,sFeat);
        check(store.step(key)==Protocol.STEP_FEATURES&&store.size()==1&&Arrays.equals(store.get(key),sFeat),"section store upgrades to features");
        rejects(()->store.put(key,sSurf),"section store rejects downgrade");
        var reopened=new SectionStore(base.resolve("sec-store"),8,10_000_000);
        check(reopened.step(key)==Protocol.STEP_FEATURES&&reopened.size()==1,"reopened section store restores state");

        var planner=new SectionPlanner(512,24,4096,60000);
        planner.refresh(List.of(new DynamicPlanner.Focus(0,0)),reopened,Set.of(),0);
        var first=planner.next(t->true,0);
        check(first!=null&&first.key().detail()==(byte)6&&first.step()==Protocol.STEP_SURFACE&&!first.key().equals(key),"nearest detail 6 surface scheduled first");
        check(!planner.wanted(new SectionStore.Key((byte)6,7,0),Protocol.STEP_SURFACE),"detail 6 surface capped at 24 chunks");
        check(planner.wanted(new SectionStore.Key((byte)7,7,0),Protocol.STEP_SURFACE),"detail 7 surface covers 56+ chunks");
        var featOnly=planner.next(t->t.step()==Protocol.STEP_FEATURES,0);
        check(featOnly!=null&&featOnly.key().detail()==(byte)6&&featOnly.step()==Protocol.STEP_FEATURES,"filtered next yields features detail 6");
        check(!featOnly.key().equals(key),"already cached section skipped");

        planner.refresh(List.of(new DynamicPlanner.Focus(0,0)),List.of(new DynamicPlanner.Focus(400,400)),reopened,Set.of(),1);
        check(planner.wanted(new SectionStore.Key((byte)7,50,50),Protocol.STEP_SURFACE),"zoom target adds detail 7 quartile");
        check(planner.wanted(new SectionStore.Key((byte)8,25,25),Protocol.STEP_SURFACE),"zoom target adds detail 8 quartile");
        check(planner.wanted(new SectionStore.Key((byte)9,12,12),Protocol.STEP_SURFACE),"zoom target adds detail 9 quartile");
        var zoomFirst=planner.next(t->true,1);
        check(zoomFirst!=null&&zoomFirst.key().detail()==(byte)9&&zoomFirst.key().sx()==12,"zoom target prioritized at front");

        var wideFeatures=new SectionPlanner(512,512,4096,60000);
        wideFeatures.refresh(List.of(new DynamicPlanner.Focus(0,0)),reopened,Set.of(),0);
        check(wideFeatures.wanted(new SectionStore.Key((byte)6,40,40),Protocol.STEP_FEATURES),"unbounded detail 6 features wanted across horizon");
        check(wideFeatures.pendingCount()<=4096,"ring scan respects pending queue budget");

        var secDelivery=new SectionDeliveryState(16,4);
        var coarse=new SectionStore.Key((byte)10,0,0);
        check(secDelivery.isUnseen(coarse),"unseen section reported");
        var pending=secDelivery.begin(coarse,Protocol.STEP_SURFACE,0);
        check(!secDelivery.acknowledge(pending.token(),"imported-sec:6,0,0"),"mismatched section detail ACK rejected");
        check(secDelivery.acknowledge(pending.token(),"imported-sec:10,0,0"),"matching section ACK accepted");
        check(!secDelivery.isUnseen(coarse)&&!secDelivery.eligible(coarse,Protocol.STEP_SURFACE,1),"acked surface suppressed");
        check(secDelivery.eligible(coarse,Protocol.STEP_FEATURES,1),"features upgrade eligible");

        String customProf=Protocol.profileFor(999L,"minecraft:the_end",0,256,"NoiseBasedChunkGenerator");
        var endStore=new SectionStore(base.resolve("dim-store"),customProf,8,10_000_000);
        var endKey=new SectionStore.Key("minecraft:the_end",(byte)7,2,-3);
        byte[] endBytes=Protocol.encodeSection(new Protocol.Section("minecraft:the_end",(byte)7,2,-3,0,256,Protocol.STEP_SURFACE,
                Collections.nCopies(4096,List.of(new Protocol.Run(64,256,0,15,"minecraft:air","minecraft:the_end"),new Protocol.Run(0,64,0,0,"minecraft:end_stone","minecraft:the_end")))),customProf);
        endStore.put(endKey,endBytes);
        check(endStore.contains(endKey)&&Arrays.equals(endStore.get(endKey),endBytes),"dimension/profile section store round-trip");
        var endPlanner=new SectionPlanner("minecraft:the_end",128,24,1024,60000);
        check(!endPlanner.wanted(new SectionStore.Key("minecraft:overworld",(byte)6,0,0),Protocol.STEP_SURFACE),"cross-dimension key rejected");
        var endDelivery=new SectionDeliveryState(16,4);
        var ep=endDelivery.begin(endKey,Protocol.STEP_SURFACE,0);
        check(endDelivery.acknowledge(ep.token(),"imported-sec:minecraft:the_end,7,2,-3"),"dimension-qualified ACK accepted");
        check(ClientLocalGenerator.refineSolidTop(-64,-61,y->y<=-62)==-61,"negative-Y binary search terminates above solid");
        check(ClientLocalGenerator.refineSolidTop(-16,-13,y->y<=-16)==-15,"negative boundary binary search terminates cleanly");
        check(ClientLocalGenerator.refineSolidTop(60,63,y->y<=62)==63,"positive binary search terminates above solid");
    }
    public static void main(String[] args) throws Exception {
        plannerTests();policyTests();deliveryTests();storeTests();sectionTests();
        System.out.println("DYNAMIC_CORE_TEST_PASS checks="+checks);
    }
}
