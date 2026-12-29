package org.bxteam.divinemc.culling;

import java.util.Arrays;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * The places a player is looked from, to know what walls hide from him.
 *
 * <p>What he is shown reaches him a ping and two ticks after it was decided, when he is somewhere else. So he is looked from his eyes, but also
 * from the places he can have reached by then: all around him as far as he runs in that time (or goes, when he is faster), halfway there when
 * it is far, up in a jump, and down or up as fast as he falls or rises, no further than the walls. What he would see at the corner is then on its way before he turns it. In third person his game looks from four blocks
 * behind him or in front of him, and does not tell the server: he is looked from there too.
 */
public final class Viewpoints {
    /** What a step takes to change what the player is shown, his ping aside, in seconds: up to a pass and a tick. */
    private static final double REACTION = 0.1;
    /** Blocks per second. */
    private static final double SPRINT = 5.6;
    private static final double JUMP = 8.4;
    private static final double HIGHEST_JUMP = 1.25;
    private static final double FURTHEST_STEP = 4.0;
    private static final int STEPS_AROUND = 4;
    /** Past this many blocks, he is looked from halfway too: he could see through an opening on the way that shows nothing from either end. */
    private static final double LONG_STEP = 1.5;
    /** He is looked from the same places until he is this far from where he was: it is added to his steps. */
    private static final double SAME_PLACE = 0.25;
    private static final int MOVES_KEPT = 4;
    /** A ping is taken up to the next multiple of this: he is not looked at again each time it changes a little. */
    private static final int PING_STEP_MS = 25;
    private static final int HIGHEST_PING_MS = 1000;

    private final WallSight sight;
    /** x, y, z each: his eyes, the places around him, then his third person cameras. */
    private double[] views = new double[3 * (1 + 2 * STEPS_AROUND + 2 + 2)];
    private double[] viewsBefore = new double[this.views.length];
    private int count;
    private int cameras;
    private int countBefore = -1;
    private int camerasBefore;
    private int firstNew;

    private final Vec3[] moves = new Vec3[MOVES_KEPT];
    private final long[] movedAt = new long[MOVES_KEPT];
    private int move;
    private double heading;
    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private double step;
    private double stepsHeading;
    private double rise;
    private double fall;
    private @Nullable Vec3 lastEye;
    // blocks per second, over his last moves: around him, and up (down when negative)
    private double speedAround;
    private double speedUp;

    /** @param sight opened by the caller before each {@link #place}, and asked by {@link #sees} */
    public Viewpoints(final WallSight sight) {
        this.sight = sight;
    }

    /** How long what is decided now takes to be on the screen of a player with this ping (in milliseconds), in seconds. */
    static double delay(final int ping) {
        return REACTION + Math.clamp((ping + PING_STEP_MS - 1L) / PING_STEP_MS * PING_STEP_MS, 0, HIGHEST_PING_MS) / 1000.0;
    }

    /** The player is somewhere else, or was not looked at for a while: where he was tells nothing. */
    public void restart() {
        Arrays.fill(this.moves, null);
        this.lastEye = null;
        this.countBefore = -1;
    }

