package org.bxteam.divinemc.block;

import java.util.function.BooleanSupplier;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.jspecify.annotations.Nullable;

/**
 * Many changes of blocks and biomes in one world, worked out on any thread and put into the world by the server thread in one go.
 *
 * <p>A batch works on its own copy of the 16x16x16 chunk sections, taken the first time each one is read. Everything that takes time
 * happens on that copy: reading blocks, deciding, changing them, then {@link #prepare()}, which builds the new sections, their
 * counters, height maps and packets. Only {@link #commit} touches the world. It checks that every block the batch has read is still
 * what it was, then puts the new sections in the place of the old ones: a few microseconds, for ten blocks as for ten thousand.
 *
 * <p>So a batch behaves as if everything it did had happened at once, inside {@code commit}: what a player or a machine changed in the
 * meantime is never overwritten and never lost. When a block it relied on has changed, nothing is applied and the caller starts again.
 *
 * <p>The blocks change like with {@code Block#setBlockData(data, false)}: no event, no drop, and the neighbours are not told (see
 * {@link #connect}). Chunks that are not loaded are never loaded. A batch belongs to one thread at a time and is used once.
 *
 * <p>Block states are given as numbers ({@link #stateOf}, {@link #dataOf}), which stay the same until the server stops.
 */
public interface BlockBatch {

    /** What {@link #get}, {@link #peek} and {@link #connect} answer for a block that cannot be read: chunk not loaded, or outside the world. */
    int UNKNOWN = -1;

    static BlockBatch of(final World world) {
        return BlockBatchProvider.INSTANCE.create(world);
    }

    /** The number of a block state, from 0 to {@link #states()} - 1. */
    static int stateOf(final BlockData data) {
        return BlockBatchProvider.INSTANCE.stateOf(data);
    }

    static BlockData dataOf(final int state) {
        return BlockBatchProvider.INSTANCE.dataOf(state);
    }

    /** How many block states there are. */
    static int states() {
        return BlockBatchProvider.INSTANCE.states();
    }

    /**
     * Whether {@link #set} can place and remove a block in this state. False for the ones that are more than a state: they have a block
     * entity (chest, sign, hopper...) or are a point of interest (bed, workstation, lodestone...). They can still be read, and
     * {@linkplain #place placed}.
     */
    static boolean isPlain(final int state) {
        return BlockBatchProvider.INSTANCE.isPlain(state);
    }

    /**
     * The block here: what the world had when the batch first read this section, with the changes made since by the batch.
     * {@link #commit} fails if the world has another block here by then.
     */
    int get(int x, int y, int z);

    /** The same block, without relying on it: the world may have another one by the time of {@link #commit}. */
    int peek(int x, int y, int z);

    /**
     * Changes this block.
     *
     * @return false if it cannot be changed here: it cannot be read, or one of the two states is not {@linkplain #isPlain plain}
     */
    boolean set(int x, int y, int z, int state);

    /**
     * Puts this block here with what it holds: the text of a sign, the items of a chest, the skin of a head. Any block will do, and it
     * takes the place of any other: what the old one held is gone, without a drop. Unlike {@link #set}, it also replaces a block that
     * looks the same.
     *
     * @param block a state that belongs to no block of a world: {@link BlockData#createBlockState()}, or one read from a structure. Its
     *              own position does not count. It is copied: changing it afterwards changes nothing here
     * @return false if the block here cannot be read
     */
    boolean place(int x, int y, int z, BlockState block);

    /**
     * Gives this block the shape its neighbours in the batch give it, as when a player places it: fences, walls, panes and stairs
     * connect.
     *
     * @return its state afterwards
     */
    int connect(int x, int y, int z);

    /** The biome of this block, with the changes made since by the batch; null if it cannot be read. {@link #commit} fails if a biome of this section has changed by then. */
    @Nullable Biome biome(int x, int y, int z);

    /** The biome of the 16x16x16 section this block is in when all its blocks have the same one; null if they do not, or it cannot be read. */
    @Nullable Biome biomeOfSection(int x, int y, int z);

    /**
     * Gives this biome to this block. The players are sent the biomes of the chunk, not its blocks.
     *
     * @return false if the biome here cannot be read
     */
    boolean setBiome(int x, int y, int z, Biome biome);

    /**
     * Gives this biome to the whole 16x16x16 section this block is in, at once.
     *
     * @return false if it cannot be read
     */
    boolean setBiomeOfSection(int x, int y, int z, Biome biome);

    /** How many blocks differ from the world as the batch has read it. Biomes, and blocks {@linkplain #place placed} over their like, are not counted. */
    int changes();

    /** Builds everything {@link #commit} needs. Any thread; to do again after another change. */
    void prepare();

    /**
     * Applies the prepared changes on the server thread, from a scheduler task or an event outside the worlds' own threads. All or nothing.
     *
     * @param last called once it is certain that the blocks can change and just before they do; false gives up, with nothing changed. The
     *             place to take what the change costs: nothing can come between the two
     * @return false if nothing was changed: a block or a biome the batch relied on is different now, a chunk is no longer loaded, or {@code last} gave up
     */
    boolean commit(BooleanSupplier last);
}
