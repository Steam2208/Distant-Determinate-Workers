package local.distributedlod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Bounded, profile-and-dimension-namespaced SQLite + RAM store for native DH sections (detail 6..12, 64x64 columns). */
final class SectionStore implements AutoCloseable {
    record Key(String dimension, byte detail, int sx, int sz) {
        Key(byte detail, int sx, int sz) {
            this(Protocol.DEFAULT_DIMENSION, detail, sx, sz);
        }
        int centerChunkX() {
            int shift = detail - 4;
            return (sx << shift) + (1 << Math.max(0, shift - 1));
        }
        int centerChunkZ() {
            int shift = detail - 4;
            return (sz << shift) + (1 << Math.max(0, shift - 1));
        }
    }

    private final Path dbPath;
    private final String profile;
    private final int maxEntries;
    private final long maxBytes;
    private final long maxMemoryBytes;
    private final Connection conn;
    private final PreparedStatement selectDataStmt;
    private final PreparedStatement upsertStmt;
    private final PreparedStatement deleteStmt;
    private final Map<Key, Long> sizes = new LinkedHashMap<>();
    private final Map<Key, Byte> steps = new LinkedHashMap<>();
    private final Map<Key, String> digests = new HashMap<>();
    private final Map<Key, byte[]> memoryCache = new LinkedHashMap<>(256, 0.75f, true);
    private long bytes;
    private long memoryBytes;
    private boolean closed;

    SectionStore(Path parent, int maxEntries, long maxBytes) throws IOException {
        this(parent, Protocol.PROFILE, maxEntries, maxBytes);
    }

