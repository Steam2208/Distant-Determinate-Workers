package local.distributedlod;

import java.util.*;
import java.util.function.Predicate;

/** Bounded per-client native DH section import window; token-checked ACKs and upgrade-aware tracking. */
final class SectionDeliveryState {
    record Pending(SectionStore.Key key, byte step, UUID token, long sentAt, int attempts) {}
    private final LinkedHashMap<SectionStore.Key, Byte> acknowledged = new LinkedHashMap<>();
    private final LinkedHashMap<SectionStore.Key, Long> cooldown = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, Pending> inFlight = new LinkedHashMap<>();
    private final Set<SectionStore.Key> inFlightKeys = new HashSet<>();
    private final int limit;
    private final int maxInFlight;

    SectionDeliveryState(int limit, int maxInFlight) {
        if (limit < 1 || limit > 262_144 || maxInFlight < 1 || maxInFlight > 128)
            throw new IllegalArgumentException("section delivery limit");
        this.limit = limit;
        this.maxInFlight = maxInFlight;
    }

    boolean hasSlot() { return inFlight.size() < maxInFlight; }
    int inFlightCount() { return inFlight.size(); }
    boolean isUnseen(SectionStore.Key key) { return !acknowledged.containsKey(key); }

    boolean eligible(SectionStore.Key key, byte availableStep, long now) {
        return !inFlightKeys.contains(key)
                && acknowledged.getOrDefault(key, (byte) -1) < availableStep
                && cooldown.getOrDefault(key, Long.MIN_VALUE) <= now;
    }

    Pending begin(SectionStore.Key key, byte step, long now) {
        if (!hasSlot() || !eligible(key, step, now)) throw new IllegalStateException("section import window full");
        cooldown.remove(key);
        var p = new Pending(key, step, UUID.randomUUID(), now, 1);
        inFlight.put(p.token(), p);
        inFlightKeys.add(key);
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
                inFlightKeys.remove(p.key);
                cooldown.put(p.key, now + 60000);
                while (cooldown.size() > limit) cooldown.remove(cooldown.keySet().iterator().next());
                continue;
            }
            var updated = new Pending(p.key, p.step, p.token, now, p.attempts + 1);
            entry.setValue(updated);
            return updated;
        }
        return null;
    }

    boolean acknowledge(UUID token, String tag) {
        var p = inFlight.get(token);
        if (p == null) return false;
        String v2 = "imported-sec:" + p.key.dimension() + "," + p.key.detail() + "," + p.key.sx() + "," + p.key.sz();
        String v1 = "imported-sec:" + p.key.detail() + "," + p.key.sx() + "," + p.key.sz();
        if (!tag.equals(v2) && !tag.equals(v1)) return false;
        inFlight.remove(token);
        inFlightKeys.remove(p.key);
        acknowledged.merge(p.key, p.step, (a, b) -> (byte) Math.max(a, b));
        while (acknowledged.size() > limit) acknowledged.remove(acknowledged.keySet().iterator().next());
        return true;
    }

    void skip(SectionStore.Key key) {
        if (inFlightKeys.remove(key)) {
            inFlight.values().removeIf(p -> p.key.equals(key));
        }
        acknowledged.put(key, Protocol.STEP_FEATURES);
        while (acknowledged.size() > limit) acknowledged.remove(acknowledged.keySet().iterator().next());
    }

    void invalidate(SectionStore.Key key) {
        if (inFlightKeys.remove(key)) {
            inFlight.values().removeIf(p -> p.key.equals(key));
        }
        acknowledged.remove(key);
        cooldown.remove(key);
    }

    void cancelOutOfRange(Predicate<SectionStore.Key> inRange) {
        var it = inFlight.values().iterator();
        while (it.hasNext()) {
            var p = it.next();
            if (!inRange.test(p.key)) {
                it.remove();
                inFlightKeys.remove(p.key);
            }
        }
    }
}

