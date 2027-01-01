package local.distributedlod;

import java.util.*;

/** Deterministic bounded nearest-first work queue; no Minecraft state or clock access. */
final class DynamicPlanner {
    static final int LIMIT = 1_875_000;
    record Pos(int x, int z) {}
    record Focus(int x, int z) {}
    private final int radius, maxPending, maxRemembered;
    private final long retryMillis;
    private List<Focus> foci = List.of();
    private final ArrayDeque<Pos> pending = new ArrayDeque<>();
    private final Set<Pos> reserved = new HashSet<>();
    private final LinkedHashSet<Pos> completed = new LinkedHashSet<>();
    private final LinkedHashMap<Pos, Long> deferred = new LinkedHashMap<>();

    DynamicPlanner(int radius, int maxPending, int maxRemembered, long retryMillis) {
        if (radius < 1 || radius > 512 || maxPending < 1 || maxPending > 4096
                || maxRemembered < maxPending || maxRemembered > 1_048_576
                || retryMillis < 1000 || retryMillis > 300000) throw new IllegalArgumentException("planner limits");
        this.radius = radius; this.maxPending = maxPending;
        this.maxRemembered = maxRemembered; this.retryMillis = retryMillis;
    }
    static boolean valid(int x, int z) { return Math.abs((long)x) <= LIMIT && Math.abs((long)z) <= LIMIT; }
    void refresh(Collection<Focus> players, long now) {
        var next = new ArrayList<Focus>();
        for (var focus : players) {
            if (next.size() == 8) break;
            if (valid(focus.x, focus.z) && !next.contains(focus)) next.add(focus);
        }
        foci = List.copyOf(next);
        completed.removeIf(p -> !wanted(p));
        deferred.keySet().removeIf(p -> !wanted(p));
        reserved.removeIf(p -> !wanted(p));
        pending.clear();
        if (foci.isEmpty()) { trim(); return; }
        Comparator<Pos> order = Comparator.comparingLong(this::distance).thenComparingInt(Pos::x).thenComparingInt(Pos::z);
        var top = new PriorityQueue<Pos>(maxPending + 1, order.reversed());
        var seen = new HashSet<Pos>();
        for (int r = 0; r <= radius; r++) {
            if (top.size() >= maxPending && (long) r * r > distance(top.peek())) break;
            for (var focus : foci) {
                if (r == 0) {
                    offerRingPos(focus.x, focus.z, now, top, seen);
                } else {
                    for (int dx = -r; dx <= r; dx++) {
                        offerRingPos((long) focus.x + dx, (long) focus.z - r, now, top, seen);
                        offerRingPos((long) focus.x + dx, (long) focus.z + r, now, top, seen);
                    }
                    for (int dz = -r + 1; dz <= r - 1; dz++) {
                        offerRingPos((long) focus.x - r, (long) focus.z + dz, now, top, seen);
                        offerRingPos((long) focus.x + r, (long) focus.z + dz, now, top, seen);
                    }
                }
            }
        }
        var sorted = new ArrayList<>(top);
        sorted.sort(order);
        pending.addAll(sorted);
        trim();
    }
    private void offerRingPos(long lx, long lz, long now, PriorityQueue<Pos> top, Set<Pos> seen) {
        if (Math.abs(lx) > LIMIT || Math.abs(lz) > LIMIT) return;
        var p = new Pos((int) lx, (int) lz);
        if (!seen.add(p) || completed.contains(p) || reserved.contains(p)
                || deferred.getOrDefault(p, Long.MIN_VALUE) > now) return;
        top.offer(p);
        if (top.size() > maxPending) top.poll();
    }
    private long distance(Pos p) {
        long distance = Long.MAX_VALUE;
        for (var f : foci) {
            long dx = (long)p.x - f.x, dz = (long)p.z - f.z;
            distance = Math.min(distance, dx*dx + dz*dz);
        }
        return distance;
    }
    Pos peek(long now) {
        if (reserved.size() >= maxPending) return null;
        while (!pending.isEmpty()) {
            var p = pending.peekFirst();
            if (!wanted(p) || completed.contains(p) || reserved.contains(p) || deferred.getOrDefault(p, Long.MIN_VALUE) > now) {
                pending.removeFirst();
                continue;
            }
            return p;
        }
        return null;
    }
    long nearestDistanceSq(Pos p) { return distance(p); }
    Pos next(long now) {
        if (reserved.size() >= maxPending) return null;
        while (!pending.isEmpty()) {
            var p = pending.removeFirst();
            if (!wanted(p) || completed.contains(p) || reserved.contains(p) || deferred.getOrDefault(p, Long.MIN_VALUE) > now) continue;
            reserved.add(p); trim(); return p;
        }
        return null;
    }
    void complete(Pos p) { reserved.remove(p); deferred.remove(p); if (wanted(p)) completed.add(p); trim(); }
    void defer(Pos p, long now) { reserved.remove(p); if (wanted(p)) deferred.put(p, now + retryMillis); trim(); }
    void release(Pos p) { reserved.remove(p); deferred.remove(p); }
    boolean wanted(Pos p) {
        if (!valid(p.x, p.z)) return false;
        for (var f : foci) if (Math.abs((long)p.x - f.x) <= radius && Math.abs((long)p.z - f.z) <= radius) return true;
        return false;
    }
    int pendingCount() { return pending.size(); }
    int rememberedCount() { return completed.size() + deferred.size() + reserved.size(); }
    private void trim() {
        while (rememberedCount() > maxRemembered && !completed.isEmpty()) completed.remove(completed.iterator().next());
        while (rememberedCount() > maxRemembered && !deferred.isEmpty()) deferred.remove(deferred.keySet().iterator().next());
    }
}
