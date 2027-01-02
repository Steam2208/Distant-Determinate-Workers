package local.distributedlod;

import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Runtime wiring for both strict lab runs (-Ddlod.lab=true) and production multiplayer dedicated servers/clients. */
final class LabRuntime {
    static final Logger LOG = LogUtils.getLogger();
    static LabMode mode;
    static String ROLE;
    static final int HELLO = 0, READY = 1, TASK = 2, RESULT = 3, IMPORT = 4, ACK = 5, CANCEL = 6, FAIL = 7, ZOOM = 8;
    static DynamicCoordinator dynamic;
    static final Map<UUID, Boolean> ready = new HashMap<>();
    static final Map<String, byte[]> cache = new LinkedHashMap<>();
    static final Set<UUID> awaitingAcks = new HashSet<>();
    static Task active;
    static int nextTask = 0, ticks = 0;
    static boolean checking = false;
    static Path cacheDirectory;

    record Task(UUID id, UUID owner, int x, int z, long deadline) {}

    public record Wire(int kind, UUID token, String profile, String checksum, byte[] data) implements CustomPacketPayload {
        public static final Type<Wire> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("distributedlod", "wire"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Wire> CODEC = StreamCodec.of(
                (b, p) -> { b.writeVarInt(p.kind); b.writeUUID(p.token); b.writeUtf(p.profile, 64); b.writeUtf(p.checksum, 256); b.writeByteArray(p.data); },
                b -> new Wire(b.readVarInt(), b.readUUID(), b.readUtf(64), b.readUtf(256), b.readByteArray(WorldGenBundle.MAX_BUNDLE)));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    static Wire message(int kind, UUID token, String checksum, byte[] data) {
        return new Wire(kind, token, Protocol.PROFILE, checksum, data);
    }

    static Wire message(int kind, UUID token, String profile, String checksum, byte[] data) {
        return new Wire(kind, token, profile, checksum, data);
    }

    LabRuntime(IEventBus bus, LabMode settings) {
        mode = settings;
        ROLE = settings.role().id;
        bus.addListener(this::register);
        if (settings.role() == LabMode.Role.CLIENT) {
            ClientHooks.register();
            return;
        }
        if (settings.role() == LabMode.Role.COORDINATOR) {
            String scheduler = System.getProperty("dlod.scheduler", "dynamic");
            if (!scheduler.equals("fixed") && !scheduler.equals("dynamic")) throw new IllegalArgumentException("dlod.scheduler");
            if (settings.isLab()) {
                cacheDirectory = LabCache.directory(System.getProperty("dlod.cacheName"));
                if (scheduler.equals("dynamic")) dynamic = new DynamicCoordinator(cacheDirectory, true);
            }
        }
        NeoForge.EVENT_BUS.addListener(this::started);
        NeoForge.EVENT_BUS.addListener(this::stopping);
        NeoForge.EVENT_BUS.addListener(this::login);
        NeoForge.EVENT_BUS.addListener(this::changedDimension);
        NeoForge.EVENT_BUS.addListener(this::respawn);
        NeoForge.EVENT_BUS.addListener(this::logout);
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener((BlockEvent.BreakEvent ev) -> { if (!ev.isCanceled()) onBlockEdit(ev.getLevel(), ev.getPos()); });
        NeoForge.EVENT_BUS.addListener((BlockEvent.EntityPlaceEvent ev) -> { if (!ev.isCanceled()) onBlockEdit(ev.getLevel(), ev.getPos()); });
        NeoForge.EVENT_BUS.addListener((ExplosionEvent.Detonate ev) -> {
            if (dynamic == null || !(ev.getLevel() instanceof ServerLevel sl)) return;
            var seen = new HashSet<Long>();
            for (var bp : ev.getAffectedBlocks()) {
                long key = ChunkPos.asLong(bp.getX() >> 4, bp.getZ() >> 4);
                if (seen.add(key)) dynamic.markModified(sl.getServer(), sl, bp.getX() >> 4, bp.getZ() >> 4);
            }
        });
    }

    private static void onBlockEdit(LevelAccessor level, BlockPos pos) {
        if (dynamic != null && level instanceof ServerLevel sl) {
            dynamic.markModified(sl.getServer(), sl, pos.getX() >> 4, pos.getZ() >> 4);
        }
    }

    void register(RegisterPayloadHandlersEvent e) {
        var r = e.registrar("prototype-2").optional();
        r.playBidirectional(Wire.TYPE, Wire.CODEC, new net.neoforged.neoforge.network.handling.DirectionalPayloadHandler<Wire>(
                (p, c) -> ClientHooks.receive(p), (p, c) -> receive(p, (ServerPlayer) c.player())));
    }

    void started(ServerStartedEvent e) {
        var server = e.getServer();
        if (mode.isProduction()) {
            if (!server.isDedicatedServer() || !DlodConfig.isEnabled()) {
                LOG.info("DLOD_SERVER_DORMANT dedicated={} enabled={}", server.isDedicatedServer(), DlodConfig.isEnabled());
                return;
            }
            cacheDirectory = server.getWorldPath(LevelResource.ROOT).resolve("dlod-cache");
            dynamic = new DynamicCoordinator(cacheDirectory, false);
        } else if (server.overworld().getSeed() != Protocol.SEED) {
            throw new IllegalStateException("DLOD lab requires disposable world with configured test seed");
        }
        com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.set(
                com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiGeneratorPlan.DISABLED);
        com.seibel.distanthorizons.core.config.Config.Common.MultiThreading.numberOfThreads.set(1);
        com.seibel.distanthorizons.core.config.Config.Server.savedLodsOnly.set(true);
        LOG.info("DLOD_STARTED role={} mode={} profile={}", ROLE, mode.isLab() ? "lab" : "production", Protocol.PROFILE);
        if (ROLE.equals("worker")) Worker.started(server);
        if (dynamic != null) dynamic.start(server);
    }

    void stopping(ServerStoppingEvent e) {
        if (dynamic != null) dynamic.close();
    }

    void login(PlayerEvent.PlayerLoggedInEvent e) {
        if (!ROLE.equals("coordinator") || !(e.getEntity() instanceof ServerPlayer p)) return;
        if (dynamic == null) {
            if (!mode.isLab()) return;
            p.connection.teleport(0.5, 160, 24.5, -90, 10);
            p.getAbilities().flying = true;
            p.onUpdateAbilities();
            PacketDistributor.sendToPlayer(p, message(HELLO, new UUID(0, 0), "fixed", Protocol.MANIFEST.getBytes(StandardCharsets.UTF_8)));
            return;
        }
        dynamic.sendHello(p);
    }

    void changedDimension(PlayerEvent.PlayerChangedDimensionEvent e) {
        if (!ROLE.equals("coordinator") || dynamic == null || !(e.getEntity() instanceof ServerPlayer p)) return;
        dynamic.sendHello(p);
    }

    void respawn(PlayerEvent.PlayerRespawnEvent e) {
        if (!ROLE.equals("coordinator") || dynamic == null || !(e.getEntity() instanceof ServerPlayer p)) return;
        dynamic.sendHello(p);
    }

    void logout(PlayerEvent.PlayerLoggedOutEvent e) {
        ready.remove(e.getEntity().getUUID());
        if (dynamic != null && e.getEntity() instanceof ServerPlayer player) dynamic.logout(player);
        if (active != null && active.owner.equals(e.getEntity().getUUID())) active = null;
    }

    void tick(ServerTickEvent.Post e) {
        if (ROLE.equals("worker")) { Worker.tick(e.getServer()); return; }
        if (!ROLE.equals("coordinator")) return;
        var server = e.getServer();
        if (dynamic != null) { dynamic.tick(server); return; }
        if (!mode.isLab()) return;
        if (++ticks % 20 != 0) return;
        if (active != null) {
            if (System.currentTimeMillis() > active.deadline) { LOG.warn("DLOD_LEASE_EXPIRED {}", active.id); active = null; }
            else return;
        }
        if (checking || nextTask >= 16 || ready.size() < 2) return;
        var owner = ready.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).findFirst().orElse(null);
        if (owner == null) return;
        int x = Protocol.TARGET_X + nextTask % 4, z = Protocol.TARGET_Z + nextTask / 4;
        checking = true;
        var level = server.overworld();
        level.getChunkSource().chunkMap.read(new ChunkPos(x, z)).whenComplete((tag, error) -> server.execute(() -> {
            checking = false;
            if (error != null) { LOG.error("DLOD_DISK_CHECK", error); return; }
            if (tag.isPresent() || level.hasChunk(x, z)) { LOG.warn("DLOD_SKIP_REAL {},{}", x, z); nextTask++; return; }
            var player = server.getPlayerList().getPlayer(owner);
            if (player == null) return;
            active = new Task(UUID.randomUUID(), owner, x, z, System.currentTimeMillis() + 180_000);
            PacketDistributor.sendToPlayer(player, message(TASK, active.id, x + "," + z, new byte[0]));
            LOG.info("DLOD_TASK {} {},{} owner={}", active.id, x, z, player.getGameProfile().getName());
        }));
    }

