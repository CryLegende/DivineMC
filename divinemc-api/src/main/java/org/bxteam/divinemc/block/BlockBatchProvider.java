package org.bxteam.divinemc.block;

import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.ApiStatus;

/** The server's side of {@link BlockBatch}. */
@ApiStatus.Internal
public interface BlockBatchProvider {

    BlockBatchProvider INSTANCE = load();

    private static BlockBatchProvider load() {
        try {
            return (BlockBatchProvider) Class.forName("org.bxteam.divinemc.block.ServerBlockBatchProvider").getConstructor().newInstance();
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("This server has no block batches", e);
        }
    }

    BlockBatch create(World world);

    int stateOf(BlockData data);

    BlockData dataOf(int state);

    int states();

    boolean isPlain(int state);
}
