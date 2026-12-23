package org.bxteam.divinemc.util;

import java.lang.reflect.Proxy;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SkyHand: finds the block states whose collision shape depends on nothing but the state, so that collision checks read
 * it from the state instead of asking the block each time (a fence or a glass pane rebuilds its map key on every call).
 */
@NullMarked
public final class ContextFreeShapes {
    /** Refuses every question: a shape that looks at the entity is not constant. */
    private static final CollisionContext NO_CONTEXT = (CollisionContext) Proxy.newProxyInstance(
        ContextFreeShapes.class.getClassLoader(), new Class<?>[] {CollisionContext.class},
        (proxy, method, args) -> {
            throw new UnsupportedOperationException(method.getName());
        }
    );

    private ContextFreeShapes() {
    }

    /** The collision shape of a state, or null when it needs the level, the position or the entity. */
    public static @Nullable VoxelShape collisionShape(final BlockState state) {
        try {
            return state.getCollisionShape(null, null, NO_CONTEXT);
        } catch (final RuntimeException e) {
            return null;
        }
    }
}
