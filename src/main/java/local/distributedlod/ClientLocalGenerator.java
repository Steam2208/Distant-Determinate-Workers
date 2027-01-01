package local.distributedlod;

import com.seibel.distanthorizons.common.wrappers.block.BlockStateWrapper_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper_neoforge;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** In-process deterministic LOD generator running directly on the client from server-synced worldgen state. */
final class ClientLocalGenerator {
    private final String dimension;
    private final int minY;
    private final int height;
    private final int seaLevel;
    private final boolean hasSkyLight;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final LevelHeightAccessor heightAccessor;
    private final Registry<Biome> biomeRegistry;
    private final BiomeManager biomeManager;
    private final StructureManager noopStructures;
    private final WorldGenerationContext worldGenCtx;
    private final ConcurrentHashMap<BlockState, String> blockSerialCache = new ConcurrentHashMap<>();
    private final com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper dhWrapper;
    private final ThreadLocal<DensityFunction> threadSurfaceDensity;
    private final ThreadLocal<Climate.Sampler> threadSampler;

    private ClientLocalGenerator(ClientLevel level, WorldGenBundle.Payload payload, ChunkGenerator generator,
            RandomState randomState) {
        this.dimension = payload.dimension();
        this.minY = payload.minY();
        this.height = payload.height();
        this.seaLevel = payload.seaLevel();
        this.hasSkyLight = payload.hasSkyLight();
        this.generator = generator;
        this.randomState = randomState;
        this.heightAccessor = LevelHeightAccessor.create(minY, height);
        this.biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        this.biomeManager = new BiomeManager((x, y, z) -> generator.getBiomeSource().getNoiseBiome(x, y, z, randomState.sampler()),
                BiomeManager.obfuscateSeed(payload.seed()));
        this.noopStructures = new StructureManager(null, new WorldOptions(payload.seed(), false, false), null) {
            @Override public boolean shouldGenerateStructures() { return false; }
            @Override public boolean hasAnyStructureAt(net.minecraft.core.BlockPos pos) { return false; }
            @Override public java.util.List<net.minecraft.world.level.levelgen.structure.StructureStart> startsForStructure(
                    ChunkPos pos, java.util.function.Predicate<net.minecraft.world.level.levelgen.structure.Structure> pred) {
                return List.of();
            }
            @Override public void fillStartsForStructure(net.minecraft.world.level.levelgen.structure.Structure structure,
                    it.unimi.dsi.fastutil.longs.LongSet chunks,
                    java.util.function.Consumer<net.minecraft.world.level.levelgen.structure.StructureStart> consumer) {}
        };
        this.worldGenCtx = new WorldGenerationContext(generator, heightAccessor);
        this.dhWrapper = ClientLevelWrapper_neoforge.getWrapper(level);
        this.threadSurfaceDensity = (generator instanceof NoiseBasedChunkGenerator)
                ? ThreadLocal.withInitial(() -> buildCachedDensity(randomState.router().finalDensity()))
                : null;
        this.threadSampler = ThreadLocal.withInitial(() -> {
            Climate.Sampler s = randomState.sampler();
            return new Climate.Sampler(
                    buildCachedDensity(s.temperature()),
                    buildCachedDensity(s.humidity()),
                    buildCachedDensity(s.continentalness()),
                    buildCachedDensity(s.erosion()),
                    buildCachedDensity(s.depth()),
                    buildCachedDensity(s.weirdness()),
                    s.spawnTarget());
        });
    }

    /** Wrap FlatCache / Cache2D / CacheOnce per worker thread so 2D splines evaluate only once per column. */
    private static DensityFunction buildCachedDensity(DensityFunction root) {
        var wrapped = new IdentityHashMap<DensityFunction, DensityFunction>();
        return root.mapAll(fn -> wrapped.computeIfAbsent(fn, f -> {
            if (f instanceof DensityFunctions.MarkerOrMarked m) {
                String name = ((Enum<?>) (Object) m.type()).name();
                if (name.equals("FlatCache") || name.equals("Cache2D")) {
                    return new Cache2DNode(m.wrapped());
                }
                if (name.equals("CacheOnce") || name.equals("Interpolated")) {
                    return new Cache3DNode(m.wrapped());
                }
                return m.wrapped();
            }
            return f;
        }));
    }

    private static final class Cache2DNode implements DensityFunction.SimpleFunction {
        private final DensityFunction inner;
        private int lastX = Integer.MIN_VALUE, lastZ = Integer.MIN_VALUE;
        private double lastVal;
        Cache2DNode(DensityFunction inner) { this.inner = inner; }
        @Override public double compute(FunctionContext ctx) {
            int x = ctx.blockX(), z = ctx.blockZ();
            if (x == lastX && z == lastZ) return lastVal;
            double v = inner.compute(ctx);
            lastX = x; lastZ = z; lastVal = v;
            return v;
        }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { return inner.codec(); }
    }

