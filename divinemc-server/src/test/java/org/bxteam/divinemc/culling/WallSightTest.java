package org.bxteam.divinemc.culling;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import org.bukkit.support.RegistryHelper;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@VanillaFeature
public class WallSightTest {
    /** Solid blocks in chunks that are all loaded, but one. */
    private static final class Scene implements WallSight.Blocks {
        final Map<Long, long[]> sections = new HashMap<>();
        final Set<BlockPos> solid = new HashSet<>();
        int unloaded = Integer.MAX_VALUE;

        void put(final int x, final int y, final int z) {
            final int index = (y & 15) << 8 | (z & 15) << 4 | x & 15;
            this.sections.computeIfAbsent(BlockPos.asLong(x >> 4, y >> 4, z >> 4), key -> new long[64])[index >>> 6] |= 1L << index;
            this.solid.add(new BlockPos(x, y, z));
        }

        void fill(final int minX, final int minY, final int minZ, final int maxX, final int maxY, final int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        this.put(x, y, z);
                    }
                }
            }
        }

        @Override
        public long[] solid(final int x, final int y, final int z) {
            return x == this.unloaded ? null : this.sections.getOrDefault(BlockPos.asLong(x, y, z), LevelChunkSection.SKYHAND$NOTHING_SOLID);
        }

        WallSight from(final double x, final double y, final double z) {
            final WallSight sight = new WallSight();
            sight.open(this);
            sight.lookFrom(x, y, z);
            return sight;
        }
    }

    @Test
    public void aWallHidesWhatIsBehindIt() {
        final Scene scene = new Scene();
        assertTrue(scene.from(0.5, 65.6, 0.5).sees(10, 64, -1, 12, 66, 1));
        scene.fill(5, 50, -40, 5, 90, 40);
        assertFalse(scene.from(0.5, 65.6, 0.5).sees(10, 64, -1, 12, 66, 1));
        assertTrue(scene.from(0.5, 65.6, 0.5).sees(3, 64, -1, 4, 66, 1), "in front of the wall");
        assertFalse(scene.from(20.5, 65.6, 0.5).sees(3, 64, -1, 4, 66, 1), "from the other side");
    }

    @Test
    public void whatStandsAgainstTheOtherSideOfAWallIsHidden() {
        final Scene scene = new Scene();
        scene.fill(5, 50, -40, 5, 90, 40);
        // its box goes half a block into the wall
        assertFalse(scene.from(0.5, 65.6, 0.5).sees(5.5, 63.5, -1.5, 8, 66.5, 1.5));
        // and out of it on the side of the eye
        assertTrue(scene.from(0.5, 65.6, 0.5).sees(4.8, 63.5, -1.5, 8, 66.5, 1.5));
    }

    @Test
    public void anOpeningOfOneBlockIsEnough() {
        for (int hole = -3; hole <= 3; hole++) {
            final Scene scene = new Scene();
            for (int y = 50; y <= 90; y++) {
                for (int z = -40; z <= 40; z++) {
                    if (y != 65 || z != hole) {
                        scene.put(5, y, z);
                    }
                }
            }
            // straight behind the hole, as far from the wall as the eye: what shows is two blocks wide
            final double behind = 2 * (hole + 0.5) - 0.5;
            assertTrue(scene.from(0.5, 65.5, 0.5).sees(10, 65, behind - 0.5, 11, 66, behind + 0.5), "hole at " + hole);
            assertFalse(scene.from(0.5, 65.5, 0.5).sees(10, 65, behind + 4, 11, 66, behind + 5), "beside the hole at " + hole);
        }
    }

    @Test
    public void everyDoubtIsSeen() {
        final Scene scene = new Scene();
        scene.fill(5, 50, -40, 5, 90, 40);
        assertTrue(scene.from(5.5, 65.5, 0.5).sees(10, 64, -1, 12, 66, 1), "the eye is in the wall");
        assertTrue(scene.from(0.5, 65.5, 0.5).sees(-1, 60, -1, 12, 70, 2), "the eye is in the box");
        scene.unloaded = 0;
        assertTrue(scene.from(0.5, 65.5, 0.5).sees(10, 64, -1, 12, 66, 1), "the chunk is not loaded");
    }

    @Test
    public void nobodyGoesThroughWalls() {
        final Scene scene = new Scene();
        scene.fill(3, 50, -40, 3, 90, 40);
        final WallSight sight = scene.from(0.5, 65.5, 0.5);
        final double free = sight.free(4.5, 65.5, 0.5) * 4;
        assertTrue(free > 2.0 && free < 2.5, "stopped at " + free);
        assertEquals(1.0, sight.free(-3.5, 65.5, 0.5));
        assertEquals(0.0, sight.free(0.5, 65.5, 0.5));
    }

    @Test
    public void aSectionKeepsItsMapUpToDate() {
        final LevelChunkSection section = new LevelChunkSection(PalettedContainerFactory.create(RegistryHelper.registryAccess()));
        assertSame(LevelChunkSection.SKYHAND$NOTHING_SOLID, section.skyhand$solid());
        section.setBlockState(3, 7, 11, Blocks.STONE.defaultBlockState(), false);
        section.setBlockState(4, 7, 11, Blocks.GLASS.defaultBlockState(), false);
        section.setBlockState(5, 7, 11, Blocks.OAK_STAIRS.defaultBlockState(), false);
        assertEquals(1, count(section.skyhand$solid()));
        final int index = 7 << 8 | 11 << 4 | 3;
        assertTrue((section.skyhand$solid()[index >>> 6] & 1L << index) != 0L);
        final long[] map = section.skyhand$solid();
        section.setBlockState(4, 7, 11, Blocks.OAK_LEAVES.defaultBlockState(), false);
        assertSame(map, section.skyhand$solid(), "nothing more nor less hides the view");
        section.setBlockState(3, 7, 11, Blocks.AIR.defaultBlockState(), false);
        assertEquals(0, count(section.skyhand$solid()));
        section.setBlockState(15, 15, 15, Blocks.DEEPSLATE.defaultBlockState(), false);
        assertEquals(1, count(section.skyhand$solid()));
        assertTrue((section.skyhand$solid()[63] & 1L << 63) != 0L);
    }

    private static int count(final long[] solid) {
        int count = 0;
        for (final long part : solid) {
            count += Long.bitCount(part);
        }
        return count;
    }

    /** The shortcuts change nothing: every ray, walked block by block from the eye, says the same. */
    @Test
    public void saysWhatEveryRayWalkedBlockByBlockSays() {
        final Random random = new Random(7);
        int seen = 0;
        int hidden = 0;
        for (int scenes = 0; scenes < 150; scenes++) {
            final Scene scene = new Scene();
            for (int walls = 0; walls < 20; walls++) {
                final int x = random.nextInt(60) - 30;
                final int z = random.nextInt(60) - 30;
                final boolean along = random.nextBoolean();
                scene.fill(x, 58, z, along ? x + 2 + random.nextInt(14) : x, 60 + random.nextInt(12), along ? z : z + 2 + random.nextInt(14));
            }
            scene.unloaded = scenes % 5 == 0 ? 1 : Integer.MAX_VALUE;
            final WallSight sight = new WallSight();
            sight.open(scene);
            for (int boxes = 0; boxes < 60; boxes++) {
                final double eyeX = random.nextDouble() * 30 - 15;
                final double eyeY = 60 + random.nextDouble() * 6;
                final double eyeZ = random.nextDouble() * 30 - 15;
                final double x = eyeX + random.nextDouble() * 36 - 18;
                final double y = eyeY + random.nextDouble() * 24 - 12;
                final double z = eyeZ + random.nextDouble() * 36 - 18;
                final double wide = 0.6 + random.nextDouble() * 2.4;
                final double high = 0.6 + random.nextDouble() * 2.4;
                sight.lookFrom(eyeX, eyeY, eyeZ);
                final boolean sees = sight.sees(x, y, z, x + wide, y + high, z + wide);
                assertEquals(everyRay(scene, eyeX, eyeY, eyeZ, x, y, z, x + wide, y + high, z + wide), sees, "from " + eyeX + " " + eyeY + " " + eyeZ + " to " + x + " " + y + " " + z);
                if (sees) {
                    seen++;
                } else {
                    hidden++;
                }
            }
        }
        System.out.println("Seen: " + seen + ", hidden: " + hidden);
        assertTrue(seen > 1000 && hidden > 1000);
    }

    private static boolean everyRay(final Scene scene, final double eyeX, final double eyeY, final double eyeZ, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        final boolean insideX = eyeX >= minX && eyeX <= maxX;
        final boolean insideY = eyeY >= minY && eyeY <= maxY;
        final boolean insideZ = eyeZ >= minZ && eyeZ <= maxZ;
        if (insideX && insideY && insideZ) {
            return true;
        }
        final int alongX = (int) Math.max(1, Math.ceil((maxX - minX - 0.1) / 0.5));
        final int alongY = (int) Math.max(1, Math.ceil((maxY - minY - 0.1) / 0.5));
        final int alongZ = (int) Math.max(1, Math.ceil((maxZ - minZ - 0.1) / 0.5));
        for (int i = 0; i <= alongX; i++) {
            for (int j = 0; j <= alongY; j++) {
                for (int k = 0; k <= alongZ; k++) {
                    final boolean face = !insideX && i == (eyeX < minX ? 0 : alongX) || !insideY && j == (eyeY < minY ? 0 : alongY) || !insideZ && k == (eyeZ < minZ ? 0 : alongZ);
                    if (face && clear(scene, eyeX, eyeY, eyeZ, minX + 0.05 + (maxX - minX - 0.1) * i / alongX, minY + 0.05 + (maxY - minY - 0.1) * j / alongY, minZ + 0.05 + (maxZ - minZ - 0.1) * k / alongZ)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean clear(final Scene scene, final double eyeX, final double eyeY, final double eyeZ, final double toX, final double toY, final double toZ) {
        if (Mth.floor(toX) >> 4 != scene.unloaded && scene.solid.contains(BlockPos.containing(toX, toY, toZ))) {
            return false;
        }
        int x = Mth.floor(eyeX);
        int y = Mth.floor(eyeY);
        int z = Mth.floor(eyeZ);
        boolean out = false;
        for (int left = Math.abs(Mth.floor(toX) - x) + Math.abs(Mth.floor(toY) - y) + Math.abs(Mth.floor(toZ) - z); left > 0; left--) {
            if (x >> 4 == scene.unloaded) {
                return true;
            }
            if (!scene.solid.contains(new BlockPos(x, y, z))) {
                out = true;
            } else if (out) {
                return false;
            }
            final double nextX = toX == eyeX ? Double.MAX_VALUE : ((toX > eyeX ? x + 1 : x) - eyeX) / (toX - eyeX);
            final double nextY = toY == eyeY ? Double.MAX_VALUE : ((toY > eyeY ? y + 1 : y) - eyeY) / (toY - eyeY);
            final double nextZ = toZ == eyeZ ? Double.MAX_VALUE : ((toZ > eyeZ ? z + 1 : z) - eyeZ) / (toZ - eyeZ);
            if (nextX < nextY && nextX < nextZ) {
                x += toX > eyeX ? 1 : -1;
            } else if (nextY < nextZ) {
                y += toY > eyeY ? 1 : -1;
            } else {
                z += toZ > eyeZ ? 1 : -1;
            }
        }
        return true;
    }

    /** Points a tenth of a block apart, and rays walked by hundredths: nearly nothing they see may be said hidden, and nothing they do not see may be said seen. */
    @Test
    public void agreesWithFarMoreRays() {
        final Random random = new Random(42);
        int seen = 0;
        int missed = 0;
        int wrong = 0;
        for (int scenes = 0; scenes < 60; scenes++) {
            final Scene scene = new Scene();
            for (int walls = 0; walls < 14; walls++) {
                final int x = random.nextInt(18) - 9;
                final int z = random.nextInt(18) - 9;
                final boolean along = random.nextBoolean();
                scene.fill(x, 60, z, along ? x + 2 + random.nextInt(7) : x, 62 + random.nextInt(6), along ? z : z + 2 + random.nextInt(7));
            }
            final double eyeX = random.nextDouble() * 16 - 8;
            final double eyeY = 61.6 + random.nextDouble() * 2;
            final double eyeZ = random.nextDouble() * 16 - 8;
            if (scene.solid.contains(BlockPos.containing(eyeX, eyeY, eyeZ))) {
                continue;
            }
            final WallSight sight = scene.from(eyeX, eyeY, eyeZ);
            for (int boxes = 0; boxes < 12; boxes++) {
                final double x = random.nextDouble() * 24 - 12;
                final double y = 60 + random.nextDouble() * 3;
                final double z = random.nextDouble() * 24 - 12;
                final double wide = 0.6 + random.nextDouble() * 2.4;
                final double high = 0.6 + random.nextDouble() * 2.4;
                final double part = seenPart(scene, eyeX, eyeY, eyeZ, x, y, z, x + wide, y + high, z + wide);
                final boolean sees = sight.sees(x, y, z, x + wide, y + high, z + wide);
                if (part > 0.0) {
                    seen++;
                    if (!sees && part > 0.02) {
                        missed++;
                    }
                } else if (sees) {
                    wrong++;
                }
            }
        }
        System.out.println("Boxes seen: " + seen + ", missed though more than 2 % of them shows: " + missed + ", said seen though none of the rays reaches them: " + wrong);
        assertTrue(seen > 150);
        assertTrue(missed * 100 <= seen, missed + " missed out of " + seen);
        assertTrue(wrong * 50 <= seen, wrong + " wrong");
    }

    private static double seenPart(final Scene scene, final double eyeX, final double eyeY, final double eyeZ, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        int points = 0;
        int reached = 0;
        for (double x = minX; x <= maxX; x += 0.15) {
            for (double y = minY; y <= maxY; y += 0.15) {
                for (double z = minZ; z <= maxZ; z += 0.15) {
                    if (x > minX && x + 0.15 <= maxX && y > minY && y + 0.15 <= maxY && z > minZ && z + 0.15 <= maxZ) {
                        continue;
                    }
                    points++;
                    final double length = Math.sqrt((x - eyeX) * (x - eyeX) + (y - eyeY) * (y - eyeY) + (z - eyeZ) * (z - eyeZ));
                    boolean clear = !scene.solid.contains(BlockPos.containing(x, y, z));
                    for (double at = 0.0; at < length && clear; at += 0.02) {
                        final double share = at / length;
                        clear = !scene.solid.contains(new BlockPos(Mth.floor(eyeX + (x - eyeX) * share), Mth.floor(eyeY + (y - eyeY) * share), Mth.floor(eyeZ + (z - eyeZ) * share)));
                    }
                    reached += clear ? 1 : 0;
                }
            }
        }
        return (double) reached / points;
    }
}