    SectionStore(Path parent, String profile, int maxEntries, long maxBytes) throws IOException {
        if (profile == null || profile.length() != 64 || !profile.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("invalid section store profile");
        if (maxEntries < 1 || maxEntries > 1_048_576 || maxBytes < Protocol.MAX_COMPRESSED || maxBytes > 17_179_869_184L)
            throw new IllegalArgumentException("section cache limits");
        this.profile = profile;
        this.dbPath = parent.resolve("sections-" + profile + ".sqlite");
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.maxMemoryBytes = Math.min(maxBytes, DlodConfig.maxMemoryBytes());
        Files.createDirectories(parent);
        try {
            var props = new Properties();
            props.setProperty("busy_timeout", "5000");
            this.conn = dh_sqlite.JDBC.createConnection("jdbc:dh_sqlite:" + dbPath.toAbsolutePath(), props);
            try (var st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.execute("PRAGMA temp_store=MEMORY");
                st.execute("CREATE TABLE IF NOT EXISTS sections ("
                        + "dim TEXT NOT NULL,"
                        + "detail INTEGER NOT NULL,"
                        + "sx INTEGER NOT NULL,"
                        + "sz INTEGER NOT NULL,"
                        + "step INTEGER NOT NULL,"
                        + "size INTEGER NOT NULL,"
                        + "data BLOB NOT NULL,"
                        + "PRIMARY KEY (dim, detail, sx, sz)"
                        + ") WITHOUT ROWID");
            }
            this.selectDataStmt = conn.prepareStatement(
                    "SELECT data FROM sections WHERE dim=? AND detail=? AND sx=? AND sz=?");
            this.upsertStmt = conn.prepareStatement(
                    "INSERT INTO sections(dim, detail, sx, sz, step, size, data) VALUES (?, ?, ?, ?, ?, ?, ?) "
                            + "ON CONFLICT(dim, detail, sx, sz) DO UPDATE SET step=excluded.step, size=excluded.size, data=excluded.data");
            this.deleteStmt = conn.prepareStatement(
                    "DELETE FROM sections WHERE dim=? AND detail=? AND sx=? AND sz=?");

            loadIndex();
            migrateLegacyDirectory(parent.resolve("sections-" + profile));
        } catch (SQLException e) {
            throw new IOException("Failed to initialize section SQLite DB " + dbPath, e);
        }
    }

    private void loadIndex() throws SQLException, IOException {
        try (var st = conn.createStatement();
             var rs = st.executeQuery("SELECT dim, detail, sx, sz, step, size FROM sections")) {
            while (rs.next()) {
                if (sizes.size() >= maxEntries) throw new IOException("existing section cache exceeds entry budget");
                String dim = rs.getString(1);
                byte detail = (byte) rs.getInt(2);
                int sx = rs.getInt(3);
                int sz = rs.getInt(4);
                byte step = (byte) rs.getInt(5);
                long fileSize = rs.getLong(6);
                if (!Protocol.validSection(detail, sx, sz)
                        || (step != Protocol.STEP_SURFACE && step != Protocol.STEP_FEATURES)
                        || fileSize <= 0 || fileSize > Protocol.MAX_COMPRESSED) {
                    throw new IOException("invalid section cache record");
                }
                var key = new Key(dim, detail, sx, sz);
                if (bytes + fileSize > maxBytes) throw new IOException("existing section cache exceeds byte budget");
                sizes.put(key, fileSize);
                steps.put(key, step);
                bytes += fileSize;
            }
        }
    }

    private void migrateLegacyDirectory(Path legacyDir) throws IOException, SQLException {
        if (!Files.isDirectory(legacyDir, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> files;
        try (var stream = Files.list(legacyDir)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".sec")).toList();
        }
        if (files.isEmpty()) {
            try (var stream = Files.list(legacyDir)) {
                if (stream.findAny().isEmpty()) Files.deleteIfExists(legacyDir);
            }
            return;
        }
        int migrated = 0;
        boolean prevAuto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            for (var file : files) {
                byte[] data = readBounded(file);
                var header = Protocol.decodeSectionHeader(data, profile);
                var key = new Key(header.dimension(), header.sectionDetail(), header.sx(), header.sz());
                if (!file.getFileName().toString().equals(name(key))) {
                    throw new IOException("section cache filename/coordinate mismatch");
                }
                Byte existingStep = steps.get(key);
                if (existingStep != null && existingStep >= header.quality()) continue;
                if (existingStep == null) {
                    if (sizes.size() >= maxEntries) throw new IOException("existing section cache exceeds entry budget");
                    if (bytes + data.length > maxBytes) throw new IOException("existing section cache exceeds byte budget");
                    bytes += data.length;
                } else {
                    long previous = sizes.get(key);
                    long updated = bytes - previous + data.length;
                    if (updated > maxBytes) throw new IOException("existing section cache exceeds byte budget");
                    bytes = updated;
                }
                bindKey(upsertStmt, key);
                upsertStmt.setInt(5, header.quality());
                upsertStmt.setLong(6, data.length);
                upsertStmt.setBytes(7, data);
                upsertStmt.addBatch();
                sizes.put(key, (long) data.length);
                steps.put(key, header.quality());
                migrated++;
                if ((migrated & 255) == 0) upsertStmt.executeBatch();
            }
            upsertStmt.executeBatch();
            conn.commit();
        } catch (Throwable err) {
            try { conn.rollback(); } catch (SQLException ignored) {}
            if (err instanceof IOException io) throw io;
            if (err instanceof SQLException sql) throw sql;
            throw new IOException("legacy section migration failed", err);
        } finally {
            conn.setAutoCommit(prevAuto);
        }
        for (var file : files) Files.deleteIfExists(file);
        try (var stream = Files.list(legacyDir)) {
            if (stream.findAny().isEmpty()) Files.deleteIfExists(legacyDir);
        }
        LabRuntime.LOG.info("DLOD_SQLITE_MIGRATED profile={} migrated={} db={}", profile, migrated, dbPath.getFileName());
    }