    static void receive(Wire p, ServerPlayer player) {
        if (!ROLE.equals("coordinator")) return;
        if (dynamic != null) { dynamic.receive(p, player); return; }
        if (!mode.isLab()) return;
        if (!p.profile.equals(Protocol.PROFILE)) { LOG.warn("DLOD_READ_ONLY profile mismatch"); return; }
        if (p.kind == READY) { ready.put(player.getUUID(), p.checksum.equals("worker")); LOG.info("DLOD_READY {} {}", player.getGameProfile().getName(), p.checksum); return; }
        if (p.kind == ACK) { LOG.info("DLOD_CLIENT_ACK {} {}", player.getGameProfile().getName(), p.checksum); return; }
        if (p.kind != RESULT || active == null || !active.id.equals(p.token) || !active.owner.equals(player.getUUID())) return;
        var task = active;
        try {
            if (!Protocol.digest(p.data).equals(p.checksum)) throw new IllegalArgumentException("checksum");
            var chunk = Protocol.decode(p.data);
            if (chunk.x() != task.x || chunk.z() != task.z) throw new IllegalArgumentException("coordinates");
            if (System.currentTimeMillis() > task.deadline) throw new IllegalArgumentException("expired");
            var server = player.getServer();
            var level = server.overworld();
            checking = true;
            level.getChunkSource().chunkMap.read(new ChunkPos(task.x, task.z)).whenComplete((tag, error) -> server.execute(() -> {
                checking = false;
                if (active != task) return;
                if (error != null) { LOG.error("DLOD_FINAL_CHECK", error); active = null; return; }
                if (tag.isPresent() || level.hasChunk(task.x, task.z)) { LOG.warn("DLOD_REJECT_REAL {},{}", task.x, task.z); active = null; nextTask++; return; }
                try {
                    Path dir = cacheDirectory;
                    Files.createDirectories(dir);
                    Path target = dir.resolve(task.x + "_" + task.z + ".bin");
                    if (Files.exists(target)) throw new IllegalStateException("lab cache already exists; use fresh lab");
                    Files.write(target, p.data, StandardOpenOption.CREATE_NEW);
                    cache.put(task.x + "," + task.z, p.data);
                    for (var recipient : server.getPlayerList().getPlayers()) {
                        if (ready.containsKey(recipient.getUUID())) {
                            PacketDistributor.sendToPlayer(recipient, message(IMPORT, p.token, p.checksum, p.data));
                        }
                    }
                    LOG.info("DLOD_ACCEPTED {},{} bytes={} digest={}", task.x, task.z, p.data.length, p.checksum);
                    active = null;
                    nextTask++;
                    if (nextTask == 16) LOG.info("DLOD_BATCH_COMPLETE accepted={}", cache.size());
                } catch (Exception ex) { LOG.error("DLOD_COMMIT_FAILED", ex); active = null; }
            }));
        } catch (Exception ex) { LOG.error("DLOD_REJECTED", ex); active = null; }
    }
}
