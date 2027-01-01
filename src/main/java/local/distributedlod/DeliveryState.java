package local.distributedlod;

import java.util.*;
import java.util.function.Predicate;

/** Bounded per-client import window; token-checked ACKs and bounded retry history. */
final class DeliveryState {
    record Pending(DynamicPlanner.Pos pos, byte step, UUID token, long sentAt, int attempts) {}
    private final LinkedHashMap<DynamicPlanner.Pos, Byte> acknowledged = new LinkedHashMap<>();
    private final LinkedHashMap<DynamicPlanner.Pos, Long> cooldown = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, Pending> inFlight = new LinkedHashMap<>();
    private final Set<DynamicPlanner.Pos> inFlightPositions = new HashSet<>();
    private final int limit;
    private final int maxInFlight;
    DeliveryState(int limit) { this(limit, 1); }
    DeliveryState(int limit, int maxInFlight) {
        if (limit < 1 || limit > 65536 || maxInFlight < 1 || maxInFlight > 128)
            throw new IllegalArgumentException("delivery limit");
        this.limit = limit;
        this.maxInFlight = maxInFlight;
    }
    Pending pending() { return inFlight.isEmpty() ? null : inFlight.values().iterator().next(); }
    boolean hasSlot() { return inFlight.size() < maxInFlight; }
    int inFlightCount() { return inFlight.size(); }
    boolean isUnseen(DynamicPlanner.Pos pos) { return !acknowledged.containsKey(pos); }
    boolean eligible(DynamicPlanner.Pos pos, long now) { return eligible(pos, (byte) 0, now); }
    boolean eligible(DynamicPlanner.Pos pos, byte availableStep, long now) {
        return !inFlightPositions.contains(pos) && acknowledged.getOrDefault(pos, (byte) -1) < availableStep
                && cooldown.getOrDefault(pos, Long.MIN_VALUE) <= now;
    }
    Pending begin(DynamicPlanner.Pos pos, long now) { return begin(pos, (byte) 0, now); }
    Pending begin(DynamicPlanner.Pos pos, byte step, long now) {
        if (!hasSlot() || !eligible(pos, step, now)) throw new IllegalStateException("import window full");
        cooldown.remove(pos);
        var p = new Pending(pos, step, UUID.randomUUID(), now, 1);
        inFlight.put(p.token(), p);
        inFlightPositions.add(pos);
        return p;
    }
    Pending retry(long now) {
        var it = inFlight.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            var p = entry.getValue();
            if (now - p.sentAt < 15000) continue;
            if (p.attempts >= 3) {
                it.remove();
                inFlightPositions.remove(p.pos);
                cooldown.put(p.pos, now + 60000);
                while (cooldown.size() > limit) cooldown.remove(cooldown.keySet().iterator().next());
                continue;
            }
            var updated = new Pending(p.pos, p.step, p.token, now, p.attempts + 1);
            entry.setValue(updated);
            return updated;
        }
        return null;
    }
    boolean acknowledge(UUID token, String coordinates) {
        var p = inFlight.get(token);
        if (p == null || !coordinates.equals("imported:" + p.pos.x() + "," + p.pos.z())) return false;
        inFlight.remove(token);
        inFlightPositions.remove(p.pos);
        acknowledged.merge(p.pos, p.step, (a, b) -> (byte) Math.max(a, b));
        while (acknowledged.size() > limit) acknowledged.remove(acknowledged.keySet().iterator().next());
        return true;
    }
    void skip(DynamicPlanner.Pos pos) {
        if (inFlightPositions.remove(pos)) {
            inFlight.values().removeIf(p -> p.pos.equals(pos));
        }
        acknowledged.put(pos, Protocol.STEP_FEATURES);
        while (acknowledged.size() > limit) acknowledged.remove(acknowledged.keySet().iterator().next());
    }
    void cancelOutOfRange(Predicate<DynamicPlanner.Pos> inRange) {
        var it = inFlight.values().iterator();
        while (it.hasNext()) {
            var p = it.next();
            if (!inRange.test(p.pos)) {
                it.remove();
                inFlightPositions.remove(p.pos);
            }
        }
    }
    void cancelPending() {
        inFlight.clear();
        inFlightPositions.clear();
    }
    int rememberedCount() { return acknowledged.size() + cooldown.size(); }
}
