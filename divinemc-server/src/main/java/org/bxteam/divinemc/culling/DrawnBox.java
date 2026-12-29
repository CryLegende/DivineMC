package org.bxteam.divinemc.culling;

import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

/**
 * Where a client draws an entity, when it is not within its bounding box: the display entities, which have none, an armor stand that is a
 * marker, the rope of a leash. With what rides it, what it rides: a stack is seen or hidden whole, for one half of it is nothing without the
 * other.
 *
 * <p>Computed on a culling worker thread: what is read here may be a tick old.
 */
final class DrawnBox {
    /** The space one letter takes in a text of size 1, and the height of a line, in blocks. */
    private static final float LETTER = 6 * 0.025F;
    private static final float LINE = 0.25F;
    private static final int MOST_LINES = 64;

    private DrawnBox() { }

    /** The box of an entity and of all that rides it, null when they are more than can be told. */
    static @Nullable AABB of(final Entity entity) {
        AABB box = alone(entity);
        for (final Entity passenger : entity.getPassengers()) {
            final AABB rider = of(passenger);
            if (rider == null) {
                return null;
            }
            box = box.minmax(rider);
        }
        return box;
    }

    private static AABB alone(final Entity entity) {
        if (entity instanceof final Display display) {
            final double reach = reach(display);
            return new AABB(entity.getX() - reach, entity.getY() - reach, entity.getZ() - reach, entity.getX() + reach, entity.getY() + reach, entity.getZ() + reach);
        }
        AABB box = entity.getBoundingBox();
        if (entity instanceof final ArmorStand stand && stand.isMarker()) {
            // it holds and wears its things where it would if it were not a marker
            box = EntityTypes.ARMOR_STAND.getDimensions().scale(stand.getScale()).makeBoundingBox(entity.position());
        }
        final Entity holder = leashHolder(entity);
        return holder == null ? box : box.minmax(holder.getBoundingBox());
    }

    /** What holds its leash, null when it has none. {@link Leashable#getLeashHolder} looks an entity up, which only the threads of the world may. */
    static @Nullable Entity leashHolder(final Entity entity) {
        final Leashable.LeashData leash = entity instanceof final Leashable leashable ? leashable.getLeashData() : null;
        return leash == null ? null : leash.leashHolder;
    }

    /** How far from its place a display entity draws, whichever way it is turned. */
    private static double reach(final Display display) {
        final Matrix4f matrix = new Matrix4f(Display.createTransformation(display.getEntityData()).getMatrix());
        final float x;
        final float low;
        final float high;
        final float z;
        switch (display) {
            case final Display.TextDisplay text -> {
                final String said = text.getText().getString();
                final int width = Math.max(1, text.getLineWidth());
                final long lines = said.chars().filter(letter -> letter == '\n').count() + 1L + (long) (said.length() * LETTER / (width * 0.025F));
                x = width * 0.025F / 2.0F + LETTER;
                low = 0.0F;
                high = Math.min(MOST_LINES, lines) * LINE + LINE;
                z = 0.0F;
            }
            // a block is drawn from its corner, some of them out of their cube
            case final Display.BlockDisplay ignored -> {
                x = 1.25F;
                low = -0.25F;
                high = 1.5F;
                z = 1.25F;
            }
            default -> {
                x = 0.75F;
                low = -0.75F;
                high = 0.75F;
                z = 0.75F;
            }
        }
        double furthest = 0.0;
        final Vector3f corner = new Vector3f();
        for (int i = 0; i < 8; i++) {
            matrix.transformPosition(corner.set((i & 1) == 0 ? -x : x, (i & 2) == 0 ? low : high, (i & 4) == 0 ? -z : z));
            furthest = Math.max(furthest, corner.lengthSquared());
        }
        return Math.sqrt(furthest);
    }
}
