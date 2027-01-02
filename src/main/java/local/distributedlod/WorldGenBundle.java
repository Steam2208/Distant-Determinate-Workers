package local.distributedlod;

import com.mojang.serialization.Codec;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistrySynchronization;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorType;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Compact wire snapshot of server worldgen registries + ChunkGenerator so remote clients run deterministic LODs in-process. */
final class WorldGenBundle {
    static final int MAGIC = 0x444C4731; // "DLG1"
    static final int MAX_BUNDLE = 4_194_304;
    static final List<RegistryDataLoader.RegistryData<?>> SYNC_DEFS = List.of(
            new RegistryDataLoader.RegistryData<>(Registries.NOISE, NormalNoise.NoiseParameters.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.DENSITY_FUNCTION, DensityFunction.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.NOISE_SETTINGS, NoiseGeneratorSettings.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.PROCESSOR_LIST, StructureProcessorType.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.CONFIGURED_CARVER, ConfiguredWorldCarver.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.CONFIGURED_FEATURE, ConfiguredFeature.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.PLACED_FEATURE, PlacedFeature.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.BIOME, Biome.DIRECT_CODEC, false),
            new RegistryDataLoader.RegistryData<>(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST, MultiNoiseBiomeSourceParameterList.DIRECT_CODEC, false)
    );

    record Payload(String dimension, long seed, int minY, int height, int seaLevel, boolean hasSkyLight,
                   Tag generatorTag,
                   Map<ResourceKey<? extends Registry<?>>, List<RegistrySynchronization.PackedRegistryEntry>> registries) {}

    static byte[] pack(ServerLevel level) {
        try {
            var access = level.registryAccess();
            var ops = RegistryOps.<Tag>create(NbtOps.INSTANCE, access);
            var root = new CompoundTag();
            root.putString("dim", level.dimension().location().toString());
            root.putLong("seed", level.getSeed());
            root.putInt("minY", level.getMinBuildHeight());
            root.putInt("height", level.getHeight());
            root.putInt("seaLevel", level.getChunkSource().getGenerator().getSeaLevel());
            root.putBoolean("sky", level.dimensionType().hasSkyLight());

            Tag genTag = ChunkGenerator.CODEC.encodeStart(ops, level.getChunkSource().getGenerator()).getOrThrow();
            root.put("gen", genTag);

            var regsTag = new CompoundTag();
            for (var def : SYNC_DEFS) {
                regsTag.put(def.key().location().toString(), encodeRegistry(def, access, ops));
            }
            root.put("regs", regsTag);

            var raw = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(raw)) {
                out.writeInt(MAGIC);
                NbtIo.writeCompressed(root, out);
            }
            var compressed = new ByteArrayOutputStream();
            try (var gz = new GZIPOutputStream(compressed)) { raw.writeTo(gz); }
            byte[] bytes = compressed.toByteArray();
            if (bytes.length > MAX_BUNDLE) {
                LabRuntime.LOG.warn("DLOD_WORLDGEN_BUNDLE_OVERSIZED dim={} bytes={} fallback=viewer",
                        level.dimension().location(), bytes.length);
                return Protocol.manifestFor(level.getSeed(), level.dimension().location().toString(),
                        level.getMinBuildHeight(), level.getHeight(),
                        level.getChunkSource().getGenerator().getClass().getSimpleName()).getBytes(StandardCharsets.UTF_8);
            }
            return bytes;
        } catch (Throwable error) {
            LabRuntime.LOG.warn("DLOD_WORLDGEN_BUNDLE_FALLBACK dim={}", level.dimension().location(), error);
            return Protocol.manifestFor(level.getSeed(), level.dimension().location().toString(),
                    level.getMinBuildHeight(), level.getHeight(),
                    level.getChunkSource().getGenerator().getClass().getSimpleName()).getBytes(StandardCharsets.UTF_8);
        }
    }

    private static <T> ListTag encodeRegistry(RegistryDataLoader.RegistryData<T> def, net.minecraft.core.RegistryAccess access, RegistryOps<Tag> ops) {
        var list = new ListTag();
        Optional<Registry<T>> opt = access.registry(def.key());
        if (opt.isEmpty()) return list;
        Codec<T> codec = def.elementCodec();
        for (var entry : opt.get().entrySet()) {
            var item = new CompoundTag();
            item.putString("id", entry.getKey().location().toString());
            item.put("val", codec.encodeStart(ops, entry.getValue()).getOrThrow());
            list.add(item);
        }
        return list;
    }

    static Payload unpack(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 8 || bytes.length > MAX_BUNDLE) return null;
        byte[] raw;
        try (var gz = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            raw = gz.readNBytes(Protocol.MAX_RAW + 1);
        } catch (IOException notGzip) {
            return null;
        }
        if (raw.length > Protocol.MAX_RAW || raw.length < 8) return null;
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            if (in.readInt() != MAGIC) return null;
            CompoundTag root = NbtIo.readCompressed(in, net.minecraft.nbt.NbtAccounter.create(Protocol.MAX_RAW));
            String dim = root.getString("dim");
            long seed = root.getLong("seed");
            int minY = root.getInt("minY");
            int height = root.getInt("height");
            int seaLevel = root.getInt("seaLevel");
            boolean sky = root.getBoolean("sky");
            Tag genTag = root.get("gen");
            CompoundTag regsTag = root.getCompound("regs");
            Map<ResourceKey<? extends Registry<?>>, List<RegistrySynchronization.PackedRegistryEntry>> map = new LinkedHashMap<>();
            for (var def : SYNC_DEFS) {
                var list = regsTag.getList(def.key().location().toString(), Tag.TAG_COMPOUND);
                var packed = new ArrayList<RegistrySynchronization.PackedRegistryEntry>(list.size());
                for (int i = 0; i < list.size(); i++) {
                    var item = list.getCompound(i);
                    var rl = ResourceLocation.parse(item.getString("id"));
                    packed.add(new RegistrySynchronization.PackedRegistryEntry(rl, Optional.ofNullable(item.get("val"))));
                }
                map.put(def.key(), packed);
            }
            return new Payload(dim, seed, minY, height, seaLevel, sky, genTag, map);
        }
    }

    private WorldGenBundle() {}
}

