package local.distributedlod;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.common.wrappers.WrapperFactory_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper_neoforge;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

final class ClientHooks {
    static final int MAX_WORKER_TASKS = 48;
    static final int MAX_IMPORT_QUEUE = 512;
    static final int MAX_CONCURRENT_IMPORTS = 8;
    static final boolean worker = LabRuntime.mode.contributing();
    static final Path mailbox = LabRuntime.mode.mailbox();

    private record QueuedImport(UUID token, String checksum, Protocol.Chunk chunk, Protocol.Section sectionObj, long section) {}

    static final ArrayList<QueuedImport> imports = new ArrayList<>();
    static final Map<UUID, String> imported = new LinkedHashMap<>();
    static final Set<UUID> queued = new HashSet<>();
    static final Set<Long> activeSections = new HashSet<>();
    static final Map<UUID, LabRuntime.Wire> tasks = new ConcurrentHashMap<>();
    static final Set<UUID> finishingTasks = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger threadId = new AtomicInteger(1);
    private static final ExecutorService importExecutor = Executors.newFixedThreadPool(4, r -> {
        var t = new Thread(r, "dlod-client-import-" + threadId.getAndIncrement());
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService mailboxPoller = worker ? Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "dlod-client-mailbox");
        t.setDaemon(true);
        return t;
    }) : null;
    static boolean dynamic;
    static long session;
    static String lastReportedRole;

    static void register() {
        NeoForge.EVENT_BUS.addListener(ClientHooks::tick);
        if (mailboxPoller != null) {
            mailboxPoller.scheduleWithFixedDelay(() -> pollMailbox(Minecraft.getInstance()), 10, 10, TimeUnit.MILLISECONDS);
        }
    }

    static String desiredRole() {
        if (!worker) return "viewer";
        var plan = com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.get();
        return switch (plan) {
            case DISABLED -> "viewer";
            case SURFACE_ONLY -> "worker:surface";
            case CHUNKS_ONLY -> "worker:chunks";
            case SURFACE_THEN_CHUNKS -> "worker:both";
        };
    }

    static void receive(LabRuntime.Wire p) {
        try {
            if (!p.profile().equals(Protocol.PROFILE)) {
                LabRuntime.LOG.warn("DLOD_PROFILE_MISMATCH");
                return;
            }
            if (p.kind() == LabRuntime.HELLO) {
                cancelAllTasks();
                synchronized (imports) {
                    imports.clear();
                    imported.clear();
                    queued.clear();
                    activeSections.clear();
                    session++;
                }
                dynamic = p.checksum().startsWith("dynamic:");
                int renderRadius = 64;
                if (dynamic) {
                    try {
                        renderRadius = Math.max(64, Math.min(512, Integer.parseInt(p.checksum().substring("dynamic:".length()))));
                    } catch (NumberFormatException ignored) {}
                }
                if (!worker) {
                    // Pure viewer instances have no local worker backend, so keep the UI toggle disabled.
                    com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.set(
                            com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiGeneratorPlan.DISABLED);
                }
                if (com.seibel.distanthorizons.core.config.Config.Common.MultiThreading.numberOfThreads.get() < 2) {
                    com.seibel.distanthorizons.core.config.Config.Common.MultiThreading.numberOfThreads.uiSetWithoutSaving(2);
                }
                com.seibel.distanthorizons.core.config.Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.set(renderRadius);
                String role = desiredRole();
                lastReportedRole = role;
                PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.READY, p.token(), role, new byte[0]));
                LabRuntime.LOG.info("DLOD_HANDSHAKE role={} plan={}", role,
                        com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.get());
            } else if (p.kind() == LabRuntime.TASK && worker) {
                if (tasks.containsKey(p.token())) return;
                if (tasks.size() >= MAX_WORKER_TASKS) {
                    PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.FAIL, p.token(), "worker-busy", new byte[0]));
                    return;
                }
                if (p.checksum().startsWith("sec:")) {
                    if (!dynamic) throw new IllegalArgumentException("section tasks require dynamic mode");
                    String[] parts = p.checksum().substring(4).split(",");
                    if (parts.length != 4) throw new IllegalArgumentException("section task spec");
                    byte detail = Byte.parseByte(parts[0]);
                    int sx = Integer.parseInt(parts[1]), sz = Integer.parseInt(parts[2]);
                    String stage = parts[3];
                    if (!stage.equals("S") && !stage.equals("C")) throw new IllegalArgumentException("task stage");
                    if (!Protocol.validSection(detail, sx, sz)) throw new IllegalArgumentException("section bounds");
                    Files.createDirectories(mailbox);
                    Path target = mailbox.resolve(p.token() + ".job"), temp = mailbox.resolve(p.token() + ".request-part");
                    Files.writeString(temp, Protocol.PROFILE + ",sec," + detail + "," + sx + "," + sz + "," + stage, StandardOpenOption.CREATE_NEW);
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                    tasks.put(p.token(), p);
                    LabRuntime.LOG.info("DLOD_CLIENT_TASK {} sec={}:{},{} stage={}", p.token(), detail, sx, sz, stage);
                    return;
                }
                String[] parts = p.checksum().split(",");
                if (parts.length < 2 || parts.length > 3) throw new IllegalArgumentException("task coordinates");
                int x = Integer.parseInt(parts[0]), z = Integer.parseInt(parts[1]);
                String stage = parts.length == 3 ? parts[2] : "C";
                if (!stage.equals("S") && !stage.equals("C")) throw new IllegalArgumentException("task stage");
                if (!Protocol.validCoordinates(x, z) || (!dynamic && (x < Protocol.TARGET_X || x >= Protocol.TARGET_X + 4 || z < Protocol.TARGET_Z || z >= Protocol.TARGET_Z + 4)))
                    throw new IllegalArgumentException("task region");
                Files.createDirectories(mailbox);
                Path target = mailbox.resolve(p.token() + ".job"), temp = mailbox.resolve(p.token() + ".request-part");
                Files.writeString(temp, Protocol.PROFILE + "," + x + "," + z + "," + stage, StandardOpenOption.CREATE_NEW);
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                tasks.put(p.token(), p);
                LabRuntime.LOG.info("DLOD_CLIENT_TASK {} {},{} stage={}", p.token(), x, z, stage);
            } else if (p.kind() == LabRuntime.CANCEL && worker) {
                cancelTask(p.token());
            } else if (p.kind() == LabRuntime.IMPORT) {
                synchronized (imports) {
                    String prev = imported.get(p.token());
                    if (prev != null) {
                        if (!Protocol.digest(p.data()).equals(p.checksum())) throw new IllegalArgumentException("duplicate checksum");
                        PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.ACK, p.token(), prev, new byte[0]));
                        return;
                    }
                    if (queued.contains(p.token())) return;
                    if (imports.size() >= MAX_IMPORT_QUEUE) throw new IllegalStateException("import queue limit");
                }
                if (!Protocol.digest(p.data()).equals(p.checksum())) throw new IllegalArgumentException("import checksum");
                Protocol.Section secObj = null;
                Protocol.Chunk chunkObj = null;
                long dhSection;
                if (Protocol.isSection(p.data())) {
                    secObj = Protocol.decodeSection(p.data());
                    dhSection = DhSectionPos.encode(secObj.sectionDetail(), secObj.sx(), secObj.sz());
                } else {
                    chunkObj = Protocol.decode(p.data());
                    dhSection = DhSectionPos.encode((byte) 6, Math.floorDiv(chunkObj.x(), 4), Math.floorDiv(chunkObj.z(), 4));
                }
                synchronized (imports) {
                    String prev = imported.get(p.token());
                    if (prev != null) {
                        PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.ACK, p.token(), prev, new byte[0]));
                        return;
                    }
                    if (queued.contains(p.token())) return;
                    if (imports.size() >= MAX_IMPORT_QUEUE) throw new IllegalStateException("import queue limit");
                    imports.add(new QueuedImport(p.token(), p.checksum(), chunkObj, secObj, dhSection));
                    queued.add(p.token());
                }
            }
        } catch (Exception e) {
            LabRuntime.LOG.error("DLOD_CLIENT_RECEIVE_FAILED", e);
        }
    }

    /** Cancel only the given UUID request; a reconnect or cancellation must not leave the old job running. */
    static void cancelTask(UUID token) {
        if (tasks.remove(token) == null) return;
        try {
            Files.writeString(mailbox.resolve(token + ".cancel"), "cancel", StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException ignored) { /* Cancellation is idempotent. */ }
        catch (Exception error) {
            LabRuntime.LOG.error("DLOD_CANCEL_PUBLICATION_FAILED {}", token, error);
        }
    }

    static void cancelAllTasks() {
        for (UUID token : List.copyOf(tasks.keySet())) cancelTask(token);
    }

    static void tick(ClientTickEvent.Post e) {
        var mc = Minecraft.getInstance();
        try {
            Path control = Path.of("dlod-control.txt");
            if (Files.isRegularFile(control)) {
                String cmd = Files.readString(control).trim();
                Files.delete(control);
                if (cmd.equals("screenshot")) {
                    net.minecraft.client.Screenshot.grab(mc.gameDirectory, mc.getMainRenderTarget(),
                            text -> LabRuntime.LOG.info("DLOD_SCREENSHOT {}", text.getString()));
                }
                if (cmd.equals("stop")) mc.stop();
                if (cmd.equals("probe-target") || cmd.equals("replay-target")) LabChecks.control(cmd);
                if (cmd.equals("plan-disabled")) {
                    com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.set(
                            com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiGeneratorPlan.DISABLED);
                }
                if (cmd.equals("plan-enabled")) {
                    com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.set(
                            com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiGeneratorPlan.SURFACE_THEN_CHUNKS);
                }
            }
        } catch (Exception ex) {
            LabRuntime.LOG.error("DLOD_CONTROL_FAILED", ex);
        }
        if (mc.level == null || mc.getConnection() == null) {
            lastReportedRole = null;
            synchronized (imports) {
                if (!tasks.isEmpty() || !imports.isEmpty() || !activeSections.isEmpty()) session++;
                imports.clear();
                imported.clear();
                queued.clear();
                activeSections.clear();
            }
            cancelAllTasks();
            return;
        }
        if (lastReportedRole != null) {
            if (!worker && com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.get().generationEnabled) {
                com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.set(
                        com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiGeneratorPlan.DISABLED);
                LabRuntime.LOG.info("DLOD_VIEWER_ONLY_PLAN_LOCKED reason=no-local-worker-mailbox");
            } else {
                String role = desiredRole();
                if (!role.equals(lastReportedRole)) {
                    lastReportedRole = role;
                    cancelAllTasks();
                    PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.READY, new UUID(0, 0), role, new byte[0]));
                    LabRuntime.LOG.info("DLOD_GENERATOR_PLAN_TOGGLED role={} plan={}", role,
                            com.seibel.distanthorizons.core.config.Config.Common.WorldGenerator.generatorPlan.get());
                }
            }
        }
        drainNextImport(mc);
        if (worker) pollMailbox(mc);
    }

    private static void pollMailbox(Minecraft mc) {
        if (!worker || tasks.isEmpty() || mc.level == null || mc.getConnection() == null) return;
        for (UUID token : List.copyOf(tasks.keySet())) {
            if (!tasks.containsKey(token) || !finishingTasks.add(token)) continue;
            boolean dispatched = false;
            try {
                Path failed = mailbox.resolve(token + ".error");
                if (Files.isRegularFile(failed, LinkOption.NOFOLLOW_LINKS)) {
                    Files.delete(failed);
                    dispatched = true;
                    mc.execute(() -> {
                        finishingTasks.remove(token);
                        if (tasks.remove(token) != null && mc.getConnection() != null) {
                            PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.FAIL, token, "worker-generation-failed", new byte[0]));
                        }
                    });
                    continue;
                }
                Path output = mailbox.resolve(token + ".bin");
                if (Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] data;
                    try (var input = Files.newInputStream(output)) {
                        data = input.readNBytes(Protocol.MAX_COMPRESSED + 1);
                    }
                    if (data.length > Protocol.MAX_COMPRESSED) throw new IllegalArgumentException("worker result size");
                    if (Protocol.isSection(data)) Protocol.decodeSection(data);
                    else Protocol.decode(data);
                    String digest = Protocol.digest(data);
                    Files.delete(output);
                    dispatched = true;
                    mc.execute(() -> {
                        finishingTasks.remove(token);
                        if (tasks.remove(token) != null && mc.getConnection() != null) {
                            PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.RESULT, token, digest, data));
                        }
                    });
                }
            } catch (Exception ex) {
                // A mailbox error must never clear unrelated queued tasks or async DH imports.
                LabRuntime.LOG.error("DLOD_WORKER_POLL_FAILED", ex);
                cancelTask(token);
                dispatched = true;
                mc.execute(() -> {
                    finishingTasks.remove(token);
                    if (mc.getConnection() != null) {
                        PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.FAIL, token, "worker-result-unreadable", new byte[0]));
                    }
                });
            } finally {
                if (!dispatched) finishingTasks.remove(token);
            }
        }
    }

    private static String ackTag(QueuedImport item) {
        if (item.sectionObj() != null) {
            var s = item.sectionObj();
            return "imported-sec:" + s.sectionDetail() + "," + s.sx() + "," + s.sz();
        }
        var c = item.chunk();
        return "imported:" + c.x() + "," + c.z();
    }

    private static void drainNextImport(Minecraft mc) {
        if (mc.level == null || mc.getConnection() == null || DhApi.Delayed.worldProxy == null || SharedApi.getAbstractDhWorld() == null)
            return;
        var wrapper = ClientLevelWrapper_neoforge.getWrapper(mc.level);
        var level = SharedApi.getAbstractDhWorld().getLevel(wrapper);
        if (level == null) return;
        final int minY = mc.level.getMinBuildHeight(), height = mc.level.getHeight();
        while (true) {
            List<QueuedImport> batch = null;
            long section = 0;
            long epoch;
            synchronized (imports) {
                if (activeSections.size() >= MAX_CONCURRENT_IMPORTS || imports.isEmpty()) return;
                QueuedImport head = null;
                for (var item : imports) {
                    if (!activeSections.contains(item.section())) {
                        head = item;
                        break;
                    }
                }
                if (head == null) return;
                section = head.section();
                activeSections.add(section);
                epoch = session;
                batch = new ArrayList<>();
                if (head.sectionObj() != null) {
                    batch.add(head);
                    imports.remove(head);
                } else {
                    var it = imports.iterator();
                    while (it.hasNext()) {
                        var item = it.next();
                        if (item.sectionObj() == null && item.section() == section) {
                            batch.add(item);
                            it.remove();
                        }
                    }
                }
            }
            final List<QueuedImport> finalBatch = batch;
            final long finalSection = section;
            CompletableFuture.supplyAsync(() -> {
                try {
                    if (finalBatch.size() == 1 && finalBatch.get(0).sectionObj() != null) {
                        var s = finalBatch.get(0).sectionObj();
                        if (s.minY() != minY || s.height() != height) throw new IllegalArgumentException("height mismatch");
                        return DhImportData.createSection(s,
                                name -> WrapperFactory_neoforge.INSTANCE.deserializeBlockStateWrapper(name, wrapper),
                                name -> WrapperFactory_neoforge.INSTANCE.deserializeBiomeWrapper(name, wrapper));
                    }
                    var chunks = new ArrayList<Protocol.Chunk>(finalBatch.size());
                    for (var item : finalBatch) {
                        var c = item.chunk();
                        if (c.minY() != minY || c.height() != height) throw new IllegalArgumentException("height mismatch");
                        chunks.add(c);
                    }
                    return DhImportData.createBatch(chunks,
                            name -> WrapperFactory_neoforge.INSTANCE.deserializeBlockStateWrapper(name, wrapper),
                            name -> WrapperFactory_neoforge.INSTANCE.deserializeBiomeWrapper(name, wrapper));
                } catch (Exception err) {
                    throw new CompletionException(err);
                }
            }, importExecutor).thenCompose(level::updateDataSourcesAsync).whenComplete((v, error) -> mc.execute(() -> {
                synchronized (imports) {
                    if (epoch != session) return;
                    activeSections.remove(finalSection);
                    for (var item : finalBatch) queued.remove(item.token());
                    if (error != null) {
                        LabRuntime.LOG.error("DLOD_IMPORT_FAILED", error);
                        drainNextImport(mc);
                        return;
                    }
                    for (var item : finalBatch) {
                        imported.put(item.token(), ackTag(item));
                        while (imported.size() > 65536) imported.remove(imported.keySet().iterator().next());
                    }
                }
                for (var item : finalBatch) {
                    String tag = ackTag(item);
                    if (item.sectionObj() != null) {
                        var s = item.sectionObj();
                        String stepLabel = s.quality() == Protocol.STEP_SURFACE ? "SURFACE" : "FEATURES";
                        int shift = s.sectionDetail() - 4;
                        int ccx = (s.sx() << shift) + (1 << Math.max(0, shift - 1));
                        int ccz = (s.sz() << shift) + (1 << Math.max(0, shift - 1));
                        LabRuntime.LOG.info("DLOD_IMPORTED {},{} sec={}:{},{} columns=4096 preliminaryStep={} digest={}",
                                ccx, ccz, s.sectionDetail(), s.sx(), s.sz(), stepLabel, item.checksum());
                    } else {
                        var c = item.chunk();
                        String stepLabel = c.quality() == Protocol.STEP_SURFACE ? "SURFACE" : "FEATURES";
                        LabRuntime.LOG.info("DLOD_IMPORTED {},{} columns=256 preliminaryStep={} digest={}",
                                c.x(), c.z(), stepLabel, item.checksum());
                    }
                    if (mc.getConnection() != null) {
                        PacketDistributor.sendToServer(LabRuntime.message(LabRuntime.ACK, item.token(), tag, new byte[0]));
                    }
                }
                drainNextImport(mc);
            }));
        }
    }
}
