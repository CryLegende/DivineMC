package org.bxteam.divinemc.block;

import net.minecraft.world.level.block.Block;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class ServerBlockBatchProvider implements BlockBatchProvider {

    @Override
    public BlockBatch create(final World world) {
        return new ServerBlockBatch(((CraftWorld) world).getHandle());
    }

    @Override
    public int stateOf(final BlockData data) {
        return Block.getId(((CraftBlockData) data).getState());
    }

    @Override
    public BlockData dataOf(final int state) {
        return Block.stateById(state).asBlockData();
    }

    @Override
    public int states() {
        return Block.BLOCK_STATE_REGISTRY.size();
    }

    @Override
    public boolean isPlain(final int state) {
        return ServerBlockBatch.isPlainState(state);
    }
}
