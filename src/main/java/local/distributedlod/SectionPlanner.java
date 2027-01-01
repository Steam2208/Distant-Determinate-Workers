package local.distributedlod;

import java.util.*;

/** Multi-detail native DH section planner (nearest client-outward detail 6..10 SURFACE, then fine detail 6 FEATURES). */
final class SectionPlanner {
    record Task(SectionStore.Key key, byte step) {}
    record Band(byte detail, byte step, int chunkRadius) {}

    private final String dimension;
    private final List<Band> bands;
    private final int maxPending;
    private final long retryMillis;
    private List<DynamicPlanner.Focus> foci = List.of();
    private Set<SectionStore.Key> zoomKeys = Set.of();
    private List<SectionStore.Key> zoomOrder = List.of();
    private final ArrayDeque<Task> pending = new ArrayDeque<>();
    private final Set<Task> reserved = new HashSet<>();
    private final LinkedHashMap<Task, Long> deferred = new LinkedHashMap<>();

    SectionPlanner(int radiusChunks, int featuresRadiusChunks, int maxPending, long retryMillis) {
        this(Protocol.DEFAULT_DIMENSION, radiusChunks, featuresRadiusChunks, maxPending, retryMillis);
    }

    SectionPlanner(String dimension, int radiusChunks, int featuresRadiusChunks, int maxPending, long retryMillis) {
        if (dimension == null || dimension.isBlank() || radiusChunks < 1 || radiusChunks > 512 || maxPending < 1 || maxPending > 8192)
            throw new IllegalArgumentException("section planner limits");
        this.dimension = dimension;
        this.maxPending = maxPending;
        this.retryMillis = retryMillis;
        var list = new ArrayList<Band>();
        list.add(new Band((byte) 6, Protocol.STEP_SURFACE, Math.min(radiusChunks, 24)));
        if (radiusChunks > 24)  list.add(new Band((byte) 7, Protocol.STEP_SURFACE, Math.min(radiusChunks, 64)));
        if (radiusChunks > 64)  list.add(new Band((byte) 8, Protocol.STEP_SURFACE, Math.min(radiusChunks, 128)));
        if (radiusChunks > 128) list.add(new Band((byte) 9, Protocol.STEP_SURFACE, Math.min(radiusChunks, 256)));
        if (radiusChunks > 256) list.add(new Band((byte) 10, Protocol.STEP_SURFACE, radiusChunks));
        list.add(new Band((byte) 6, Protocol.STEP_FEATURES, Math.min(radiusChunks, Math.max(4, featuresRadiusChunks))));
        this.bands = List.copyOf(list);
    }

    static boolean inRange(DynamicPlanner.Focus focus, SectionStore.Key key, int chunkRadius) {
        int shift = key.detail() - 4;
        long size = 1L << shift;
        long minX = (long) key.sx() << shift, maxX = minX + size - 1;
        long minZ = (long) key.sz() << shift, maxZ = minZ + size - 1;
        long dx = focus.x() < minX ? minX - focus.x() : (focus.x() > maxX ? focus.x() - maxX : 0);
        long dz = focus.z() < minZ ? minZ - focus.z() : (focus.z() > maxZ ? focus.z() - maxZ : 0);
        return dx <= chunkRadius && dz <= chunkRadius;
    }

    boolean wanted(SectionStore.Key key, byte step) {
        if (!dimension.equals(key.dimension()) || !Protocol.validSection(key.detail(), key.sx(), key.sz())) return false;
        if (step == Protocol.STEP_SURFACE && zoomKeys.contains(key)) return true;
        for (var band : bands) {
            if (band.detail != key.detail() || band.step != step) continue;
            for (var f : foci) if (inRange(f, key, band.chunkRadius)) return true;
        }
        return false;
    }

    void refresh(Collection<DynamicPlanner.Focus> players, SectionStore store, Set<DynamicPlanner.Pos> modifiedChunks, long now) {
        refresh(players, List.of(), store, modifiedChunks, now);
    }

