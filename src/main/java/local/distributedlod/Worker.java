package local.distributedlod;

import com.seibel.distanthorizons.common.wrappers.WrapperFactory_neoforge;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ServerLevelWrapper_neoforge;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.worldGeneration.IRoughGenerator;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated headless process. Generates DH rough surface sections (stage=S) and FEATURES sections/chunks (stage=C). */
final class Worker {
    static Path mailbox;
    static int generated;
    static final int MAX_CHUNKS = Integer.getInteger("dlod.worker.maxChunks", 8192);
    static final int MAX_IN_FLIGHT = Math.max(1, Math.min(48, Integer.getInteger("dlod.worker.maxInFlight", 24)));
    static final int MAX_FEATURE_SECTIONS = Math.max(1, Math.min(8, Integer.getInteger("dlod.worker.maxFeatureSections", 3)));
    static final ChunkStatus TARGET_STATUS = resolveStatus(System.getProperty("dlod.worker.status", "FEATURES"));
    private static final TicketType<ChunkPos> GEN_TICKET = TicketType.create("dlod_worker", Comparator.comparingLong(ChunkPos::toLong));

    private record InFlightEntry(List<ChunkPos> tickets, int ticketDistance, boolean featureSection) {}
    private static final Map<String, InFlightEntry> inFlight = new HashMap<>();
    private static final Set<String> featureSectionsInFlight = new HashSet<>();
    private static final Object roughLock = new Object();
    private static final Map<Long, CompletableFuture<byte[][]>> roughSections = new LinkedHashMap<>(128, 0.75f, true);
    private static IRoughGenerator roughGen;
    private static boolean roughGenTried;
    private static final AtomicInteger encodeThreadId = new AtomicInteger(1);
    private static final ExecutorService encodePool = Executors.newFixedThreadPool(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)),
            r -> {
                var t = new Thread(r, "dlod-worker-encode-" + encodeThreadId.getAndIncrement());
                t.setDaemon(true);
                return t;
            });

    private static ChunkStatus resolveStatus(String raw) {
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "SURFACE" -> ChunkStatus.SURFACE;
            case "FEATURES" -> ChunkStatus.FEATURES;
            case "FULL" -> ChunkStatus.FULL;
            default -> throw new IllegalArgumentException("dlod.worker.status=" + raw);
        };
    }

    private static synchronized IRoughGenerator roughGenerator(ServerLevel level) {
        if (!roughGenTried) {
            roughGenTried = true;
            try {
                var dhWorld = SharedApi.getAbstractDhWorld();
                var wrapper = ServerLevelWrapper_neoforge.getWrapper(level);
                var dhLevel = dhWorld != null ? dhWorld.getLevel(wrapper) : null;
                if (dhLevel != null) {
                    var chunkGen = WrapperFactory_neoforge.INSTANCE.createChunkGenerator(dhLevel);
                    roughGen = WrapperFactory_neoforge.INSTANCE.createRoughGenerator(dhLevel, chunkGen);
                    LabRuntime.LOG.info("DLOD_WORKER_ROUGH_READY enabled={}", roughGen != null);
                } else {
                    LabRuntime.LOG.warn("DLOD_WORKER_ROUGH_FALLBACK reason=no-dh-server-level");
                }
            } catch (Throwable error) {
                LabRuntime.LOG.warn("DLOD_WORKER_ROUGH_FALLBACK", error);
            }
        }
        return roughGen;
    }

    static void started(MinecraftServer server) {
        if (MAX_CHUNKS < 1 || MAX_CHUNKS > 65536) throw new IllegalArgumentException("dlod.worker.maxChunks");
        mailbox = LabRuntime.mode.mailbox();
        try { Files.createDirectories(mailbox); } catch (Exception e) { throw new RuntimeException(e); }
        roughGenerator(server.overworld());
        LabRuntime.LOG.info("DLOD_WORKER_WAITING mailbox={} maxChunks={} maxInFlight={} maxFeatureSections={} status={}",
                mailbox, MAX_CHUNKS, MAX_IN_FLIGHT, MAX_FEATURE_SECTIONS, TARGET_STATUS);
    }

    static void tick(MinecraftServer server) {
        if (mailbox == null) return;
        try {
            try (var cancellations = Files.list(mailbox)) {
                for (var cancel : cancellations.filter(p -> p.getFileName().toString().endsWith(".cancel")).limit(16).toList()) {
                    String token = cancel.getFileName().toString().replace(".cancel", "");
                    UUID.fromString(token);
                    if (!inFlight.containsKey(token)) cleanupCancelled(token);
                }
            }
            if (inFlight.size() >= MAX_IN_FLIGHT) return;
            List<Path> queue;
            try (var jobs = Files.list(mailbox)) {
                queue = jobs.filter(p -> p.getFileName().toString().endsWith(".job"))
                        .filter(p -> !inFlight.containsKey(p.getFileName().toString().replace(".job", "")))
                        .sorted(Comparator.comparingLong(Worker::jobOrder).thenComparing(p -> p.getFileName().toString()))
                        .limit(MAX_IN_FLIGHT * 2L).toList();
            }
            if (queue.isEmpty()) return;
            for (var file : queue) {
                if (inFlight.size() >= MAX_IN_FLIGHT) break;
                launchJob(server, file);
            }
        } catch (Exception error) {
            LabRuntime.LOG.error("DLOD_WORKER_TICK_FAILED", error);
        }
    }

    private static long jobOrder(Path path) {
        try { return Files.getLastModifiedTime(path).toMillis(); }
        catch (Exception e) { return Long.MAX_VALUE; }
    }

    private static void launchJob(MinecraftServer server, Path file) {
        String id = null;
        try {
            id = file.getFileName().toString().replace(".job", "");
            UUID.fromString(id);
            if (inFlight.containsKey(id)) return;
            Path output = mailbox.resolve(id + ".bin");
            if (Files.exists(output)) return;
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 256)
                throw new IllegalArgumentException("worker request size/type");
            String[] request = Files.readString(file).trim().split(",");
            if ((request.length == 6 || request.length == 7) && request[1].equals("sec") && request[0].equals(Protocol.PROFILE)) {
                launchSectionJob(server, file, output, id, request);
                return;
            }
            if ((request.length != 3 && request.length != 4) || !request[0].equals(Protocol.PROFILE))
                throw new IllegalArgumentException("worker profile/format");
            int x = Integer.parseInt(request[1]), z = Integer.parseInt(request[2]);
            String stage = request.length == 4 ? request[3] : "C";
            if (!stage.equals("S") && !stage.equals("C")) throw new IllegalArgumentException("worker stage");
            if (!Protocol.validCoordinates(x, z)) throw new IllegalArgumentException("worker coordinate bounds");
            if (generated + inFlight.size() >= MAX_CHUNKS)
                throw new IllegalStateException("worker session chunk budget exhausted");
            final String taskId = id;
            final ChunkPos chunkPos = new ChunkPos(x, z);
            final long started = System.nanoTime();
            var level = server.overworld();

            if (stage.equals("S")) {
                var rough = roughGenerator(level);
                if (rough != null) {
                    inFlight.put(taskId, new InFlightEntry(List.of(), 0, false));
                    launchRoughChunkJob(server, level, rough, taskId, file, output, x, z, started);
                    return;
                }
            }

            ChunkStatus status = stage.equals("S") ? ChunkStatus.SURFACE : TARGET_STATUS;
            byte quality = stage.equals("S") ? Protocol.STEP_SURFACE : Protocol.STEP_FEATURES;
            int distance = ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(status);
            var chunkSource = level.getChunkSource();
            inFlight.put(taskId, new InFlightEntry(List.of(chunkPos), distance, false));
            chunkSource.addRegionTicket(GEN_TICKET, chunkPos, distance, chunkPos);
            encodePool.execute(() -> chunkSource.getChunkFuture(x, z, status, true).whenCompleteAsync((res, err) -> {
                if (cancelled(taskId)) {
                    finishOnServer(server, taskId, file, false, true, null);
                    return;
                }
                ChunkAccess chunk = res != null ? res.orElse(null) : null;
                if (err != null || chunk == null) {
                    Throwable cause = err != null ? err : new IllegalStateException(res != null ? res.getError() : "chunk generation failed");
                    finishOnServer(server, taskId, file, true, false, cause);
                    return;
                }
                var wrapper = ServerLevelWrapper_neoforge.getWrapper(level);
                var wrapped = new ChunkWrapper_neoforge(chunk, wrapper);
                var nearby = new ArrayList<IChunkWrapper>(9);
                for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                    var neighbor = dx == 0 && dz == 0 ? chunk : chunkSource.getChunk(x + dx, z + dz, ChunkStatus.SURFACE, false);
                    if (neighbor != null) nearby.add(neighbor == chunk ? wrapped : new ChunkWrapper_neoforge(neighbor, wrapper));
                }
                int min = level.getMinBuildHeight(), height = level.getHeight();
                boolean hasSkyLight = level.dimensionType().hasSkyLight();
                encodePool.execute(() -> {
                    try {
                        byte[] bytes = DhImportData.encodeWrapped(wrapper, wrapped, nearby, min, height, hasSkyLight, quality, () -> cancelled(taskId));
                        if (bytes == null || cancelled(taskId)) {
                            server.execute(() -> finishOnServer(server, taskId, file, false, true, null));
                            return;
                        }
                        publishResult(output, file, taskId, bytes);
                        server.execute(() -> {
                            int genIndex = ++generated;
                            LabRuntime.LOG.info("DLOD_WORKER_DONE {},{} stage={} bytes={} ms={} heapMiB={} generated={}",
                                    x, z, stage, bytes.length, (System.nanoTime() - started) / 1_000_000,
                                    (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576, genIndex);
                            finishOnServer(server, taskId, file, false, false, null);
                        });
                    } catch (Throwable failure) {
                        server.execute(() -> finishOnServer(server, taskId, file, true, cancelled(taskId), failure));
                    }
                });
            }, server));
        } catch (Exception error) {
            LabRuntime.LOG.error("DLOD_WORKER_FAILED", error);
            if (id != null) {
                cleanupInFlightTickets(server, id);
                reportFailure(id, file);
            }
        }
    }

    private static void launchSectionJob(MinecraftServer server, Path file, Path output, String taskId, String[] request) {
        int off = request.length == 7 ? 1 : 0;
        String dimension = off == 1 ? request[2] : Protocol.DEFAULT_DIMENSION;
        byte detail = Byte.parseByte(request[2 + off]);
        int sx = Integer.parseInt(request[3 + off]), sz = Integer.parseInt(request[4 + off]);
        String stage = request[5 + off];
        if (!stage.equals("S") && !stage.equals("C")) throw new IllegalArgumentException("worker section stage");
        if (!Protocol.validSection(detail, sx, sz)) throw new IllegalArgumentException("worker section bounds");
        if (stage.equals("C") && detail != Protocol.MIN_SECTION_DETAIL)
            throw new IllegalArgumentException("FEATURES section only valid at detail 6");
        if (generated + inFlight.size() >= MAX_CHUNKS)
            throw new IllegalStateException("worker session budget exhausted");

        final long started = System.nanoTime();
        var level = findLevel(server, dimension);
        if (level == null) throw new IllegalArgumentException("unknown worker dimension " + dimension);

        if (stage.equals("S")) {
            var rough = roughGenerator(level);
            if (rough == null) throw new IllegalStateException("rough generator unavailable for section detail " + detail);
            inFlight.put(taskId, new InFlightEntry(List.of(), 0, false));
            encodePool.execute(() -> {
                try {
                    byte[] bytes = DhImportData.encodeRoughSectionPayload(level, rough, dimension, Protocol.PROFILE, detail, sx, sz, () -> cancelled(taskId));
                    if (bytes == null || cancelled(taskId)) {
                        server.execute(() -> finishOnServer(server, taskId, file, false, true, null));
                        return;
                    }
                    publishResult(output, file, taskId, bytes);
                    server.execute(() -> {
                        int genIndex = ++generated;
                        LabRuntime.LOG.info("DLOD_WORKER_DONE sec={}:{}:{},{} stage=S bytes={} ms={} heapMiB={} generated={}",
                                dimension, detail, sx, sz, bytes.length, (System.nanoTime() - started) / 1_000_000,
                                (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576, genIndex);
                        finishOnServer(server, taskId, file, false, false, null);
                    });
                } catch (Throwable failure) {
                    server.execute(() -> finishOnServer(server, taskId, file, true, cancelled(taskId), failure));
                }
            });
            return;
        }

        // Cap parallel 4x4 FEATURES sections (16 chunks each) so heap remains bounded alongside rough jobs.
        if (featureSectionsInFlight.size() >= MAX_FEATURE_SECTIONS) return;

        int distance = ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(TARGET_STATUS);
        var chunkSource = level.getChunkSource();
        var tickets = new ArrayList<ChunkPos>(16);
        int baseCx = sx * 4, baseCz = sz * 4;
        for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
            var cp = new ChunkPos(baseCx + ox, baseCz + oz);
            tickets.add(cp);
            chunkSource.addRegionTicket(GEN_TICKET, cp, distance, cp);
        }
        featureSectionsInFlight.add(taskId);
        inFlight.put(taskId, new InFlightEntry(tickets, distance, true));

        @SuppressWarnings("unchecked")
        CompletableFuture<ChunkResult<ChunkAccess>>[][] futures = new CompletableFuture[4][4];
        var all = new ArrayList<CompletableFuture<?>>(16);
        encodePool.execute(() -> {
            for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                var f = chunkSource.getChunkFuture(baseCx + ox, baseCz + oz, TARGET_STATUS, true);
                futures[ox][oz] = f;
                all.add(f);
            }
            CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).whenCompleteAsync((ignored, err) -> {
                if (cancelled(taskId)) {
                    finishOnServer(server, taskId, file, false, true, null);
                    return;
                }
                if (err != null) {
                    finishOnServer(server, taskId, file, true, false, err);
                    return;
                }
                try {
                    var wrapper = ServerLevelWrapper_neoforge.getWrapper(level);
                    ChunkWrapper_neoforge[][] grid = new ChunkWrapper_neoforge[4][4];
                    @SuppressWarnings("unchecked")
                    List<IChunkWrapper>[][] neighborLists = new List[4][4];
                    for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                        var res = futures[ox][oz].getNow(null);
                        ChunkAccess chunk = res != null ? res.orElse(null) : null;
                        if (chunk == null) {
                            throw new IllegalStateException(res != null ? res.getError() : "section chunk generation failed");
                        }
                        grid[ox][oz] = new ChunkWrapper_neoforge(chunk, wrapper);
                    }
                    for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
                        var wrapped = grid[ox][oz];
                        int cx = baseCx + ox, cz = baseCz + oz;
                        var nearby = new ArrayList<IChunkWrapper>(9);
                        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                            int nx = ox + dx, nz = oz + dz;
                            if (nx >= 0 && nx < 4 && nz >= 0 && nz < 4) {
                                nearby.add(grid[nx][nz]);
                            } else {
                                var neighbor = chunkSource.getChunk(cx + dx, cz + dz, ChunkStatus.SURFACE, false);
                                if (neighbor != null) nearby.add(new ChunkWrapper_neoforge(neighbor, wrapper));
                            }
                        }
                        neighborLists[ox][oz] = nearby;
                    }
                    int min = level.getMinBuildHeight(), height = level.getHeight();
                    boolean hasSkyLight = level.dimensionType().hasSkyLight();
                    encodePool.execute(() -> {
                        try {
                            byte[] bytes = DhImportData.encodeFeaturesSection(wrapper, dimension, Protocol.PROFILE, grid, neighborLists,
                                    sx, sz, min, height, hasSkyLight, () -> cancelled(taskId));
                            if (bytes == null || cancelled(taskId)) {
                                server.execute(() -> finishOnServer(server, taskId, file, false, true, null));
                                return;
                            }
                            publishResult(output, file, taskId, bytes);
                            server.execute(() -> {
                                int genIndex = ++generated;
                                LabRuntime.LOG.info("DLOD_WORKER_DONE sec=6:{},{} stage=C bytes={} ms={} heapMiB={} generated={}",
                                        sx, sz, bytes.length, (System.nanoTime() - started) / 1_000_000,
                                        (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576, genIndex);
                                finishOnServer(server, taskId, file, false, false, null);
                            });
                        } catch (Throwable failure) {
                            server.execute(() -> finishOnServer(server, taskId, file, true, cancelled(taskId), failure));
                        }
                    });
                } catch (Throwable gatheringError) {
                    finishOnServer(server, taskId, file, true, false, gatheringError);
                }
            }, server);
        });
    }

    private static ServerLevel findLevel(MinecraftServer server, String dimension) {
        for (var sl : server.getAllLevels()) {
            if (sl.dimension().location().toString().equals(dimension)) return sl;
        }
        return null;
    }

    private static void launchRoughChunkJob(MinecraftServer server, ServerLevel level, IRoughGenerator rough,
            String taskId, Path file, Path output, int x, int z, long started) {
        int sx = Math.floorDiv(x, 4), sz = Math.floorDiv(z, 4);
        long sectionKey = DhSectionPos.encode((byte) 6, sx, sz);
        int localIdx = Math.floorMod(x, 4) * 4 + Math.floorMod(z, 4);
        CompletableFuture<byte[][]> secFuture;
        boolean creator = false;
        synchronized (roughLock) {
            secFuture = roughSections.get(sectionKey);
            if (secFuture == null) {
                secFuture = new CompletableFuture<>();
                roughSections.put(sectionKey, secFuture);
                while (roughSections.size() > 256) roughSections.remove(roughSections.keySet().iterator().next());
                creator = true;
            }
        }
        final CompletableFuture<byte[][]> targetFuture = secFuture;
        if (creator) {
            encodePool.execute(() -> {
                try {
                    byte[][] encoded = DhImportData.encodeRoughSection(level, rough, sx, sz, () -> false);
                    targetFuture.complete(encoded);
                } catch (Throwable err) {
                    synchronized (roughLock) { roughSections.remove(sectionKey, targetFuture); }
                    targetFuture.completeExceptionally(err);
                }
            });
        }
        targetFuture.whenCompleteAsync((chunks, err) -> {
            try {
                if (cancelled(taskId)) {
                    server.execute(() -> finishOnServer(server, taskId, file, false, true, null));
                    return;
                }
                if (err != null || chunks == null || chunks[localIdx] == null) {
                    Throwable cause = err != null ? err : new IllegalStateException("rough surface returned null");
                    server.execute(() -> finishOnServer(server, taskId, file, true, false, cause));
                    return;
                }
                byte[] bytes = chunks[localIdx];
                publishResult(output, file, taskId, bytes);
                server.execute(() -> {
                    int genIndex = ++generated;
                    LabRuntime.LOG.info("DLOD_WORKER_DONE {},{} stage=S bytes={} ms={} heapMiB={} generated={}",
                            x, z, bytes.length, (System.nanoTime() - started) / 1_000_000,
                            (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576, genIndex);
                    finishOnServer(server, taskId, file, false, false, null);
                });
            } catch (Throwable failure) {
                server.execute(() -> finishOnServer(server, taskId, file, true, cancelled(taskId), failure));
            }
        }, encodePool);
    }

    private static void publishResult(Path output, Path file, String taskId, byte[] bytes) throws java.io.IOException {
        Path temp = mailbox.resolve(taskId + ".part");
        Files.write(temp, bytes, StandardOpenOption.CREATE_NEW);
        Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE);
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
    }

    private static void cleanupInFlightTickets(MinecraftServer server, String id) {
        var entry = inFlight.remove(id);
        if (entry != null) {
            if (entry.featureSection()) featureSectionsInFlight.remove(id);
            if (!entry.tickets().isEmpty()) {
                var chunkSource = server.overworld().getChunkSource();
                for (var cp : entry.tickets()) {
                    chunkSource.removeRegionTicket(GEN_TICKET, cp, entry.ticketDistance(), cp);
                }
            }
        }
    }

    private static void finishOnServer(MinecraftServer server, String id, Path file,
            boolean failed, boolean wasCancelled, Throwable error) {
        cleanupInFlightTickets(server, id);
        if (wasCancelled || cancelled(id)) {
            try { cleanupCancelled(id); }
            catch (Exception cleanupErr) { LabRuntime.LOG.error("DLOD_WORKER_CLEANUP_FAILED", cleanupErr); }
            return;
        }
        if (failed) {
            LabRuntime.LOG.error("DLOD_WORKER_FAILED", error);
            reportFailure(id, file);
        }
    }

    private static void reportFailure(String id, Path file) {
        try {
            if (cancelled(id)) { cleanupCancelled(id); return; }
            Path failed = mailbox.resolve(id + ".error");
            if (!Files.exists(failed)) Files.writeString(failed, "worker-generation-failed", StandardOpenOption.CREATE_NEW);
            if (file != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file);
        } catch (Exception reporting) { LabRuntime.LOG.error("DLOD_WORKER_REPORT_FAILED", reporting); }
    }

    private static boolean cancelled(String id) { return Files.isRegularFile(mailbox.resolve(id + ".cancel"), LinkOption.NOFOLLOW_LINKS); }

    private static void cleanupCancelled(String id) throws java.io.IOException {
        UUID.fromString(id);
        for (String suffix : List.of(".job", ".bin", ".part", ".error", ".cancel")) {
            Path path = mailbox.resolve(id + suffix);
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Files.delete(path);
        }
    }
}
