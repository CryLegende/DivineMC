package org.bxteam.divinemc.block;

import java.util.function.BooleanSupplier;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;

/**
 * Many block changes in one world, worked out on any thread and put into the world by the server thread in one go.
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
     * Whether a batch can place and remove a block in this state. False for the ones that are more than a state: they have a block
     * entity (chest, sign, hopper...) or are a point of interest (bed, workstation, lodestone...). They can still be read.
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
     * Gives this block the shape its neighbours in the batch give it, as when a player places it: fences, walls, panes and stairs
     * connect.
     *
     * @return its state afterwards
     */
    int connect(int x, int y, int z);

    /** How many blocks differ from the world as the batch has read it. */
    int changes();

    /** Builds everything {@link #commit} needs. Any thread; to do again after another change. */
    void prepare();

    /**
     * Applies the prepared changes on the server thread, from a scheduler task or an event outside the worlds' own threads. All or nothing.
     *
     * @param last called once it is certain that the blocks can change and just before they do; false gives up, with nothing changed. The
     *             place to take what the change costs: nothing can come between the two
     * @return false if nothing was changed: a block the batch relied on is different now, a chunk is no longer loaded, or {@code last} gave up
     */
    boolean commit(BooleanSupplier last);
}
