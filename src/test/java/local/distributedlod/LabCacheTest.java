package local.distributedlod;

import java.nio.file.Path;

public final class LabCacheTest {
    public static void main(String[] args) {
        if (!LabCache.directory(null).equals(Path.of("dlod-cache"))) throw new AssertionError("default");
        if (!LabCache.directory("dlod-cache-interactive_123").equals(Path.of("dlod-cache-interactive_123"))) throw new AssertionError("fresh");
        String[] invalid = {"", "dlod-cache", "..", "../dlod-cache-new", "D:/dlod-cache-new", "dlod-cache-a/b", "dlod-cache-", "dlod-cache-" + "a".repeat(65)};
        for (String name : invalid) {
            try { LabCache.directory(name); }
            catch (IllegalArgumentException expected) { continue; }
            throw new AssertionError("Accepted invalid cache name: " + name);
        }
        System.out.println("LAB_CACHE_TEST_PASS cases=10");
    }
}
