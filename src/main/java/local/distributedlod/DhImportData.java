package local.distributedlod;

import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiDistantGeneratorMode;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper_neoforge;
import com.seibel.distanthorizons.common.wrappers.world.ServerLevelWrapper_neoforge;
import com.seibel.distanthorizons.core.dataObjects.fullData.FullDataPointIdMap;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.transformers.LodDataBuilder;
import com.seibel.distanthorizons.core.generation.DhLightingEngine;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.worldGeneration.IRoughGenerator;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.io.IOException;

/** Shared by the live client and offline DH conversion regressions. */
final class DhImportData {
    @FunctionalInterface interface Resolver<T> { T resolve(String name) throws IOException; }
    static FullDataSourceV2 create(Protocol.Chunk chunk, Resolver<IBlockStateWrapper> blocks,
            Resolver<IBiomeWrapper> biomes) throws IOException {
        return createBatch(List.of(chunk), blocks, biomes);
    }
    static FullDataSourceV2 createBatch(List<Protocol.Chunk> chunks, Resolver<IBlockStateWrapper> blocks,
            Resolver<IBiomeWrapper> biomes) throws IOException {
        if (chunks.isEmpty()) throw new IllegalArgumentException("empty chunk batch");
        var first = chunks.get(0);
        int sx = Math.floorDiv(first.x(), 4), sz = Math.floorDiv(first.z(), 4);
        long section = DhSectionPos.encode((byte)6, sx, sz);
        var data = FullDataSourceV2.createEmpty(section);
        var blockCache = new HashMap<String, IBlockStateWrapper>();
        var biomeCache = new HashMap<String, IBiomeWrapper>();
        for (var chunk : chunks) {
            if (Math.floorDiv(chunk.x(), 4) != sx || Math.floorDiv(chunk.z(), 4) != sz)
                throw new IllegalArgumentException("chunk section mismatch");
            int ox = Math.floorMod(chunk.x(), 4) * 16, oz = Math.floorMod(chunk.z(), 4) * 16;
            EDhApiWorldGenerationStep step = chunk.quality() == Protocol.STEP_SURFACE
                    ? EDhApiWorldGenerationStep.SURFACE : EDhApiWorldGenerationStep.FEATURES;
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                var points = new ArrayList<DhApiTerrainDataPoint>();
                for (var run : chunk.columns().get(x * 16 + z)) {
                    var block = blockCache.get(run.block());
                    if (block == null) { block = blocks.resolve(run.block()); blockCache.put(run.block(), block); }
                    var biome = biomeCache.get(run.biome());
                    if (biome == null) { biome = biomes.resolve(run.biome()); biomeCache.put(run.biome(), biome); }
                    // This internal DH entrypoint expects relative Y (its converter offset is zero),
                    // unlike the public whole-chunk converter which subtracts chunk.bottomYBlockPos.
                    points.add(DhApiTerrainDataPoint.create((byte)0, run.blockLight(), run.skyLight(),
                            run.bottom(), run.top(), block, biome));
                }
                data.setApiDataPointColumn(ox + x, oz + z, step, points);
            }
        }
        // Match LodDataBuilder.createFromChunk so DH marks the section non-empty and schedules parent aggregation.
        data.isEmpty = false;
        data.applyToParent = Boolean.TRUE;
        return data;
    }
    /** Build a bounded wire payload from one ChunkAccess via DH's converter; returns null if cancelled. */
    static byte[] encodeLevelChunk(ServerLevel level, ChunkAccess chunk, boolean runDhLighting, BooleanSupplier cancelled) throws IOException {
        var wrapper = ServerLevelWrapper_neoforge.getWrapper(level);
        var wrapped = new ChunkWrapper_neoforge(chunk, wrapper);
        ArrayList<IChunkWrapper> nearby = null;
        if (runDhLighting) {
            int x = chunk.getPos().x, z = chunk.getPos().z;
            nearby = new ArrayList<>(9);
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                var neighbor = dx == 0 && dz == 0 ? chunk : level.getChunkSource().getChunk(x + dx, z + dz, ChunkStatus.SURFACE, false);
                if (neighbor != null) nearby.add(neighbor == chunk ? wrapped : new ChunkWrapper_neoforge(neighbor, wrapper));
            }
        }
        return encodeWrapped(wrapper, wrapped, nearby, level.getMinBuildHeight(), level.getHeight(),
                level.dimensionType().hasSkyLight(), Protocol.STEP_FEATURES, cancelled);
    }
    /** Encode a pre-gathered ChunkWrapper + optional neighbors; safe to execute on background worker threads. */
    static byte[] encodeWrapped(ServerLevelWrapper_neoforge wrapper, ChunkWrapper_neoforge wrapped,
            ArrayList<IChunkWrapper> nearby, int min, int height, boolean hasSkyLight, byte quality, BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) return null;
        if (nearby != null) DhLightingEngine.INSTANCE.lightChunk(wrapped, nearby, hasSkyLight ? 15 : 0);
        int x = wrapped.getChunkPos().getX(), z = wrapped.getChunkPos().getZ();
        int ox = Math.floorMod(x, 4) * 16, oz = Math.floorMod(z, 4) * 16;
        var columns = new ArrayList<List<Protocol.Run>>(256);
        try (var built = LodDataBuilder.createFromChunk(wrapper, wrapped)) {
            if (built == null) throw new IllegalStateException("DH chunk conversion returned null");
            for (int lx = 0; lx < 16; lx++) {
                if (cancelled.getAsBoolean()) return null;
                for (int lz = 0; lz < 16; lz++) {
                    columns.add(extractRuns(built.mapping, built.getColumnAtRelPos(ox + lx, oz + lz), height));
                }
            }
        }
        return Protocol.encode(new Protocol.Chunk(x, z, min, height, List.copyOf(columns), quality));
    }
    static FullDataSourceV2 createSection(Protocol.Section s, Resolver<IBlockStateWrapper> blocks,
            Resolver<IBiomeWrapper> biomes) throws IOException {
        long section = DhSectionPos.encode(s.sectionDetail(), s.sx(), s.sz());
        var data = FullDataSourceV2.createEmpty(section);
        var blockCache = new HashMap<String, IBlockStateWrapper>();
        var biomeCache = new HashMap<String, IBiomeWrapper>();
        byte pointDetail = (byte) (s.sectionDetail() - 6);
        EDhApiWorldGenerationStep step = s.quality() == Protocol.STEP_SURFACE
                ? EDhApiWorldGenerationStep.SURFACE : EDhApiWorldGenerationStep.FEATURES;
        for (int x = 0; x < 64; x++) for (int z = 0; z < 64; z++) {
            var points = new ArrayList<DhApiTerrainDataPoint>();
            for (var run : s.columns().get(x * 64 + z)) {
                var block = blockCache.get(run.block());
                if (block == null) { block = blocks.resolve(run.block()); blockCache.put(run.block(), block); }
                var biome = biomeCache.get(run.biome());
                if (biome == null) { biome = biomes.resolve(run.biome()); biomeCache.put(run.biome(), biome); }
                points.add(DhApiTerrainDataPoint.create(pointDetail, run.blockLight(), run.skyLight(),
                        run.bottom(), run.top(), block, biome));
            }
            data.setApiDataPointColumn(x, z, step, points);
        }
        data.isEmpty = false;
        data.applyToParent = Boolean.TRUE;
        return data;
    }
    /** Generate and encode one entire 64x64-column section payload at sectionDetail (6..12) via DH rough generator. */
    static byte[] encodeRoughSectionPayload(ServerLevel level, IRoughGenerator roughGenerator, byte sectionDetail,
            int sx, int sz, BooleanSupplier cancelled) throws IOException {
        return encodeRoughSectionPayload(level, roughGenerator, Protocol.DEFAULT_DIMENSION, Protocol.PROFILE, sectionDetail, sx, sz, cancelled);
    }

    static byte[] encodeRoughSectionPayload(ServerLevel level, IRoughGenerator roughGenerator, String dimension, String profile,
            byte sectionDetail, int sx, int sz, BooleanSupplier cancelled) throws IOException {
        long section = DhSectionPos.encode(sectionDetail, sx, sz);
        byte dataDetail = (byte) (sectionDetail - 6);
        int minBlockX = DhSectionPos.getMinCornerBlockX(section);
        int minBlockZ = DhSectionPos.getMinCornerBlockZ(section);
        int minChunkX = Math.floorDiv(minBlockX, 16);
        int minChunkZ = Math.floorDiv(minBlockZ, 16);
        int min = level.getMinBuildHeight(), height = level.getHeight();
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        try (var source = FullDataSourceV2.createEmpty(section)) {
            roughGenerator.generateSurface(minChunkX, minChunkZ, minBlockX, minBlockZ, dataDetail,
                    source, EDhApiDistantGeneratorMode.FEATURES, ignored -> {});
            if (cancelled.getAsBoolean()) return null;
            DhLightingEngine.INSTANCE.bakeDataSourceSkyLight(source, hasSkyLight ? 15 : 0);
            var columns = new ArrayList<List<Protocol.Run>>(4096);
            for (int x = 0; x < 64; x++) {
                if (cancelled.getAsBoolean()) return null;
                for (int z = 0; z < 64; z++) {
                    columns.add(extractRuns(source.mapping, source.getColumnAtRelPos(x, z), height));
                }
            }
            return Protocol.encodeSection(
                    new Protocol.Section(dimension, sectionDetail, sx, sz, min, height, Protocol.STEP_SURFACE, List.copyOf(columns)),
                    profile);
        }
    }

    /** Generate and encode one full 4x4 chunk section (sectionDetail=6) from pre-lit ChunkWrappers into a single Protocol.Section. */
    static byte[] encodeFeaturesSection(ServerLevelWrapper_neoforge wrapper, ChunkWrapper_neoforge[][] grid,
            List<IChunkWrapper>[][] neighborLists, int sx, int sz, int min, int height, boolean hasSkyLight,
            BooleanSupplier cancelled) throws IOException {
        return encodeFeaturesSection(wrapper, Protocol.DEFAULT_DIMENSION, Protocol.PROFILE, grid, neighborLists, sx, sz, min, height, hasSkyLight, cancelled);
    }

    static byte[] encodeFeaturesSection(ServerLevelWrapper_neoforge wrapper, String dimension, String profile,
            ChunkWrapper_neoforge[][] grid, List<IChunkWrapper>[][] neighborLists, int sx, int sz, int min, int height,
            boolean hasSkyLight, BooleanSupplier cancelled) throws IOException {
        int maxSky = hasSkyLight ? 15 : 0;
        var columns = new ArrayList<List<Protocol.Run>>(Collections.nCopies(4096, List.of()));
        for (int cxOff = 0; cxOff < 4; cxOff++) for (int czOff = 0; czOff < 4; czOff++) {
            if (cancelled.getAsBoolean()) return null;
            var wrapped = grid[cxOff][czOff];
            DhLightingEngine.INSTANCE.lightChunk(wrapped, new ArrayList<>(neighborLists[cxOff][czOff]), maxSky);
            try (var built = LodDataBuilder.createFromChunk(wrapper, wrapped)) {
                if (built == null) throw new IllegalStateException("DH chunk conversion returned null");
                int ox = cxOff * 16, oz = czOff * 16;
                for (int lx = 0; lx < 16; lx++) for (int lz = 0; lz < 16; lz++) {
                    columns.set((ox + lx) * 64 + (oz + lz), extractRuns(built.mapping, built.getColumnAtRelPos(ox + lx, oz + lz), height));
                }
            }
        }
        return Protocol.encodeSection(
                new Protocol.Section(dimension, (byte) 6, sx, sz, min, height, Protocol.STEP_FEATURES, List.copyOf(columns)),
                profile);
    }
    /** Generate and encode all 16 rough surface chunks (4x4 section sx,sz) in one DH rough generator pass. */
    static byte[][] encodeRoughSection(ServerLevel level, IRoughGenerator roughGenerator, int sx, int sz,
            BooleanSupplier cancelled) throws IOException {
        long section = DhSectionPos.encode((byte) 6, sx, sz);
        int min = level.getMinBuildHeight(), height = level.getHeight();
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        var encoded = new byte[16][];
        try (var source = FullDataSourceV2.createEmpty(section)) {
            roughGenerator.generateSurface(sx * 4, sz * 4, sx * 64, sz * 64, (byte) 0,
                    source, EDhApiDistantGeneratorMode.FEATURES, ignored -> {});
            if (cancelled.getAsBoolean()) return null;
            DhLightingEngine.INSTANCE.bakeDataSourceSkyLight(source, hasSkyLight ? 15 : 0);
            for (int cxOff = 0; cxOff < 4; cxOff++) for (int czOff = 0; czOff < 4; czOff++) {
                if (cancelled.getAsBoolean()) return null;
                int cx = sx * 4 + cxOff, cz = sz * 4 + czOff;
                int ox = cxOff * 16, oz = czOff * 16;
                var columns = new ArrayList<List<Protocol.Run>>(256);
                for (int lx = 0; lx < 16; lx++) for (int lz = 0; lz < 16; lz++) {
                    columns.add(extractRuns(source.mapping, source.getColumnAtRelPos(ox + lx, oz + lz), height));
                }
                encoded[cxOff * 4 + czOff] = Protocol.encode(new Protocol.Chunk(cx, cz, min, height, List.copyOf(columns), Protocol.STEP_SURFACE));
            }
        }
        return encoded;
    }
    /** Convert one DH column from LodDataBuilder into bounded top-down Protocol runs. */
    static List<Protocol.Run> extractRuns(FullDataPointIdMap mapping, LongArrayList points, int height) {
        if (points == null || points.isEmpty()) throw new IllegalStateException("Empty DH column");
        var runs = new ArrayList<Protocol.Run>(points.size());
        for (int i = 0; i < points.size(); i++) {
            long point = points.getLong(i);
            int bottom = FullDataPointUtil.getBottomY(point);
            if (bottom >= height) continue;
            // LodDataBuilder encodes the top air span up to exclusiveMaxBuildHeight + 1; clamp to dimension height.
            int top = Math.min(bottom + FullDataPointUtil.getHeight(point), height);
            if (top <= bottom) continue;
            int id = FullDataPointUtil.getId(point);
            String block = mapping.getBlockStateWrapper(id).getSerialString();
            String biome = mapping.getBiomeWrapper(id).getSerialString();
            int bl = FullDataPointUtil.getBlockLight(point), sl = FullDataPointUtil.getSkyLight(point);
            Protocol.Run last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            if (last != null && last.bottom() == top && last.block().equals(block) && last.biome().equals(biome)
                    && last.blockLight() == bl && last.skyLight() == sl) {
                runs.set(runs.size() - 1, new Protocol.Run(bottom, last.top(), bl, sl, block, biome));
            } else {
                runs.add(new Protocol.Run(bottom, top, bl, sl, block, biome));
            }
        }
        return List.copyOf(runs);
    }
    private DhImportData() {}
}
