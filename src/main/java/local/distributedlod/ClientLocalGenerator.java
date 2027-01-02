package local.distributedlod;

import com.mojang.serialization.Lifecycle;
import com.seibel.distanthorizons.common.wrappers.block.BlockStateWrapper_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper_neoforge;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.RandomSource;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** In-process deterministic LOD generator running directly on the client from server-synced worldgen state. */
final class ClientLocalGenerator {
    private final String dimension;
    private final ClientLevel level;
    private final long seed;
    private final int minY;
    private final int height;
    private final int seaLevel;
    private final String defaultFluid;
    private final boolean hasSkyLight;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final LevelHeightAccessor heightAccessor;
    private final RegistryAccess registryAccess;
    private final Registry<Biome> biomeRegistry;
    private final BiomeManager biomeManager;
    private final StructureManager noopStructures;
    private final WorldGenerationContext worldGenCtx;
    private final ConcurrentHashMap<BlockState, String> blockSerialCache = new ConcurrentHashMap<>();
    private final com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper dhWrapper;
    private final ThreadLocal<DensityFunction> threadSurfaceDensity;
    private final ThreadLocal<Climate.Sampler> threadSampler;
    private final OrigeonNetherBridge origeonNether;

    private ClientLocalGenerator(ClientLevel level, RegistryAccess registryAccess, WorldGenBundle.Payload payload,
            ChunkGenerator generator, RandomState randomState) {
        this.level = level;
        this.dimension = payload.dimension();
        this.seed = payload.seed();
        this.minY = payload.minY();
        this.height = payload.height();
        this.seaLevel = (generator instanceof NoiseBasedChunkGenerator nbcg)
                ? nbcg.generatorSettings().value().seaLevel()
                : generator.getSeaLevel();
        this.hasSkyLight = payload.hasSkyLight();
        this.generator = generator;
        this.randomState = randomState;
        this.heightAccessor = LevelHeightAccessor.create(minY, height);
        this.registryAccess = registryAccess;
        this.biomeRegistry = registryAccess.registryOrThrow(Registries.BIOME);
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
        this.defaultFluid = (generator instanceof NoiseBasedChunkGenerator nbcg)
                ? serializeBlock(nbcg.generatorSettings().value().defaultFluid())
                : (dimension.equals("minecraft:the_end") ? "minecraft:air"
                : dimension.equals("minecraft:the_nether") ? "minecraft:lava" : "minecraft:water");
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
        this.origeonNether = OrigeonNetherBridge.tryCreate(randomState, this::serializeBlock);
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
            RegistryAccess fullAccess = mergeRegistryAccess(level.registryAccess(), combined);
            var ops = RegistryOps.create(NbtOps.INSTANCE, fullAccess);
            ChunkGenerator chunkGen = ChunkGenerator.CODEC.parse(ops, payload.generatorTag()).getOrThrow();
            var noiseLookup = fullAccess.lookupOrThrow(Registries.NOISE);
            NoiseGeneratorSettings noiseSettings = chunkGen instanceof NoiseBasedChunkGenerator nbcg
                    ? nbcg.generatorSettings().value() : NoiseGeneratorSettings.dummy();
            RandomState random = RandomState.create(noiseSettings, noiseLookup, payload.seed());
            LabRuntime.LOG.info("DLOD_LOCAL_GENERATOR_READY dim={} generator={} seaLevel={}",
                    payload.dimension(), chunkGen.getClass().getSimpleName(), payload.seaLevel());
            return new ClientLocalGenerator(level, fullAccess, payload, chunkGen, random);
        } catch (Throwable error) {
            LabRuntime.LOG.warn("DLOD_LOCAL_GENERATOR_UNAVAILABLE fallback=viewer", error);
            return null;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static RegistryAccess mergeRegistryAccess(RegistryAccess base, RegistryAccess extra) {
        var byKey = new LinkedHashMap<ResourceKey<? extends Registry<?>>, Registry<?>>();
        base.registries().forEach(e -> byKey.put(e.key(), e.value()));
        extra.registries().forEach(e -> byKey.put(e.key(), e.value()));
        if (!byKey.containsKey(Registries.STRUCTURE)) {
            byKey.put(Registries.STRUCTURE, new MappedRegistry<>(Registries.STRUCTURE, Lifecycle.stable()).freeze());
        }
        return new RegistryAccess.Frozen() {
            @Override
            public <E> Optional<Registry<E>> registry(ResourceKey<? extends Registry<? extends E>> key) {
                return Optional.ofNullable((Registry<E>) byKey.get(key));
            }

            @Override
            public java.util.stream.Stream<RegistryEntry<?>> registries() {
                return byKey.entrySet().stream().map(e -> new RegistryEntry<>((ResourceKey) e.getKey(), (Registry) e.getValue()));
            }
        };
    }

    String dimension() { return dimension; }

    byte[] generateSection(byte detail, int sx, int sz, byte step, String profile, BooleanSupplier cancelled) throws IOException {
        if (origeonNether != null) {
            return generateOrigeonNether(detail, sx, sz, step, profile, cancelled);
        }
        if (step == Protocol.STEP_SURFACE || detail > Protocol.MIN_SECTION_DETAIL) {
            return generateRough(detail, sx, sz, profile, cancelled);
        }
        return generateDetailed(sx, sz, profile, cancelled);
    }

    private byte[] generateOrigeonNether(byte detail, int sx, int sz, byte step, String profile, BooleanSupplier cancelled)
            throws IOException {
        int baseStep = detail >= 9 ? 8 : (detail == 8 ? 4 : ((detail == 7 || step == Protocol.STEP_SURFACE) ? 2 : 1));
        for (int yStep = baseStep; yStep <= 8; yStep *= 2) {
            try {
                return encodeOrigeonNether(detail, sx, sz, step, profile, yStep, cancelled);
            } catch (IOException sizeOrEncodeError) {
                if (cancelled.getAsBoolean() || yStep >= 8) throw sizeOrEncodeError;
            }
        }
        throw new IOException("origeon nether encode overflow");
    }

    private byte[] encodeOrigeonNether(byte detail, int sx, int sz, byte step, String profile, int yStep,
            BooleanSupplier cancelled) throws IOException {
        int stride = 1 << (detail - 6);
        int originX = sx << detail;
        int originZ = sz << detail;
        int halfStride = stride >> 1;
        int maxAbs = minY + height;
        int bedrockRelTop = Math.min(height, 4);
        int startAbs = minY + bedrockRelTop;
        var columns = new ArrayList<List<Protocol.Run>>(4096);
        var runs = new ArrayList<Protocol.Run>(16);
        for (int x = 0; x < 64; x++) {
            if (cancelled.getAsBoolean()) return null;
            int wx = originX + x * stride + halfStride;
            for (int z = 0; z < 64; z++) {
                int wz = originZ + z * stride + halfStride;
                runs.clear();
                if (bedrockRelTop > 0) {
                    runs.add(new Protocol.Run(0, bedrockRelTop, 0, 0, origeonNether.bedrock, OrigeonNetherBridge.WASTES_ID));
                }
                int colTopAbs = Math.min(maxAbs, Math.max(-31, origeonNether.columnTop(wx, wz)));
                int[] glow = origeonNether.glowRange(wx, wz);
                String curBlock = null;
                String curBiome = OrigeonNetherBridge.WASTES_ID;
                int curStartRel = bedrockRelTop;
                int curLight = 0;
                int lastSolidTopRel = -1;
                int lastSolidTopAbs = Integer.MIN_VALUE;
                String lastSolidBlock = null;
                String lastSolidBiome = OrigeonNetherBridge.WASTES_ID;
                for (int yAbs = startAbs; yAbs < colTopAbs; yAbs += yStep) {
                    byte kind = origeonNether.block(wx, yAbs, wz);
                    String biomeId = OrigeonNetherBridge.WASTES_ID;
                    String block;
                    switch (kind) {
                        case 0 -> {
                            int bOrd = origeonNether.biomeOrdinal(wx, yAbs, wz);
                            biomeId = OrigeonNetherBridge.biomeId(bOrd);
                            if (origeonNether.block(wx, yAbs + yStep, wz) != -1 || yAbs < -32) {
                                block = origeonNether.netherrack;
                            } else {
                                block = switch (bOrd) {
                                    case 1 -> origeonNether.crimsonNylium;
                                    case 2 -> origeonNether.warpedNylium;
                                    case 3 -> origeonNether.soulSand;
                                    case 4 -> origeonNether.basalt;
                                    default -> origeonNether.netherrack;
                                };
                            }
                        }
                        case 1 -> block = switch (origeonNether.bark(wx, yAbs, wz)) {
                            case 0 -> origeonNether.magma;
                            case 1 -> origeonNether.netherrack;
                            case 2 -> origeonNether.soulSand;
                            default -> origeonNether.soulSoil;
                        };
                        case 2 -> block = origeonNether.shroomlight(wx, yAbs, wz)
                                ? origeonNether.shroomlight : origeonNether.glowstone;
                        case 3 -> block = origeonNether.magma;
                        case 5, 6 -> block = origeonNether.weepingVines;
                        case 7, 8 -> block = origeonNether.twistingVines;
                        case 9 -> block = origeonNether.ancientDebris;
                        case 10 -> block = origeonNether.bark(wx, yAbs, wz) == 0
                                ? origeonNether.magma : origeonNether.basalt;
                        default -> block = yAbs < -32 ? origeonNether.lava : origeonNether.air;
                    }
                    if (block != origeonNether.air && block != origeonNether.lava) {
                        int topAbs = Math.min(colTopAbs, yAbs + yStep);
                        lastSolidTopAbs = topAbs;
                        lastSolidTopRel = topAbs - minY;
                        lastSolidBlock = block;
                        lastSolidBiome = biomeId;
                    }
                    int light;
                    if (block == origeonNether.air) {
                        light = OrigeonNetherBridge.airLight(yAbs, glow);
                    } else if (block == origeonNether.lava || block == origeonNether.glowstone
                            || block == origeonNether.shroomlight || block == origeonNether.magma) {
                        light = 15;
                    } else {
                        light = 0;
                    }
                    if (curBlock != null && (curBlock != block || curLight != light || curBiome != biomeId)) {
                        runs.add(new Protocol.Run(curStartRel, yAbs - minY, curLight, 0, curBlock, curBiome));
                        curBlock = block;
                        curBiome = biomeId;
                        curStartRel = yAbs - minY;
                        curLight = light;
                    } else if (curBlock == null) {
                        curBlock = block;
                        curBiome = biomeId;
                        curStartRel = yAbs - minY;
                        curLight = light;
                    }
                }
                int colTopRel = Math.max(bedrockRelTop, colTopAbs - minY);
                boolean placedFungus = false;
                if (detail <= 8 && lastSolidBlock != null && lastSolidTopAbs >= -32
                        && (colTopRel - lastSolidTopRel) <= yStep + 2
                        && (lastSolidBlock == origeonNether.crimsonNylium || lastSolidBlock == origeonNether.warpedNylium)) {
                    var treeSpec = lastSolidBlock == origeonNether.crimsonNylium
                            ? OrigeonNetherBridge.CRIMSON_FUNGUS : OrigeonNetherBridge.WARPED_FUNGUS;
                    var canopy = sampleCanopy(wx, wz, detail, treeSpec, seed);
                    if (canopy != null && lastSolidTopRel + canopy.leafTopOffset <= height) {
                        if (curBlock != null && curBlock != origeonNether.air && lastSolidTopRel > curStartRel) {
                            runs.add(new Protocol.Run(curStartRel, Math.min(lastSolidTopRel, colTopRel), curLight, 0, curBlock, curBiome));
                        }
                        int leafBottom = Math.min(height, lastSolidTopRel + canopy.leafBottomOffset);
                        int leafTop = Math.min(height, lastSolidTopRel + canopy.leafTopOffset);
                        int baseAirLight = OrigeonNetherBridge.airLight(lastSolidTopAbs, glow);
                        if (leafBottom > lastSolidTopRel) {
                            runs.add(new Protocol.Run(lastSolidTopRel, leafBottom, canopy.trunk ? 0 : baseAirLight, 0,
                                    canopy.trunk ? origeonNether.stemFor(lastSolidBlock) : origeonNether.air, lastSolidBiome));
                        }
                        if (leafTop > leafBottom) {
                            boolean glowAccent = (mixHash(wx, wz, seed ^ 0x4A7C159E3779B97FL) & 15L) == 0L;
                            runs.add(new Protocol.Run(leafBottom, leafTop, glowAccent ? 15 : 0, 0,
                                    glowAccent ? origeonNether.shroomlight : origeonNether.wartFor(lastSolidBlock),
                                    lastSolidBiome));
                        }
                        if (leafTop < height) {
                            runs.add(new Protocol.Run(leafTop, height, OrigeonNetherBridge.airLight(colTopAbs, glow),
                                    0, origeonNether.air, OrigeonNetherBridge.WASTES_ID));
                        }
                        placedFungus = true;
                    }
                }
                if (!placedFungus) {
                    if (curBlock != null && colTopRel > curStartRel) {
                        runs.add(new Protocol.Run(curStartRel, colTopRel, curLight, 0, curBlock, curBiome));
                    }
                    if (colTopRel < height) {
                        runs.add(new Protocol.Run(colTopRel, height, OrigeonNetherBridge.airLight(colTopAbs, glow),
                                0, origeonNether.air, OrigeonNetherBridge.WASTES_ID));
                    }
                }
                Collections.reverse(runs);
                columns.add(List.copyOf(runs));
            }
        }
        return Protocol.encodeSection(
                new Protocol.Section(dimension, detail, sx, sz, minY, height, step, List.copyOf(columns)),
                profile);
    }

    private static final class OrigeonNetherBridge {
        static final String WASTES_ID = "minecraft:nether_wastes";
        private static final String[] BIOME_IDS = {
                "minecraft:nether_wastes",
                "minecraft:crimson_forest",
                "minecraft:warped_forest",
                "minecraft:soul_sand_valley",
                "minecraft:basalt_deltas"
        };

        private static final RoughTree CRIMSON_FUNGUS = new RoughTree(
                "minecraft:nether_wart_block", "minecraft:crimson_stem", 7, 650, 5, 10, 2, false);
        private static final RoughTree WARPED_FUNGUS = new RoughTree(
                "minecraft:warped_wart_block", "minecraft:warped_stem", 7, 650, 5, 10, 2, false);

        private final Object netherModel;
        private final MethodHandle columnTopMh;
        private final MethodHandle glowRangeMh;
        private final MethodHandle blockMh;
        private final MethodHandle barkMh;
        private final MethodHandle shroomlightMh;
        private final MethodHandle biomeMh;
        final String air, bedrock, lava, netherrack, crimsonNylium, warpedNylium, soulSand, soulSoil,
                basalt, magma, glowstone, shroomlight, ancientDebris, weepingVines, twistingVines,
                crimsonStem, warpedStem, netherWartBlock, warpedWartBlock;

        private OrigeonNetherBridge(Object netherModel, MethodHandle columnTopMh, MethodHandle glowRangeMh,
                MethodHandle blockMh, MethodHandle barkMh, MethodHandle shroomlightMh, MethodHandle biomeMh,
                java.util.function.Function<BlockState, String> serializer) {
            this.netherModel = netherModel;
            this.columnTopMh = columnTopMh;
            this.glowRangeMh = glowRangeMh;
            this.blockMh = blockMh;
            this.barkMh = barkMh;
            this.shroomlightMh = shroomlightMh;
            this.biomeMh = biomeMh;
            this.air = serializer.apply(Blocks.AIR.defaultBlockState());
            this.bedrock = serializer.apply(Blocks.BEDROCK.defaultBlockState());
            this.lava = serializer.apply(Blocks.LAVA.defaultBlockState());
            this.netherrack = serializer.apply(Blocks.NETHERRACK.defaultBlockState());
            this.crimsonNylium = serializer.apply(Blocks.CRIMSON_NYLIUM.defaultBlockState());
            this.warpedNylium = serializer.apply(Blocks.WARPED_NYLIUM.defaultBlockState());
            this.soulSand = serializer.apply(Blocks.SOUL_SAND.defaultBlockState());
            this.soulSoil = serializer.apply(Blocks.SOUL_SOIL.defaultBlockState());
            this.basalt = serializer.apply(Blocks.BASALT.defaultBlockState());
            this.magma = serializer.apply(Blocks.MAGMA_BLOCK.defaultBlockState());
            this.glowstone = serializer.apply(Blocks.GLOWSTONE.defaultBlockState());
            this.shroomlight = serializer.apply(Blocks.SHROOMLIGHT.defaultBlockState());
            this.ancientDebris = serializer.apply(Blocks.ANCIENT_DEBRIS.defaultBlockState());
            this.weepingVines = serializer.apply(Blocks.WEEPING_VINES_PLANT.defaultBlockState());
            this.twistingVines = serializer.apply(Blocks.TWISTING_VINES_PLANT.defaultBlockState());
            this.crimsonStem = serializer.apply(Blocks.CRIMSON_STEM.defaultBlockState());
            this.warpedStem = serializer.apply(Blocks.WARPED_STEM.defaultBlockState());
            this.netherWartBlock = serializer.apply(Blocks.NETHER_WART_BLOCK.defaultBlockState());
            this.warpedWartBlock = serializer.apply(Blocks.WARPED_WART_BLOCK.defaultBlockState());
        }

        String stemFor(String nylium) {
            return nylium == crimsonNylium ? crimsonStem : warpedStem;
        }

        String wartFor(String nylium) {
            return nylium == crimsonNylium ? netherWartBlock : warpedWartBlock;
        }

        static OrigeonNetherBridge tryCreate(RandomState randomState,
                java.util.function.Function<BlockState, String> serializer) {
            try {
                Class<?> holderCls = Class.forName("dev.origeon.world.ModelHolder");
                if (!holderCls.isInstance(randomState)) return null;
                boolean isNether = (boolean) holderCls.getMethod("origeon$nether").invoke(randomState);
                if (!isNether) return null;
                Object worldModel = holderCls.getMethod("origeon$model").invoke(randomState);
                if (worldModel == null) return null;
                Object netherModel = worldModel.getClass().getMethod("nether").invoke(worldModel);
                if (netherModel == null) return null;
                Class<?> nmCls = netherModel.getClass();
                var lookup = MethodHandles.publicLookup();
                var columnTopMh = lookup.unreflect(nmCls.getMethod("columnTop", int.class, int.class))
                        .asType(MethodType.methodType(int.class, Object.class, int.class, int.class));
                var glowRangeMh = lookup.unreflect(nmCls.getMethod("glowRange", int.class, int.class))
                        .asType(MethodType.methodType(int[].class, Object.class, int.class, int.class));
                var blockMh = lookup.unreflect(nmCls.getMethod("block", int.class, int.class, int.class))
                        .asType(MethodType.methodType(byte.class, Object.class, int.class, int.class, int.class));
                var barkMh = lookup.unreflect(nmCls.getMethod("bark", int.class, int.class, int.class))
                        .asType(MethodType.methodType(int.class, Object.class, int.class, int.class, int.class));
                var shroomlightMh = lookup.unreflect(nmCls.getMethod("shroomlight", int.class, int.class, int.class))
                        .asType(MethodType.methodType(boolean.class, Object.class, int.class, int.class, int.class));
                var biomeMh = lookup.unreflect(nmCls.getMethod("biome", int.class, int.class, int.class))
                        .asType(MethodType.methodType(Enum.class, Object.class, int.class, int.class, int.class));
                LabRuntime.LOG.info("DLOD_ORIGEON_NETHER_READY");
                return new OrigeonNetherBridge(netherModel, columnTopMh, glowRangeMh, blockMh, barkMh,
                        shroomlightMh, biomeMh, serializer);
            } catch (ClassNotFoundException ignored) {
                return null;
            } catch (Throwable err) {
                LabRuntime.LOG.warn("DLOD_ORIGEON_NETHER_BRIDGE_FAILED", err);
                return null;
            }
        }

        int columnTop(int x, int z) {
            try { return (int) columnTopMh.invokeExact(netherModel, x, z); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        int[] glowRange(int x, int z) {
            try { return (int[]) glowRangeMh.invokeExact(netherModel, x, z); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        byte block(int x, int y, int z) {
            try { return (byte) blockMh.invokeExact(netherModel, x, y, z); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        int bark(int x, int y, int z) {
            try { return (int) barkMh.invokeExact(netherModel, x, y, z); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        boolean shroomlight(int x, int y, int z) {
            try { return (boolean) shroomlightMh.invokeExact(netherModel, x, y, z); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        int biomeOrdinal(int x, int y, int z) {
            try { return ((Enum<?>) biomeMh.invokeExact(netherModel, x, y, z)).ordinal(); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        static String biomeId(int ord) {
            return ord >= 0 && ord < BIOME_IDS.length ? BIOME_IDS[ord] : WASTES_ID;
        }

        static int airLight(int y, int[] glow) {
            int light = Math.max(5, 15 - Math.abs(y + 32));
            if (glow != null) {
                int dist = y < glow[0] ? glow[0] - y : (y > glow[1] ? y - glow[1] : 0);
                light = Math.max(light, 15 - dist);
            }
            int clamped = Math.min(15, Math.max(0, light));
            return clamped >= 14 ? 15 : ((clamped + 1) / 3) * 3;
        }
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
            int base = generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, heightAccessor, randomState);
            return base <= minY ? Integer.MIN_VALUE : base;
        }
        DensityFunction density = threadSurfaceDensity.get();
        int topStart = Math.min(minY + height - 1, dimension.equals("minecraft:the_nether") ? 120
                : dimension.equals("minecraft:the_end") ? 128 : 256);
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
        return Integer.MIN_VALUE;
    }

    private int sampleIslandBottom(int x, int z, int topAbs) {
        if (threadSurfaceDensity == null || !dimension.equals("minecraft:the_end")) return minY;
        DensityFunction density = threadSurfaceDensity.get();
        if (density.compute(new DensityFunction.SinglePointContext(x, minY, z)) > 0.0) return minY;
        int limit = Math.max(minY, topAbs - 1);
        for (int y = minY + 4; y <= limit; y += 4) {
            if (density.compute(new DensityFunction.SinglePointContext(x, y, z)) > 0.0) {
                int lo = Math.max(minY, y - 4), hi = y;
                while (lo < hi) {
                    int mid = lo + ((hi - lo) >> 1);
                    if (density.compute(new DensityFunction.SinglePointContext(x, mid, z)) > 0.0) hi = mid;
                    else lo = mid + 1;
                }
                return lo;
            }
        }
        return Math.max(minY, topAbs - 1);
    }

    private byte[] generateRough(byte detail, int sx, int sz, String profile, BooleanSupplier cancelled) throws IOException {
        int stride = 1 << (detail - 6);
        int originX = sx << detail;
        int originZ = sz << detail;
        int halfStride = stride >> 1;
        int relSea = Math.max(0, Math.min(height, seaLevel - minY));
        boolean hasFluidOcean = !defaultFluid.equals("minecraft:air") && relSea > 0;
        int maxSky = hasSkyLight ? 15 : 0;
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
                int qy = QuartPos.fromBlock(topAbs == Integer.MIN_VALUE ? seaLevel : topAbs);
                int qz = QuartPos.fromBlock(sampleZ);
                long qKey = (((long) qx & 0x3FFFFFFL) << 38) | (((long) qz & 0x3FFFFFFL) << 12) | (qy & 0xFFFL);
                String biomeId = biomeCache.computeIfAbsent(qKey, ignored -> biomeSource
                        .getNoiseBiome(qx, qy, qz, sampler)
                        .unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains"));
                if (topAbs == Integer.MIN_VALUE) {
                    if (!hasFluidOcean) {
                        columns.add(List.of(new Protocol.Run(0, height, 0, maxSky, "minecraft:air", biomeId)));
                    } else {
                        var voidRuns = new ArrayList<Protocol.Run>(2);
                        if (relSea < height) voidRuns.add(new Protocol.Run(relSea, height, 0, maxSky, "minecraft:air", biomeId));
                        voidRuns.add(new Protocol.Run(0, relSea, dimension.equals("minecraft:the_nether") ? 15 : 0,
                                maxSky, defaultFluid, biomeId));
                        columns.add(List.copyOf(voidRuns));
                    }
                    continue;
                }
                int surfaceY = Math.max(1, Math.min(height, topAbs - minY));
                int bottomY = dimension.equals("minecraft:the_end")
                        ? Math.max(0, Math.min(surfaceY - 1, sampleIslandBottom(sampleX, sampleZ, topAbs) - minY))
                        : 0;
                String topBlock = surfaceBlockFor(biomeId, topAbs, seaLevel, dimension);
                String deepBlock = dimension.equals("minecraft:the_nether") ? "minecraft:netherrack"
                        : dimension.equals("minecraft:the_end") ? "minecraft:end_stone"
                        : (topAbs - 5 < 0 ? "minecraft:deepslate" : "minecraft:stone");

                var runs = new ArrayList<Protocol.Run>(6);
                CanopySample canopy = null;
                if (hasFluidOcean && surfaceY >= relSea && topAbs >= seaLevel
                        && !topBlock.equals("minecraft:stone")
                        && !topBlock.equals("minecraft:sand")
                        && !topBlock.equals("minecraft:terracotta")) {
                    RoughTree spec = roughTreeFor(biomeId, topAbs, dimension);
                    if (spec != null) {
                        canopy = sampleCanopy(sampleX, sampleZ, detail, spec, seed);
                    }
                }
                if (canopy != null) {
                    int leafTop = Math.min(height, surfaceY + canopy.leafTopOffset);
                    int leafBottom = Math.min(leafTop, surfaceY + canopy.leafBottomOffset);
                    if (leafTop < height) runs.add(new Protocol.Run(leafTop, height, 0, maxSky, "minecraft:air", biomeId));
                    if (leafTop > leafBottom) runs.add(new Protocol.Run(leafBottom, leafTop, 0, maxSky, canopy.leafBlock, biomeId));
                    if (leafBottom > surfaceY) {
                        runs.add(new Protocol.Run(surfaceY, leafBottom, 0, Math.max(0, maxSky - 3),
                                canopy.trunk ? canopy.logBlock : "minecraft:air", biomeId));
                    }
                    int topSky = Math.max(0, maxSky - 3);
                    int topLayerBottom = Math.max(bottomY, surfaceY - Math.min(4, surfaceY - bottomY));
                    if (surfaceY > topLayerBottom) {
                        runs.add(new Protocol.Run(topLayerBottom, surfaceY, 0, topSky, topBlock, biomeId));
                    }
                    if (topLayerBottom > bottomY) runs.add(new Protocol.Run(bottomY, topLayerBottom, 0, 0, deepBlock, biomeId));
                    if (bottomY > 0) runs.add(new Protocol.Run(0, bottomY, 0, 0, "minecraft:air", biomeId));
                } else {
                    int airBottom = hasFluidOcean ? Math.max(surfaceY, relSea) : surfaceY;
                    if (airBottom < height) runs.add(new Protocol.Run(airBottom, height, 0, maxSky, "minecraft:air", biomeId));
                    if (hasFluidOcean && surfaceY < relSea) {
                        runs.add(new Protocol.Run(surfaceY, relSea, dimension.equals("minecraft:the_nether") ? 15 : 0,
                                maxSky, defaultFluid, biomeId));
                    }
                    int topSky = (hasFluidOcean && surfaceY < relSea) ? Math.max(0, maxSky - 4) : maxSky;
                    int topLayerBottom = Math.max(bottomY, surfaceY - Math.min(4, surfaceY - bottomY));
                    if (surfaceY > topLayerBottom) {
                        runs.add(new Protocol.Run(topLayerBottom, surfaceY, 0, topSky, topBlock, biomeId));
                    }
                    if (topLayerBottom > bottomY) runs.add(new Protocol.Run(bottomY, topLayerBottom, 0, 0, deepBlock, biomeId));
                    if (bottomY > 0) runs.add(new Protocol.Run(0, bottomY, 0, 0, "minecraft:air", biomeId));
                }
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
        var grid = new ProtoChunk[6][6];
        var heightTypes = EnumSet.of(
                Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.WORLD_SURFACE);
        for (int gx = 0; gx < 6; gx++) for (int gz = 0; gz < 6; gz++) {
            if (cancelled.getAsBoolean()) return null;
            var pos = new ChunkPos(baseCx - 1 + gx, baseCz - 1 + gz);
            var proto = new ProtoChunk(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
            nbcg.createBiomes(randomState, Blender.empty(), noopStructures, proto).join();
            proto.setPersistedStatus(ChunkStatus.BIOMES);
            nbcg.fillFromNoise(Blender.empty(), randomState, noopStructures, proto).join();
            proto.setPersistedStatus(ChunkStatus.NOISE);
            nbcg.buildSurface(proto, worldGenCtx, randomState, noopStructures, biomeManager, biomeRegistry, Blender.empty());
            proto.setPersistedStatus(ChunkStatus.SURFACE);
            Heightmap.primeHeightmaps(proto, heightTypes);
            grid[gx][gz] = proto;
        }
        var wgLevel = new LocalWorldGenLevel(level, registryAccess, seed, seaLevel, minY, height,
                biomeManager, nbcg, threadSampler.get(), baseCx, baseCz, grid);
        for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
            if (cancelled.getAsBoolean()) return null;
            nbcg.applyBiomeDecoration(wgLevel, grid[ox + 1][oz + 1], noopStructures);
            grid[ox + 1][oz + 1].setPersistedStatus(ChunkStatus.FEATURES);
        }
        for (int ox = 0; ox < 4; ox++) for (int oz = 0; oz < 4; oz++) {
            if (cancelled.getAsBoolean()) return null;
            var proto = grid[ox + 1][oz + 1];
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
                sky = (state.is(Blocks.WATER) || state.is(BlockTags.LEAVES)) ? Math.max(0, sky - 2) : 0;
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
        if (biomeId.contains("snow") || biomeId.contains("frozen") || biomeId.contains("ice")
                || biomeId.contains("grove") || (biomeId.contains("peaks") && topAbsY > 140))
            return "minecraft:snow_block";
        if (biomeId.contains("old_growth") && biomeId.contains("taiga")) return "minecraft:podzol";
        if (biomeId.contains("mushroom")) return "minecraft:mycelium";
        if (topAbsY > 135) return "minecraft:stone";
        return "minecraft:grass_block";
    }

    private record RoughTree(String leafBlock, String logBlock, int spacing, int chancePermille, int minH, int maxH,
            int clearGap, boolean darkForest) {}

    private record CanopySample(String leafBlock, String logBlock, int leafBottomOffset, int leafTopOffset, boolean trunk) {}

    private static RoughTree roughTreeFor(String biomeId, int topAbsY, String dimension) {
        if (!dimension.equals("minecraft:overworld")) return null;
        if (biomeId.contains("dark_forest")) {
            return new RoughTree("minecraft:dark_oak_leaves", "minecraft:dark_oak_log", 5, 830, 5, 8, 2, true);
        }
        if (biomeId.contains("birch")) {
            return new RoughTree("minecraft:birch_leaves", "minecraft:birch_log", 6, 700, 5, 9, 2, false);
        }
        if (biomeId.contains("old_growth") && biomeId.contains("taiga")) {
            return new RoughTree("minecraft:spruce_leaves", "minecraft:spruce_log", 6, 760, 7, 13, 1, false);
        }
        if (biomeId.contains("taiga") || biomeId.contains("grove") || biomeId.contains("windswept_forest")) {
            return new RoughTree("minecraft:spruce_leaves", "minecraft:spruce_log", 6, 620, 5, 10, 1, false);
        }
        if (biomeId.contains("sparse_jungle")) {
            return new RoughTree("minecraft:jungle_leaves", "minecraft:jungle_log", 8, 360, 5, 9, 2, false);
        }
        if (biomeId.contains("jungle")) {
            return new RoughTree("minecraft:jungle_leaves", "minecraft:jungle_log", 5, 860, 6, 14, 3, false);
        }
        if (biomeId.contains("cherry")) {
            return new RoughTree("minecraft:cherry_leaves", "minecraft:cherry_log", 7, 560, 5, 7, 2, false);
        }
        if (biomeId.contains("mangrove")) {
            return new RoughTree("minecraft:mangrove_leaves", "minecraft:mangrove_log", 6, 660, 5, 8, 2, false);
        }
        if (biomeId.contains("swamp")) {
            return new RoughTree("minecraft:oak_leaves", "minecraft:oak_log", 7, 480, 4, 6, 2, false);
        }
        if (biomeId.contains("savanna")) {
            return new RoughTree("minecraft:acacia_leaves", "minecraft:acacia_log", 10, 280, 5, 7, 3, false);
        }
        if (biomeId.contains("forest")) {
            return new RoughTree("minecraft:oak_leaves", "minecraft:oak_log", 6, 700, 4, 7, 2, false);
        }
        if (biomeId.contains("wooded_badlands") && topAbsY > 82) {
            return new RoughTree("minecraft:oak_leaves", "minecraft:oak_log", 8, 350, 4, 5, 1, false);
        }
        if (biomeId.contains("meadow") || biomeId.contains("plains")) {
            return new RoughTree("minecraft:oak_leaves", "minecraft:oak_log", 16, 95, 4, 6, 2, false);
        }
        return null;
    }

    private static CanopySample sampleCanopy(int x, int z, byte detail, RoughTree tree, long seed) {
        long macro = smoothClumpPermille(x, z, seed ^ 0x517CC1B727220A95L);
        if (detail >= 8) {
            long h = mixHash(x, z, seed ^ 0x9E3779B97F4A7C15L);
            int localChance = (int) ((tree.chancePermille * (650L + macro * 550L / 1024L)) / 1000L);
            if ((h & 1023L) >= localChance) return null;
            int span = Math.max(1, tree.maxH - tree.minH + 1);
            int topH = tree.minH + (int) (((h >>> 10) & 0xFFL) % span);
            String leaf = pickLeaf(tree, h);
            return new CanopySample(leaf, tree.logBlock, 0, Math.max(2, topH - 1), false);
        }
        int spacing = tree.spacing;
        int baseCx = Math.floorDiv(x, spacing);
        int baseCz = Math.floorDiv(z, spacing);
        int bestTop = 0;
        int bestGap = tree.clearGap;
        boolean bestTrunk = false;
        String bestLeaf = tree.leafBlock;
        for (int ox = -1; ox <= 1; ox++) for (int oz = -1; oz <= 1; oz++) {
            int cx = baseCx + ox, cz = baseCz + oz;
            long h = mixHash(cx, cz, seed ^ 0xD1B54A32D192ED03L);
            if ((h & 1023L) >= tree.chancePermille) continue;
            if (macro < 180 && ((h >>> 24) & 3L) != 0L) continue;
            int margin = spacing >= 6 ? 1 : 0;
            int jitterSpan = Math.max(1, spacing - 2 * margin);
            int tx = cx * spacing + margin + (int) (Math.floorMod(h >>> 10, jitterSpan));
            int tz = cz * spacing + margin + (int) (Math.floorMod(h >>> 18, jitterSpan));
            int r = 2 + (int) ((h >>> 26) & 1L);
            if (spacing <= 5) r = 2;
            int dx = x - tx, dz = z - tz;
            int distSq = dx * dx + dz * dz;
            if (distSq > r * r) continue;
            int span = Math.max(1, tree.maxH - tree.minH + 1);
            int crownTop = tree.minH + (int) (((h >>> 28) & 0xFFL) % span);
            int edgeDrop = distSq == 0 ? 0 : (distSq >= r * r - 1 ? 1 : 0);
            int top = Math.max(tree.clearGap + 1, crownTop - edgeDrop);
            if (top > bestTop) {
                bestTop = top;
                bestGap = Math.min(tree.clearGap, top - 1);
                bestTrunk = distSq == 0;
                bestLeaf = pickLeaf(tree, h);
            }
        }
        return bestTop > 0 ? new CanopySample(bestLeaf, tree.logBlock, bestGap, bestTop, bestTrunk) : null;
    }

    private static String pickLeaf(RoughTree tree, long h) {
        if (tree.darkForest) {
            int roll = (int) ((h >>> 36) & 63L);
            if (roll == 0) return "minecraft:red_mushroom_block";
            if (roll == 1) return "minecraft:brown_mushroom_block";
        }
        if (tree.leafBlock.equals("minecraft:oak_leaves") && ((h >>> 42) & 7L) == 0L) {
            return "minecraft:birch_leaves";
        }
        return tree.leafBlock;
    }

    private static long smoothClumpPermille(int x, int z, long seed) {
        int gx = Math.floorDiv(x, 32), gz = Math.floorDiv(z, 32);
        double fx = (x - gx * 32) / 32.0;
        double fz = (z - gz * 32) / 32.0;
        double v00 = (mixHash(gx, gz, seed) & 1023L);
        double v10 = (mixHash(gx + 1, gz, seed) & 1023L);
        double v01 = (mixHash(gx, gz + 1, seed) & 1023L);
        double v11 = (mixHash(gx + 1, gz + 1, seed) & 1023L);
        double a = v00 + (v10 - v00) * fx;
        double b = v01 + (v11 - v01) * fx;
        return Math.round(a + (b - a) * fz);
    }

    private static long mixHash(int x, int z, long seed) {
        long h = seed ^ ((long) x * 0x9E3779B97F4A7C15L) ^ ((long) z * 0xBF58476D1CE4E5B9L);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    /** Minimal WorldGenLevel backed by an in-memory 6x6 ProtoChunk grid for client feature/tree placement. */
    private static final class LocalWorldGenLevel implements WorldGenLevel {
        private final ClientLevel metaLevel;
        private final RegistryAccess registryAccess;
        private final long seed;
        private final int seaLevel;
        private final int minY;
        private final int height;
        private final BiomeManager biomeManager;
        private final NoiseBasedChunkGenerator generator;
        private final Climate.Sampler sampler;
        private final int baseCx;
        private final int baseCz;
        private final ProtoChunk[][] grid;

        LocalWorldGenLevel(ClientLevel metaLevel, RegistryAccess registryAccess, long seed, int seaLevel,
                int minY, int height, BiomeManager biomeManager, NoiseBasedChunkGenerator generator,
                Climate.Sampler sampler, int baseCx, int baseCz, ProtoChunk[][] grid) {
            this.metaLevel = metaLevel;
            this.registryAccess = registryAccess;
            this.seed = seed;
            this.seaLevel = seaLevel;
            this.minY = minY;
            this.height = height;
            this.biomeManager = biomeManager;
            this.generator = generator;
            this.sampler = sampler;
            this.baseCx = baseCx;
            this.baseCz = baseCz;
            this.grid = grid;
        }

        private ProtoChunk findChunk(int cx, int cz) {
            int gx = cx - baseCx + 1, gz = cz - baseCz + 1;
            return (gx >= 0 && gx < 6 && gz >= 0 && gz < 6) ? grid[gx][gz] : null;
        }

        @Override public long getSeed() { return seed; }
        @Override public net.minecraft.server.level.ServerLevel getLevel() { return null; }
        @Override public RegistryAccess registryAccess() { return registryAccess; }
        @Override public DimensionType dimensionType() { return metaLevel.dimensionType(); }
        @Override public FeatureFlagSet enabledFeatures() { return metaLevel.enabledFeatures(); }
        @Override public LevelData getLevelData() { return metaLevel.getLevelData(); }
        @Override public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) { return metaLevel.getCurrentDifficultyAt(pos); }
        @Override public MinecraftServer getServer() { return null; }
        @Override public ChunkSource getChunkSource() { return null; }
        @Override public RandomSource getRandom() { return RandomSource.createThreadSafe(); }
        @Override public long nextSubTickCount() { return 0L; }
        @Override public long dayTime() { return metaLevel.dayTime(); }
        @Override public int getSkyDarken() { return 0; }
        @Override public int getSeaLevel() { return seaLevel; }
        @Override public int getMinBuildHeight() { return minY; }
        @Override public int getHeight() { return height; }
        @Override public boolean isClientSide() { return false; }
        @Override public BiomeManager getBiomeManager() { return biomeManager; }

        @Override public Holder<Biome> getUncachedNoiseBiome(int qx, int qy, int qz) {
            return generator.getBiomeSource().getNoiseBiome(qx, qy, qz, sampler);
        }

        @Override public boolean ensureCanWrite(BlockPos pos) {
            return findChunk(Math.floorDiv(pos.getX(), 16), Math.floorDiv(pos.getZ(), 16)) != null;
        }

        @Override public ChunkAccess getChunk(int cx, int cz, ChunkStatus status, boolean load) { return findChunk(cx, cz); }
        @Override public boolean hasChunk(int cx, int cz) { return findChunk(cx, cz) != null; }
        @Override public net.minecraft.world.level.BlockGetter getChunkForCollisions(int cx, int cz) { return findChunk(cx, cz); }

        @Override public BlockState getBlockState(BlockPos pos) {
            if (isOutsideBuildHeight(pos)) return Blocks.VOID_AIR.defaultBlockState();
            ProtoChunk c = findChunk(Math.floorDiv(pos.getX(), 16), Math.floorDiv(pos.getZ(), 16));
            return c != null ? c.getBlockState(pos) : Blocks.AIR.defaultBlockState();
        }

        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public <T extends BlockEntity> Optional<T> getBlockEntity(BlockPos pos, net.minecraft.world.level.block.entity.BlockEntityType<T> type) { return Optional.empty(); }

        @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
            if (isOutsideBuildHeight(pos)) return false;
            ProtoChunk c = findChunk(Math.floorDiv(pos.getX(), 16), Math.floorDiv(pos.getZ(), 16));
            if (c == null) return false;
            c.setBlockState(pos, state, false);
            return true;
        }

        @Override public boolean removeBlock(BlockPos pos, boolean isMoving) { return setBlock(pos, Blocks.AIR.defaultBlockState(), 3, 512); }
        @Override public boolean destroyBlock(BlockPos pos, boolean dropBlock, Entity entity, int recursionLeft) { return removeBlock(pos, false); }
        @Override public int getHeight(Heightmap.Types type, int x, int z) {
            ProtoChunk c = findChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
            return c != null ? c.getHeight(type, x & 15, z & 15) + 1 : seaLevel;
        }

        @Override public BlockPos getHeightmapPos(Heightmap.Types type, BlockPos pos) {
            return new BlockPos(pos.getX(), getHeight(type, pos.getX(), pos.getZ()), pos.getZ());
        }

        @Override public boolean isStateAtPosition(BlockPos pos, java.util.function.Predicate<BlockState> pred) { return pred.test(getBlockState(pos)); }
        @Override public boolean isFluidAtPosition(BlockPos pos, java.util.function.Predicate<FluidState> pred) { return pred.test(getFluidState(pos)); }
        @Override public LevelTickAccess<Block> getBlockTicks() { return BlackholeTickAccess.emptyLevelList(); }
        @Override public LevelTickAccess<Fluid> getFluidTicks() { return BlackholeTickAccess.emptyLevelList(); }
        @Override public WorldBorder getWorldBorder() { return metaLevel.getWorldBorder(); }
        @Override public LevelLightEngine getLightEngine() { return metaLevel.getLightEngine(); }
        @Override public float getShade(Direction dir, boolean shade) { return metaLevel.getShade(dir, shade); }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) { return metaLevel.getBlockTint(pos, resolver); }
        @Override public List<Entity> getEntities(Entity except, AABB box, java.util.function.Predicate<? super Entity> pred) { return List.of(); }
        @Override public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> test, AABB box, java.util.function.Predicate<? super T> pred) { return List.of(); }
        @Override public List<? extends Player> players() { return List.of(); }
        @Override public List<VoxelShape> getEntityCollisions(Entity entity, AABB box) { return List.of(); }
        @Override public boolean addFreshEntity(Entity entity) { return false; }
        @Override public void playSound(Player player, BlockPos pos, net.minecraft.sounds.SoundEvent sound, net.minecraft.sounds.SoundSource cat, float vol, float pitch) {}
        @Override public void addParticle(net.minecraft.core.particles.ParticleOptions p, double x, double y, double z, double xd, double yd, double zd) {}
        @Override public void levelEvent(Player player, int id, BlockPos pos, int data) {}
        @Override public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context ctx) {}
    }
}
