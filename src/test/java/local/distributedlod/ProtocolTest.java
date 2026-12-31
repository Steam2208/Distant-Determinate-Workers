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
        byte[] damaged=a.clone();damaged[damaged.length/2]^=1;rejects(damaged);
        rejects(new byte[0]);rejects(new byte[Protocol.MAX_COMPRESSED+1]);rejects(Arrays.copyOf(a,a.length/2));
        var bad=new ArrayList<>(columns);bad.set(0,List.of(new Protocol.Run(1,384,0,15,"minecraft:air","minecraft:plains")));
        try{Protocol.encode(new Protocol.Chunk(40,0,-64,384,bad));throw new AssertionError();}catch(IOException expected){checks++;}
        check(!Protocol.digest(a).equals(Protocol.digest(new byte[]{1})));
        System.out.println("PROTOCOL_TEST_PASS checks="+checks+" encodedBytes="+a.length+" profile="+Protocol.PROFILE);
    }
}