    private static void bindKey(PreparedStatement ps, Key key) throws SQLException {
        ps.setString(1, key.dimension());
        ps.setInt(2, key.detail());
        ps.setInt(3, key.sx());
        ps.setInt(4, key.sz());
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

    private static String dimTag(String dimension) {
        return Protocol.digest(dimension.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
    }

    private static String name(Key key) {
        return dimTag(key.dimension()) + "_" + key.detail() + "_" + key.sx() + "_" + key.sz() + ".sec";
    }

    private static byte[] readBounded(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > Protocol.MAX_COMPRESSED)
            throw new IOException("invalid section cache file");
        try (var in = Files.newInputStream(path)) {
            byte[] data = in.readNBytes(Protocol.MAX_COMPRESSED + 1);
            if (data.length > Protocol.MAX_COMPRESSED) throw new IOException("section cache size limit");
            return data;
        }
    }

    synchronized byte[] get(Key key) throws IOException {
        if (!sizes.containsKey(key)) return null;
        byte[] cached = memoryCache.get(key);
        if (cached != null) return cached;
        try {
            bindKey(selectDataStmt, key);
            try (var rs = selectDataStmt.executeQuery()) {
                if (!rs.next()) throw new IOException("missing section cache row");
                byte[] data = rs.getBytes(1);
                if (data == null || data.length == 0 || data.length > Protocol.MAX_COMPRESSED)
                    throw new IOException("invalid cached section size");
                var s = Protocol.decodeSectionHeader(data, profile);
                if (!s.dimension().equals(key.dimension()) || s.sectionDetail() != key.detail()
                        || s.sx() != key.sx() || s.sz() != key.sz())
                    throw new IOException("section coordinates");
                digests.computeIfAbsent(key, ignored -> Protocol.digest(data));
                cacheInMemory(key, data);
                return data;
            }
        } catch (SQLException e) {
            throw new IOException("SQLite section read failed", e);
        }
    }

    synchronized boolean contains(Key key) { return sizes.containsKey(key); }
    synchronized byte step(Key key) { return steps.getOrDefault(key, (byte) -1); }
    Set<Key> keys() { return Collections.unmodifiableSet(sizes.keySet()); }
    synchronized int size() { return sizes.size(); }
    synchronized long bytes() { return bytes; }
    synchronized long memoryBytes() { return memoryBytes; }
    String profile() { return profile; }

    synchronized String digest(Key key) throws IOException {
        String existing = digests.get(key);
        if (existing != null) return existing;
        byte[] data = get(key);
        if (data == null) return null;
        String computed = Protocol.digest(data);
        digests.put(key, computed);
        return computed;
    }

    synchronized void put(Key key, byte[] data) throws IOException {
        var s = Protocol.decodeSection(data, profile);
        putValidated(key, s, data, Protocol.digest(data));
    }

    synchronized void putValidated(Key key, Protocol.Section s, byte[] data, String digest) throws IOException {
        if (!s.dimension().equals(key.dimension()) || s.sectionDetail() != key.detail() || s.sx() != key.sx() || s.sz() != key.sz())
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
            writeRow(key, incoming, data);
            sizes.put(key, (long) data.length);
            steps.put(key, incoming);
            digests.put(key, digest);
            bytes = updatedBytes;
            cacheInMemory(key, data);
            return;
        }
        if (sizes.size() >= maxEntries || bytes + Protocol.MAX_COMPRESSED > maxBytes)
            throw new IOException("section cache budget exhausted");
        writeRow(key, incoming, data);
        sizes.put(key, (long) data.length);
        steps.put(key, incoming);
        digests.put(key, digest);
        bytes += data.length;
        cacheInMemory(key, data);
    }

    private void writeRow(Key key, byte step, byte[] data) throws IOException {
        try {
            bindKey(upsertStmt, key);
            upsertStmt.setInt(5, step);
            upsertStmt.setLong(6, data.length);
            upsertStmt.setBytes(7, data);
            upsertStmt.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("SQLite section write failed", e);
        }
    }

    synchronized boolean remove(Key key) throws IOException {
        byte[] cached = memoryCache.remove(key);
        if (cached != null) memoryBytes = Math.max(0L, memoryBytes - cached.length);
        digests.remove(key);
        steps.remove(key);
        Long previous = sizes.remove(key);
        if (previous == null) return false;
        bytes = Math.max(0L, bytes - previous);
        try {
            bindKey(deleteStmt, key);
            deleteStmt.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("SQLite section delete failed", e);
        }
        return true;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { selectDataStmt.close(); } catch (SQLException ignored) {}
        try { upsertStmt.close(); } catch (SQLException ignored) {}
        try { deleteStmt.close(); } catch (SQLException ignored) {}
        try (var st = conn.createStatement()) { st.execute("PRAGMA wal_checkpoint(TRUNCATE)"); }
        catch (SQLException ignored) {}
        try { conn.close(); } catch (SQLException ignored) {}
    }
}