    private static final class Cache3DNode implements DensityFunction.SimpleFunction {
        private final DensityFunction inner;
        private int lastX = Integer.MIN_VALUE, lastY = Integer.MIN_VALUE, lastZ = Integer.MIN_VALUE;
        private double lastVal;
        Cache3DNode(DensityFunction inner) { this.inner = inner; }
        @Override public double compute(FunctionContext ctx) {
            int x = ctx.blockX(), y = ctx.blockY(), z = ctx.blockZ();
            if (x == lastX && y == lastY && z == lastZ) return lastVal;
            double v = inner.compute(ctx);
            lastX = x; lastY = y; lastZ = z; lastVal = v;
            return v;
        }
        @Override public double minValue() { return inner.minValue(); }
        @Override public double maxValue() { return inner.maxValue(); }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { return inner.codec(); }
    }

    static ClientLocalGenerator create(ClientLevel level, byte[] helloData) {
        try {
            var payload = WorldGenBundle.unpack(helloData);
            if (payload == null || !level.dimension().location().toString().equals(payload.dimension())) return null;
            RegistryAccess.Frozen combined = RegistryDataLoader.load(
                    payload.registries(), ResourceProvider.EMPTY, level.registryAccess(), WorldGenBundle.SYNC_DEFS);
            var ops = RegistryOps.create(NbtOps.INSTANCE, combined);
            ChunkGenerator chunkGen = ChunkGenerator.CODEC.parse(ops, payload.generatorTag()).getOrThrow();
            var noiseLookup = combined.lookupOrThrow(Registries.NOISE);
            NoiseGeneratorSettings noiseSettings = chunkGen instanceof NoiseBasedChunkGenerator nbcg
                    ? nbcg.generatorSettings().value() : NoiseGeneratorSettings.dummy();
            RandomState random = RandomState.create(noiseSettings, noiseLookup, payload.seed());
            LabRuntime.LOG.info("DLOD_LOCAL_GENERATOR_READY dim={} generator={} seaLevel={}",
                    payload.dimension(), chunkGen.getClass().getSimpleName(), payload.seaLevel());
            return new ClientLocalGenerator(level, payload, chunkGen, random);
        } catch (Throwable error) {
            LabRuntime.LOG.warn("DLOD_LOCAL_GENERATOR_UNAVAILABLE fallback=viewer", error);
            return null;
        }
    }

    String dimension() { return dimension; }

    byte[] generateSection(byte detail, int sx, int sz, byte step, String profile, BooleanSupplier cancelled) throws IOException {
        if (step == Protocol.STEP_SURFACE || detail > Protocol.MIN_SECTION_DETAIL) {
            return generateRough(detail, sx, sz, profile, cancelled);
        }
        return generateDetailed(sx, sz, profile, cancelled);
    }

    static int refineSolidTop(int lo, int hi, java.util.function.IntPredicate isSolid) {
        while (lo < hi) {
            int mid = lo + ((hi - lo + 1) >> 1);
            if (isSolid.test(mid)) lo = mid;
            else hi = mid - 1;
        }
        return lo + 1;
    }

