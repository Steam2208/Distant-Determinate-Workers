package local.distributedlod;

import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ServerLevelWrapper_neoforge;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.neoforge.network.PacketDistributor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Dynamic coordinator: per-dimension conductor and bounded section DB without server chunk generation. */
final class DynamicCoordinator {
    private final int radius;
    private final int featuresRadius;
    private final int cacheEntries;
    private final long cacheBytes;
    private final int workerWindow;
    private final int importWindow;
    private final boolean labMode;
    private final Path directory;

    enum WorkerPlan {
        NONE(false, false), SURFACE(true, false), CHUNKS(false, true), BOTH(true, true);
        final boolean surface, chunks;
        WorkerPlan(boolean surface, boolean chunks) { this.surface = surface; this.chunks = chunks; }
        boolean accepts(byte step) { return step == Protocol.STEP_SURFACE ? surface : chunks; }
        static WorkerPlan parse(String wireRole) {
            return switch (wireRole) {
                case "viewer" -> NONE;
                case "worker:surface" -> SURFACE;
                case "worker:chunks" -> CHUNKS;
                case "worker", "worker:both" -> BOTH;
                default -> null;
            };
        }
    }

    private record Lease(UUID token, UUID owner, SectionPlanner.Task task, long deadline) {}
    private record ZoomTarget(DynamicPlanner.Focus focus, long expiresAt) {}
    private record ScanMemo(int cx, int cz, long revision, long cooldownUntil) {}

    private final class DimState {
        final String dimension;
        final String profile;
        final byte[] manifestBytes;
        final SectionPlanner planner;
        final SectionStore store;
        final Path modifiedFile;
        final LinkedHashSet<DynamicPlanner.Pos> modifiedChunks = new LinkedHashSet<>();
        final Map<UUID, WorkerPlan> workerPlans = new HashMap<>();
        final Map<UUID, ZoomTarget> zoomTargets = new HashMap<>();
        final Map<UUID, SectionDeliveryState> deliveries = new HashMap<>();
        final Map<UUID, ScanMemo> scanMemos = new HashMap<>();
        final Map<UUID, Lease> activeLeases = new LinkedHashMap<>();
        final Set<SectionStore.Key> activeKeys = new HashSet<>();
        final LinkedHashSet<SectionStore.Key> dirtyRealSections = new LinkedHashSet<>();
        final Set<SectionStore.Key> bakingRealSections = new HashSet<>();
        List<DynamicPlanner.Focus> lastFoci = List.of();
        List<DynamicPlanner.Focus> lastZoomFoci = List.of();
        int cycles, cursor, workerCursor, accepted, acceptedSurface, acceptedChunks;
        long storeRevision;

