package org.bxteam.divinemc.block;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.chunk.ChunkSystemChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import io.papermc.paper.antixray.ChunkPacketBlockController;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.chars.CharOpenHashSet;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.Util;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.lighting.LightEngine;
import org.bukkit.craftbukkit.block.CraftBiome;
import org.bukkit.craftbukkit.block.CraftBlockEntityState;
import org.bukkit.craftbukkit.block.CraftBlockState;
import org.bxteam.divinemc.culling.EntityCullingManager;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SkyHand: block changes prepared on any thread, then swapped into the world by the server thread.
 * <p>
 * The palette of a section only ever grows, and is replaced by another object when its size changes. So a section still holds what it held
 * when it was copied exactly when it still has the same palette object and the same packed array, which takes about 0.1 µs to compare: no
 * version counter has to be kept by everything that changes blocks. When the arrays differ, something else changed in the section, often a
 * machine that has nothing to do with the batch: the few numbers that differ tell which blocks, and these are carried over to the new section,
 * unless the batch relied on one of them. The biomes of a section are kept the same way.
 * <p>
 * A read made while the world's thread writes may mix the two states of a section. It is harmless: such a copy is equal to neither, or to the
 * latest one, and only the comparison made on the server thread counts.
 */
@NullMarked
public final class ServerBlockBatch implements BlockBatch {
    private static final int CELLS = 16 * 16 * 16;
    private static final int UNTOUCHED = Integer.MIN_VALUE;
    private static final BitSet NOT_PLAIN = notPlain();

    private final ServerLevel level;
    private final int minY;
    private final int maxY;
    private final Long2ObjectLinkedOpenHashMap<Column> columns = new Long2ObjectLinkedOpenHashMap<>();
    private @Nullable Column last;
    private @Nullable BlockBatchSurroundings surroundings;
    private boolean prepared;
    private boolean used;

    ServerBlockBatch(final ServerLevel level) {
        this.level = level;
        this.minY = level.getMinY();
        this.maxY = level.getMaxY();
    }

    static boolean isPlainState(final int state) {
        return !NOT_PLAIN.get(state);
    }

    private static BitSet notPlain() {
        final BitSet states = new BitSet(Block.BLOCK_STATE_REGISTRY.size());
        for (final BlockState state : Block.BLOCK_STATE_REGISTRY) {
            if (state.hasBlockEntity() || PoiTypes.hasPoi(state)) {
                states.set(Block.getId(state));
            }
        }
        return states;
    }

    private static int cell(final int x, final int y, final int z) {
        return (y & 15) << 8 | (z & 15) << 4 | x & 15;
    }

    private @Nullable Section section(final int x, final int y, final int z) {
        return y < this.minY || y > this.maxY ? null : this.column(x, z).section(y - this.minY >> 4);
    }

    private @Nullable Biomes biomes(final int x, final int y, final int z) {
        final Biomes biomes = y < this.minY || y > this.maxY ? null : this.column(x, z).biomes(y - this.minY >> 4);
        if (biomes != null) {
            biomes.relied = true;
        }
        return biomes;
    }

    private Column column(final int x, final int z) {
        final int chunkX = x >> 4;
        final int chunkZ = z >> 4;
        Column column = this.last;
        if (column == null || column.x != chunkX || column.z != chunkZ) {
            final long key = ChunkPos.pack(chunkX, chunkZ);
            column = this.columns.get(key);
            if (column == null) {
                column = new Column(this.level, chunkX, chunkZ);
                this.columns.put(key, column);
            }
            this.last = column;
        }
        return column;
    }

    @Override
    public int get(final int x, final int y, final int z) {
        final Section section = this.section(x, y, z);
        if (section == null) {
            return UNKNOWN;
        }
        final int cell = cell(x, y, z);
        section.read[cell >>> 6] |= 1L << cell;
        return section.now[cell];
    }

    @Override
    public int peek(final int x, final int y, final int z) {
        final Section section = this.section(x, y, z);
        return section == null ? UNKNOWN : section.now[cell(x, y, z)];
    }

    @Override
    public boolean set(final int x, final int y, final int z, final int state) {
        final Section section = this.section(x, y, z);
        if (section == null) {
            return false;
        }
        final int cell = cell(x, y, z);
        final boolean placed = section.placed != null && section.placed.containsKey(cell);
        if (placed || state != section.before[cell]) {
            if (state < 0 || state >= Block.BLOCK_STATE_REGISTRY.size() || NOT_PLAIN.get(state) || !placed && NOT_PLAIN.get(section.before[cell])) {
                return false;
            }
            if (placed) {
                section.placed.put(cell, null);
            }
        }
        this.put(section, cell, state);
        return true;
    }

