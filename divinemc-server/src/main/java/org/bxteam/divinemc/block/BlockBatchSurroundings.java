package org.bxteam.divinemc.block;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.TickPriority;
import org.bukkit.craftbukkit.util.DelegatedLevelAccessor;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** SkyHand: what a block sees around it when it takes its shape in a {@link ServerBlockBatch}. It reads the batch, and changes nothing in the world. */
@NullMarked
final class BlockBatchSurroundings extends DelegatedLevelAccessor {
    private final ServerBlockBatch batch;
    private final RandomSource random = RandomSource.create();

    BlockBatchSurroundings(final ServerLevel level, final ServerBlockBatch batch) {
        this.batch = batch;
        this.setDelegate(level);
    }

    @Override
    public BlockState getBlockState(final BlockPos pos) {
        final int state = this.batch.get(pos.getX(), pos.getY(), pos.getZ());
        return state == BlockBatch.UNKNOWN ? Blocks.AIR.defaultBlockState() : Block.stateById(state);
    }

    @Override
    public FluidState getFluidState(final BlockPos pos) {
        return this.getBlockState(pos).getFluidState();
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(final BlockPos pos) {
        return null;
    }

    @Override
    public RandomSource getRandom() {
        return this.random;
    }

    @Override
    public boolean setBlock(final BlockPos pos, final BlockState blockState, final int updateFlags, final int updateLimit) {
        return false;
    }

    @Override
    public boolean removeBlock(final BlockPos pos, final boolean movedByPiston) {
        return false;
    }

    @Override
    public boolean destroyBlock(final BlockPos pos, final boolean dropResources, final @Nullable Entity breaker, final int updateLimit) {
        return false;
    }

    @Override
    public void scheduleTick(final BlockPos pos, final Block type, final int tickDelay, final TickPriority priority) {
    }

    @Override
    public void scheduleTick(final BlockPos pos, final Block type, final int tickDelay) {
    }

    @Override
    public void scheduleTick(final BlockPos pos, final Fluid type, final int tickDelay, final TickPriority priority) {
    }

    @Override
    public void scheduleTick(final BlockPos pos, final Fluid type, final int tickDelay) {
    }

    @Override
    public void updateNeighborsAt(final BlockPos pos, final Block sourceBlock) {
    }

    @Override
    public void neighborShapeChanged(final Direction direction, final BlockPos pos, final BlockPos neighborPos, final BlockState neighborState, final int updateFlags, final int updateLimit) {
    }

    @Override
    public void playSound(final @Nullable Entity except, final BlockPos pos, final SoundEvent sound, final SoundSource source, final float volume, final float pitch) {
    }

    @Override
    public void addParticle(final ParticleOptions particle, final double x, final double y, final double z, final double xd, final double yd, final double zd) {
    }

    @Override
    public void levelEvent(final @Nullable Entity source, final int type, final BlockPos pos, final int data) {
    }

    @Override
    public void levelEvent(final int type, final BlockPos pos, final int data) {
    }

    @Override
    public void gameEvent(final Holder<GameEvent> gameEvent, final Vec3 position, final GameEvent.Context context) {
    }
}
