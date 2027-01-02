package local.distributedlod;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Bounded, independent wire model. Y coordinates are relative to minY. */
public final class Protocol {
    public static final long SEED = 63182641025L;
    public static final int MAX_CHUNK_COMPRESSED = 32_768, MAX_COMPRESSED = 524_288, MAX_RAW = 8_000_000;
    public static final int SECTION_MAGIC = 0x444C5331;
    public static final int SECTION_MAGIC_V2 = 0x444C5332;
    public static final byte MIN_SECTION_DETAIL = 6, MAX_SECTION_DETAIL = 12;
    public static final int TARGET_X = 40, TARGET_Z = 0; // Legacy fixed smoke test only.
    public static final String DEFAULT_DIMENSION = "minecraft:overworld";

    public static boolean validCoordinates(int x, int z) {
        return Math.abs((long) x) <= 1_875_000 && Math.abs((long) z) <= 1_875_000;
    }

    public static boolean validSection(byte detail, int sx, int sz) {
        if (detail < MIN_SECTION_DETAIL || detail > MAX_SECTION_DETAIL) return false;
        int shift = detail - 4;
        long minChunkX = (long) sx << shift, minChunkZ = (long) sz << shift;
        long maxChunkX = minChunkX + (1L << shift) - 1, maxChunkZ = minChunkZ + (1L << shift) - 1;
        return Math.abs(minChunkX) <= 1_875_000 && Math.abs(maxChunkX) <= 1_875_000
                && Math.abs(minChunkZ) <= 1_875_000 && Math.abs(maxChunkZ) <= 1_875_000;
    }

    public static final byte STEP_SURFACE = 0;
    public static final byte STEP_FEATURES = 1;
    public static final String MANIFEST = "{\"dimension\":\"minecraft:overworld\",\"format\":1,\"generator\":\"vanilla-default-full\",\"mc\":\"1.21.1\",\"neoforge\":\"21.1.264\",\"seed\":" + SEED + ",\"scope\":\"minimal-local-lab-only\"}";
    public static final String PROFILE = digest(MANIFEST.getBytes(StandardCharsets.UTF_8));

    public static String manifestFor(long seed, String dimension, int minY, int height, String generatorTag) {
        String safeDim = Objects.requireNonNull(dimension, "dimension");
        String safeGen = generatorTag == null ? "unknown" : generatorTag;
        return "{\"dimension\":\"" + safeDim + "\",\"format\":2,\"generator\":\"" + safeGen
                + "\",\"height\":" + height + ",\"minY\":" + minY + ",\"mc\":\"1.21.1\",\"neoforge\":\"21.1.264\",\"seed\":" + seed + "}";
    }

    public static String profileFor(long seed, String dimension, int minY, int height, String generatorTag) {
        return digest(manifestFor(seed, dimension, minY, height, generatorTag).getBytes(StandardCharsets.UTF_8));
    }

    public record Run(int bottom, int top, int blockLight, int skyLight, String block, String biome) {}

    public record Chunk(int x, int z, int minY, int height, List<List<Run>> columns, byte quality) {
        public Chunk(int x, int z, int minY, int height, List<List<Run>> columns) {
            this(x, z, minY, height, columns, STEP_FEATURES);
        }
    }

    public record Section(String dimension, byte sectionDetail, int sx, int sz, int minY, int height, byte quality, List<List<Run>> columns) {
        public Section(byte sectionDetail, int sx, int sz, int minY, int height, byte quality, List<List<Run>> columns) {
            this(DEFAULT_DIMENSION, sectionDetail, sx, sz, minY, height, quality, columns);
        }
    }

    public record SectionHeader(String dimension, byte sectionDetail, byte quality, int sx, int sz, int minY, int height) {}