        DimState(String dimension, String profile, byte[] manifestBytes) {
            this.dimension = dimension;
            this.profile = profile;
            this.manifestBytes = manifestBytes;
            this.planner = new SectionPlanner(dimension, radius, featuresRadius, 4096, 60000);
            this.modifiedFile = directory.resolve("modified-" + profile + ".txt");
            try {
                this.store = new SectionStore(directory, profile, cacheEntries, cacheBytes);
                if (Files.isRegularFile(modifiedFile, LinkOption.NOFOLLOW_LINKS)) {
                    for (String line : Files.readAllLines(modifiedFile)) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) continue;
                        String[] parts = trimmed.split(",");
                        if (parts.length != 2) continue;
                        var pos = new DynamicPlanner.Pos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                        if (DynamicPlanner.valid(pos.x(), pos.z())) {
                            modifiedChunks.add(pos);
                        }
                    }
                }
            } catch (Exception error) {
                throw new IllegalStateException("Cannot open bounded section cache for " + dimension, error);
            }
            LabRuntime.LOG.info("DLOD_DYNAMIC_DIM_READY dim={} profile={} restored={} modified={}",
                    dimension, profile, store.size(), modifiedChunks.size());
        }
    }

    private final Map<String, DimState> dims = new LinkedHashMap<>();
    private final Map<UUID, String> playerDims = new HashMap<>();
    private final Map<UUID, Long> lastHelloSentAt = new HashMap<>();
    private final ExecutorService realBakePool = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "dlod-real-section-bake");
        t.setDaemon(true);
        return t;
    });
    private int totalCycles;

    DynamicCoordinator(Path directory) {
        this(directory, true);
    }

    DynamicCoordinator(Path directory, boolean labMode) {
        this.directory = directory;
        this.labMode = labMode;
        this.radius = DlodConfig.radiusChunks(labMode ? 20 : 512);
        this.featuresRadius = DlodConfig.featuresRadiusChunks();
        this.cacheEntries = DlodConfig.maxCachedSections();
        this.cacheBytes = DlodConfig.maxCacheBytes();
        this.workerWindow = DlodConfig.workerWindow();
        this.importWindow = DlodConfig.importWindow();
    }

    static long now() { return System.nanoTime() / 1_000_000; }

    private DimState getOrCreateDim(ServerLevel level) {
        String dimId = level.dimension().location().toString();
        return dims.computeIfAbsent(dimId, id -> {
            String manifest = labMode
                    ? Protocol.MANIFEST
                    : Protocol.manifestFor(level.getSeed(), id, level.getMinBuildHeight(), level.getHeight(),
                            level.getChunkSource().getGenerator().getClass().getSimpleName());
            byte[] manifestBytes = labMode ? manifest.getBytes(StandardCharsets.UTF_8) : WorldGenBundle.pack(level);
            String profile = labMode ? Protocol.PROFILE : Protocol.digest(manifest.getBytes(StandardCharsets.UTF_8));
            return new DimState(id, profile, manifestBytes);
        });
    }

    void start(MinecraftServer server) {
        if (server != null) {
            for (var level : server.getAllLevels()) {
                getOrCreateDim(level);
            }
        }
        LabRuntime.LOG.info("DLOD_DYNAMIC_STARTED mode={} radiusChunks={} featuresRadius={} cacheEntries={} cacheBytes={} dims={}",
                labMode ? "lab" : "production", radius, featuresRadius, cacheEntries, cacheBytes, dims.size());
    }

    void close() {
        realBakePool.shutdown();
        for (var dim : dims.values()) {
            dim.store.close();
        }
    }

    void sendHello(ServerPlayer player) {
        var level = player.serverLevel();
        var dim = getOrCreateDim(level);
        UUID id = player.getUUID();
        String prevDimId = playerDims.put(id, dim.dimension);
        if (prevDimId != null && !prevDimId.equals(dim.dimension)) {
            var prev = dims.get(prevDimId);
            if (prev != null) removePlayerFromDim(player.getServer(), prev, id, "dimension-change");
        }
        LabRuntime.ready.remove(id);
        lastHelloSentAt.put(id, now());
        String helloTag = "dynamic:" + radius + "|" + dim.dimension;
        send(player, dim.profile, LabRuntime.HELLO, new UUID(0, 0), helloTag, dim.manifestBytes);
    }

    void logout(ServerPlayer player) {
        UUID id = player.getUUID();
        lastHelloSentAt.remove(id);
        String dimId = playerDims.remove(id);
        if (dimId != null) {
            var dim = dims.get(dimId);
            if (dim != null) removePlayerFromDim(player.getServer(), dim, id, "disconnect");
        }
    }

    private void removePlayerFromDim(MinecraftServer server, DimState dim, UUID playerId, String reason) {
        dim.workerPlans.remove(playerId);
        dim.zoomTargets.remove(playerId);
        dim.deliveries.remove(playerId);
        dim.scanMemos.remove(playerId);
        for (var lease : List.copyOf(dim.activeLeases.values())) {
            if (lease.owner.equals(playerId)) cancelLease(server, dim, lease, false, reason);
        }
    }

    void markModified(MinecraftServer server, ServerLevel level, int cx, int cz) {
        if (!DynamicPlanner.valid(cx, cz)) return;
        var dim = dims.get(level.dimension().location().toString());
        if (dim == null) return;
        var pos = new DynamicPlanner.Pos(cx, cz);
        boolean added = dim.modifiedChunks.add(pos);
        while (dim.modifiedChunks.size() > 65536) dim.modifiedChunks.remove(dim.modifiedChunks.iterator().next());
        if (added) {
            try {
                Files.createDirectories(dim.modifiedFile.getParent());
                Files.writeString(dim.modifiedFile, cx + "," + cz + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException error) { LabRuntime.LOG.warn("DLOD_MODIFIED_PERSIST_FAILED {},{}", cx, cz, error); }
        }
        var fineKey = new SectionStore.Key(dim.dimension, (byte) 6, Math.floorDiv(cx, 4), Math.floorDiv(cz, 4));
        if (!labMode) dim.dirtyRealSections.add(fineKey);
    }

    void tick(MinecraftServer server) {
        long time = now();
        totalCycles++;
        for (var level : server.getAllLevels()) {
            var dim = dims.get(level.dimension().location().toString());
            if (dim == null) continue;
            tickDim(server, level, dim, time);
        }
    }

    private void tickDim(MinecraftServer server, ServerLevel level, DimState dim, long time) {
        dim.cycles++;
        for (var p : level.players()) {
            String knownDim = playerDims.get(p.getUUID());
            if (!dim.dimension.equals(knownDim) && time - lastHelloSentAt.getOrDefault(p.getUUID(), 0L) >= 2000L) {
                LabRuntime.LOG.info("DLOD_DIM_MISMATCH_HELLO player={} oldDim={} newDim={}",
                        p.getScoreboardName(), knownDim, dim.dimension);
                sendHello(p);
            }
        }
        var players = level.players().stream()
                .filter(p -> LabRuntime.ready.containsKey(p.getUUID())
                        && dim.dimension.equals(playerDims.get(p.getUUID())))
                .toList();
        var foci = players.stream().map(p -> new DynamicPlanner.Focus(p.chunkPosition().x, p.chunkPosition().z)).toList();
        dim.zoomTargets.values().removeIf(z -> z.expiresAt <= time);
        var zoomFoci = dim.zoomTargets.values().stream().map(ZoomTarget::focus).distinct().toList();
        if (!foci.equals(dim.lastFoci) || !zoomFoci.equals(dim.lastZoomFoci) || dim.cycles % 40 == 1) {
            dim.planner.refresh(foci, zoomFoci, dim.store, dim.modifiedChunks, time);
            dim.lastFoci = foci;
            dim.lastZoomFoci = zoomFoci;
        }
        for (var lease : List.copyOf(dim.activeLeases.values())) {
            if (!dim.planner.wanted(lease.task.key(), lease.task.step())
                    || !LabRuntime.ready.containsKey(lease.owner) || time >= lease.deadline) {
                cancelLease(server, dim, lease, time >= lease.deadline, "moved-disconnected-or-expired");
            }
        }
        if ((dim.cycles & 1) == 0) pump(dim, players, time);
        if (!labMode && dim.cycles % 20 == 0 && !dim.dirtyRealSections.isEmpty() && dim.bakingRealSections.isEmpty()) {
            tryBakeDirtyRealSection(server, level, dim);
        }
        if (totalCycles % 200 == 0 && (!players.isEmpty() || !dim.activeLeases.isEmpty())) {
            LabRuntime.LOG.info("DLOD_DYNAMIC_STATUS dim={} clients={} pending={} active={} accepted={} surface={} features={} cached={} bytes={} ramBytes={}",
                    dim.dimension, players.size(), dim.planner.pendingCount(), dim.activeLeases.size(),
                    dim.accepted, dim.acceptedSurface, dim.acceptedChunks,
                    dim.store.size(), dim.store.bytes(), dim.store.memoryBytes());
        }
        if (players.isEmpty()) return;
        var workers = players.stream().filter(p -> Boolean.TRUE.equals(LabRuntime.ready.get(p.getUUID()))).toList();
        if (!workers.isEmpty()) dispatchNext(server, dim, workers, time);
    }

    private void tryBakeDirtyRealSection(MinecraftServer server, ServerLevel level, DimState dim) {
        if (dim.dirtyRealSections.isEmpty()) return;
        var chunkSource = level.getChunkSource();
        var wrapper = ServerLevelWrapper_neoforge.getWrapper(level);
        SectionStore.Key readyKey = null;
        ChunkWrapper_neoforge[][] grid = null;
        for (var candidate : dim.dirtyRealSections) {
            if (dim.bakingRealSections.contains(candidate)) continue;
            int baseCx = candidate.sx() * 4, baseCz = candidate.sz() * 4;
            var candidateGrid = new ChunkWrapper_neoforge[4][4];
            boolean allFull = true;
            for (int ox = 0; ox < 4 && allFull; ox++) for (int oz = 0; oz < 4; oz++) {
                var chunk = chunkSource.getChunk(baseCx + ox, baseCz + oz, ChunkStatus.FULL, false);
                if (chunk == null) { allFull = false; break; }
                candidateGrid[ox][oz] = new ChunkWrapper_neoforge(chunk, wrapper);
            }
            if (allFull) {
                readyKey = candidate;
                grid = candidateGrid;
                break;
            }
        }
        if (readyKey == null) return;
        dim.dirtyRealSections.remove(readyKey);
        final var fineKey = readyKey;
        final var finalGrid = grid;
        int baseCx = fineKey.sx() * 4, baseCz = fineKey.sz() * 4;
        @SuppressWarnings("unchecked")
        List<IChunkWrapper>[][] neighbors = new List[4][4];
        for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
            var near = new ArrayList<IChunkWrapper>(9);
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                int nx = ox + dx, nz = oz + dz;
                if (nx >= 0 && nx < 4 && nz >= 0 && nz < 4) near.add(grid[nx][nz]);
                else {
                    var n = chunkSource.getChunk(baseCx + ox + dx, baseCz + oz + dz, ChunkStatus.SURFACE, false);
                    if (n != null) near.add(new ChunkWrapper_neoforge(n, wrapper));
                }
            }
            neighbors[ox][oz] = near;
        }
        int min = level.getMinBuildHeight(), height = level.getHeight();
        boolean sky = level.dimensionType().hasSkyLight();
        dim.bakingRealSections.add(fineKey);
        realBakePool.execute(() -> {
            try {
                byte[] data = DhImportData.encodeFeaturesSection(wrapper, dim.dimension, dim.profile,
                        finalGrid, neighbors, fineKey.sx(), fineKey.sz(), min, height, sky, () -> false);
                server.execute(() -> {
                    dim.bakingRealSections.remove(fineKey);
                    if (data == null) return;
                    try {
                        dim.store.remove(fineKey);
                        dim.store.put(fineKey, data);
                        dim.storeRevision++;
                        for (var state : dim.deliveries.values()) state.invalidate(fineKey);
                        LabRuntime.LOG.info("DLOD_REAL_SECTION_SYNCED dim={} sec=6:{},{} bytes={}",
                                dim.dimension, fineKey.sx(), fineKey.sz(), data.length);
                    } catch (IOException failure) {
                        LabRuntime.LOG.warn("DLOD_REAL_SECTION_COMMIT_FAILED dim={} sec=6:{},{}",
                                dim.dimension, fineKey.sx(), fineKey.sz(), failure);
                    }
                });
            } catch (Throwable failure) {
                server.execute(() -> dim.bakingRealSections.remove(fineKey));
                LabRuntime.LOG.warn("DLOD_REAL_SECTION_BAKE_FAILED dim={} sec=6:{},{}",
                        dim.dimension, fineKey.sx(), fineKey.sz(), failure);
            }
        });
    }

    private int leasesFor(DimState dim, UUID owner) {
        int count = 0;
        for (var lease : dim.activeLeases.values()) if (lease.owner.equals(owner)) count++;
        return count;
    }

    private boolean reserveCapacity(DimState dim, SectionStore.Key key) {
        int extraEntries = dim.store.contains(key) ? 0 : 1;
        int projected = dim.store.size() + dim.activeLeases.size() + extraEntries;
        long projectedBytes = dim.store.bytes() + (long) dim.activeLeases.size() * Protocol.MAX_COMPRESSED;
        return projected <= cacheEntries && projectedBytes + Protocol.MAX_COMPRESSED <= cacheBytes;
    }

    private void dispatchNext(MinecraftServer server, DimState dim, List<ServerPlayer> workers, long time) {
        int count = workers.size();
        int start = Math.floorMod(dim.workerCursor++, count);
        for (int wi = 0; wi < count; wi++) {
            var owner = workers.get((start + wi) % count);
            if (!LabRuntime.ready.containsKey(owner.getUUID()) || server.getPlayerList().getPlayer(owner.getUUID()) != owner) continue;
            var plan = dim.workerPlans.getOrDefault(owner.getUUID(), WorkerPlan.NONE);
            if (!plan.surface && !plan.chunks) continue;
            int inFlight = leasesFor(dim, owner.getUUID());
            while (inFlight < workerWindow) {
                var task = dim.planner.next(t -> plan.accepts(t.step()) && !dim.activeKeys.contains(t.key()), time);
                if (task == null) break;
                if (dim.store.step(task.key()) >= task.step()) {
                    dim.planner.complete(task);
                    continue;
                }
                if (!reserveCapacity(dim, task.key())) {
                    dim.planner.release(task);
                    if (dim.cycles % 300 == 0) LabRuntime.LOG.warn("DLOD_BUDGET_PAUSED dim={} cache limit reached", dim.dimension);
                    return;
                }
                var lease = new Lease(UUID.randomUUID(), owner.getUUID(), task, time + 180000);
                dim.activeLeases.put(lease.token(), lease);
                dim.activeKeys.add(task.key());
                inFlight++;
                String stageCode = task.step() == Protocol.STEP_SURFACE ? "S" : "C";
                String spec = "sec:" + dim.dimension + "," + task.key().detail() + "," + task.key().sx() + "," + task.key().sz() + "," + stageCode;
                send(owner, dim.profile, LabRuntime.TASK, lease.token(), spec, new byte[0]);
                LabRuntime.LOG.info("DLOD_TASK {} {},{} dim={} sec={}:{},{} stage={} owner={} mode=dynamic",
                        lease.token(), task.key().centerChunkX(), task.key().centerChunkZ(),
                        dim.dimension, task.key().detail(), task.key().sx(), task.key().sz(), stageCode, owner.getGameProfile().getName());
            }
        }
    }

    void receive(LabRuntime.Wire wire, ServerPlayer player) {
        String dimId = playerDims.get(player.getUUID());
        if (dimId == null) return;
        var dim = dims.get(dimId);
        if (dim == null || !dim.profile.equals(wire.profile())) return;

        if (wire.kind() == LabRuntime.READY) {
            if (!LabRuntime.ready.containsKey(player.getUUID()) && LabRuntime.ready.size() >= 64) return;
            WorkerPlan plan = WorkerPlan.parse(wire.checksum());
            if (plan == null) return;
            dim.workerPlans.put(player.getUUID(), plan);
            boolean isWorker = plan != WorkerPlan.NONE;
            Boolean previous = LabRuntime.ready.put(player.getUUID(), isWorker);
            dim.deliveries.computeIfAbsent(player.getUUID(), id -> new SectionDeliveryState(Math.min(262_144, cacheEntries * 2), importWindow));
            for (var lease : List.copyOf(dim.activeLeases.values())) {
                if (lease.owner.equals(player.getUUID()) && !plan.accepts(lease.task.step())) {
                    cancelLease(player.getServer(), dim, lease, false, "opted-out");
                }
            }
            LabRuntime.LOG.info(previous == null ? "DLOD_READY {} {}" : "DLOD_ROLE_UPDATED {} {}",
                    player.getGameProfile().getName(), wire.checksum());
            return;
        }
        if (wire.kind() == LabRuntime.ACK) {
            var state = dim.deliveries.get(player.getUUID());
            if (state != null && state.acknowledge(wire.token(), wire.checksum())) {
                LabRuntime.LOG.info("DLOD_CLIENT_ACK {} {}", player.getGameProfile().getName(), wire.checksum());
            }
            return;
        }
        if (wire.kind() == LabRuntime.ZOOM) {
            if ("clear".equals(wire.checksum())) {
                dim.zoomTargets.remove(player.getUUID());
                return;
            }
            String[] parts = wire.checksum().split(",");
            if (parts.length != 2) return;
            try {
                int cx = Integer.parseInt(parts[0]), cz = Integer.parseInt(parts[1]);
                var pc = player.chunkPosition();
                if (DynamicPlanner.valid(cx, cz)
                        && Math.abs((long) cx - pc.x) <= radius && Math.abs((long) cz - pc.z) <= radius) {
                    dim.zoomTargets.put(player.getUUID(), new ZoomTarget(new DynamicPlanner.Focus(cx, cz), now() + 4000));
                }
            } catch (NumberFormatException ignored) {}
            return;
        }
        var lease = dim.activeLeases.get(wire.token());
        if (lease == null || !lease.owner.equals(player.getUUID())) return;
        if (wire.kind() == LabRuntime.FAIL) {
            dim.activeLeases.remove(lease.token());
            dim.activeKeys.remove(lease.task.key());
            var k = lease.task.key();
            LabRuntime.LOG.warn("DLOD_WORKER_REPORTED_FAILURE dim={} sec={}:{},{} stage={} {}",
                    dim.dimension, k.detail(), k.sx(), k.sz(), lease.task.step() == Protocol.STEP_SURFACE ? "S" : "C", wire.checksum());
            dim.planner.defer(lease.task, now());
            return;
        }
        if (wire.kind() != LabRuntime.RESULT) return;
        dim.activeLeases.remove(lease.token());
        dim.activeKeys.remove(lease.task.key());
        try {
            var key = lease.task.key();
            if (now() >= lease.deadline || !dim.planner.wanted(key, lease.task.step())) {
                cancelLeaseResult(dim, lease);
                return;
            }
            if (!Protocol.digest(wire.data()).equals(wire.checksum())) throw new IllegalArgumentException("checksum");
            var section = Protocol.decodeSection(wire.data(), dim.profile);
            var level = player.serverLevel();
            if (!section.dimension().equals(dim.dimension) || section.sectionDetail() != key.detail()
                    || section.sx() != key.sx() || section.sz() != key.sz()
                    || section.quality() != lease.task.step()
                    || section.minY() != level.getMinBuildHeight()
                    || section.height() != level.getHeight()) {
                throw new IllegalArgumentException("section metadata/step mismatch");
            }
            try {
                dim.store.putValidated(key, section, wire.data(), wire.checksum());
                dim.storeRevision++;
                dim.planner.complete(lease.task);
                if (section.quality() == Protocol.STEP_SURFACE) dim.acceptedSurface++;
                else dim.acceptedChunks++;
                dim.accepted++;
                LabRuntime.LOG.info("DLOD_ACCEPTED {},{} dim={} sec={}:{},{} stage={} bytes={} mode=dynamic cached={}",
                        key.centerChunkX(), key.centerChunkZ(), dim.dimension, key.detail(), key.sx(), key.sz(),
                        section.quality() == Protocol.STEP_SURFACE ? "S" : "C", wire.data().length, dim.store.size());
            } catch (Exception failure) {
                dim.planner.defer(lease.task, now());
                LabRuntime.LOG.error("DLOD_COMMIT_FAILED", failure);
            }
        } catch (Exception error) {
            dim.planner.defer(lease.task, now());
            LabRuntime.LOG.warn("DLOD_REJECTED {}", error.toString());
        }
    }

    private void cancelLeaseResult(DimState dim, Lease lease) {
        dim.planner.defer(lease.task, now());
        var k = lease.task.key();
        LabRuntime.LOG.info("DLOD_CANCEL {} dim={} sec={}:{},{} reason=late-or-obsolete-result", lease.token(), dim.dimension, k.detail(), k.sx(), k.sz());
    }

    private void cancelLease(MinecraftServer server, DimState dim, Lease lease, boolean cooldown, String reason) {
        if (dim.activeLeases.remove(lease.token()) == null) return;
        dim.activeKeys.remove(lease.task.key());
        if (cooldown) dim.planner.defer(lease.task, now()); else dim.planner.release(lease.task);
        var player = server.getPlayerList().getPlayer(lease.owner);
        if (player != null) send(player, dim.profile, LabRuntime.CANCEL, lease.token(), "", new byte[0]);
        var k = lease.task.key();
        LabRuntime.LOG.info("DLOD_CANCEL {} dim={} sec={}:{},{} reason={}", lease.token(), dim.dimension, k.detail(), k.sx(), k.sz(), reason);
    }

    private boolean inRange(ServerPlayer player, DimState dim, SectionStore.Key key) {
        if (!player.serverLevel().dimension().location().toString().equals(dim.dimension)) return false;
        var center = player.chunkPosition();
        return inRange(center.x, center.z, key, radius);
    }

    private static boolean inRange(int focusX, int focusZ, SectionStore.Key key, int radius) {
        int shift = key.detail() - 4;
        long size = 1L << shift;
        long minX = (long) key.sx() << shift, maxX = minX + size - 1;
        long minZ = (long) key.sz() << shift, maxZ = minZ + size - 1;
        long dx = focusX < minX ? minX - focusX : (focusX > maxX ? focusX - maxX : 0);
        long dz = focusZ < minZ ? minZ - focusZ : (focusZ > maxZ ? focusZ - maxZ : 0);
        return dx <= radius && dz <= radius;
    }

    private static int deliveryTier(SectionStore.Key k, SectionDeliveryState state, int cx, int cz) {
        if (!state.isUnseen(k)) return 3;
        if (k.detail() >= 7) return 1;
        long dx = (long) k.centerChunkX() - cx, dz = (long) k.centerChunkZ() - cz;
        return (dx * dx + dz * dz <= 32L * 32L) ? 0 : 2;
    }

    private List<SectionStore.Key> nearestBatchFor(ServerPlayer player, DimState dim, SectionDeliveryState state, long time, int limit) {
        if (limit <= 0 || !player.serverLevel().dimension().location().toString().equals(dim.dimension)) return List.of();
        var center = player.chunkPosition();
        int cx = center.x, cz = center.z;
        Comparator<SectionStore.Key> order = Comparator
                .<SectionStore.Key>comparingInt(k -> deliveryTier(k, state, cx, cz))
                .thenComparingInt(SectionStore.Key::detail)
                .thenComparingLong(k -> {
                    long dx = (long) k.centerChunkX() - cx, dz = (long) k.centerChunkZ() - cz;
                    return dx * dx + dz * dz;
                })
                .thenComparingInt(SectionStore.Key::sx)
                .thenComparingInt(SectionStore.Key::sz);
        var best = new PriorityQueue<SectionStore.Key>(limit + 1, order.reversed());
        for (var k : dim.store.keys()) {
            byte step = dim.store.step(k);
            if (step < 0 || !inRange(cx, cz, k, radius) || !state.eligible(k, step, time)) continue;
            best.offer(k);
            if (best.size() > limit) best.poll();
        }
        if (best.isEmpty()) return List.of();
        var sorted = new ArrayList<>(best);
        sorted.sort(order);
        return sorted;
    }

    private void pump(DimState dim, List<ServerPlayer> players, long time) {
        if (players.isEmpty()) return;
        int total = players.size();
        int start = Math.floorMod(dim.cursor++, total);
        for (int count = 0; count < total; count++) {
            var player = players.get((start + count) % total);
            var state = dim.deliveries.get(player.getUUID());
            if (state == null) continue;
            state.cancelOutOfRange(k -> inRange(player, dim, k));
            int sent = 0;
            while (sent < 12) {
                var retry = state.retry(time);
                if (retry == null) break;
                var key = retry.key();
                try {
                    byte[] data = dim.store.get(key);
                    if (data == null) { state.skip(key); continue; }
                    String digest = dim.store.digest(key);
                    send(player, dim.profile, LabRuntime.IMPORT, retry.token(), digest, data);
                    sent++;
                } catch (Exception failure) { state.skip(key); LabRuntime.LOG.error("DLOD_CACHE_DELIVERY_FAILED", failure); }
            }
            int remainingSlots = Math.min(12 - sent, importWindow - state.inFlightCount());
            if (remainingSlots <= 0 || !state.hasSlot()) continue;
            var center = player.chunkPosition();
            var memo = dim.scanMemos.get(player.getUUID());
            if (memo != null && memo.cx == center.x && memo.cz == center.z
                    && memo.revision == dim.storeRevision && time < memo.cooldownUntil) {
                continue;
            }
            var batch = nearestBatchFor(player, dim, state, time, remainingSlots);
            if (batch.isEmpty()) {
                dim.scanMemos.put(player.getUUID(), new ScanMemo(center.x, center.z, dim.storeRevision, time + 2000L));
                continue;
            }
            dim.scanMemos.remove(player.getUUID());
            for (var key : batch) {
                if (!state.hasSlot()) break;
                try {
                    byte[] data = dim.store.get(key);
                    if (data == null) { state.skip(key); continue; }
                    byte step = dim.store.step(key);
                    var delivery = state.begin(key, step, time);
                    String digest = dim.store.digest(key);
                    send(player, dim.profile, LabRuntime.IMPORT, delivery.token(), digest, data);
                } catch (Exception failure) { state.skip(key); LabRuntime.LOG.error("DLOD_CACHE_DELIVERY_FAILED", failure); }
            }
        }
    }

    private static void send(ServerPlayer player, String profile, int kind, UUID token, String checksum, byte[] data) {
        PacketDistributor.sendToPlayer(player, LabRuntime.message(kind, token, profile, checksum, data));
    }
}
