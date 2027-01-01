package local.distributedlod;

import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;

/** Runtime configuration for production multiplayer, overridden cleanly by explicit lab -Ddlod.* JVM flags. */
final class DlodConfig {
    static final ModConfigSpec COMMON_SPEC;
    static final ModConfigSpec.BooleanValue ENABLED;
    static final ModConfigSpec.IntValue RADIUS_CHUNKS;
    static final ModConfigSpec.IntValue FEATURES_RADIUS_CHUNKS;
    static final ModConfigSpec.IntValue MAX_CACHED_SECTIONS;
    static final ModConfigSpec.LongValue MAX_CACHE_BYTES;
    static final ModConfigSpec.LongValue MAX_MEMORY_BYTES;
    static final ModConfigSpec.IntValue WORKER_WINDOW;
    static final ModConfigSpec.IntValue IMPORT_WINDOW;

    static final ModConfigSpec CLIENT_SPEC;
    static final ModConfigSpec.BooleanValue ALLOW_CONTRIBUTION;

    static {
        var common = new ModConfigSpec.Builder();
        common.push("coordinator");
        ENABLED = common.comment("Enable distributed LOD coordination and delivery.")
                .define("enabled", true);
        RADIUS_CHUNKS = common.comment("Maximum LOD render/scheduling chunk radius synced to clients (16..512).")
                .defineInRange("radiusChunks", 512, 16, 512);
        FEATURES_RADIUS_CHUNKS = common.comment("Detail-6 FEATURES generation radius around each player (4..512 chunks).")
                .defineInRange("featuresRadiusChunks", 512, 4, 512);
        MAX_CACHED_SECTIONS = common.comment("Maximum cached sections per dimension DB.")
                .defineInRange("maxCachedSections", 524_288, 64, 1_048_576);
        MAX_CACHE_BYTES = common.comment("Maximum disk cache bytes per dimension DB.")
                .defineInRange("maxCacheBytes", 4L * 1024 * 1024 * 1024, (long) Protocol.MAX_COMPRESSED, 17_179_869_184L);
        MAX_MEMORY_BYTES = common.comment("Maximum in-memory LRU cache bytes per dimension DB.")
                .defineInRange("maxMemoryBytes", 256L * 1024 * 1024, (long) Protocol.MAX_COMPRESSED, 8_589_934_592L);
        WORKER_WINDOW = common.comment("Maximum parallel tasks leased to one contributing client (1..48).")
                .defineInRange("workerWindow", 24, 1, 48);
        IMPORT_WINDOW = common.comment("Maximum unacknowledged import packets in flight per client (1..128).")
                .defineInRange("importWindow", 64, 1, 128);
        common.pop();
        COMMON_SPEC = common.build();

        var client = new ModConfigSpec.Builder();
        client.push("worker");
        ALLOW_CONTRIBUTION = client.comment("Allow this client to contribute deterministic LOD sections when DH Distant Generator Plan is enabled.")
                .define("allowContribution", true);
        client.pop();
        CLIENT_SPEC = client.build();
    }

    static void register(ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, COMMON_SPEC);
        container.registerConfig(ModConfig.Type.CLIENT, CLIENT_SPEC);
    }

    private static int intPropOr(String key, ModConfigSpec.IntValue cfg, int fallback, int min, int max) {
        String raw = System.getProperty(key);
        if (raw != null) {
            return Math.max(min, Math.min(max, Integer.parseInt(raw)));
        }
        try {
            if (COMMON_SPEC.isLoaded()) return Math.max(min, Math.min(max, cfg.get()));
        } catch (Throwable ignored) {}
        return Math.max(min, Math.min(max, fallback));
    }

    private static long longPropOr(String key, ModConfigSpec.LongValue cfg, long fallback, long min, long max) {
        String raw = System.getProperty(key);
        if (raw != null) {
            return Math.max(min, Math.min(max, Long.parseLong(raw)));
        }
        try {
            if (COMMON_SPEC.isLoaded()) return Math.max(min, Math.min(max, cfg.get()));
        } catch (Throwable ignored) {}
        return Math.max(min, Math.min(max, fallback));
    }

    static boolean isEnabled() {
        try {
            if (COMMON_SPEC.isLoaded()) return ENABLED.get();
        } catch (Throwable ignored) {}
        return true;
    }

    static boolean clientAllowsContribution() {
        try {
            if (CLIENT_SPEC.isLoaded()) return ALLOW_CONTRIBUTION.get();
        } catch (Throwable ignored) {}
        return true;
    }

    static int radiusChunks(int labDefault) { return intPropOr("dlod.radiusChunks", RADIUS_CHUNKS, labDefault, 1, 512); }
    static int featuresRadiusChunks() { return intPropOr("dlod.featuresRadiusChunks", FEATURES_RADIUS_CHUNKS, 512, 4, 512); }
    static int maxCachedSections() { return intPropOr("dlod.maxCachedChunks", MAX_CACHED_SECTIONS, 8192, 1, 1_048_576); }
    static long maxCacheBytes() { return longPropOr("dlod.maxCacheBytes", MAX_CACHE_BYTES, 256L * 1024 * 1024, Protocol.MAX_COMPRESSED, 17_179_869_184L); }
    static long maxMemoryBytes() { return longPropOr("dlod.memoryCacheBytes", MAX_MEMORY_BYTES, 64L * 1024 * 1024, Protocol.MAX_COMPRESSED, 8_589_934_592L); }
    static int workerWindow() { return intPropOr("dlod.workerWindow", WORKER_WINDOW, 24, 1, 48); }
    static int importWindow() { return intPropOr("dlod.importWindow", IMPORT_WINDOW, 64, 1, 128); }

    private DlodConfig() {}
}