    public static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    public static byte[] encode(Chunk c) throws IOException {
        validate(c);
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(raw)) {
            out.writeInt(0x444C4F32);
            out.writeUTF(PROFILE);
            out.writeByte(c.quality);
            out.writeInt(c.x);
            out.writeInt(c.z);
            out.writeInt(c.minY);
            out.writeInt(c.height);
            var palette = new LinkedHashMap<String, Integer>();
            for (var col : c.columns) for (var r : col) {
                palette.computeIfAbsent(r.block, k -> palette.size());
                palette.computeIfAbsent(r.biome, k -> palette.size());
            }
            if (palette.size() > 4096) throw new IOException("palette too large");
            out.writeInt(palette.size());
            for (var s : palette.keySet()) out.writeUTF(s);
            for (var col : c.columns) {
                out.writeShort(col.size());
                for (var r : col) {
                    out.writeShort(r.bottom);
                    out.writeShort(r.top);
                    out.writeByte(r.blockLight);
                    out.writeByte(r.skyLight);
                    out.writeShort(palette.get(r.block));
                    out.writeShort(palette.get(r.biome));
                }
            }
        }
        if (raw.size() > MAX_RAW) throw new IOException("raw limit");
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) { raw.writeTo(gzip); }
        if (compressed.size() > MAX_COMPRESSED) throw new IOException("compressed limit; split task required");
        return compressed.toByteArray();
    }

    public static Chunk decode(byte[] data) throws IOException {
        if (data.length == 0 || data.length > MAX_COMPRESSED) throw new IOException("compressed limit");
        byte[] raw;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(data))) { raw = gzip.readNBytes(MAX_RAW + 1); }
        if (raw.length > MAX_RAW) throw new IOException("raw limit");
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            int magic = in.readInt();
            if ((magic != 0x444C4F31 && magic != 0x444C4F32) || !in.readUTF().equals(PROFILE))
                throw new IOException("profile/format mismatch");
            byte quality = magic == 0x444C4F32 ? in.readByte() : STEP_FEATURES;
            int x = in.readInt(), z = in.readInt(), min = in.readInt(), h = in.readInt(), n = in.readInt();
            if (n < 1 || n > 4096) throw new IOException("palette size");
            var palette = new ArrayList<String>();
            for (int i = 0; i < n; i++) {
                var s = in.readUTF();
                if (s.length() > 1024) throw new IOException("palette string");
                palette.add(s);
            }
            var columns = new ArrayList<List<Run>>();
            for (int i = 0; i < 256; i++) {
                int count = in.readUnsignedShort();
                if (count < 1 || count > 4096) throw new IOException("run count");
                var col = new ArrayList<Run>();
                for (int j = 0; j < count; j++) {
                    int b = in.readUnsignedShort(), t = in.readUnsignedShort(), bl = in.readUnsignedByte(), sl = in.readUnsignedByte(), bi = in.readUnsignedShort(), bm = in.readUnsignedShort();
                    if (bi >= n || bm >= n) throw new IOException("palette index");
                    col.add(new Run(b, t, bl, sl, palette.get(bi), palette.get(bm)));
                }
                columns.add(List.copyOf(col));
            }
            if (in.read() != -1) throw new IOException("trailing bytes");
            var c = new Chunk(x, z, min, h, List.copyOf(columns), quality);
            validate(c);
            return c;
        }
    }

    public static void validate(Chunk c) throws IOException {
        if ((c.quality != STEP_SURFACE && c.quality != STEP_FEATURES) || c.height < 1 || c.height > 4095
                || c.minY < -2048 || c.minY > 2048 || c.columns.size() != 256
                || Math.abs((long) c.x) > 1_875_000 || Math.abs((long) c.z) > 1_875_000)
            throw new IOException("chunk bounds");
        for (var col : c.columns) {
            int next = c.height;
            if (col.isEmpty() || col.size() > c.height) throw new IOException("column size");
            for (var r : col) {
                if (r.top != next || r.bottom < 0 || r.bottom >= r.top || r.blockLight < 0 || r.blockLight > 15
                        || r.skyLight < 0 || r.skyLight > 15 || r.block.length() > 1024 || r.biome.length() > 1024)
                    throw new IOException("column gap/bounds");
                next = r.bottom;
            }
            if (next != 0) throw new IOException("incomplete column");
        }
    }

    public static boolean isSection(byte[] data) throws IOException {
        if (data.length == 0 || data.length > MAX_COMPRESSED) throw new IOException("compressed limit");
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(data));
             var in = new DataInputStream(gzip)) {
            int magic = in.readInt();
            return magic == SECTION_MAGIC || magic == SECTION_MAGIC_V2;
        }
    }

    public static byte[] encodeSection(Section s) throws IOException {
        return encodeSection(s, PROFILE);
    }

    public static byte[] encodeSection(Section s, String profile) throws IOException {
        if (profile == null || profile.length() != 64) throw new IOException("invalid profile");
        validateSection(s);
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(raw)) {
            out.writeInt(SECTION_MAGIC_V2);
            out.writeUTF(profile);
            out.writeUTF(s.dimension);
            out.writeByte(s.sectionDetail);
            out.writeByte(s.quality);
            out.writeInt(s.sx);
            out.writeInt(s.sz);
            out.writeInt(s.minY);
            out.writeInt(s.height);
            var palette = new LinkedHashMap<String, Integer>();
            for (var col : s.columns) for (var r : col) {
                palette.computeIfAbsent(r.block, k -> palette.size());
                palette.computeIfAbsent(r.biome, k -> palette.size());
            }
            if (palette.size() > 16384) throw new IOException("section palette too large");
            out.writeInt(palette.size());
            for (var str : palette.keySet()) out.writeUTF(str);
            for (var col : s.columns) {
                out.writeShort(col.size());
                for (var r : col) {
                    out.writeShort(r.bottom);
                    out.writeShort(r.top);
                    out.writeByte(r.blockLight);
                    out.writeByte(r.skyLight);
                    out.writeShort(palette.get(r.block));
                    out.writeShort(palette.get(r.biome));
                }
            }
        }
        if (raw.size() > MAX_RAW) throw new IOException("raw limit");
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) { raw.writeTo(gzip); }
        if (compressed.size() > MAX_COMPRESSED) throw new IOException("compressed limit; split task required");
        return compressed.toByteArray();
    }

    public static Section decodeSection(byte[] data) throws IOException {
        return decodeSection(data, PROFILE);
    }

    public static SectionHeader decodeSectionHeader(byte[] data, String expectedProfile) throws IOException {
        if (data.length == 0 || data.length > MAX_COMPRESSED) throw new IOException("compressed limit");
        try (var in = new ByteArrayInputStream(data)) {
            return decodeSectionHeader(in, expectedProfile);
        }
    }

    public static SectionHeader decodeSectionHeader(InputStream compressed, String expectedProfile) throws IOException {
        try (var gzip = new GZIPInputStream(compressed, 512);
             var in = new DataInputStream(gzip)) {
            int magic = in.readInt();
            if ((magic != SECTION_MAGIC && magic != SECTION_MAGIC_V2) || !in.readUTF().equals(expectedProfile))
                throw new IOException("profile/format mismatch");
            String dimension = magic == SECTION_MAGIC_V2 ? in.readUTF() : DEFAULT_DIMENSION;
            byte detail = in.readByte(), quality = in.readByte();
            int sx = in.readInt(), sz = in.readInt(), min = in.readInt(), h = in.readInt();
            validateSectionHeader(dimension, detail, quality, sx, sz, min, h);
            return new SectionHeader(dimension, detail, quality, sx, sz, min, h);
        }
    }

    private static void validateSectionHeader(String dimension, byte detail, byte quality, int sx, int sz, int minY, int height)
            throws IOException {
        if (dimension == null || dimension.isBlank() || dimension.length() > 256
                || (quality != STEP_SURFACE && quality != STEP_FEATURES)
                || !validSection(detail, sx, sz)
                || height < 1 || height > 4095 || minY < -2048 || minY > 2048)
            throw new IOException("section bounds");
    }

    public static Section decodeSection(byte[] data, String expectedProfile) throws IOException {
        if (data.length == 0 || data.length > MAX_COMPRESSED) throw new IOException("compressed limit");
        byte[] raw;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(data), 8192)) { raw = gzip.readNBytes(MAX_RAW + 1); }
        if (raw.length > MAX_RAW) throw new IOException("raw limit");
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            int magic = in.readInt();
            if ((magic != SECTION_MAGIC && magic != SECTION_MAGIC_V2) || !in.readUTF().equals(expectedProfile))
                throw new IOException("profile/format mismatch");
            String dimension = magic == SECTION_MAGIC_V2 ? in.readUTF() : DEFAULT_DIMENSION;
            byte detail = in.readByte(), quality = in.readByte();
            int sx = in.readInt(), sz = in.readInt(), min = in.readInt(), h = in.readInt(), n = in.readInt();
            validateSectionHeader(dimension, detail, quality, sx, sz, min, h);
            if (n < 1 || n > 16384) throw new IOException("palette size");
            String[] palette = new String[n];
            for (int i = 0; i < n; i++) {
                var str = in.readUTF();
                if (str.length() > 1024) throw new IOException("palette string");
                palette[i] = str;
            }
            @SuppressWarnings("unchecked")
            List<Run>[] columns = new List[4096];
            for (int i = 0; i < 4096; i++) {
                int count = in.readUnsignedShort();
                if (count < 1 || count > 4096 || count > h) throw new IOException("run count");
                Run[] runs = new Run[count];
                int next = h;
                for (int j = 0; j < count; j++) {
                    int b = in.readUnsignedShort(), t = in.readUnsignedShort();
                    int bl = in.readUnsignedByte(), sl = in.readUnsignedByte();
                    int bi = in.readUnsignedShort(), bm = in.readUnsignedShort();
                    if (bi >= n || bm >= n) throw new IOException("palette index");
                    if (t != next || b < 0 || b >= t || bl > 15 || sl > 15) throw new IOException("column gap/bounds");
                    next = b;
                    runs[j] = new Run(b, t, bl, sl, palette[bi], palette[bm]);
                }
                if (next != 0) throw new IOException("incomplete column");
                columns[i] = Collections.unmodifiableList(Arrays.asList(runs));
            }
            if (in.read() != -1) throw new IOException("trailing bytes");
            return new Section(dimension, detail, sx, sz, min, h, quality, Collections.unmodifiableList(Arrays.asList(columns)));
        }
    }

    public static void validateSection(Section s) throws IOException {
        if (s.columns.size() != 4096) throw new IOException("section bounds");
        validateSectionHeader(s.dimension, s.sectionDetail, s.quality, s.sx, s.sz, s.minY, s.height);
        for (var col : s.columns) {
            int next = s.height;
            if (col.isEmpty() || col.size() > s.height) throw new IOException("column size");
            for (var r : col) {
                if (r.top != next || r.bottom < 0 || r.bottom >= r.top || r.blockLight < 0 || r.blockLight > 15
                        || r.skyLight < 0 || r.skyLight > 15 || r.block.length() > 1024 || r.biome.length() > 1024)
                    throw new IOException("column gap/bounds");
                next = r.bottom;
            }
            if (next != 0) throw new IOException("incomplete column");
        }
    }
}