    @Override
    public boolean place(final int x, final int y, final int z, final org.bukkit.block.BlockState block) {
        final Section section = this.section(x, y, z);
        if (section == null) {
            return false;
        }
        if (section.placed == null) {
            section.placed = new Int2ObjectLinkedOpenHashMap<>();
        }
        final int cell = cell(x, y, z);
        section.placed.put(cell, block instanceof final CraftBlockEntityState<?> holder ? holder.getSnapshotNBT() : null);
        this.put(section, cell, Block.getId(((CraftBlockState) block).getHandle()));
        this.prepared = false;
        return true;
    }

    private void put(final Section section, final int cell, final int state) {
        section.read[cell >>> 6] |= 1L << cell;
        if (state != section.before[cell]) {
            section.changed[cell >>> 6] |= 1L << cell;
        } else {
            section.changed[cell >>> 6] &= ~(1L << cell);
        }
        if (section.now[cell] != state) {
            if (section.now == section.before) {
                section.now = section.before.clone();
            }
            section.now[cell] = (char) state;
            this.prepared = false;
        }
    }

    @Override
    public org.bukkit.block.@Nullable Biome biome(final int x, final int y, final int z) {
        final Biomes biomes = this.biomes(x, y, z);
        return biomes == null ? null : CraftBiome.minecraftHolderToBukkit(biomes.get(cell(x, y, z)));
    }

    @Override
    public org.bukkit.block.@Nullable Biome biomeOfSection(final int x, final int y, final int z) {
        final Biomes biomes = this.biomes(x, y, z);
        final Holder<Biome> only = biomes == null ? null : biomes.only();
        return only == null ? null : CraftBiome.minecraftHolderToBukkit(only);
    }

    @Override
    public boolean setBiome(final int x, final int y, final int z, final org.bukkit.block.Biome biome) {
        final Biomes biomes = this.biomes(x, y, z);
        if (biomes == null) {
            return false;
        }
        this.prepared &= !biomes.set(cell(x, y, z), holder(biome));
        return true;
    }

    @Override
    public boolean setBiomeOfSection(final int x, final int y, final int z, final org.bukkit.block.Biome biome) {
        final Biomes biomes = this.biomes(x, y, z);
        if (biomes == null) {
            return false;
        }
        biomes.setAll(holder(biome));
        this.prepared = false;
        return true;
    }

    private static Holder<Biome> holder(final org.bukkit.block.Biome biome) {
        final Holder<Biome> holder = CraftBiome.bukkitToMinecraftHolder(biome);
        if (holder == null) {
            throw new IllegalArgumentException(biome + " is no biome of this server");
        }
        return holder;
    }

    @Override
    public int connect(final int x, final int y, final int z) {
        final int state = this.get(x, y, z);
        if (state == UNKNOWN) {
            return UNKNOWN;
        }
        if (this.surroundings == null) {
            this.surroundings = new BlockBatchSurroundings(this.level, this);
        }
        final BlockState block = Block.stateById(state);
        final BlockState shaped = Block.updateFromNeighbourShapes(block, this.surroundings, new BlockPos(x, y, z));
        return shaped != block && shaped.is(block.getBlock()) && this.set(x, y, z, Block.getId(shaped)) ? Block.getId(shaped) : state;
    }

    @Override
    public int changes() {
        int changes = 0;
        for (final Column column : this.columns.values()) {
            for (final Section section : column.sections) {
                changes += section == null ? 0 : section.changes();
            }
        }
        return changes;
    }

    @Override
    public void prepare() {
        for (final Column column : this.columns.values()) {
            column.prepare();
        }
        this.prepared = true;
    }

