package org.bxteam.divinemc.culling;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
public class ViewpointsTest {
    private static final long[] AIR = new long[64];
    private final Map<Long, long[]> sections = new HashMap<>();
    private final WallSight sight = new WallSight();
    private final Viewpoints viewpoints = new Viewpoints(this.sight);

    /** A wall a block thick along z, from x = 5, that stops at z = 0. */
    private void wall() {
        for (int y = 50; y < 90; y++) {
            for (int z = -60; z < 0; z++) {
                final int index = (y & 15) << 8 | (z & 15) << 4 | 5;
                this.sections.computeIfAbsent(BlockPos.asLong(0, y >> 4, z >> 4), key -> new long[64])[index >>> 6] |= 1L << index;
            }
        }
    }

    private void place(final Vec3 eye, final long now, final int ping, final Vec3 look, final boolean again) {
        this.sight.open((x, y, z) -> this.sections.getOrDefault(BlockPos.asLong(x, y, z), AIR));
        this.viewpoints.place(eye, now, ping, look, 4.0, again);
    }

    /** What stands behind the wall, as far from it as the player: {@code offset} blocks before its end. */
    private boolean seesBehind(final double offset) {
        return this.viewpoints.sees(8.0, 64.0, -offset - 1.0, 9.0, 66.0, -offset, 0);
    }

    @Test
    public void whatIsBehindTheCornerIsShownBeforeHeTurnsIt() {
        this.wall();
        // running along the wall towards its end: how far from the end he is when he is first shown what is behind it
        final double[] shown = new double[3];
        final int[] pings = {-1, 50, 250};
        for (int i = 0; i < pings.length; i++) {
            this.viewpoints.restart();
            double z = -12.0;
            for (long now = 0; z < 6.0; now += 50, z += 5.6 * 0.05) {
                this.place(new Vec3(2.5, 65.6, z), now, pings[i], null, false);
                if (this.seesBehind(3.0)) {
                    break;
                }
            }
            shown[i] = z;
        }
        // from his eyes, once he is past the end: the corner is 3 blocks away, what is behind it another 3
        assertTrue(shown[0] > 0.0, "eyes: " + shown[0]);
        final double at50 = shown[0] - shown[1];
        final double at250 = shown[0] - shown[2];
        assertTrue(at50 >= 5.6 * 0.15 && at50 < 5.6 * 0.15 + 0.8, "ping 50: " + at50 + " blocks earlier");
        assertTrue(at250 >= 5.6 * 0.35 && at250 < 5.6 * 0.35 + 0.8, "ping 250: " + at250 + " blocks earlier");
    }

    @Test
    public void heIsNotLookedFromTheOtherSideOfTheWall() {
        this.wall();
        this.place(new Vec3(4.6, 65.6, -20.0), 0, 250, null, true);
        assertFalse(this.viewpoints.sees(8.0, 64.0, -21.0, 9.0, 66.0, -20.0, 0));
        assertTrue(this.viewpoints.sees(2.0, 64.0, -21.0, 3.0, 66.0, -20.0, 0));
    }

    @Test
    public void nothingIsLookedForAgainWhileHeStands() {
        this.wall();
        final Vec3 north = new Vec3(0, 0, -1);
        this.place(new Vec3(2.5, 65.6, -20.0), 0, 60, north, true);
        assertEquals(0, this.viewpoints.firstNew());
        this.place(new Vec3(2.5, 65.6, -20.0), 50, 60, north, false);
        assertFalse(this.viewpoints.sees(2.0, 64.0, -21.0, 3.0, 66.0, -20.0, this.viewpoints.firstNew()), "no place is new");
        // a small step changes nothing either
        this.place(new Vec3(2.6, 65.6, -20.1), 100, 60, north, false);
        assertFalse(this.viewpoints.sees(2.0, 64.0, -21.0, 3.0, 66.0, -20.0, this.viewpoints.firstNew()));
        // but once he stops there, he is looked from where he is, once
        this.place(new Vec3(2.6, 65.6, -20.1), 110, 60, north, false);
        assertEquals(0, this.viewpoints.firstNew());
        this.place(new Vec3(2.6, 65.6, -20.1), 120, 60, north, false);
        assertFalse(this.viewpoints.sees(2.0, 64.0, -21.0, 3.0, 66.0, -20.0, this.viewpoints.firstNew()));
        // he turns his head: only his cameras are elsewhere
        this.place(new Vec3(2.6, 65.6, -20.1), 150, 60, new Vec3(0, 0, 1), false);
        final int cameras = this.viewpoints.firstNew();
        assertTrue(cameras >= 5, "from place " + cameras);
        // a real one
        this.place(new Vec3(2.5, 65.6, -20.5), 200, 60, north, false);
        assertEquals(0, this.viewpoints.firstNew());
        // blocks changed around him
        this.place(new Vec3(2.5, 65.6, -20.5), 250, 60, north, true);
        assertEquals(0, this.viewpoints.firstNew());
    }

    /** A floor with a hole he falls through: what is in the room under it is shown before he is in it. */
    @Test
    public void whoFallsIsLookedFromBelow() {
        for (int x = -16; x < 16; x++) {
            for (int z = -16; z < 16; z++) {
                if (x != 0 || z != 0) {
                    final int index = (63 & 15) << 8 | (z & 15) << 4 | x & 15;
                    this.sections.computeIfAbsent(BlockPos.asLong(x >> 4, 63 >> 4, z >> 4), key -> new long[64])[index >>> 6] |= 1L << index;
                }
            }
        }
        final double[] shown = new double[2];
        for (int i = 0; i < 2; i++) {
            this.viewpoints.restart();
            double y = 72.0;
            for (long now = 0; y > 50.0; now += 50, y -= 20.0 * 0.05) {
                this.place(new Vec3(0.5, y, 0.5), now, i == 0 ? -1 : 100, null, false);
                if (this.viewpoints.sees(10.0, 60.0, 0.0, 11.0, 61.0, 1.0, 0)) {
                    break;
                }
            }
            shown[i] = y;
        }
        assertTrue(shown[1] - shown[0] >= 3.0, "seen from " + shown[0] + " by his eyes, shown from " + shown[1]);
    }

    @Test
    public void hisCameraSeesOverALowWall() {
        // three blocks high, he looks down at it from behind
        for (int z = -16; z < 16; z++) {
            for (int y = 64; y < 67; y++) {
                final int index = (y & 15) << 8 | (z & 15) << 4 | 5;
                this.sections.computeIfAbsent(BlockPos.asLong(0, y >> 4, z >> 4), key -> new long[64])[index >>> 6] |= 1L << index;
            }
        }
        final Vec3 eye = new Vec3(4.0, 65.6, 0.5);
        this.place(eye, 0, 0, null, true);
        assertFalse(this.viewpoints.sees(12.0, 64.0, 0.0, 13.0, 66.0, 1.0, 0));
        this.place(eye, 50, 0, new Vec3(0.7, -0.7, 0.0), true);
        assertTrue(this.viewpoints.sees(12.0, 64.0, 0.0, 13.0, 66.0, 1.0, 0));
    }
}
