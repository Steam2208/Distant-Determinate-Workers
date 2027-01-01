package local.distributedlod;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Dynamic lab coordinator: pure conductor and bounded LOD DB scheduling native DH sections (detail 10..6). */
final class DynamicCoordinator {
    private static final int RADIUS = Integer.getInteger("dlod.radiusChunks", 20);
    private static final int FEATURES_RADIUS = Integer.getInteger("dlod.featuresRadiusChunks", 24);
    private static final int CACHE_ENTRIES = Integer.getInteger("dlod.maxCachedChunks", 8192);
    private static final long CACHE_BYTES = Long.getLong("dlod.maxCacheBytes", 256L * 1024 * 1024);
    private static final int WORKER_WINDOW = Math.max(1, Math.min(48, Integer.getInteger("dlod.workerWindow", 24)));
    private static final int IMPORT_WINDOW = Math.max(1, Math.min(128, Integer.getInteger("dlod.importWindow", 64)));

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

    private final SectionPlanner planner = new SectionPlanner(RADIUS, FEATURES_RADIUS, 4096, 60000);
    private final Map<UUID, WorkerPlan> workerPlans = new HashMap<>();
    private final Map<UUID, SectionDeliveryState> deliveries = new HashMap<>();
    private final LinkedHashSet<DynamicPlanner.Pos> modifiedChunks = new LinkedHashSet<>();
    private final Map<UUID, Lease> activeLeases = new LinkedHashMap<>();
    private final Set<SectionStore.Key> activeKeys = new HashSet<>();
    private final Path directory;
    private final Path modifiedFile;
    private SectionStore store;
    private List<DynamicPlanner.Focus> lastFoci = List.of();
    private int cycles, cursor, workerCursor, accepted, acceptedSurface, acceptedChunks;

    private record Lease(UUID token, UUID owner, SectionPlanner.Task task, long deadline) {}

    DynamicCoordinator(Path directory) {
        this.directory = directory;
        this.modifiedFile = directory.resolve("profile-" + Protocol.PROFILE + "-modified.txt");
    }

    static long now() { return System.nanoTime() / 1_000_000; }
    String hello() { return "dynamic:" + RADIUS; }

