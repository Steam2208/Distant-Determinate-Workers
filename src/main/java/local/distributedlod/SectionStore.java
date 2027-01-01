package local.distributedlod;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Bounded, profile-namespaced disk + RAM store for native DH sections (detail 6..12, 64x64 columns). */
final class SectionStore {
    record Key(byte detail, int sx, int sz) {
        int centerChunkX() {
            int shift = detail - 4;
            return (sx << shift) + (1 << Math.max(0, shift - 1));
        }
        int centerChunkZ() {
            int shift = detail - 4;
            return (sz << shift) + (1 << Math.max(0, shift - 1));
        }
    }
    private static final long DEFAULT_MEMORY_BYTES = Long.getLong("dlod.memoryCacheBytes", 64L * 1024 * 1024);
    private final Path directory;
    private final int maxEntries;
    private final long maxBytes;
    private final long maxMemoryBytes;
    private final Map<Key, Long> sizes = new LinkedHashMap<>();
    private final Map<Key, Byte> steps = new LinkedHashMap<>();
    private final Map<Key, byte[]> memoryCache = new LinkedHashMap<>(256, 0.75f, true);
    private long bytes;
    private long memoryBytes;

    SectionStore(Path parent, int maxEntries, long maxBytes) throws IOException {
        if (maxEntries < 1 || maxEntries > 1_048_576 || maxBytes < Protocol.MAX_COMPRESSED || maxBytes > 17_179_869_184L)
            throw new IllegalArgumentException("section cache limits");
        this.directory = parent.resolve("sections-" + Protocol.PROFILE);
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.maxMemoryBytes = Math.min(maxBytes, Math.max((long) Protocol.MAX_COMPRESSED, DEFAULT_MEMORY_BYTES));
        Files.createDirectories(directory);
        try (var stream = Files.list(directory)) {
            var files = stream.filter(p -> p.getFileName().toString().endsWith(".sec")).limit(maxEntries + 1L).toList();
            if (files.size() > maxEntries) throw new IOException("existing section cache exceeds entry budget");
            for (var file : files) {
                if (sizes.size() >= maxEntries) throw new IOException("existing section cache exceeds entry budget");
                byte[] data = readBounded(file);
                var s = Protocol.decodeSection(data);
                var key = new Key(s.sectionDetail(), s.sx(), s.sz());
                if (!file.getFileName().toString().equals(name(key)) || sizes.containsKey(key))
                    throw new IOException("section cache filename/coordinate mismatch");
                if (bytes + data.length > maxBytes) throw new IOException("existing section cache exceeds byte budget");
                sizes.put(key, (long) data.length);
                steps.put(key, s.quality());
                bytes += data.length;
                cacheInMemory(key, data);
            }
        }
    }

    private void cacheInMemory(Key key, byte[] data) {
        if (data.length > maxMemoryBytes) return;
        byte[] previous = memoryCache.remove(key);
        if (previous != null) memoryBytes -= previous.length;
        while (memoryBytes + data.length > maxMemoryBytes && !memoryCache.isEmpty()) {
            var it = memoryCache.entrySet().iterator();
            var eldest = it.next();
            it.remove();
            memoryBytes -= eldest.getValue().length;
        }
        memoryCache.put(key, data);
        memoryBytes += data.length;
    }

    private static String name(Key key) { return key.detail() + "_" + key.sx() + "_" + key.sz() + ".sec"; }

    private static byte[] readBounded(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > Protocol.MAX_COMPRESSED)
            throw new IOException("invalid section cache file");
        try (var in = Files.newInputStream(path)) {
            byte[] data = in.readNBytes(Protocol.MAX_COMPRESSED + 1);
            if (data.length > Protocol.MAX_COMPRESSED) throw new IOException("section cache size limit");
            return data;
        }
    }

    byte[] get(Key key) throws IOException {
        if (!sizes.containsKey(key)) return null;
        byte[] cached = memoryCache.get(key);
        if (cached != null) return cached;
        byte[] data = readBounded(directory.resolve(name(key)));
        var s = Protocol.decodeSection(data);
        if (s.sectionDetail() != key.detail() || s.sx() != key.sx() || s.sz() != key.sz())
            throw new IOException("section coordinates");
        cacheInMemory(key, data);
        return data;
    }

    boolean contains(Key key) { return sizes.containsKey(key); }
    byte step(Key key) { return steps.getOrDefault(key, (byte) -1); }
    Set<Key> keys() { return Collections.unmodifiableSet(sizes.keySet()); }
    int size() { return sizes.size(); }
    long bytes() { return bytes; }
    long memoryBytes() { return memoryBytes; }

    void put(Key key, byte[] data) throws IOException {
        var s = Protocol.decodeSection(data);
        if (s.sectionDetail() != key.detail() || s.sx() != key.sx() || s.sz() != key.sz())
            throw new IOException("section coordinates");
        byte incoming = s.quality();
        if (sizes.containsKey(key)) {
            byte current = steps.getOrDefault(key, Protocol.STEP_FEATURES);
            if (incoming < current) throw new IOException("cannot downgrade cached section step");
            if (incoming == current) {
                if (!Arrays.equals(get(key), data)) throw new IOException("conflicting cached section");
                return;
            }
            long previous = sizes.get(key);
            long updatedBytes = bytes - previous + data.length;
            if (updatedBytes > maxBytes) throw new IOException("section cache budget exhausted");
            Path target = directory.resolve(name(key));
            Path staged = directory.resolve("pending-" + UUID.randomUUID() + ".part");
            Files.write(staged, data, StandardOpenOption.CREATE_NEW);
            try {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                if (Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) Files.delete(staged);
            }
            sizes.put(key, (long) data.length);
            steps.put(key, incoming);
            bytes = updatedBytes;
            cacheInMemory(key, data);
            return;
        }
        if (sizes.size() >= maxEntries || bytes + Protocol.MAX_COMPRESSED > maxBytes)
            throw new IOException("section cache budget exhausted");
        Path target = directory.resolve(name(key));
        Path staged = directory.resolve("pending-" + UUID.randomUUID() + ".part");
        Files.write(staged, data, StandardOpenOption.CREATE_NEW);
        try {
            Files.move(staged, target);
        } finally {
            if (Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) Files.delete(staged);
        }
        sizes.put(key, (long) data.length);
        steps.put(key, incoming);
        bytes += data.length;
        cacheInMemory(key, data);
    }

    boolean remove(Key key) throws IOException {
        byte[] cached = memoryCache.remove(key);
        if (cached != null) memoryBytes = Math.max(0L, memoryBytes - cached.length);
        steps.remove(key);
        Long previous = sizes.remove(key);
        if (previous == null) return false;
        bytes = Math.max(0L, bytes - previous);
        Path target = directory.resolve(name(key));
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) Files.delete(target);
        return true;
    }
}

