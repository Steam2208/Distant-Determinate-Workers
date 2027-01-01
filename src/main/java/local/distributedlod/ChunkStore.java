package local.distributedlod;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Bounded, profile-namespaced disk + RAM cache. Never replaces an existing result. */
final class ChunkStore {
    private static final long DEFAULT_MEMORY_BYTES = Long.getLong("dlod.memoryCacheBytes", 64L * 1024 * 1024);
    private final Path directory;
    private final int maxEntries;
    private final long maxBytes;
    private final long maxMemoryBytes;
    private final Map<DynamicPlanner.Pos, Long> sizes = new LinkedHashMap<>();
    private final Map<DynamicPlanner.Pos, Byte> steps = new LinkedHashMap<>();
    private final Map<DynamicPlanner.Pos, byte[]> memoryCache = new LinkedHashMap<>(256, 0.75f, true);
    private long bytes;
    private long memoryBytes;
    ChunkStore(Path parent, int maxEntries, long maxBytes) throws IOException {
        if (maxEntries < 1 || maxEntries > 1_048_576 || maxBytes < Protocol.MAX_CHUNK_COMPRESSED || maxBytes > 17_179_869_184L)
            throw new IllegalArgumentException("cache limits");
        this.directory = parent.resolve("profile-" + Protocol.PROFILE);
        this.maxEntries = maxEntries; this.maxBytes = maxBytes;
        this.maxMemoryBytes = Math.min(maxBytes, Math.max((long) Protocol.MAX_CHUNK_COMPRESSED, DEFAULT_MEMORY_BYTES));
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
                sizes.put(pos, (long)data.length); steps.put(pos, chunk.quality()); bytes += data.length;
                cacheInMemory(pos, data);
            }
        }
    }
    private void cacheInMemory(DynamicPlanner.Pos pos, byte[] data) {
        if (data.length > maxMemoryBytes) return;
        byte[] previous = memoryCache.remove(pos);
        if (previous != null) memoryBytes -= previous.length;
        while (memoryBytes + data.length > maxMemoryBytes && !memoryCache.isEmpty()) {
            var it = memoryCache.entrySet().iterator();
            var eldest = it.next();
            it.remove();
            memoryBytes -= eldest.getValue().length;
        }
        memoryCache.put(pos, data);
        memoryBytes += data.length;
    }
    private static String name(DynamicPlanner.Pos pos) { return pos.x() + "_" + pos.z() + ".bin"; }
    private static byte[] readBounded(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > Protocol.MAX_CHUNK_COMPRESSED)
            throw new IOException("invalid cache file");
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(Protocol.MAX_CHUNK_COMPRESSED + 1);
            if (bytes.length > Protocol.MAX_CHUNK_COMPRESSED) throw new IOException("cache size limit");
            return bytes;
        }
    }
    byte[] get(DynamicPlanner.Pos pos) throws IOException {
        if (!sizes.containsKey(pos)) return null;
        byte[] cached = memoryCache.get(pos);
        if (cached != null) return cached;
        byte[] bytes = readBounded(directory.resolve(name(pos)));
        var chunk = Protocol.decode(bytes);
        if (chunk.x() != pos.x() || chunk.z() != pos.z()) throw new IOException("cache coordinates");
        cacheInMemory(pos, bytes);
        return bytes;
    }
    boolean contains(DynamicPlanner.Pos pos) { return sizes.containsKey(pos); }
    byte step(DynamicPlanner.Pos pos) { return steps.getOrDefault(pos, (byte) -1); }
    Set<DynamicPlanner.Pos> positions() { return Collections.unmodifiableSet(sizes.keySet()); }
    boolean hasCapacity() { return sizes.size() < maxEntries && bytes + Protocol.MAX_CHUNK_COMPRESSED <= maxBytes; }
    int size() { return sizes.size(); }
    long bytes() { return bytes; }
    long memoryBytes() { return memoryBytes; }
    int memoryEntries() { return memoryCache.size(); }
    void put(DynamicPlanner.Pos pos, byte[] data) throws IOException {
        var chunk = Protocol.decode(data);
        if (chunk.x() != pos.x() || chunk.z() != pos.z()) throw new IOException("cache coordinates");
        byte incomingStep = chunk.quality();
        if (sizes.containsKey(pos)) {
            byte currentStep = steps.getOrDefault(pos, Protocol.STEP_FEATURES);
            if (incomingStep < currentStep) throw new IOException("cannot downgrade cached step");
            if (incomingStep == currentStep) {
                if (!Arrays.equals(get(pos), data)) throw new IOException("conflicting cached result");
                return;
            }
            long previous = sizes.get(pos);
            long updatedBytes = bytes - previous + data.length;
            if (updatedBytes > maxBytes) throw new IOException("cache budget exhausted");
            Path target = directory.resolve(name(pos));
            Path staged = directory.resolve("pending-" + UUID.randomUUID() + ".part");
            Files.write(staged, data, StandardOpenOption.CREATE_NEW);
            try {
                // Upgrade lower-detail pass (e.g. SURFACE -> FEATURES) atomically.
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                if (Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) Files.delete(staged);
            }
            sizes.put(pos, (long)data.length); steps.put(pos, incomingStep); bytes = updatedBytes;
            cacheInMemory(pos, data);
            return;
        }
        if (!hasCapacity()) throw new IOException("cache budget exhausted");
        Path target = directory.resolve(name(pos));
        Path staged = directory.resolve("pending-" + UUID.randomUUID() + ".part");
        Files.write(staged, data, StandardOpenOption.CREATE_NEW);
        try {
            // No REPLACE_EXISTING: never replace an earlier result of the same or higher step.
            Files.move(staged, target);
        } finally {
            if (Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) Files.delete(staged);
        }
        sizes.put(pos, (long)data.length); steps.put(pos, incomingStep); bytes += data.length;
        cacheInMemory(pos, data);
    }
    /** Explicitly invalidate one cached chunk (e.g. after a live world edit) and reclaim budget. */
    boolean remove(DynamicPlanner.Pos pos) throws IOException {
        byte[] cached = memoryCache.remove(pos);
        if (cached != null) memoryBytes = Math.max(0L, memoryBytes - cached.length);
        steps.remove(pos);
        Long previous = sizes.remove(pos);
        if (previous == null) return false;
        bytes = Math.max(0L, bytes - previous);
        Path target = directory.resolve(name(pos));
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) Files.delete(target);
        return true;
    }
}
