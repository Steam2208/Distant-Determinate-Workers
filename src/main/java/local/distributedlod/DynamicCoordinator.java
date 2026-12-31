package local.distributedlod;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.network.PacketDistributor;
import java.nio.file.Path;
import java.util.*;

/** First dynamic lab coordinator: bounded planning, one lease, disk cache and ACK-paced delivery. */
final class DynamicCoordinator {
    private static final int RADIUS = Integer.getInteger("dlod.radiusChunks", 12);
    private static final int CACHE_ENTRIES = Integer.getInteger("dlod.maxCachedChunks", 4096);
    private static final long CACHE_BYTES = Long.getLong("dlod.maxCacheBytes", 64L * 1024 * 1024);
    private final DynamicPlanner planner = new DynamicPlanner(RADIUS, 1024, 65536, 60000);
    private final Map<UUID, DeliveryState> deliveries = new HashMap<>();
    private final Set<UUID> deliveryChecks = new HashSet<>();
    private final Path directory;
    private ChunkStore store;
    private Lease active;
    private DynamicPlanner.Pos probe;
    private int cycles, cursor, accepted;
    private record Lease(UUID token, UUID owner, DynamicPlanner.Pos pos, long deadline) {}
    DynamicCoordinator(Path directory) { this.directory = directory; }
    static long now() { return System.nanoTime() / 1_000_000; }
    String hello() { return "dynamic:" + RADIUS; }
    void start() {
        try { store = new ChunkStore(directory, CACHE_ENTRIES, CACHE_BYTES); }
        catch (Exception error) { throw new IllegalStateException("Cannot open bounded dynamic cache", error); }
        LabRuntime.LOG.info("DLOD_DYNAMIC_STARTED radiusChunks={} queueLimit=1024 cacheEntries={} cacheBytes={} restored={}",
                RADIUS, CACHE_ENTRIES, CACHE_BYTES, store.size());
    }
    void logout(ServerPlayer player) {
        deliveries.remove(player.getUUID()); deliveryChecks.remove(player.getUUID());
        if (active != null && active.owner.equals(player.getUUID())) cancel(player.getServer(), false, "disconnect");
    }
    void tick(MinecraftServer server) {
        long time = now(); cycles++;
        var players = server.getPlayerList().getPlayers().stream()
                .filter(p -> LabRuntime.ready.containsKey(p.getUUID()) && p.level() == server.overworld()).toList();
        planner.refresh(players.stream().map(p -> new DynamicPlanner.Focus(p.chunkPosition().x, p.chunkPosition().z)).toList(), time);
        if (active != null && (!planner.wanted(active.pos) || !LabRuntime.ready.containsKey(active.owner)
                || time >= active.deadline)) cancel(server, time >= active.deadline, "moved-disconnected-or-expired");
        pump(server, players, time);
        if (cycles % 20 == 0) LabRuntime.LOG.info("DLOD_DYNAMIC_STATUS clients={} pending={} active={} accepted={} cached={} bytes={}",
                players.size(), planner.pendingCount(), active != null, accepted, store.size(), store.bytes());
        if (active != null || probe != null || players.isEmpty()) return;
        var owner = players.stream().filter(p -> Boolean.TRUE.equals(LabRuntime.ready.get(p.getUUID()))).findFirst().orElse(null);
        if (owner == null) return;
        // At most four cheap cached selections, and at most one new disk probe per second.
        for (int i = 0; i < 4; i++) {
            var pos = planner.next(time);
            if (pos == null) return;
            if (store.contains(pos)) { planner.complete(pos); continue; }
            if (!store.hasCapacity()) {
                planner.release(pos);
                if (cycles % 60 == 0) LabRuntime.LOG.warn("DLOD_BUDGET_PAUSED cache entry/byte limit; cached delivery remains enabled");
                return;
            }
            probe = pos;
            var level = server.overworld();
            level.getChunkSource().chunkMap.read(new ChunkPos(pos.x(), pos.z())).whenComplete((tag, error) -> server.execute(() -> {
                if (!pos.equals(probe)) return;
                probe = null;
                if (error != null) { planner.defer(pos, now()); LabRuntime.LOG.warn("DLOD_DISK_CHECK_FAILED {},{}", pos.x(), pos.z(), error); return; }
                if (!planner.wanted(pos)) { planner.release(pos); return; }
                if (RealChunkPolicy.blocksPreliminary(level.hasChunk(pos.x(), pos.z()), tag.isPresent(), tag.map(t -> t.getString("Status")).orElse(null))) {
                    planner.complete(pos); return;
                }
                if (!LabRuntime.ready.containsKey(owner.getUUID()) || server.getPlayerList().getPlayer(owner.getUUID()) != owner) {
                    planner.release(pos); return;
                }
                active = new Lease(UUID.randomUUID(), owner.getUUID(), pos, now() + 180000);
                send(owner, LabRuntime.TASK, active.token, pos.x() + "," + pos.z(), new byte[0]);
                LabRuntime.LOG.info("DLOD_TASK {} {},{} owner={} mode=dynamic", active.token, pos.x(), pos.z(), owner.getGameProfile().getName());
            }));
            return;
        }
    }
    void receive(LabRuntime.Wire wire, ServerPlayer player) {
        if (wire.kind() == LabRuntime.READY) {
            if (!LabRuntime.ready.containsKey(player.getUUID()) && LabRuntime.ready.size() >= 8) return;
            if (!wire.checksum().equals("worker") && !wire.checksum().equals("viewer")) return;
            LabRuntime.ready.put(player.getUUID(), wire.checksum().equals("worker"));
            deliveries.computeIfAbsent(player.getUUID(), id -> new DeliveryState(CACHE_ENTRIES));
            LabRuntime.LOG.info("DLOD_READY {} {}", player.getGameProfile().getName(), wire.checksum()); return;
        }
        if (wire.kind() == LabRuntime.ACK) {
            var state = deliveries.get(player.getUUID());
            if (state != null && state.acknowledge(wire.token(), wire.checksum()))
                LabRuntime.LOG.info("DLOD_CLIENT_ACK {} {}", player.getGameProfile().getName(), wire.checksum());
            return;
        }
        if (active == null || !active.token.equals(wire.token()) || !active.owner.equals(player.getUUID())) return;
        if (wire.kind() == LabRuntime.FAIL) {
            LabRuntime.LOG.warn("DLOD_WORKER_REPORTED_FAILURE {},{} {}", active.pos.x(), active.pos.z(), wire.checksum());
            planner.defer(active.pos, now()); active = null; return;
        }
        if (wire.kind() != LabRuntime.RESULT || probe != null) return;
        var lease = active;
        try {
            if (now() >= lease.deadline || !planner.wanted(lease.pos)) { cancel(player.getServer(), true, "late-or-obsolete-result"); return; }
            if (!Protocol.digest(wire.data()).equals(wire.checksum())) throw new IllegalArgumentException("checksum");
            var chunk = Protocol.decode(wire.data());
            if (chunk.x() != lease.pos.x() || chunk.z() != lease.pos.z() || chunk.minY() != player.getServer().overworld().getMinBuildHeight()
                    || chunk.height() != player.getServer().overworld().getHeight()) throw new IllegalArgumentException("coordinates/height");
            var server = player.getServer(); var level = server.overworld(); probe = lease.pos;
            level.getChunkSource().chunkMap.read(new ChunkPos(chunk.x(), chunk.z())).whenComplete((tag, error) -> server.execute(() -> {
                if (lease.pos.equals(probe)) probe = null;
                if (active != lease) return;
                if (error != null) { planner.defer(lease.pos, now()); active = null; return; }
                if (now() >= lease.deadline || !planner.wanted(lease.pos)) { cancel(server, true, "late-final-check"); return; }
                if (RealChunkPolicy.blocksPreliminary(level.hasChunk(chunk.x(), chunk.z()), tag.isPresent(), tag.map(t -> t.getString("Status")).orElse(null))) {
                    planner.complete(lease.pos); active = null;
                    LabRuntime.LOG.info("DLOD_REJECT_REAL {},{}", chunk.x(), chunk.z()); return;
                }
                try {
                    store.put(lease.pos, wire.data()); planner.complete(lease.pos); accepted++;
                    LabRuntime.LOG.info("DLOD_ACCEPTED {},{} bytes={} mode=dynamic cached={}", chunk.x(), chunk.z(), wire.data().length, store.size());
                } catch (Exception failure) { planner.defer(lease.pos, now()); LabRuntime.LOG.error("DLOD_COMMIT_FAILED", failure); }
                active = null;
            }));
        } catch (Exception error) {
            planner.defer(lease.pos, now()); active = null; LabRuntime.LOG.warn("DLOD_REJECTED {}", error.toString());
        }
    }
    private void cancel(MinecraftServer server, boolean cooldown, String reason) {
        if (active == null) return;
        var lease = active; active = null;
        if (cooldown) planner.defer(lease.pos, now()); else planner.release(lease.pos);
        var player = server.getPlayerList().getPlayer(lease.owner);
        if (player != null) send(player, LabRuntime.CANCEL, lease.token, "", new byte[0]);
        LabRuntime.LOG.info("DLOD_CANCEL {} {},{} reason={}", lease.token, lease.pos.x(), lease.pos.z(), reason);
    }
    private boolean inRange(ServerPlayer player, DynamicPlanner.Pos pos) {
        var center = player.chunkPosition();
        return player.level() == player.getServer().overworld() && Math.abs((long)pos.x() - center.x) <= RADIUS
                && Math.abs((long)pos.z() - center.z) <= RADIUS;
    }
    private void pump(MinecraftServer server, List<ServerPlayer> players, long time) {
        if (players.isEmpty()) return;
        // <=2 imports/sec overall, <=1 unacknowledged import per client. Rotate for fairness.
        for (int count = 0; count < Math.min(2, players.size()); count++) {
            var player = players.get(Math.floorMod(cursor++, players.size()));
            var id = player.getUUID(); var state = deliveries.get(id);
            if (state == null || deliveryChecks.contains(id)) continue;
            var pending = state.pending();
            if (pending != null && !inRange(player, pending.pos())) { state.cancelPending(); pending = null; }
            var retry = state.retry(time);
            if (state.pending() != null && retry == null) continue;
            DynamicPlanner.Pos pos;
            if (retry != null) pos = retry.pos();
            else {
                var center = player.chunkPosition();
                pos = store.positions().stream().filter(p -> inRange(player, p) && state.eligible(p, time))
                        .min(Comparator.<DynamicPlanner.Pos>comparingLong(p -> {
                            long dx = (long)p.x() - center.x, dz = (long)p.z() - center.z; return dx*dx + dz*dz;
                        }).thenComparingInt(DynamicPlanner.Pos::x).thenComparingInt(DynamicPlanner.Pos::z)).orElse(null);
                if (pos == null) continue;
            }
            deliveryChecks.add(id);
            var level = server.overworld();
            level.getChunkSource().chunkMap.read(new ChunkPos(pos.x(), pos.z())).whenComplete((tag, error) -> server.execute(() -> {
                deliveryChecks.remove(id);
                if (deliveries.get(id) != state || server.getPlayerList().getPlayer(id) != player) return;
                if (error != null || !inRange(player, pos)) { state.cancelPending(); return; }
                if (RealChunkPolicy.blocksPreliminary(level.hasChunk(pos.x(), pos.z()), tag.isPresent(), tag.map(t -> t.getString("Status")).orElse(null))) {
                    state.skip(pos); return;
                }
                try {
                    byte[] data = store.get(pos);
                    if (data == null) { state.skip(pos); return; }
                    var delivery = retry != null ? retry : state.begin(pos, now());
                    send(player, LabRuntime.IMPORT, delivery.token(), Protocol.digest(data), data);
                } catch (Exception failure) { state.skip(pos); LabRuntime.LOG.error("DLOD_CACHE_DELIVERY_FAILED", failure); }
            }));
        }
    }
    private static void send(ServerPlayer player, int kind, UUID token, String checksum, byte[] data) {
        PacketDistributor.sendToPlayer(player, LabRuntime.message(kind, token, checksum, data));
    }
}
