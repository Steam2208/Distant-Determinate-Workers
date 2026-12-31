package local.distributedlod;

import java.util.*;

/** One unacknowledged import per client; token-checked ACKs and bounded retry history. */
final class DeliveryState {
    record Pending(DynamicPlanner.Pos pos, UUID token, long sentAt, int attempts) {}
    private final LinkedHashSet<DynamicPlanner.Pos> acknowledged = new LinkedHashSet<>();
    private final LinkedHashMap<DynamicPlanner.Pos, Long> cooldown = new LinkedHashMap<>();
    private final int limit;
    private Pending pending;
    DeliveryState(int limit) {
        if (limit < 1 || limit > 65536) throw new IllegalArgumentException("delivery limit");
        this.limit = limit;
    }
    Pending pending() { return pending; }
    boolean eligible(DynamicPlanner.Pos pos, long now) {
        return !acknowledged.contains(pos) && cooldown.getOrDefault(pos, Long.MIN_VALUE) <= now;
    }
    Pending begin(DynamicPlanner.Pos pos, long now) {
        if (pending != null || !eligible(pos, now)) throw new IllegalStateException("import window full");
        cooldown.remove(pos);
        return pending = new Pending(pos, UUID.randomUUID(), now, 1);
    }
    Pending retry(long now) {
        if (pending == null || now - pending.sentAt < 15000) return null;
        if (pending.attempts >= 3) {
            cooldown.put(pending.pos, now + 60000);
            while (cooldown.size() > limit) cooldown.remove(cooldown.keySet().iterator().next());
            pending = null; return null;
        }
        return pending = new Pending(pending.pos, pending.token, now, pending.attempts + 1);
    }
    boolean acknowledge(UUID token, String coordinates) {
        if (pending == null || !pending.token.equals(token)
                || !coordinates.equals("imported:" + pending.pos.x() + "," + pending.pos.z())) return false;
        acknowledged.add(pending.pos);
        while (acknowledged.size() > limit) acknowledged.remove(acknowledged.iterator().next());
        pending = null; return true;
    }
    void skip(DynamicPlanner.Pos pos) {
        if (pending != null && pending.pos.equals(pos)) pending = null;
        acknowledged.add(pos);
        while (acknowledged.size() > limit) acknowledged.remove(acknowledged.iterator().next());
    }
    void cancelPending() { pending = null; }
    int rememberedCount() { return acknowledged.size() + cooldown.size(); }
}