    /**
     * Works out where the player is to be looked from.
     *
     * @param ping      in milliseconds, -1 to look from his eyes only
     * @param look      the way he looks, null not to look from his third person cameras
     * @param lookAgain whether what was hidden is to be looked for again even if these places have not changed
     */
    public void place(final Vec3 at, final long now, final int ping, final @Nullable Vec3 look, final double cameraDistance, final boolean lookAgain) {
        double step = 0.0;
        double rise = 0.0;
        double fall = 0.0;
        if (ping >= 0) {
            this.measure(at, now);
            final double delay = delay(ping);
            step = Math.min(FURTHEST_STEP, delay * Math.max(SPRINT, this.speedAround) + SAME_PLACE);
            rise = Math.min(FURTHEST_STEP, Math.max(Math.min(HIGHEST_JUMP, delay * JUMP), delay * this.speedUp));
            fall = Math.min(FURTHEST_STEP, Math.max(0.0, -delay * this.speedUp));
        }
        // the ones he had still do while he hardly moves, unless he now goes further in a step; once he stops, he is looked from where he is
        final boolean stopped = at.equals(this.lastEye) && (at.x != this.eyeX || at.y != this.eyeY || at.z != this.eyeZ);
        this.lastEye = at;
        final boolean kept = ping >= 0 && !lookAgain && !stopped && this.countBefore > 0 && step <= this.step && rise <= this.rise && fall <= this.fall
            && Math.abs(at.x - this.eyeX) < SAME_PLACE && Math.abs(at.y - this.eyeY) < SAME_PLACE && Math.abs(at.z - this.eyeZ) < SAME_PLACE;
        if (!kept) {
            this.eyeX = at.x;
            this.eyeY = at.y;
            this.eyeZ = at.z;
            this.step = step;
            this.rise = rise;
            this.fall = fall;
        } else {
            step = this.step;
            rise = this.rise;
            fall = this.fall;
        }
        final Vec3 eye = kept ? new Vec3(this.eyeX, this.eyeY, this.eyeZ) : at;
        final double[] views = this.viewsBefore;
        this.viewsBefore = this.views;
        this.views = views;
        views[0] = eye.x;
        views[1] = eye.y;
        views[2] = eye.z;
        this.count = 1;
        this.sight.lookFrom(eye.x, eye.y, eye.z);

        if (ping >= 0) {
            if (!kept) {
                this.stepsHeading = this.heading;
            }
            for (int i = 0; i < STEPS_AROUND; i++) {
                final double angle = this.stepsHeading + i * 2.0 * Math.PI / STEPS_AROUND;
                this.add(eye, Math.cos(angle) * step, 0.0, Math.sin(angle) * step);
                if (step > LONG_STEP) {
                    this.add(eye, Math.cos(angle) * step / 2.0, 0.0, Math.sin(angle) * step / 2.0);
                }
            }
            this.add(eye, 0.0, rise, 0.0);
            this.add(eye, 0.0, -fall, 0.0);
        }
        this.cameras = this.count;
        if (look != null) {
            this.add(eye, -look.x * cameraDistance, -look.y * cameraDistance, -look.z * cameraDistance);
            this.add(eye, look.x * cameraDistance, look.y * cameraDistance, look.z * cameraDistance);
        }

        final int same = lookAgain ? 0 : same(views, this.viewsBefore, Math.min(this.count, this.countBefore));
        // the places of the player and those of his cameras go together: when one changed, he is looked from all of them again
        this.firstNew = same < this.cameras || this.cameras != this.camerasBefore ? 0 : same < this.count ? this.cameras : this.count;
        this.countBefore = this.count;
        this.camerasBefore = this.cameras;
    }

    /** The first of the places from which what was hidden is to be looked for again: none of those before it has changed. */
    public int firstNew() {
        return this.firstNew;
    }

    /** Whether a part of this box can be seen from one of these places, from the given one on. */
    public boolean sees(final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ, final int first) {
        for (int view = first; view < this.count; view++) {
            this.sight.lookFrom(this.views[3 * view], this.views[3 * view + 1], this.views[3 * view + 2]);
            if (this.sight.sees(minX, minY, minZ, maxX, maxY, maxZ)) {
                return true;
            }
        }
        return false;
    }

    /** How many of the first places are the same. */
    private static int same(final double[] views, final double[] before, final int count) {
        for (int i = 0; i < 3 * count; i++) {
            if (views[i] != before[i]) {
                return i / 3;
            }
        }
        return Math.max(0, count);
    }

    private void add(final Vec3 eye, final double x, final double y, final double z) {
        final double free = this.sight.free(eye.x + x, eye.y + y, eye.z + z);
        if (free * free * (x * x + y * y + z * z) < 0.01) {
            return; // against a wall
        }
        final int at = 3 * this.count++;
        this.views[at] = eye.x + x * free;
        this.views[at + 1] = eye.y + y * free;
        this.views[at + 2] = eye.z + z * free;
    }

    /** Works out the speed of the player over his last moves. The way he goes is kept while he stands. */
    private void measure(final Vec3 eye, final long now) {
        final int oldest = this.move;
        final Vec3 from = this.moves[oldest];
        final long since = now - this.movedAt[oldest];
        this.moves[oldest] = eye;
        this.movedAt[oldest] = now;
        this.move = (oldest + 1) % MOVES_KEPT;
        if (from == null || since <= 0L) {
            this.speedAround = 0.0;
            this.speedUp = 0.0;
            return;
        }
        final double x = eye.x - from.x;
        final double z = eye.z - from.z;
        this.speedAround = Math.sqrt(x * x + z * z) * 1000.0 / since;
        this.speedUp = (eye.y - from.y) * 1000.0 / since;
        if (this.speedAround > 0.5) {
            this.heading = Math.atan2(z, x);
        }
    }
}