    @Override
    public boolean commit(final BooleanSupplier last) {
        final MinecraftServer server = this.level.getServer();
        if (Thread.currentThread() != server.getRunningThread() || server.isIteratingOverLevels) {
            throw new IllegalStateException("A block batch is committed on the server thread, outside the ticks of the worlds");
        }
        if (this.used || !this.prepared) {
            throw new IllegalStateException(this.used ? "This block batch has already been committed" : "This block batch is not prepared");
        }
        for (final Column column : this.columns.values()) {
            if (!column.check()) {
                this.used = true;
                return false;
            }
        }
        if (!last.getAsBoolean()) {
            return false;
        }
        this.used = true;

        final Reference2ObjectLinkedOpenHashMap<ServerPlayer, List<Packet<? super ClientGamePacketListener>>> mail = new Reference2ObjectLinkedOpenHashMap<>();
        final Reference2ObjectLinkedOpenHashMap<ServerPlayer, List<ClientboundChunksBiomesPacket.ChunkBiomeData>> biomes = new Reference2ObjectLinkedOpenHashMap<>();
        final List<Column> lit = new ArrayList<>();
        BoundingBox changed = null;
        BoundingBox hiding = null;
        for (final Column column : this.columns.values()) {
            if (!column.changes) {
                continue;
            }
            column.apply(mail, biomes);
            if (!column.light.isEmpty() || !column.turned.isEmpty()) {
                lit.add(column);
            }
            if (column.box == null) {
                continue;
            }
            changed = enclosing(changed, column.box);
            if (column.hides) {
                hiding = enclosing(hiding, column.box);
            }
        }
        if (changed != null) {
            this.level.skyhand$blocksChanged(changed);
        }
        if (hiding != null) {
            EntityCullingManager.onBlocksChange(this.level, hiding);
        }
        // one packet for all the chunks: a client redraws the chunks around each packet it gets
        biomes.forEach((player, chunks) -> mail.computeIfAbsent(player, p -> new ArrayList<>()).add(new ClientboundChunksBiomesPacket(chunks)));
        mail.forEach((player, packets) -> player.connection.send(packets.size() == 1 ? packets.getFirst() : new ClientboundBundlePacket(packets)));
        if (!lit.isEmpty()) {
            final ThreadedLevelLightEngine engine = this.level.getChunkSource().getLightEngine();
            Util.backgroundExecutor().execute(() -> {
                for (final Column column : lit) {
                    column.tellEmptiness(engine);
                    if (!column.light.isEmpty()) {
                        engine.skyhand$checkBlocks(column.x, column.z, column.light);
                    }
                }
            });
        }
        return true;
    }

    private static BoundingBox enclosing(final @Nullable BoundingBox box, final BoundingBox other) {
        return box == null ? other : new BoundingBox(
            Math.min(box.minX(), other.minX()), Math.min(box.minY(), other.minY()), Math.min(box.minZ(), other.minZ()),
            Math.max(box.maxX(), other.maxX()), Math.max(box.maxY(), other.maxY()), Math.max(box.maxZ(), other.maxZ())
        );
    }

    /** One of the four height maps of a chunk: what it was, and the one that replaces it (null: it stays). {@code was} and {@code now}: the same, by column. */
    private record Heights(Heightmap.Types type, Heightmap live, long[] raw, @Nullable Heightmap next, int[] was, int[] now) {
    }

    private static final class Column {
        private final ServerLevel level;
        private final int x;
        private final int z;
        private final @Nullable LevelChunk chunk;
        private final @Nullable Section[] sections;
        private final @Nullable Biomes[] biomes;

        private final List<Heights> heights = new ArrayList<>(4);
        private final int[] tops = new int[16 * 16];
        /** The columns where something else has changed a block since the copy. */
        private final long[] moved = new long[16 * 16 >> 6];
        private final Set<BlockPos> light = new HashSet<>();
        /** The sections that have become empty, or are no longer. */
        private final List<SectionPos> turned = new ArrayList<>();
        private final List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
        private boolean sureOfHeights;
        private boolean changes;
        /** The sections with changed blocks (null: none), and whether one of these blocks starts or stops hiding what is behind it. */
        private @Nullable BoundingBox box;
        private boolean hides;
        /** What the players are sent of the biomes; null: they do not change. */
        private ClientboundChunksBiomesPacket.@Nullable ChunkBiomeData biomeData;
        private boolean sureOfBiomes;

        private Column(final ServerLevel level, final int x, final int z) {
            this.level = level;
            this.x = x;
            this.z = z;
            this.chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
            this.sections = new Section[level.getSectionsCount()];
            this.biomes = new Biomes[this.sections.length];
        }

        private @Nullable Section section(final int index) {
            Section section = this.sections[index];
            if (section == null && this.chunk != null) {
                section = Section.read(this.chunk, index);
                this.sections[index] = section;
            }
            return section;
        }

        private @Nullable Biomes biomes(final int index) {
            Biomes biomes = this.biomes[index];
            if (biomes == null && this.chunk != null) {
                biomes = new Biomes(this.chunk.getSections()[index].biomes);
                this.biomes[index] = biomes;
            }
            return biomes;
        }

        private void prepare() {
            this.sureOfHeights = true;
            this.changes = false;
            this.box = null;
            this.hides = false;
            this.heights.clear();
            this.light.clear();
            this.packets.clear();
            Arrays.fill(this.tops, UNTOUCHED);
            int lowest = Integer.MAX_VALUE;
            int highest = Integer.MIN_VALUE;
            for (int index = this.sections.length - 1; index >= 0; index--) {
                final Section section = this.sections[index];
                if (section == null) {
                    continue;
                }
                section.next = null;
                final SectionPos at = SectionPos.of(this.x, this.level.getSectionYFromSectionIndex(index), this.z);
                if (section.changes() != 0) {
                    final int bottom = this.level.getMinY() + (index << 4);
                    lowest = Math.min(lowest, bottom);
                    highest = Math.max(highest, bottom + 15);
                    section.prepare(at, this.light, this.packets);
                    this.changes = true;
                    this.hides |= section.hides;
                    this.findTops(section, bottom);
                }
                if (section.placed != null) {
                    section.fill(this.level, at, this.packets);
                    this.changes = true;
                }
            }
            if (lowest <= highest) {
                this.box = new BoundingBox(this.x << 4, lowest, this.z << 4, (this.x << 4) + 15, highest, (this.z << 4) + 15);
                this.prepareHeights();
            }
            this.prepareBiomes();
        }

