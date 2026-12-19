package org.bxteam.divinemc.chunk;

import com.mojang.logging.LogUtils;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.nbt.CollectionTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.bxteam.divinemc.config.DivineWorldConfig;
import org.slf4j.Logger;

/**
 * Empty chunks in worlds declared empty (void worlds such as skyblock island worlds).
 * <p>
 * A chunk is empty when regenerating it gives back exactly what would be saved: only air, the biome the world's
 * generator gives, no block entity, no scheduled tick, no structure, no proto-chunk entity and no plugin data except
 * keys listed as ignorable. Such a chunk is not written to disk (an older copy is deleted): the generator makes it again
 * on the next load, which costs less than reading it back.
 * <p>
 * Guard: in the same worlds, a freshly generated chunk that comes out of the terrain step with blocks is reported,
 * at most once a minute, so a generator regression shows up in the log instead of filling the world.
 */
public final class EmptyChunks {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** Root keys that never carry content worth keeping. */
    private static final Set<String> HARMLESS = Set.of(
        "DataVersion", "xPos", "yPos", "zPos", "status", "LastUpdate", "InhabitedTime", "isLightOn", "Heightmaps",
        "Paper.FailedSpawnAttempts", "starlight.light_version", "carving_mask",
        // markers of chunks from older versions: they only steer how new terrain meets old terrain, an empty world has none
        "blending_data", "below_zero_retrogen", "retrogen", "UpgradeData"
    );

    private static final LongAdder DROPPED = new LongAdder();
    private static final LongAdder GUARD_HITS = new LongAdder();
    private static final AtomicLong LAST_GUARD_LOG = new AtomicLong();
    private static volatile String lastGuardSample = "";

    private EmptyChunks() {
    }

    /** Total empty chunks not written since boot (all worlds). */
    public static long dropped() {
        return DROPPED.sum();
    }

    /**
     * Called on the save thread with the serialized chunk. True when the chunk must not be written (and any older copy
     * on disk deleted).
     */
    public static boolean shouldDrop(final ServerLevel level, final CompoundTag data) {
        final DivineWorldConfig config = level.divineConfig;
        if (!config.emptyChunksSkipSaving || data == null) {
            return false;
        }
        try {
            if (isEmpty(level, config, data)) {
                DROPPED.increment();
                return true;
            }
        } catch (final Throwable thr) {
            LOGGER.warn("Empty chunk check failed in world '{}', the chunk is saved as usual", level.dimension().identifier(), thr);
        }
        return false;
    }