    private int sampleSurfaceHeight(int x, int z) {
        if (threadSurfaceDensity == null) {
            return generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);
        }
        DensityFunction density = threadSurfaceDensity.get();
        int topStart = Math.min(minY + height - 1, dimension.equals("minecraft:the_nether") ? 120 : 256);
        int midThreshold = Math.min(topStart, 136);
        for (int y = topStart; y > midThreshold; y -= 6) {
            if (density.compute(new DensityFunction.SinglePointContext(x, y, z)) > 0.0) {
                int hi = Math.min(topStart, y + 5);
                return refineSolidTop(y, hi, testY -> density.compute(new DensityFunction.SinglePointContext(x, testY, z)) > 0.0);
            }
        }
        for (int y = midThreshold; y >= minY; y -= 4) {
            if (density.compute(new DensityFunction.SinglePointContext(x, y, z)) > 0.0) {
                int hi = Math.min(topStart, y + 3);
                return refineSolidTop(y, hi, testY -> density.compute(new DensityFunction.SinglePointContext(x, testY, z)) > 0.0);
            }
        }
        return minY + 1;
    }

    private byte[] generateRough(byte detail, int sx, int sz, String profile, BooleanSupplier cancelled) throws IOException {
        int stride = 1 << (detail - 6);
        int originX = sx << detail;
        int originZ = sz << detail;
        int halfStride = stride >> 1;
        int relSea = Math.max(0, Math.min(height, seaLevel - minY));
        int maxSky = hasSkyLight ? 15 : 0;
        String defaultFluid = dimension.equals("minecraft:the_nether") ? "minecraft:lava" : "minecraft:water";
        Climate.Sampler sampler = threadSampler.get();
        var biomeCache = new HashMap<Long, String>(512);
        var biomeSource = generator.getBiomeSource();
        var columns = new ArrayList<List<Protocol.Run>>(4096);
        for (int x = 0; x < 64; x++) {
            if (cancelled.getAsBoolean()) return null;
            int sampleX = originX + x * stride + halfStride;
            int qx = QuartPos.fromBlock(sampleX);
            for (int z = 0; z < 64; z++) {
                int sampleZ = originZ + z * stride + halfStride;
                int topAbs = sampleSurfaceHeight(sampleX, sampleZ);
                int surfaceY = Math.max(1, Math.min(height, topAbs - minY));
                int qy = QuartPos.fromBlock(topAbs);
                int qz = QuartPos.fromBlock(sampleZ);
                long qKey = (((long) qx & 0x3FFFFFFL) << 38) | (((long) qz & 0x3FFFFFFL) << 12) | (qy & 0xFFFL);
                String biomeId = biomeCache.computeIfAbsent(qKey, ignored -> biomeSource
                        .getNoiseBiome(qx, qy, qz, sampler)
                        .unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains"));
                String topBlock = surfaceBlockFor(biomeId, topAbs, seaLevel, dimension);
                String deepBlock = dimension.equals("minecraft:the_nether") ? "minecraft:netherrack"
                        : dimension.equals("minecraft:the_end") ? "minecraft:end_stone"
                        : (topAbs - 5 < 0 ? "minecraft:deepslate" : "minecraft:stone");

                var runs = new ArrayList<Protocol.Run>(4);
                int airBottom = Math.max(surfaceY, relSea);
                if (airBottom < height) runs.add(new Protocol.Run(airBottom, height, 0, maxSky, "minecraft:air", biomeId));
                if (surfaceY < relSea) runs.add(new Protocol.Run(surfaceY, relSea, dimension.equals("minecraft:the_nether") ? 15 : 0,
                        maxSky, defaultFluid, biomeId));
                int topSky = surfaceY < relSea ? Math.max(0, maxSky - 4) : maxSky;
                int topLayerBottom = Math.max(0, surfaceY - Math.min(4, surfaceY));
                if (surfaceY > topLayerBottom) {
                    runs.add(new Protocol.Run(topLayerBottom, surfaceY, 0, topSky, topBlock, biomeId));
                }
                if (topLayerBottom > 0) runs.add(new Protocol.Run(0, topLayerBottom, 0, 0, deepBlock, biomeId));
                columns.add(List.copyOf(runs));
            }
        }
        return Protocol.encodeSection(
                new Protocol.Section(dimension, detail, sx, sz, minY, height, Protocol.STEP_SURFACE, List.copyOf(columns)),
                profile);
    }

    private byte[] generateDetailed(int sx, int sz, String profile, BooleanSupplier cancelled) throws IOException {
        if (!(generator instanceof NoiseBasedChunkGenerator nbcg)) {
            return generateFromColumns(sx, sz, profile, cancelled);
        }
        var columns = new ArrayList<List<Protocol.Run>>(Collections.nCopies(4096, List.of()));
        int baseCx = sx * 4, baseCz = sz * 4;
        for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
            if (cancelled.getAsBoolean()) return null;
            var pos = new ChunkPos(baseCx + ox, baseCz + oz);
            var proto = new ProtoChunk(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
            nbcg.createBiomes(randomState, Blender.empty(), noopStructures, proto).join();
            nbcg.fillFromNoise(Blender.empty(), randomState, noopStructures, proto).join();
            nbcg.buildSurface(proto, worldGenCtx, randomState, noopStructures, biomeManager, biomeRegistry, Blender.empty());
            if (cancelled.getAsBoolean()) return null;
            int colBaseX = ox * 16, colBaseZ = oz * 16;
            for (int lx = 0; lx < 16; lx++) for (int lz = 0; lz < 16; lz++) {
                columns.set((colBaseX + lx) * 64 + (colBaseZ + lz), extractProtoColumn(proto, lx, lz));
            }
        }
        return Protocol.encodeSection(
                new Protocol.Section(dimension, (byte) 6, sx, sz, minY, height, Protocol.STEP_FEATURES, List.copyOf(columns)),
                profile);
    }

    private byte[] generateFromColumns(int sx, int sz, String profile, BooleanSupplier cancelled) throws IOException {
        int originX = sx << 6, originZ = sz << 6;
        var columns = new ArrayList<List<Protocol.Run>>(4096);
        for (int x = 0; x < 64; x++) {
            if (cancelled.getAsBoolean()) return null;
            for (int z = 0; z < 64; z++) {
                int wx = originX + x, wz = originZ + z;
                NoiseColumn col = generator.getBaseColumn(wx, wz, heightAccessor, randomState);
                String biomeId = generator.getBiomeSource()
                        .getNoiseBiome(QuartPos.fromBlock(wx), QuartPos.fromBlock(seaLevel), QuartPos.fromBlock(wz), randomState.sampler())
                        .unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
                columns.add(extractNoiseColumn(col, biomeId));
            }
        }
        return Protocol.encodeSection(
                new Protocol.Section(dimension, (byte) 6, sx, sz, minY, height, Protocol.STEP_FEATURES, List.copyOf(columns)),
                profile);
    }

    private List<Protocol.Run> extractProtoColumn(ProtoChunk chunk, int lx, int lz) {
        var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
        var runs = new ArrayList<Protocol.Run>(16);
        int sky = hasSkyLight ? 15 : 0;
        String curBlock = null, curBiome = null;
        int curTop = height, curSky = sky, curBlockLight = 0;

        for (int ry = height - 1; ry >= 0; ry--) {
            int wy = minY + ry;
            pos.set(lx, wy, lz);
            BlockState state = chunk.getBlockState(pos);
            String blockId = serializeBlock(state);
            String biomeId = chunk.getNoiseBiome(QuartPos.fromBlock(lx), QuartPos.fromBlock(wy), QuartPos.fromBlock(lz))
                    .unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
            int light = sky;
            if (!state.isAir()) {
                sky = state.is(Blocks.WATER) ? Math.max(0, sky - 2) : 0;
            }
            int bLight = state.getLightEmission();
            if (curBlock != null && curBlock.equals(blockId) && curBiome.equals(biomeId) && curSky == light && curBlockLight == bLight) {
                continue;
            }
            if (curBlock != null) {
                runs.add(new Protocol.Run(ry + 1, curTop, curBlockLight, curSky, curBlock, curBiome));
            }
            curBlock = blockId;
            curBiome = biomeId;
            curTop = ry + 1;
            curSky = light;
            curBlockLight = bLight;
        }
        if (curBlock != null) runs.add(new Protocol.Run(0, curTop, curBlockLight, curSky, curBlock, curBiome));
        return List.copyOf(runs);
    }

    private List<Protocol.Run> extractNoiseColumn(NoiseColumn col, String biomeId) {
        var runs = new ArrayList<Protocol.Run>(16);
        int sky = hasSkyLight ? 15 : 0;
        String curBlock = null;
        int curTop = height, curSky = sky, curBlockLight = 0;
        for (int ry = height - 1; ry >= 0; ry--) {
            BlockState state = col.getBlock(minY + ry);
            String blockId = serializeBlock(state);
            int light = sky;
            if (!state.isAir()) sky = state.is(Blocks.WATER) ? Math.max(0, sky - 2) : 0;
            int bLight = state.getLightEmission();
            if (curBlock != null && curBlock.equals(blockId) && curSky == light && curBlockLight == bLight) continue;
            if (curBlock != null) runs.add(new Protocol.Run(ry + 1, curTop, curBlockLight, curSky, curBlock, biomeId));
            curBlock = blockId;
            curTop = ry + 1;
            curSky = light;
            curBlockLight = bLight;
        }
        if (curBlock != null) runs.add(new Protocol.Run(0, curTop, curBlockLight, curSky, curBlock, biomeId));
        return List.copyOf(runs);
    }

    private String serializeBlock(BlockState state) {
        if (state.isAir()) return "minecraft:air";
        return blockSerialCache.computeIfAbsent(state, s -> BlockStateWrapper_neoforge.fromBlockState(s, dhWrapper).getSerialString());
    }

    private static String surfaceBlockFor(String biomeId, int topAbsY, int seaLevel, String dimension) {
        if (dimension.equals("minecraft:the_nether")) return "minecraft:netherrack";
        if (dimension.equals("minecraft:the_end")) return "minecraft:end_stone";
        if (topAbsY < seaLevel - 2) return "minecraft:sand";
        if (biomeId.contains("badlands")) return "minecraft:terracotta";
        if (biomeId.contains("desert") || biomeId.contains("beach")) return "minecraft:sand";
        if (biomeId.contains("snow") || biomeId.contains("frozen") || biomeId.contains("ice") || biomeId.contains("peaks") && topAbsY > 140)
            return "minecraft:snow_block";
        if (biomeId.contains("mushroom")) return "minecraft:mycelium";
        if (topAbsY > 135) return "minecraft:stone";
        return "minecraft:grass_block";
    }
}
