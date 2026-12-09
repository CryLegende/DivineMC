package org.bxteam.divinemc.math;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.jspecify.annotations.NullMarked;

/**
 * The native noise kernels lay a volume out with x before z, as {@link DensityVolume} did up to Minecraft 26.3. Since
 * 26.4 z comes before x: a kernel adds into a scratch area in its own order, then each run of y is added where the
 * volume expects it.
 */
@NullMarked
public final class NativeVolumeLayout {
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private NativeVolumeLayout() {
    }

    /** A zeroed area of at least {@code size} floats for one kernel call on this thread, read back by {@link #end}. */
    public static MemorySegment begin(final int size) {
        final Scratch scratch = SCRATCH.get();
        if (scratch.values.length < size) {
            scratch.values = new float[size];
            scratch.segment = MemorySegment.ofArray(scratch.values);
        } else {
            Arrays.fill(scratch.values, 0, size, 0.0F);
        }
        return scratch.segment;
    }

    /** Adds what the kernel wrote after {@link #begin} into {@code buffer}, in the layout of {@code volume}. */
    public static void end(final DensityBuffer buffer, final DensityVolume volume) {
        final float[] from = SCRATCH.get().values;
        final float[] to = buffer.values;
        final int sizeX = volume.sizeX();
        final int sizeY = volume.sizeY();
        final int sizeZ = volume.sizeZ();
        for (int x = 0; x < sizeX; x++) {
            for (int z = 0; z < sizeZ; z++) {
                final int kernel = (x + z * sizeX) * sizeY;
                final int index = volume.indexUnchecked(x, 0, z);
                for (int y = 0; y < sizeY; y++) {
                    to[index + y] += from[kernel + y];
                }
            }
        }
    }

    private static final class Scratch {
        private float[] values = new float[0];
        private MemorySegment segment = MemorySegment.ofArray(this.values);
    }
}