    void refresh(Collection<DynamicPlanner.Focus> players, Collection<DynamicPlanner.Focus> zoomTargets,
            SectionStore store, Set<DynamicPlanner.Pos> modifiedChunks, long now) {
        var next = new ArrayList<DynamicPlanner.Focus>();
        for (var f : players) {
            if (next.size() == 8) break;
            if (DynamicPlanner.valid(f.x(), f.z()) && !next.contains(f)) next.add(f);
        }
        foci = List.copyOf(next);
        zoomOrder = buildZoomKeys(zoomTargets);
        zoomKeys = zoomOrder.isEmpty() ? Set.of() : Set.copyOf(zoomOrder);
        deferred.keySet().removeIf(t -> !wanted(t.key, t.step));
        reserved.removeIf(t -> !wanted(t.key, t.step));
        pending.clear();
        if (foci.isEmpty()) return;

        for (var k : zoomOrder) {
            if (pending.size() >= maxPending) break;
            if (store.step(k) >= Protocol.STEP_SURFACE) continue;
            var t = new Task(k, Protocol.STEP_SURFACE);
            if (!reserved.contains(t) && deferred.getOrDefault(t, Long.MIN_VALUE) <= now) {
                pending.add(t);
            }
        }

        for (var band : bands) {
            if (pending.size() >= maxPending) break;
            int shift = band.detail - 4;
            int sRad = Math.floorDiv(band.chunkRadius + (1 << shift) - 1, 1 << shift);
            int targetBudget = Math.max(512, (maxPending - pending.size()) * 2);
            var candidates = new LinkedHashSet<SectionStore.Key>();
            for (int ring = 0; ring <= sRad; ring++) {
                for (var f : foci) {
                    int fSx = Math.floorDiv(f.x(), 1 << shift), fSz = Math.floorDiv(f.z(), 1 << shift);
                    for (int dx = -ring; dx <= ring; dx++) for (int dz = -ring; dz <= ring; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                        var key = new SectionStore.Key(dimension, band.detail, fSx + dx, fSz + dz);
                        if (!Protocol.validSection(key.detail(), key.sx(), key.sz())) continue;
                        if (!inRange(f, key, band.chunkRadius)) continue;
                        if (store.step(key) >= band.step) continue;
                        if (band.detail == 6 && hasModifiedChunk(key, modifiedChunks)) continue;
                        var t = new Task(key, band.step);
                        if (reserved.contains(t) || deferred.getOrDefault(t, Long.MIN_VALUE) > now) continue;
                        candidates.add(key);
                    }
                }
                if (candidates.size() >= targetBudget) break;
            }
            if (candidates.isEmpty()) continue;
            var sorted = new ArrayList<>(candidates);
            sorted.sort(Comparator.comparingLong((SectionStore.Key k) -> distSq(k))
                    .thenComparingInt(SectionStore.Key::sx).thenComparingInt(SectionStore.Key::sz));
            for (var k : sorted) {
                pending.add(new Task(k, band.step));
                if (pending.size() >= maxPending) break;
            }
        }
    }

    private List<SectionStore.Key> buildZoomKeys(Collection<DynamicPlanner.Focus> zoomTargets) {
        if (zoomTargets == null || zoomTargets.isEmpty()) return List.of();
        var out = new LinkedHashSet<SectionStore.Key>();
        for (var zf : zoomTargets) {
            if (!DynamicPlanner.valid(zf.x(), zf.z())) continue;
            boolean nearPlayer = foci.isEmpty();
            for (var pf : foci) {
                if (Math.abs((long) zf.x() - pf.x()) <= 512 && Math.abs((long) zf.z() - pf.z()) <= 512) {
                    nearPlayer = true;
                    break;
                }
            }
            if (!nearPlayer) continue;
            for (byte detail = 9; detail >= 7; detail--) {
                int parentShift = (detail + 1) - 4;
                int psx = Math.floorDiv(zf.x(), 1 << parentShift), psz = Math.floorDiv(zf.z(), 1 << parentShift);
                for (int dx = 0; dx < 2; dx++) for (int dz = 0; dz < 2; dz++) {
                    var k = new SectionStore.Key(dimension, detail, psx * 2 + dx, psz * 2 + dz);
                    if (Protocol.validSection(k.detail(), k.sx(), k.sz())) out.add(k);
                }
            }
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    private static boolean hasModifiedChunk(SectionStore.Key key, Set<DynamicPlanner.Pos> modifiedChunks) {
        if (modifiedChunks.isEmpty()) return false;
        int baseX = key.sx() * 4, baseZ = key.sz() * 4;
        for (int lx = 0; lx < 4; lx++) for (int lz = 0; lz < 4; lz++) {
            if (modifiedChunks.contains(new DynamicPlanner.Pos(baseX + lx, baseZ + lz))) return true;
        }
        return false;
    }

    private long distSq(SectionStore.Key k) {
        long best = Long.MAX_VALUE;
        int cx = k.centerChunkX(), cz = k.centerChunkZ();
        for (var f : foci) {
            long dx = (long) cx - f.x(), dz = (long) cz - f.z();
            best = Math.min(best, dx * dx + dz * dz);
        }
        return best;
    }

    Task next(long now) {
        return next(t -> true, now);
    }

    Task next(java.util.function.Predicate<Task> filter, long now) {
        if (reserved.size() >= maxPending) return null;
        var it = pending.iterator();
        while (it.hasNext()) {
            var t = it.next();
            if (!filter.test(t)) continue;
            it.remove();
            if (!wanted(t.key, t.step) || reserved.contains(t) || deferred.getOrDefault(t, Long.MIN_VALUE) > now) continue;
            reserved.add(t);
            return t;
        }
        return null;
    }

    void complete(Task t) { reserved.remove(t); deferred.remove(t); }
    void defer(Task t, long now) { reserved.remove(t); if (wanted(t.key, t.step)) deferred.put(t, now + retryMillis); }
    void release(Task t) { reserved.remove(t); deferred.remove(t); }
    int pendingCount() { return pending.size(); }
}