        private void prepareBiomes() {
            this.biomeData = null;
            boolean changed = false;
            for (final Biomes biomes : this.biomes) {
                changed |= biomes != null && biomes.prepare();
            }
            if (!changed) {
                return;
            }
            // the packet holds the biomes of the whole chunk
            int size = 0;
            for (int index = 0; index < this.biomes.length; index++) {
                size += this.biomes(index).size();
            }
            final byte[] bytes = new byte[size];
            final FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes).writerIndex(0));
            for (final Biomes biomes : this.biomes) {
                biomes.write(buffer);
            }
            this.biomeData = new ClientboundChunksBiomesPacket.ChunkBiomeData(this.chunk.getPos(), bytes);
            this.changes = true;
        }

        /** The highest changed block of each column of blocks; sections come from the top down. */
        private void findTops(final Section section, final int bottom) {
            for (int word = section.changed.length - 1; word >= 0; word--) {
                for (long bits = section.changed[word]; bits != 0L; bits &= bits - 1L) {
                    final int cell = word << 6 | Long.numberOfTrailingZeros(bits);
                    if (this.tops[cell & 255] == UNTOUCHED) {
                        this.tops[cell & 255] = bottom + (cell >>> 8);
                    }
                }
            }
        }

        private void prepareHeights() {
            final LevelChunk chunk = this.chunk;
            final int minY = chunk.getMinY();
            for (final Map.Entry<Heightmap.Types, Heightmap> entry : chunk.heightmaps.entrySet()) {
                final Heightmap.Types type = entry.getKey();
                final long[] raw = entry.getValue().getRawData().clone();
                final SimpleBitStorage heights = new SimpleBitStorage(Mth.ceillog2(chunk.getHeight() + 1), 16 * 16, raw.clone());
                final int[] was = new int[this.tops.length];
                heights.unpack(was);
                final int[] next = was.clone();
                boolean moved = false;
                for (int column = 0; column < this.tops.length; column++) {
                    final int top = this.tops[column];
                    final int free = was[column] + minY;
                    if (top == UNTOUCHED || top < free - 1) {
                        continue;
                    }
                    final int now = this.highest(type.isOpaque(), column, top) + 1;
                    if (now != free) {
                        heights.set(column, now - minY);
                        next[column] = now - minY;
                        moved = true;
                    }
                }
                Heightmap replacement = null;
                if (moved) {
                    replacement = new Heightmap(chunk, type);
                    replacement.setRawData(chunk, type, heights.getRaw());
                }
                this.heights.add(new Heights(type, entry.getValue(), raw, replacement, was, next));
            }
        }

        /** The highest block of this column that counts for a height map, from this height down; just under the world if there is none. */
        private int highest(final Predicate<BlockState> counts, final int column, final int from) {
            final int minY = this.level.getMinY();
            int y = from;
            while (y >= minY) {
                final Section section = this.section(y - minY >> 4);
                if (section == null) {
                    this.sureOfHeights = false;
                    return minY - 1;
                }
                if (section.empty && section.now == section.before) {
                    y = (y & ~15) - 1;
                    continue;
                }
                for (int cell = (y & 15) << 8 | column; cell >= 0; cell -= 256, y--) {
                    if (counts.test(Block.stateById(section.now[cell]))) {
                        return y;
                    }
                }
            }
            return minY - 1;
        }

        private boolean check() {
            if (this.chunk == null) {
                return true;
            }
            if (this.level.getChunkSource().getChunkAtIfLoadedImmediately(this.x, this.z) != this.chunk) {
                return false;
            }
            final LevelChunkSection[] live = this.chunk.getSections();
            for (int index = 0; index < live.length; index++) {
                final Section section = this.sections[index];
                if (section != null && !section.check(live[index])) {
                    return false;
                }
            }
            this.sureOfBiomes = true;
            for (int index = 0; index < live.length; index++) {
                final Biomes biomes = this.biomes[index];
                if (biomes != null && !biomes.isStill(live[index])) {
                    if (biomes.relied) {
                        return false;
                    }
                    this.sureOfBiomes = false;
                }
            }
            return true;
        }

        private void apply(final Map<ServerPlayer, List<Packet<? super ClientGamePacketListener>>> mail, final Map<ServerPlayer, List<ClientboundChunksBiomesPacket.ChunkBiomeData>> biomes) {
            final LevelChunk chunk = this.chunk;
            final LevelChunkSection[] live = chunk.getSections();
            boolean sure = this.sureOfHeights;
            Arrays.fill(this.moved, sure ? 0L : -1L);
            for (int index = 0; index < live.length; index++) {
                final Section section = this.sections[index];
                if (section == null) {
                    continue;
                }
                if (section.others != null) {
                    sure = false;
                    section.others.keySet().forEach(cell -> this.moved[(cell & 255) >>> 6] |= 1L << cell);
                }
                if (section.next == null) {
                    continue;
                }
                final int sectionY = this.level.getSectionYFromSectionIndex(index);
                final boolean wasEmpty = live[index].hasOnlyAir();
                live[index] = section.replacing(live[index]);
                final boolean isEmpty = live[index].hasOnlyAir();
                if (wasEmpty != isEmpty) {
                    this.turned.add(SectionPos.of(this.x, sectionY, this.z));
                    this.level.getChunkSource().onSectionEmptinessChanged(this.x, sectionY, this.z, isEmpty);
                }
            }
            for (int index = 0; index < live.length; index++) {
                final Section section = this.sections[index];
                if (section != null && section.placed != null) {
                    section.settle(this.level, chunk, this.level.getMinY() + (index << 4));
                }
                if (this.biomes[index] != null && this.biomes[index].next != null) {
                    live[index].biomes = this.biomes[index].next;
                }
            }
            for (final Heights heights : this.heights) {
                final Heightmap current = chunk.heightmaps.get(heights.type);
                if (!sure || current != heights.live || !Arrays.equals(heights.raw, current.getRawData())) {
                    this.merge(heights, current);
                } else if (heights.next != null) {
                    chunk.heightmaps.put(heights.type, heights.next);
                }
            }
            chunk.skyhand$sectionsReplaced();
            chunk.markUnsaved();

            if (this.level.chunkPacketBlockController != ChunkPacketBlockController.NO_OPERATION_INSTANCE) {
                this.tellAntiXray();
            }

            final NewChunkHolder holder = ((ChunkSystemServerLevel) this.level).moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(this.x, this.z);
            if (holder != null) {
                if (this.biomeData != null && !this.sureOfBiomes) {
                    this.biomeData = new ClientboundChunksBiomesPacket.ChunkBiomeData(chunk);
                }
                for (final ServerPlayer player : ((ChunkSystemChunkHolder) holder.vanillaChunkHolder).moonrise$getPlayers(false)) {
                    if (!this.packets.isEmpty()) {
                        mail.computeIfAbsent(player, p -> new ArrayList<>()).addAll(this.packets);
                    }
                    if (this.biomeData != null) {
                        biomes.computeIfAbsent(player, p -> new ArrayList<>()).add(this.biomeData);
                    }
                }
            }
        }

        /** Any thread. The world may have changed again since: what it holds now is what counts, and it must have the last word. */
        private void tellEmptiness(final ThreadedLevelLightEngine engine) {
            for (final SectionPos section : this.turned) {
                final LevelChunkSection[] live = this.chunk.getSections();
                final int index = this.level.getSectionIndexFromSectionY(section.y());
                boolean empty;
                do {
                    empty = live[index].hasOnlyAir();
                    engine.updateSectionStatus(section, empty);
                } while (live[index].hasOnlyAir() != empty);
            }
        }

        /**
         * Something else has changed in this chunk meanwhile. The heights prepared still hold for the columns where it has not; the others are found again in the
         * world itself.
         */
        private void merge(final Heights prepared, final Heightmap heights) {
            final Predicate<BlockState> counts = prepared.type.isOpaque();
            final LevelChunkSection[] live = this.chunk.getSections();
            final int minY = this.chunk.getMinY();
            for (int column = 0; column < this.tops.length; column++) {
                if (this.tops[column] == UNTOUCHED) {
                    continue;
                }
                final int blockX = column & 15;
                final int blockZ = column >>> 4;
                final int free = heights.getFirstAvailable(blockX, blockZ);
                if ((this.moved[column >>> 6] & 1L << column) == 0L && free - minY == prepared.was[column]) {
                    if (prepared.now[column] != prepared.was[column]) {
                        heights.setHeight(blockX, blockZ, prepared.now[column] + minY);
                    }
                    continue;
                }
                int y = Math.max(this.tops[column], free - 1);
                while (y >= minY) {
                    final LevelChunkSection section = live[y - minY >> 4];
                    if (section.hasOnlyAir()) {
                        y = (y & ~15) - 1;
                    } else if (counts.test(section.getBlockState(blockX, y & 15, blockZ))) {
                        break;
                    } else {
                        y--;
                    }
                }
                heights.setHeight(blockX, blockZ, Math.max(y, minY - 1) + 1);
            }
        }

        private void tellAntiXray() {
            final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int index = 0; index < this.sections.length; index++) {
                final Section section = this.sections[index];
                if (section == null || section.next == null) {
                    continue;
                }
                final int bottom = this.level.getMinY() + (index << 4);
                for (int word = 0; word < section.changed.length; word++) {
                    for (long bits = section.changed[word]; bits != 0L; bits &= bits - 1L) {
                        final int cell = word << 6 | Long.numberOfTrailingZeros(bits);
                        pos.set((this.x << 4) + (cell & 15), bottom + (cell >>> 8), (this.z << 4) + (cell >>> 4 & 15));
                        this.level.chunkPacketBlockController.onBlockChange(this.level, pos, Block.stateById(section.now[cell]), Block.stateById(section.before[cell]), Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT);
                    }
                }
            }
        }
    }

    private static final class Section {
        private final LevelChunkSection live;
        private final PalettedContainer.Data<BlockState> data;
        private final PalettedContainerRO<Holder<Biome>> biomes;
        private final long[] raw;
        private final char[] before;
        private final boolean empty;
        private char[] now;
        /** The blocks the caller has looked at, and those it has changed. */
        private final long[] read = new long[CELLS >> 6];
        private final long[] changed = new long[CELLS >> 6];

        private @Nullable LevelChunkSection next;
        private boolean hides;
        /** The blocks something else has changed here since the copy, by cell; null: none. */
        private @Nullable Int2ObjectOpenHashMap<BlockState> others;
        /** The blocks given with what they hold (null: nothing), by cell, then their block entities; null: none. */
        private @Nullable Int2ObjectLinkedOpenHashMap<@Nullable CompoundTag> placed;
        private final Int2ObjectOpenHashMap<BlockEntity> filled = new Int2ObjectOpenHashMap<>(0);

        private Section(final LevelChunkSection live, final PalettedContainer.Data<BlockState> data, final long[] raw, final char[] before) {
            this.live = live;
            this.data = data;
            this.biomes = live.getBiomes();
            this.raw = raw;
            this.before = before;
            this.now = before;
            this.empty = raw.length == 0 && Block.stateById(before[0]).isAir();
        }

        private static @Nullable Section read(final LevelChunk chunk, final int index) {
            for (int attempt = 0; attempt < 100; attempt++) {
                final LevelChunkSection live = chunk.getSections()[index];
                final PalettedContainer.Data<BlockState> data = live.getStates().data;
                final long[] raw = data.storage().getRaw().clone();
                try {
                    return new Section(live, data, raw, unpack(data, raw));
                } catch (final MissingPaletteEntryException e) {
                    // the world's thread has just added a block to this palette, and the entry is not visible from here yet
                    Thread.onSpinWait();
                }
            }
            return null;
        }

        private static char[] unpack(final PalettedContainer.Data<BlockState> data, final long[] raw) {
            final char[] states = new char[CELLS];
            if (raw.length == 0) {
                Arrays.fill(states, (char) Block.getId(data.palette().valueFor(0)));
                return states;
            }
            final int bits = data.storage().getBits();
            final int perLong = 64 / bits;
            final long mask = (1L << bits) - 1L;
            final int[] known = data.palette() instanceof GlobalPalette ? null : new int[1 << bits];
            int cell = 0;
            for (long packed : raw) {
                for (int i = 0; i < perLong && cell < CELLS; i++, packed >>>= bits) {
                    final int value = (int) (packed & mask);
                    if (known == null) {
                        states[cell++] = (char) value;
                        continue;
                    }
                    if (known[value] == 0) {
                        known[value] = Block.getId(data.palette().valueFor(value)) + 1;
                    }
                    states[cell++] = (char) (known[value] - 1);
                }
            }
            return states;
        }

        private int changes() {
            int changes = 0;
            for (final long word : this.changed) {
                changes += Long.bitCount(word);
            }
            return changes;
        }

        @SuppressWarnings("unchecked")
        private void prepare(final SectionPos section, final Set<BlockPos> light, final List<Packet<? super ClientGamePacketListener>> packets) {
            this.next = new LevelChunkSection(pack(this.live.getStates(), this.now), (PalettedContainer<Holder<Biome>>) this.biomes);
            this.hides = false;
            final int count = this.changes();
            final short[] positions = new short[count];
            final BlockState[] states = new BlockState[count];
            int from = -1;
            int to = -1;
            boolean lights = false;
            BlockState state = null;
            int n = 0;
            // in the order of the numbers the packet writes
            for (int packed = 0; packed < CELLS; packed++) {
                final int cell = (packed & 15) << 8 | packed & 0xF0 | packed >>> 8;
                if ((this.changed[cell >>> 6] & 1L << cell) == 0L) {
                    continue;
                }
                if (from != this.before[cell] || to != this.now[cell]) {
                    from = this.before[cell];
                    to = this.now[cell];
                    final BlockState old = Block.stateById(from);
                    state = Block.stateById(to);
                    lights = LightEngine.hasDifferentLightProperties(old, state);
                    this.hides |= old.isSolidRender() != state.isSolidRender();
                }
                positions[n] = (short) packed;
                states[n++] = state;
                if (lights) {
                    light.add(section.relativeToBlockPos((short) packed));
                }
            }
            packets.add(count == 1 ? new ClientboundBlockUpdatePacket(section.relativeToBlockPos(positions[0]), states[0]) : new ClientboundSectionBlocksUpdatePacket(section, positions, states));
        }

        /** Makes the block entities of the {@link #placed} blocks, and what the players are sent of them. */
        private void fill(final ServerLevel level, final SectionPos section, final List<Packet<? super ClientGamePacketListener>> packets) {
            this.filled.clear();
            this.placed.forEach((cell, tag) -> {
                final BlockState state = Block.stateById(this.now[cell]);
                if (!state.hasBlockEntity()) {
                    return;
                }
                final BlockPos pos = new BlockPos(section.minBlockX() + (cell & 15), section.minBlockY() + (cell >>> 8), section.minBlockZ() + (cell >>> 4 & 15));
                BlockEntity entity = tag == null ? null : BlockEntity.loadStatic(pos, state, tag, level.registryAccess());
                if (entity == null) {
                    entity = ((EntityBlock) state.getBlock()).newBlockEntity(pos, state);
                }
                if (entity == null) {
                    return;
                }
                entity.setLevel(level);
                this.filled.put((int) cell, entity);
                final Packet<ClientGamePacketListener> packet = entity.getUpdatePacket();
                if (packet != null) {
                    packets.add(packet);
                }
            });
        }

        /** The blocks are in the world: what they hold takes the place of what the old ones held. */
        private void settle(final ServerLevel level, final LevelChunk chunk, final int bottom) {
            for (final int cell : this.placed.keySet()) {
                final BlockPos pos = new BlockPos((chunk.getPos().x() << 4) + (cell & 15), bottom + (cell >>> 8), (chunk.getPos().z() << 4) + (cell >>> 4 & 15));
                final BlockState old = Block.stateById(this.before[cell]);
                final BlockState state = Block.stateById(this.now[cell]);
                if (old.hasBlockEntity()) {
                    chunk.removeBlockEntity(pos);
                }
                final BlockEntity entity = this.filled.get(cell);
                if (entity != null) {
                    chunk.addAndRegisterBlockEntity(entity);
                }
                if (old != state && (PoiTypes.hasPoi(old) || PoiTypes.hasPoi(state))) {
                    level.updatePOIOnBlockStateChange(pos, old, state);
                }
            }
        }

        private static PalettedContainer<BlockState> pack(final PalettedContainer<BlockState> like, final char[] states) {
            final CharOpenHashSet different = new CharOpenHashSet();
            char last = states[0];
            different.add(last);
            for (final char state : states) {
                if (state != last) {
                    last = state;
                    different.add(state);
                }
            }
            final PalettedContainer<BlockState> packed = like.recreate(Block.stateById(states[0]), Mth.ceillog2(different.size()));
            if (different.size() > 1) {
                last = states[0];
                BlockState state = Block.stateById(last);
                for (int cell = 0; cell < CELLS; cell++) {
                    if (states[cell] != last) {
                        last = states[cell];
                        state = Block.stateById(last);
                    }
                    packed.set(cell, state);
                }
            }
            return packed;
        }

        /** Whether every block the caller relied on is still there. What else has changed in the section goes to {@link #others}. */
        private boolean check(final LevelChunkSection current) {
            this.others = null;
            final PalettedContainer<BlockState> states = current.getStates();
            if (current != this.live || states.data != this.data) {
                for (int cell = 0; cell < CELLS; cell++) {
                    if (Block.getId(states.get(cell)) != this.before[cell] && !this.carry(cell, states)) {
                        return false;
                    }
                }
                return true;
            }
            final long[] raw = this.data.storage().getRaw();
            if (Arrays.equals(this.raw, raw)) {
                return true;
            }
            // the same palette: where the numbers differ, the blocks do
            final int bits = this.data.storage().getBits();
            final int perLong = 64 / bits;
            final long mask = (1L << bits) - 1L;
            for (int i = 0; i < raw.length; i++) {
                int cell = i * perLong;
                for (long different = raw[i] ^ this.raw[i]; different != 0L; different >>>= bits, cell++) {
                    if ((different & mask) != 0L && !this.carry(cell, states)) {
                        return false;
                    }
                }
            }
            return true;
        }

        private boolean carry(final int cell, final PalettedContainer<BlockState> states) {
            if ((this.read[cell >>> 6] & 1L << cell) != 0L) {
                return false;
            }
            if (this.others == null) {
                this.others = new Int2ObjectOpenHashMap<>();
            }
            this.others.put(cell, states.get(cell));
            return true;
        }

        /** The section that takes the place of this one, with what something else has changed here meanwhile. */
        private LevelChunkSection replacing(final LevelChunkSection current) {
            if (current.getBiomes() != this.biomes) {
                // its biomes have changed too: rare enough to change its blocks one by one
                for (int word = 0; word < this.changed.length; word++) {
                    for (long bits = this.changed[word]; bits != 0L; bits &= bits - 1L) {
                        final int cell = word << 6 | Long.numberOfTrailingZeros(bits);
                        current.setBlockState(cell & 15, cell >>> 8, cell >>> 4 & 15, Block.stateById(this.now[cell]));
                    }
                }
                return current;
            }
            if (this.others != null) {
                this.others.forEach((cell, state) -> this.next.setBlockState(cell & 15, cell >>> 8, cell >>> 4 & 15, state));
            }
            return this.next;
        }
    }

    /** The biomes of a section, one for each block. */
    private static final class Biomes {
        private final PalettedContainer<Holder<Biome>> live;
        private final PalettedContainer.Data<Holder<Biome>> data;
        private final PalettedContainer.Data<Holder<Biome>> copy;
        /** What they become: the same one everywhere, or one for each block; both null: they stay. */
        private @Nullable Holder<Biome> all;
        private Holder<Biome> @Nullable [] now;
        /** The caller has looked at one of them, or changed it. */
        private boolean relied;
        private @Nullable PalettedContainer<Holder<Biome>> next;

        private Biomes(final PalettedContainer<Holder<Biome>> live) {
            this.live = live;
            this.data = live.data;
            this.copy = this.data.copy();
        }

        private Holder<Biome> before(final int cell) {
            return this.copy.palette().valueFor(this.copy.storage().get(cell));
        }

        private Holder<Biome> get(final int cell) {
            return this.now != null ? this.now[cell] : this.all != null ? this.all : this.before(cell);
        }

        @SuppressWarnings("unchecked")
        private boolean set(final int cell, final Holder<Biome> biome) {
            if (this.get(cell) == biome) {
                return false;
            }
            if (this.now == null) {
                final Holder<Biome>[] now = new Holder[CELLS];
                for (int i = 0; i < CELLS; i++) {
                    now[i] = this.get(i);
                }
                this.now = now;
                this.all = null;
            }
            this.now[cell] = biome;
            return true;
        }

        private void setAll(final Holder<Biome> biome) {
            this.all = biome;
            this.now = null;
        }

        private @Nullable Holder<Biome> only() {
            final Holder<Biome> first = this.get(0);
            if (this.now != null || this.all == null && this.copy.storage().getRaw().length != 0) {
                for (int cell = 1; cell < CELLS; cell++) {
                    if (this.get(cell) != first) {
                        return null;
                    }
                }
            }
            return first;
        }

        /** Whether one of them changes. */
        private boolean prepare() {
            this.next = null;
            if (this.now == null) {
                final Holder<Biome> all = this.all;
                if (all == null) {
                    return false;
                }
                this.all = null;
                final boolean same = this.only() == all;
                this.all = all;
                if (!same) {
                    this.next = this.live.recreate(all, 0);
                }
                return !same;
            }
            final Set<Holder<Biome>> different = new ReferenceOpenHashSet<>();
            boolean changed = false;
            Holder<Biome> last = null;
            for (int cell = 0; cell < CELLS; cell++) {
                changed |= this.now[cell] != this.before(cell);
                if (this.now[cell] != last) {
                    last = this.now[cell];
                    different.add(last);
                }
            }
            if (!changed) {
                return false;
            }
            this.next = this.live.recreate(this.now[0], Mth.ceillog2(different.size()));
            if (different.size() > 1) {
                for (int cell = 0; cell < CELLS; cell++) {
                    this.next.set(cell, this.now[cell]);
                }
            }
            return true;
        }

        private PalettedContainer.Data<Holder<Biome>> prepared() {
            return this.next == null ? this.copy : this.next.data;
        }

        private int size() {
            return this.prepared().getSerializedSize(this.live.strategy.globalMap());
        }

        private void write(final FriendlyByteBuf buffer) {
            this.prepared().write(buffer, this.live.strategy.globalMap(), null, 0);
        }

        /** Whether the world still has the biomes this copy was made of. */
        private boolean isStill(final LevelChunkSection section) {
            return section.biomes == this.live && this.live.data == this.data && Arrays.equals(this.copy.storage().getRaw(), this.data.storage().getRaw());
        }
    }
}
