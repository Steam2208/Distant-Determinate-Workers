package local.distributedlod;
import java.util.*;
import java.io.*;
public final class ProtocolTest {
    static int checks;
    static void check(boolean b){if(!b)throw new AssertionError();checks++;}
    static void rejects(byte[] b)throws Exception{try{Protocol.decode(b);throw new AssertionError("accepted bad data");}catch(IOException expected){checks++;}}
    public static void main(String[] args)throws Exception {
        var columns=new ArrayList<List<Protocol.Run>>();
        for(int i=0;i<256;i++)columns.add(List.of(new Protocol.Run(128,384,0,15,"minecraft:air","minecraft:plains"),new Protocol.Run(0,128,0,0,"minecraft:stone","minecraft:plains")));
        var c=new Protocol.Chunk(40,0,-64,384,columns);
        byte[] a=Protocol.encode(c),b=Protocol.encode(c);
        check(Arrays.equals(a,b));check(Protocol.decode(a).equals(c));check(Protocol.PROFILE.length()==64);
        var surf=new Protocol.Chunk(40,0,-64,384,columns,Protocol.STEP_SURFACE);
        check(Protocol.decode(Protocol.encode(surf)).equals(surf));
        try{Protocol.encode(new Protocol.Chunk(40,0,-64,384,columns,(byte)99));throw new AssertionError();}catch(IOException expected){checks++;}
        byte[] damaged=a.clone();damaged[damaged.length/2]^=1;rejects(damaged);
        rejects(new byte[0]);rejects(new byte[Protocol.MAX_COMPRESSED+1]);rejects(Arrays.copyOf(a,a.length/2));
        var bad=new ArrayList<>(columns);bad.set(0,List.of(new Protocol.Run(1,384,0,15,"minecraft:air","minecraft:plains")));
        try{Protocol.encode(new Protocol.Chunk(40,0,-64,384,bad));throw new AssertionError();}catch(IOException expected){checks++;}
        check(!Protocol.digest(a).equals(Protocol.digest(new byte[]{1})));
        check(!Protocol.isSection(a));
        var secCols=new ArrayList<List<Protocol.Run>>(4096);
        for(int i=0;i<4096;i++)secCols.add(List.of(new Protocol.Run(100,384,0,15,"minecraft:air","minecraft:plains"),new Protocol.Run(0,100,0,0,"minecraft:stone","minecraft:plains")));
        var sec=new Protocol.Section((byte)10,1,-2,-64,384,Protocol.STEP_SURFACE,secCols);
        byte[] sA=Protocol.encodeSection(sec),sB=Protocol.encodeSection(sec);
        check(Arrays.equals(sA,sB));check(Protocol.isSection(sA));check(Protocol.decodeSection(sA).equals(sec));
        String netherProfile=Protocol.profileFor(123456L,"minecraft:the_nether",0,256,"NoiseBasedChunkGenerator");
        var netherSec=new Protocol.Section("minecraft:the_nether",(byte)8,-1,2,0,256,Protocol.STEP_SURFACE,
                Collections.nCopies(4096,List.of(new Protocol.Run(128,256,0,15,"minecraft:air","minecraft:nether_wastes"),new Protocol.Run(0,128,0,0,"minecraft:netherrack","minecraft:nether_wastes"))));
        byte[] netherBytes=Protocol.encodeSection(netherSec,netherProfile);
        check(Protocol.isSection(netherBytes)&&Protocol.decodeSection(netherBytes,netherProfile).equals(netherSec));
        try{Protocol.decodeSection(netherBytes,Protocol.PROFILE);throw new AssertionError();}catch(IOException expected){checks++;}
        try{Protocol.encodeSection(new Protocol.Section((byte)5,0,0,-64,384,Protocol.STEP_SURFACE,secCols));throw new AssertionError();}catch(IOException expected){checks++;}
        System.out.println("PROTOCOL_TEST_PASS checks="+checks+" encodedBytes="+a.length+" sectionBytes="+sA.length+" profile="+Protocol.PROFILE);
    }
}