    static boolean isEmpty(final ServerLevel level, final DivineWorldConfig config, final CompoundTag data) {
        for (final String key : data.keySet()) {
            if (HARMLESS.contains(key) || key.startsWith("starlight.")) {
                continue;
            }
            final Tag tag = data.get(key);
            switch (key) {
                case "sections" -> {
                    if (!(tag instanceof ListTag sections) || !emptySections(level, data, sections)) {
                        return false;
                    }
                }
                case "block_entities", "block_ticks", "fluid_ticks", "entities" -> {
                    if (!isEmptyCollection(tag)) {
                        return false;
                    }
                }
                case "PostProcessing" -> {
                    if (tag instanceof ListTag lists) {
                        for (int i = 0; i < lists.size(); ++i) {
                            if (!isEmptyCollection(lists.get(i))) {
                                return false;
                            }
                        }
                    } else {
                        return false;
                    }
                }
                case "structures" -> {
                    if (!(tag instanceof CompoundTag structures)) {
                        return false;
                    }
                    for (final String k : structures.keySet()) {
                        final Tag inner = structures.get(k);
                        if (!(inner instanceof CompoundTag c) || !c.isEmpty()) {
                            return false;
                        }
                    }
                }
                case "ChunkBukkitValues" -> {
                    if (!(tag instanceof CompoundTag pdc)) {
                        return false;
                    }
                    for (final String k : pdc.keySet()) {
                        if (!config.emptyChunksIgnoredData.contains(k)) {
                            return false;
                        }
                    }
                }
                default -> {
                    // unknown content: keep the chunk unless it is an empty collection
                    if (!isEmptyCollection(tag)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isEmptyCollection(final Tag tag) {
        if (tag instanceof CollectionTag c) {
            return c.isEmpty();
        }
        if (tag instanceof CompoundTag c) {
            return c.isEmpty();
        }
        return false;
    }

    private static boolean emptySections(final ServerLevel level, final CompoundTag chunk, final ListTag sections) {
        final int chunkX = chunk.getIntOr("xPos", 0);
        final int chunkZ = chunk.getIntOr("zPos", 0);
        net.minecraft.world.level.biome.NoiseBiomeResolver resolver = null;
        for (int i = 0; i < sections.size(); ++i) {
            final CompoundTag section = sections.getCompound(i).orElse(null);
            if (section == null) {
                return false;
            }
            final CompoundTag blocks = section.getCompound("block_states").orElse(null);
            if (blocks != null && !onlyValue(blocks.get("palette"), "minecraft:air")) {
                return false;
            }
            final CompoundTag biomes = section.getCompound("biomes").orElse(null);
            if (biomes != null) {
                final int sectionY = section.getByteOr("Y", (byte) 0);
                if (resolver == null) {
                    resolver = level.getChunkSource().getGenerator().getBiomeSource().createUncachedResolver(level.getChunkSource().randomState());
                }
                final String expected = expectedBiome(resolver, chunkX, sectionY, chunkZ);
                if (expected == null || !onlyValue(biomes.get("palette"), expected)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** The palette holds a single entry, equal to the given id. */
    private static boolean onlyValue(final Tag palette, final String id) {
        if (!(palette instanceof ListTag list) || list.size() != 1) {
            return false;
        }
        final String name = entryName(list.get(0));
        return name != null && (name.equals(id) || ("minecraft:" + name).equals(id));
    }

    private static String entryName(final Tag entry) {
        if (entry instanceof StringTag(String value)) {
            return value;
        }
        if (entry instanceof CompoundTag c) {
            if (c.size() > 1 && (c.contains("Properties") || c.contains("properties"))) {
                return null;
            }
            return c.getString("Name").or(() -> c.getString("id")).orElse(null);
        }
        return null;
    }

    /** Biome the world's generator gives at the centre of the section. */
    private static String expectedBiome(final net.minecraft.world.level.biome.NoiseBiomeResolver resolver, final int chunkX,
                                        final int sectionY, final int chunkZ) {
        final Holder<Biome> biome = resolver.getNoiseBiome(
            QuartPos.fromSection(chunkX) + 2, QuartPos.fromSection(sectionY) + 2, QuartPos.fromSection(chunkZ) + 2
        );
        return biome.unwrapKey().map(k -> k.identifier().toString()).orElse(null);
    }

    /** Guard, called once a chunk has gone through the terrain step. */
    public static void checkGenerated(final ServerLevel level, final ChunkAccess chunk) {
        if (!level.divineConfig.emptyChunksGuard) {
            return;
        }
        int sections = 0;
        for (final LevelChunkSection section : chunk.getSections()) {
            if (section != null && !section.hasOnlyAir()) {
                ++sections;
            }
        }
        if (sections == 0) {
            return;
        }
        GUARD_HITS.increment();
        lastGuardSample = chunk.getPos().x() + "," + chunk.getPos().z() + " (" + sections + " sections with blocks)";
        final long now = System.currentTimeMillis();
        final long last = LAST_GUARD_LOG.get();
        if (now - last >= 60_000L && LAST_GUARD_LOG.compareAndSet(last, now)) {
            final long hits = GUARD_HITS.sumThenReset();
            LOGGER.error("World '{}' is declared empty (chunks.empty-chunks) but its generator made {} chunk(s) with blocks"
                + " during the last minute, last one at chunk {}. Check the world generator.",
                level.dimension().identifier(), hits, lastGuardSample);
        }
    }
}
