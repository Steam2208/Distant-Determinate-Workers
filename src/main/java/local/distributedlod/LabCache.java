package local.distributedlod;

import java.nio.file.Path;

/** Lab-only cache location. A single child name prevents accidental path traversal. */
final class LabCache {
    private LabCache() {}

    static Path directory(String name) {
        if (name == null) return Path.of("dlod-cache");
        if (!name.matches("dlod-cache-[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("dlod.cacheName must be dlod-cache-<unique-label>");
        }
        return Path.of(name);
    }
}