    void start() {
        try {
            store = new SectionStore(directory, CACHE_ENTRIES, CACHE_BYTES);
            if (Files.isRegularFile(modifiedFile, LinkOption.NOFOLLOW_LINKS)) {
                for (String line : Files.readAllLines(modifiedFile)) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    String[] parts = trimmed.split(",");
                    if (parts.length != 2) continue;
                    var pos = new DynamicPlanner.Pos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                    if (DynamicPlanner.valid(pos.x(), pos.z())) {
                        modifiedChunks.add(pos);
                        store.remove(new SectionStore.Key((byte) 6, Math.floorDiv(pos.x(), 4), Math.floorDiv(pos.z(), 4)));
                    }
                }
            }
        } catch (Exception error) {
            throw new IllegalStateException("Cannot open bounded section cache", error);
        }
        LabRuntime.LOG.info("DLOD_DYNAMIC_STARTED radiusChunks={} featuresRadius={} cacheEntries={} cacheBytes={} restored={} modified={}",
                RADIUS, FEATURES_RADIUS, CACHE_ENTRIES, CACHE_BYTES, store.size(), modifiedChunks.size());
    }

    void logout(ServerPlayer player) {
        workerPlans.remove(player.getUUID());
        deliveries.remove(player.getUUID());
        for (var lease : List.copyOf(activeLeases.values())) {
            if (lease.owner.equals(player.getUUID())) cancelLease(player.getServer(), lease, false, "disconnect");
        }
    }

    void markModified(MinecraftServer server, int cx, int cz) {
        if (!DynamicPlanner.valid(cx, cz)) return;
        var pos = new DynamicPlanner.Pos(cx, cz);
        boolean added = modifiedChunks.add(pos);
        while (modifiedChunks.size() > 65536) modifiedChunks.remove(modifiedChunks.iterator().next());
        if (added) {
            try {
                Files.createDirectories(modifiedFile.getParent());
                Files.writeString(modifiedFile, cx + "," + cz + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException error) { LabRuntime.LOG.warn("DLOD_MODIFIED_PERSIST_FAILED {},{}", cx, cz, error); }
        }
        var fineKey = new SectionStore.Key((byte) 6, Math.floorDiv(cx, 4), Math.floorDiv(cz, 4));
        if (store != null) {
            try {
                if (store.remove(fineKey)) LabRuntime.LOG.info("DLOD_CACHE_INVALIDATED sec=6:{},{}", fineKey.sx(), fineKey.sz());
            } catch (IOException error) { LabRuntime.LOG.warn("DLOD_CACHE_INVALIDATE_FAILED {},{}", cx, cz, error); }
        }
        planner.complete(new SectionPlanner.Task(fineKey, Protocol.STEP_SURFACE));
        planner.complete(new SectionPlanner.Task(fineKey, Protocol.STEP_FEATURES));
        for (var state : deliveries.values()) state.skip(fineKey);
        if (activeKeys.contains(fineKey)) {
            for (var lease : List.copyOf(activeLeases.values())) {
                if (lease.task.key().equals(fineKey)) cancelLease(server, lease, false, "modified");
            }
        }
    }

    void tick(MinecraftServer server) {
        long time = now();
        cycles++;
        var players = server.getPlayerList().getPlayers().stream()
                .filter(p -> LabRuntime.ready.containsKey(p.getUUID()) && p.level() == server.overworld()).toList();
        var foci = players.stream().map(p -> new DynamicPlanner.Focus(p.chunkPosition().x, p.chunkPosition().z)).toList();
        if (!foci.equals(lastFoci) || cycles % 10 == 1) {
            planner.refresh(foci, store, modifiedChunks, time);
            lastFoci = foci;
        }
        for (var lease : List.copyOf(activeLeases.values())) {
            if (!planner.wanted(lease.task.key(), lease.task.step())
                    || !LabRuntime.ready.containsKey(lease.owner) || time >= lease.deadline) {
                cancelLease(server, lease, time >= lease.deadline, "moved-disconnected-or-expired");
            }
        }
        pump(server, players, time);
        if (cycles % 200 == 0) {
            LabRuntime.LOG.info("DLOD_DYNAMIC_STATUS clients={} pending={} active={} accepted={} surface={} features={} cached={} bytes={} ramBytes={}",
                    players.size(), planner.pendingCount(), activeLeases.size(), accepted, acceptedSurface, acceptedChunks,
                    store.size(), store.bytes(), store.memoryBytes());
        }
        if (players.isEmpty()) return;
        var workers = players.stream().filter(p -> Boolean.TRUE.equals(LabRuntime.ready.get(p.getUUID()))).toList();
        if (!workers.isEmpty()) dispatchNext(server, workers, time);
    }

    private int leasesFor(UUID owner) {
        int count = 0;
        for (var lease : activeLeases.values()) if (lease.owner.equals(owner)) count++;
        return count;
    }

    private boolean reserveCapacity(SectionStore.Key key) {
        int extraEntries = store.contains(key) ? 0 : 1;
        int projected = store.size() + activeLeases.size() + extraEntries;
        long projectedBytes = store.bytes() + (long) activeLeases.size() * Protocol.MAX_COMPRESSED;
        return projected <= CACHE_ENTRIES && projectedBytes + Protocol.MAX_COMPRESSED <= CACHE_BYTES;
    }

    private void dispatchNext(MinecraftServer server, List<ServerPlayer> workers, long time) {
        int count = workers.size();
        int start = Math.floorMod(workerCursor++, count);
        for (int wi = 0; wi < count; wi++) {
            var owner = workers.get((start + wi) % count);
            if (!LabRuntime.ready.containsKey(owner.getUUID()) || server.getPlayerList().getPlayer(owner.getUUID()) != owner) continue;
            var plan = workerPlans.getOrDefault(owner.getUUID(), WorkerPlan.NONE);
            if (!plan.surface && !plan.chunks) continue;
            int inFlight = leasesFor(owner.getUUID());
            while (inFlight < WORKER_WINDOW) {
                var task = planner.next(t -> plan.accepts(t.step()) && !activeKeys.contains(t.key()), time);
                if (task == null) break;
                if (store.step(task.key()) >= task.step()) {
                    planner.complete(task);
                    continue;
                }
                if (!reserveCapacity(task.key())) {
                    planner.release(task);
                    if (cycles % 300 == 0) LabRuntime.LOG.warn("DLOD_BUDGET_PAUSED cache entry/byte limit; cached delivery remains enabled");
                    return;
                }
                var lease = new Lease(UUID.randomUUID(), owner.getUUID(), task, time + 180000);
                activeLeases.put(lease.token(), lease);
                activeKeys.add(task.key());
                inFlight++;
                String stageCode = task.step() == Protocol.STEP_SURFACE ? "S" : "C";
                String spec = "sec:" + task.key().detail() + "," + task.key().sx() + "," + task.key().sz() + "," + stageCode;
                send(owner, LabRuntime.TASK, lease.token(), spec, new byte[0]);
                LabRuntime.LOG.info("DLOD_TASK {} {},{} sec={}:{},{} stage={} owner={} mode=dynamic",
                        lease.token(), task.key().centerChunkX(), task.key().centerChunkZ(),
                        task.key().detail(), task.key().sx(), task.key().sz(), stageCode, owner.getGameProfile().getName());
            }
        }
    }

    void receive(LabRuntime.Wire wire, ServerPlayer player) {
        if (wire.kind() == LabRuntime.READY) {
            if (!LabRuntime.ready.containsKey(player.getUUID()) && LabRuntime.ready.size() >= 8) return;
            WorkerPlan plan = WorkerPlan.parse(wire.checksum());
            if (plan == null) return;
            workerPlans.put(player.getUUID(), plan);
            boolean isWorker = plan != WorkerPlan.NONE;
            Boolean previous = LabRuntime.ready.put(player.getUUID(), isWorker);
            deliveries.computeIfAbsent(player.getUUID(), id -> new SectionDeliveryState(Math.min(262_144, CACHE_ENTRIES * 2), IMPORT_WINDOW));
            for (var lease : List.copyOf(activeLeases.values())) {
                if (lease.owner.equals(player.getUUID()) && !plan.accepts(lease.task.step())) {
                    cancelLease(player.getServer(), lease, false, "opted-out");
                }
            }
            LabRuntime.LOG.info(previous == null ? "DLOD_READY {} {}" : "DLOD_ROLE_UPDATED {} {}",
                    player.getGameProfile().getName(), wire.checksum());
            return;
        }
        if (wire.kind() == LabRuntime.ACK) {
            var state = deliveries.get(player.getUUID());
            if (state != null && state.acknowledge(wire.token(), wire.checksum())) {
                LabRuntime.LOG.info("DLOD_CLIENT_ACK {} {}", player.getGameProfile().getName(), wire.checksum());
            }
            return;
        }
        var lease = activeLeases.get(wire.token());
        if (lease == null || !lease.owner.equals(player.getUUID())) return;
        if (wire.kind() == LabRuntime.FAIL) {
            activeLeases.remove(lease.token());
            activeKeys.remove(lease.task.key());
            var k = lease.task.key();
            LabRuntime.LOG.warn("DLOD_WORKER_REPORTED_FAILURE sec={}:{},{} stage={} {}",
                    k.detail(), k.sx(), k.sz(), lease.task.step() == Protocol.STEP_SURFACE ? "S" : "C", wire.checksum());
            planner.defer(lease.task, now());
            return;
        }
        if (wire.kind() != LabRuntime.RESULT) return;
        activeLeases.remove(lease.token());
        activeKeys.remove(lease.task.key());
        try {
            var key = lease.task.key();
            if (now() >= lease.deadline || !planner.wanted(key, lease.task.step())) {
                cancelLeaseResult(lease);
                return;
            }
            if (!Protocol.digest(wire.data()).equals(wire.checksum())) throw new IllegalArgumentException("checksum");
            var section = Protocol.decodeSection(wire.data());
            if (section.sectionDetail() != key.detail() || section.sx() != key.sx() || section.sz() != key.sz()
                    || section.quality() != lease.task.step()
                    || section.minY() != player.getServer().overworld().getMinBuildHeight()
                    || section.height() != player.getServer().overworld().getHeight()) {
                throw new IllegalArgumentException("section metadata/step mismatch");
            }
            try {
                store.put(key, wire.data());
                planner.complete(lease.task);
                if (section.quality() == Protocol.STEP_SURFACE) {
                    acceptedSurface++;
                } else {
                    acceptedChunks++;
                }
                accepted++;
                LabRuntime.LOG.info("DLOD_ACCEPTED {},{} sec={}:{},{} stage={} bytes={} mode=dynamic cached={}",
                        key.centerChunkX(), key.centerChunkZ(), key.detail(), key.sx(), key.sz(),
                        section.quality() == Protocol.STEP_SURFACE ? "S" : "C", wire.data().length, store.size());
            } catch (Exception failure) {
                planner.defer(lease.task, now());
                LabRuntime.LOG.error("DLOD_COMMIT_FAILED", failure);
            }
        } catch (Exception error) {
            planner.defer(lease.task, now());
            LabRuntime.LOG.warn("DLOD_REJECTED {}", error.toString());
        }
    }

    private void cancelLeaseResult(Lease lease) {
        planner.defer(lease.task, now());
        var k = lease.task.key();
        LabRuntime.LOG.info("DLOD_CANCEL {} sec={}:{},{} reason=late-or-obsolete-result", lease.token(), k.detail(), k.sx(), k.sz());
    }

    private void cancelLease(MinecraftServer server, Lease lease, boolean cooldown, String reason) {
        if (activeLeases.remove(lease.token()) == null) return;
        activeKeys.remove(lease.task.key());
        if (cooldown) planner.defer(lease.task, now()); else planner.release(lease.task);
        var player = server.getPlayerList().getPlayer(lease.owner);
        if (player != null) send(player, LabRuntime.CANCEL, lease.token(), "", new byte[0]);
        var k = lease.task.key();
        LabRuntime.LOG.info("DLOD_CANCEL {} sec={}:{},{} reason={}", lease.token(), k.detail(), k.sx(), k.sz(), reason);
    }

    private static boolean inRange(ServerPlayer player, SectionStore.Key key) {
        if (player.level() != player.getServer().overworld()) return false;
        var center = player.chunkPosition();
        return SectionPlanner.inRange(new DynamicPlanner.Focus(center.x, center.z), key, RADIUS);
    }

    private List<SectionStore.Key> nearestBatchFor(ServerPlayer player, SectionDeliveryState state, long time, int limit) {
        if (limit <= 0) return List.of();
        var center = player.chunkPosition();
        Comparator<SectionStore.Key> order = Comparator
                .<SectionStore.Key>comparingInt(k -> state.isUnseen(k) ? 0 : 1)
                .thenComparingInt(SectionStore.Key::detail)
                .thenComparingLong(k -> {
                    long dx = (long) k.centerChunkX() - center.x, dz = (long) k.centerChunkZ() - center.z;
                    return dx * dx + dz * dz;
                })
                .thenComparingInt(SectionStore.Key::sx)
                .thenComparingInt(SectionStore.Key::sz);
        var best = new PriorityQueue<SectionStore.Key>(limit + 1, order.reversed());
        for (var k : store.keys()) {
            byte step = store.step(k);
            if (step < 0 || !inRange(player, k) || !state.eligible(k, step, time)) continue;
            best.offer(k);
            if (best.size() > limit) best.poll();
        }
        if (best.isEmpty()) return List.of();
        var sorted = new ArrayList<>(best);
        sorted.sort(order);
        return sorted;
    }

    private void pump(MinecraftServer server, List<ServerPlayer> players, long time) {
        if (players.isEmpty()) return;
        int total = players.size();
        int start = Math.floorMod(cursor++, total);
        for (int count = 0; count < total; count++) {
            var player = players.get((start + count) % total);
            var state = deliveries.get(player.getUUID());
            if (state == null) continue;
            state.cancelOutOfRange(k -> inRange(player, k));
            int sent = 0;
            while (sent < 16) {
                var retry = state.retry(time);
                if (retry == null) break;
                var key = retry.key();
                try {
                    byte[] data = store.get(key);
                    if (data == null) { state.skip(key); continue; }
                    send(player, LabRuntime.IMPORT, retry.token(), Protocol.digest(data), data);
                    sent++;
                } catch (Exception failure) { state.skip(key); LabRuntime.LOG.error("DLOD_CACHE_DELIVERY_FAILED", failure); }
            }
            int remainingSlots = Math.min(16 - sent, IMPORT_WINDOW - state.inFlightCount());
            if (remainingSlots <= 0 || !state.hasSlot()) continue;
            for (var key : nearestBatchFor(player, state, time, remainingSlots)) {
                if (!state.hasSlot()) break;
                try {
                    byte[] data = store.get(key);
                    if (data == null) { state.skip(key); continue; }
                    byte step = store.step(key);
                    var delivery = state.begin(key, step, time);
                    send(player, LabRuntime.IMPORT, delivery.token(), Protocol.digest(data), data);
                } catch (Exception failure) { state.skip(key); LabRuntime.LOG.error("DLOD_CACHE_DELIVERY_FAILED", failure); }
            }
        }
    }

    private static void send(ServerPlayer player, int kind, UUID token, String checksum, byte[] data) {
        PacketDistributor.sendToPlayer(player, LabRuntime.message(kind, token, checksum, data));
    }
}
