package local.distributedlod;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Bounded, independent wire model. Y coordinates are relative to minY. */
public final class Protocol {
    public static final long SEED = 63182641025L;
    public static final int MAX_COMPRESSED = 28000, MAX_RAW = 2_000_000;
    public static final int TARGET_X = 40, TARGET_Z = 0; // Legacy fixed smoke test only.
    public static boolean validCoordinates(int x, int z) {
        return Math.abs((long)x) <= 1_875_000 && Math.abs((long)z) <= 1_875_000;
    }
    public static final String MANIFEST = "{\"dimension\":\"minecraft:overworld\",\"format\":1,\"generator\":\"vanilla-default-full\",\"mc\":\"1.21.1\",\"neoforge\":\"21.1.264\",\"seed\":" + SEED + ",\"scope\":\"minimal-local-lab-only\"}";
    public static final String PROFILE = digest(MANIFEST.getBytes(StandardCharsets.UTF_8));
    public record Run(int bottom, int top, int blockLight, int skyLight, String block, String biome) {}
    public record Chunk(int x, int z, int minY, int height, List<List<Run>> columns) {}
    public static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static byte[] encode(Chunk c) throws IOException {
        validate(c);
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(raw)) {
            out.writeInt(0x444C4F31); out.writeUTF(PROFILE);
            out.writeInt(c.x); out.writeInt(c.z); out.writeInt(c.minY); out.writeInt(c.height);
            var palette = new LinkedHashMap<String,Integer>();
            for (var col : c.columns) for (var r : col) { palette.computeIfAbsent(r.block, k -> palette.size()); palette.computeIfAbsent(r.biome, k -> palette.size()); }
            if (palette.size()>4096) throw new IOException("palette too large");
            out.writeInt(palette.size()); for (var s:palette.keySet()) out.writeUTF(s);
            for (var col:c.columns) {
                out.writeShort(col.size());
                for (var r:col) { out.writeShort(r.bottom); out.writeShort(r.top); out.writeByte(r.blockLight); out.writeByte(r.skyLight); out.writeShort(palette.get(r.block)); out.writeShort(palette.get(r.biome)); }
            }
        }
        if(raw.size()>MAX_RAW) throw new IOException("raw limit");
        var compressed=new ByteArrayOutputStream();
        try(var gzip=new GZIPOutputStream(compressed)) { raw.writeTo(gzip); }
        if(compressed.size()>MAX_COMPRESSED) throw new IOException("compressed limit; split task required");
        return compressed.toByteArray();
    }
    public static Chunk decode(byte[] data) throws IOException {
        if(data.length==0 || data.length>MAX_COMPRESSED) throw new IOException("compressed limit");
        byte[] raw;
        try(var gzip=new GZIPInputStream(new ByteArrayInputStream(data))) { raw=gzip.readNBytes(MAX_RAW+1); }
        if(raw.length>MAX_RAW) throw new IOException("raw limit");
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))) {
            if(in.readInt()!=0x444C4F31 || !in.readUTF().equals(PROFILE)) throw new IOException("profile/format mismatch");
            int x=in.readInt(),z=in.readInt(),min=in.readInt(),h=in.readInt(),n=in.readInt();
            if(n<1||n>4096) throw new IOException("palette size");
            var palette=new ArrayList<String>(); for(int i=0;i<n;i++) { var s=in.readUTF(); if(s.length()>1024) throw new IOException("palette string"); palette.add(s); }
            var columns=new ArrayList<List<Run>>();
            for(int i=0;i<256;i++) {
                int count=in.readUnsignedShort(); if(count<1||count>4096) throw new IOException("run count");
                var col=new ArrayList<Run>();
                for(int j=0;j<count;j++) {
                    int b=in.readUnsignedShort(),t=in.readUnsignedShort(),bl=in.readUnsignedByte(),sl=in.readUnsignedByte(),bi=in.readUnsignedShort(),bm=in.readUnsignedShort();
                    if(bi>=n||bm>=n) throw new IOException("palette index");
                    col.add(new Run(b,t,bl,sl,palette.get(bi),palette.get(bm)));
                }
                columns.add(List.copyOf(col));
            }
            if(in.read()!=-1) throw new IOException("trailing bytes");
            var c=new Chunk(x,z,min,h,List.copyOf(columns)); validate(c); return c;
        }
    }
    public static void validate(Chunk c) throws IOException {
        if(c.height<1||c.height>4095||c.minY < -2048||c.minY>2048||c.columns.size()!=256||Math.abs((long)c.x)>1_875_000||Math.abs((long)c.z)>1_875_000) throw new IOException("chunk bounds");
        for(var col:c.columns) {
            int next=c.height;
            if(col.isEmpty()||col.size()>c.height) throw new IOException("column size");
            for(var r:col) {
                if(r.top!=next||r.bottom<0||r.bottom>=r.top||r.blockLight<0||r.blockLight>15||r.skyLight<0||r.skyLight>15||r.block.length()>1024||r.biome.length()>1024) throw new IOException("column gap/bounds");
                next=r.bottom;
            }
            if(next!=0) throw new IOException("incomplete column");
        }
    }
}
