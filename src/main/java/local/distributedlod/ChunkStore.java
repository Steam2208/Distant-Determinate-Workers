package local.distributedlod;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Bounded, profile-namespaced disk cache. Never replaces an existing result. */
final class ChunkStore {
    private final Path directory;
    private final int maxEntries;
    private final long maxBytes;
    private final Map<DynamicPlanner.Pos, Long> sizes = new LinkedHashMap<>();
    private long bytes;
    ChunkStore(Path parent, int maxEntries, long maxBytes) throws IOException {
        if (maxEntries < 1 || maxEntries > 65536 || maxBytes < Protocol.MAX_COMPRESSED || maxBytes > 1_073_741_824L)
            throw new IllegalArgumentException("cache limits");
        this.directory = parent.resolve("profile-" + Protocol.PROFILE);
        this.maxEntries = maxEntries; this.maxBytes = maxBytes;
        Files.createDirectories(directory);
        try (var stream = Files.list(directory)) {
            var files = stream.filter(p -> p.getFileName().toString().endsWith(".bin")).limit(maxEntries + 1L).toList();
            if (files.size() > maxEntries) throw new IOException("existing cache exceeds entry budget");
            for (var file : files) {
                if (sizes.size() >= maxEntries) throw new IOException("existing cache exceeds entry budget");
                byte[] data = readBounded(file);
                var chunk = Protocol.decode(data);
                var pos = new DynamicPlanner.Pos(chunk.x(), chunk.z());
                if (!file.getFileName().toString().equals(name(pos)) || sizes.containsKey(pos))
                    throw new IOException("cache filename/coordinate mismatch");
                if (bytes + data.length > maxBytes) throw new IOException("existing cache exceeds byte budget");
                sizes.put(pos, (long)data.length); bytes += data.length;
            }
        }
    }
    private static String name(DynamicPlanner.Pos pos) { return pos.x() + "_" + pos.z() + ".bin"; }
    private static byte[] readBounded(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > Protocol.MAX_COMPRESSED)
            throw new IOException("invalid cache file");
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(Protocol.MAX_COMPRESSED + 1);
            if (bytes.length > Protocol.MAX_COMPRESSED) throw new IOException("cache size limit");
            return bytes;
        }
    }
    byte[] get(DynamicPlanner.Pos pos) throws IOException {
        if (!sizes.containsKey(pos)) return null;
        byte[] bytes = readBounded(directory.resolve(name(pos)));
        var chunk = Protocol.decode(bytes);
        if (chunk.x() != pos.x() || chunk.z() != pos.z()) throw new IOException("cache coordinates");
        return bytes;
    }
    boolean contains(DynamicPlanner.Pos pos) { return sizes.containsKey(pos); }
    Set<DynamicPlanner.Pos> positions() { return Collections.unmodifiableSet(sizes.keySet()); }
    boolean hasCapacity() { return sizes.size() < maxEntries && bytes + Protocol.MAX_COMPRESSED <= maxBytes; }
    int size() { return sizes.size(); }
    long bytes() { return bytes; }
    void put(DynamicPlanner.Pos pos, byte[] data) throws IOException {
        var chunk = Protocol.decode(data);
        if (chunk.x() != pos.x() || chunk.z() != pos.z()) throw new IOException("cache coordinates");
        if (sizes.containsKey(pos)) {
            if (!Arrays.equals(get(pos), data)) throw new IOException("conflicting cached result");
            return;
        }
        if (!hasCapacity()) throw new IOException("cache budget exhausted");
        Path target = directory.resolve(name(pos));
        Path staged = directory.resolve("pending-" + UUID.randomUUID() + ".part");
        Files.write(staged, data, StandardOpenOption.CREATE_NEW);
        try {
            // No REPLACE_EXISTING: never replace an earlier result. Startup validates any incomplete file.
            Files.move(staged, target);
        } finally {
            if (Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) Files.delete(staged);
        }
        sizes.put(pos, (long)data.length); bytes += data.length;
    }
}
