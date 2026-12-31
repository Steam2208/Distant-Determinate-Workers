package local.distributedlod;

import java.util.Set;

/** Only known proto-chunk statuses are safe for speculative fill; unknown data fails closed. */
final class RealChunkPolicy {
    private static final Set<String> PARTIAL = Set.of("empty", "structure_starts", "structure_references",
            "biomes", "noise", "surface", "carvers", "features", "initialize_light", "light", "spawn");
    static boolean blocksPreliminary(boolean loadedFull, boolean saved, String status) {
        if (loadedFull) return true;
        if (!saved) return false;
        if (status == null) return true;
        String normalized = status.startsWith("minecraft:") ? status.substring(10) : status;
        return !PARTIAL.contains(normalized);
    }
}
