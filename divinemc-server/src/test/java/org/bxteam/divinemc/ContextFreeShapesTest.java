package org.bxteam.divinemc;

import ca.spottedleaf.moonrise.patches.collisions.block.CollisionBlockState;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
public class ContextFreeShapesTest {
    private static VoxelShape constant(final BlockState state) {
        return ((CollisionBlockState) state).moonrise$getConstantContextCollisionShape();
    }

    @Test
    public void constantShapesMatchTheBlock() {
        int constants = 0;
        final Set<String> asked = new TreeSet<>();
        for (final BlockState state : Block.BLOCK_STATE_REGISTRY) {
            final VoxelShape constant = constant(state);
            if (constant == null) {
                asked.add(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath());
                continue;
            }
            constants++;
            for (final BlockPos pos : new BlockPos[] {BlockPos.ZERO, new BlockPos(7, 70, -13), new BlockPos(-1201, -3, 4099)}) {
                final VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, pos, CollisionContext.empty());
                assertFalse(Shapes.joinIsNotEmpty(constant, shape, BooleanOp.NOT_SAME), () -> state + " at " + pos);
                assertEquals(shape.isEmpty(), ((CollisionBlockState) state).moonrise$emptyContextCollisionShape(), () -> state + " empty at " + pos);
            }
        }
        System.out.println("Constant collision shapes: " + constants + " states, asked each time: " + asked);
        assertTrue(constants > 25000);
    }

    @Test
    public void shapesThatDependOnTheEntityOrThePositionAreNotConstant() {
        for (final Block block : new Block[] {Blocks.POWDER_SNOW, Blocks.SCAFFOLDING, Blocks.BAMBOO, Blocks.WATER, Blocks.LAVA, Blocks.MOVING_PISTON, Blocks.SHULKER_BOX, Blocks.POINTED_DRIPSTONE}) {
            for (final BlockState state : block.getStateDefinition().getPossibleStates()) {
                assertNull(constant(state), state::toString);
            }
        }
        for (final Block block : new Block[] {Blocks.OAK_FENCE, Blocks.GLASS_PANE, Blocks.COBBLESTONE_WALL, Blocks.WHEAT, Blocks.CACTUS, Blocks.OAK_STAIRS, Blocks.HOPPER, Blocks.STONE}) {
            assertNotNull(constant(block.defaultBlockState()), block::toString);
        }
    }
}
