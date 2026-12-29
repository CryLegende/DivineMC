package org.bxteam.divinemc.culling;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.plugin.Plugin;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.Nullable;

/**
 * What walls hide from a player. A pass runs periodically on the shared culling pool (never concurrently with itself - scheduled with fixed
 * delay): it looks for every entity around him, and for the boxes plugins gave ({@link WatchedBoxes}), and publishes the set of hidden entity
 * ids. The entity tracker reads that set from {@code ChunkMap.TrackedEntity#wantsToSee} and untracks hidden entities.
 *
 * <p>He is looked from more than one place, see {@link Viewpoints}: what stands behind a corner is sent before he turns it.
 *
 * <p>Failure direction is always "visible": tracing errors, unloaded chunks and disabled states publish nothing, so the worst case is
 * vanilla behavior.
 */
public final class PlayerCullTracker implements Runnable {
    private static final IntOpenHashSet EMPTY = new IntOpenHashSet();
    private static final long FULL_PASS_INTERVAL_MS = 2500L;
    private static final double CAMERA_DISTANCE = 4.0;
    /** Past this many blocks a thing is looked for every other pass, past twice as many every fourth: what comes into view there is small. */
    private static final double FAR = 48.0;
    /** Around these distances, what was looked for less often a moment ago may be looked for more often now: it is looked for from all that changed since. */
    private static final double FAR_EDGE = 2.0;
    private static final int BEDROCK_PING_MS = 120;
    /** Degrees: a camera that turns less is where it was. */
    private static final float CAMERA_TURN = 10.0F;

    private final ServerPlayer player;
    private final WallSight sight = new WallSight();
    private final WallSight.Blocks blocks = this::solid;
    private final List<WatchedBoxes> watched = new CopyOnWriteArrayList<>();

    // Worker-thread-only state
    private final Viewpoints viewpoints = new Viewpoints(this.sight);
    /** entity id -> epoch millis until which the entity is pinned visible (flicker hysteresis). */
    private final Int2LongOpenHashMap visibleUntil = new Int2LongOpenHashMap();
    /** Hidden entity id -> where it was: while neither it nor the views move, it stays hidden without being looked for. */
    private Int2LongOpenHashMap hiddenAt = new Int2LongOpenHashMap();
    private Int2LongOpenHashMap hiddenAtBefore = new Int2LongOpenHashMap();
    private long lastFullPass;
    private @Nullable ServerLevel wallsLevel;
    private int pass;
    /** For what is at less than {@link #FAR}, then twice that, then further: the first of the views that changed since it was looked for. */
    private final int[] first = new int[3];
    /** The same for each of the last passes, as many as the furthest waits. */
    private final int[] firstOfPass = new int[4];

    // Published state, read from tick/scan/region threads
    private volatile IntOpenHashSet culled = EMPTY;
    private volatile long culledVersion;
    private volatile long seenCulledVersion;
    private volatile Vec3 lastCameraPos = Vec3.ZERO;
    private volatile @Nullable ServerLevel lastLevel;
    private volatile boolean blocksChanged = true;

    volatile ScheduledFuture<?> future;

    PlayerCullTracker(final ServerPlayer player) {
        this.player = player;
    }

    public boolean isCulled(final int entityId) {
        return this.culled.contains(entityId);
    }

    boolean pollCulledChanged() {
        final long version = this.culledVersion;
        if (version == this.seenCulledVersion) {
            return false;
        }
        this.seenCulledVersion = version;
        return true;
    }

    private void publish(final IntOpenHashSet newCulled) {
        if (!this.culled.equals(newCulled)) {
            this.culled = newCulled;
            ++this.culledVersion;
        }
    }

    /** The boxes a plugin watches for this player. */
    synchronized WatchedBoxes watchedBy(final Plugin plugin) {
        for (final WatchedBoxes boxes : this.watched) {
            if (boxes.plugin == plugin) {
                return boxes;
            }
        }
        final WatchedBoxes boxes = new WatchedBoxes(plugin);
        this.watched.add(boxes);
        return boxes;
    }

    void notifyBlockChange(final net.minecraft.world.level.Level level, final BlockPos pos, final int traceDistance) {
        if (this.blocksChanged || this.lastLevel != level) {
            return;
        }
        final Vec3 cam = this.lastCameraPos;
        if (Math.abs(pos.getX() - cam.x) <= traceDistance
            && Math.abs(pos.getY() - cam.y) <= traceDistance
            && Math.abs(pos.getZ() - cam.z) <= traceDistance) {
            this.blocksChanged = true;
        }
    }

    void notifyBlocksChange(final net.minecraft.world.level.Level level, final BoundingBox box, final int traceDistance) {
        if (this.blocksChanged || this.lastLevel != level) {
            return;
        }
        final Vec3 cam = this.lastCameraPos;
        if (cam.x + traceDistance >= box.minX() && cam.x - traceDistance <= box.maxX()
            && cam.y + traceDistance >= box.minY() && cam.y - traceDistance <= box.maxY()
            && cam.z + traceDistance >= box.minZ() && cam.z - traceDistance <= box.maxZ()) {
            this.blocksChanged = true;
        }
    }

    @Override
    public void run() {
        try {
            if (!DivineConfig.NetworkCategory.raytraceCullingEnabled || this.player.hasDisconnected()) {
                EntityCullingManager.unregister(this.player, this);
                this.release();
                return;
            }
            // dead, he comes back as the same player: plugins keep what they were given for him
            if (this.player.isRemoved() || this.player.isSpectator()) {
                this.release();
                return;
            }
            this.runPass();
        } catch (Throwable throwable) {
            this.release();
            EntityCullingManager.failed("Entity culling pass failed for " + this.player.getScoreboardName(), throwable);
        }
    }

    /** Hides nothing. */
    private void release() {
        this.publish(EMPTY);
        this.visibleUntil.clear();
        this.hiddenAt.clear();
        this.viewpoints.restart();
        this.lastLevel = null;
        this.watched.removeIf(boxes -> !boxes.plugin.isEnabled());
        for (final WatchedBoxes boxes : this.watched) {
            boxes.release();
        }
    }

    private void runPass() {
        final ServerLevel level = this.player.level();
        final Vec3 eye = this.player.getEyePosition();
        final long now = System.currentTimeMillis();

        boolean lookAgain = now - this.lastFullPass >= FULL_PASS_INTERVAL_MS;
        if (level != this.lastLevel) {
            this.lastLevel = level;
            this.visibleUntil.clear();
            this.hiddenAt.clear();
            this.viewpoints.restart();
        }
        this.lastCameraPos = eye;
        if (this.blocksChanged) {
            // before the blocks are read: one that changes from now on asks for another pass
            this.blocksChanged = false;
            lookAgain = true;
        }
        this.sight.open(this.blocks, !lookAgain && level == this.wallsLevel);
        this.wallsLevel = level;
        this.viewpoints.place(eye, now, DivineConfig.NetworkCategory.raytraceCullingFollowPing ? this.ping() : -1,
            DivineConfig.NetworkCategory.raytraceCullingThirdPerson ? Vec3.directionFromRotation(
                Math.round(this.player.getXRot() / CAMERA_TURN) * CAMERA_TURN, Math.round(this.player.getYRot() / CAMERA_TURN) * CAMERA_TURN) : null,
            CAMERA_DISTANCE * this.player.getScale(), lookAgain);
        final int firstNew = this.viewpoints.firstNew();
        if (firstNew == 0) {
            this.lastFullPass = now;
        }
        this.pass++;
        this.firstOfPass[this.pass & 3] = firstNew;
        for (int far = 0; far < this.first.length; far++) {
            // since the pass it was looked for in: this one alone, the last two, or the last four
            this.first[far] = firstNew;
            for (int ago = 1; ago < 1 << far; ago++) {
                this.first[far] = Math.min(this.first[far], this.firstOfPass[this.pass - ago & 3]);
            }
        }

        final int traceDistance = DivineConfig.NetworkCategory.raytraceCullingMaxTraceDistance;
        final double traceDistanceSqr = (double) traceDistance * traceDistance;
        final double forceVisibleRadius = DivineConfig.NetworkCategory.raytraceCullingForceVisibleRadius;
        final double forceVisibleRadiusSqr = forceVisibleRadius * forceVisibleRadius;
        final long visibilityTimeoutMs = DivineConfig.NetworkCategory.raytraceCullingVisibilityTimeoutMs;

        final double expansion = DivineConfig.NetworkCategory.raytraceCullingAabbExpansion;
        final double delay = Viewpoints.delay(this.ping());
        this.lookForEntities(level, eye, now, traceDistance, traceDistanceSqr, forceVisibleRadiusSqr, visibilityTimeoutMs);
        for (final WatchedBoxes boxes : this.watched) {
            if (!boxes.plugin.isEnabled()) {
                this.watched.remove(boxes);
                continue;
            }
            for (final WatchedBoxes.Box box : boxes.all()) {
                if (box.seenUntil > now) {
                    continue;
                }
                final double fromLast = box.distanceSqr(eye.x, eye.y, eye.z);
                final int first = this.firstFor(fromLast);
                if (box.looked && first < 0) {
                    continue;
                }
                final boolean samePlace = box.place(now, delay);
                final double distanceSqr = box.distanceSqr(eye.x, eye.y, eye.z);
                final double around = expansion + box.ahead;
                final boolean seen = distanceSqr < forceVisibleRadiusSqr || distanceSqr > traceDistanceSqr || box.isTooLarge()
                    || box.entity != null && (box.entity.isRemoved() || !box.entity.visibleByDefault || box.entity.level() != level)
                    || this.viewpoints.sees(box.x + box.minX - around, box.y + box.minY - around, box.z + box.minZ - around, box.x + box.maxX + around, box.y + box.maxY + around, box.z + box.maxZ + around,
                        box.hidden && samePlace ? first : 0);
                box.looked = true;
                if (seen) {
                    box.seenUntil = now + visibilityTimeoutMs;
                }
                boxes.found(box, !seen);
            }
        }
    }

    private void lookForEntities(final ServerLevel level, final Vec3 eye, final long now, final int traceDistance, final double traceDistanceSqr,
                                 final double forceVisibleRadiusSqr, final long visibilityTimeoutMs) {
        final Int2LongOpenHashMap before = this.hiddenAt;
        final Int2LongOpenHashMap hidden = this.hiddenAtBefore;
        hidden.clear();

        // Only the chunks he is sent, within the trace distance: walking every entity of the world for each player and each pass
        // cost more than the raytraces themselves on a world with tens of thousands of entities.
        final ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup lookup = level.moonrise$getEntityLookup();
        final int sent = Math.min(traceDistance, (ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader.getAPISendViewDistance(this.player) + 1) * 16);
        final int minChunkX = Mth.floor(eye.x - sent) >> 4;
        final int maxChunkX = Mth.floor(eye.x + sent) >> 4;
        final int minChunkZ = Mth.floor(eye.z - sent) >> 4;
        final int maxChunkZ = Mth.floor(eye.z + sent) >> 4;
        for (int chunkX = minChunkX; chunkX <= maxChunkX; ++chunkX) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; ++chunkZ) {
                final ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices slices = lookup.getChunk(chunkX, chunkZ);
                if (slices == null) {
                    continue;
                }
                final ca.spottedleaf.moonrise.common.list.EntityList entities = slices.skyhand$getEntityList();
                final Entity[] raw = entities.getRawData();
                for (int i = 0, len = Math.min(raw.length, entities.size()); i < len; ++i) {
                    final Entity entity = raw[i];
                    if (entity == null || entity == this.player) {
                        continue;
                    }

                    try {
                        this.lookFor(entity, eye, now, traceDistanceSqr, forceVisibleRadiusSqr, visibilityTimeoutMs, before, hidden);
                    } catch (final RuntimeException failure) {
                        // read while its own thread changes it: it is seen, and the others are still looked for
                        this.visibleUntil.put(entity.getId(), now + visibilityTimeoutMs);
                        EntityCullingManager.failed("Entity culling could not look for " + entity.getType(), failure);
                    }
                }
            }
        }

        this.hiddenAt = hidden;
        this.hiddenAtBefore = before;
        this.publish(hidden.isEmpty() ? EMPTY : new IntOpenHashSet(hidden.keySet()));

        for (final var iterator = this.visibleUntil.int2LongEntrySet().fastIterator(); iterator.hasNext(); ) {
            if (iterator.next().getLongValue() <= now) {
                iterator.remove();
            }
        }
    }

    /** In milliseconds. The one known of a Bedrock player is that of the proxy that speaks for him, next door: he is taken to be further. */
    private int ping() {
        return Math.max(this.player.getUUID().getMostSignificantBits() == 0L ? BEDROCK_PING_MS : 0, this.player.connection.latency());
    }

    /** The first of the views from which what is hidden this far is to be looked for in this pass, -1 when it is not its turn. */
    private int firstFor(final double distanceSqr) {
        final double distance = Math.sqrt(distanceSqr);
        final int far = distance < FAR ? 0 : distance < 2.0 * FAR ? 1 : 2;
        if ((this.pass & (1 << far) - 1) != 0) {
            return -1;
        }
        return this.first[Math.abs(distance - FAR) < FAR_EDGE || Math.abs(distance - 2.0 * FAR) < FAR_EDGE ? 2 : far];
    }

    private void lookFor(final Entity entity, final Vec3 eye, final long now, final double traceDistanceSqr, final double forceVisibleRadiusSqr,
                         final long visibilityTimeoutMs, final Int2LongOpenHashMap before, final Int2LongOpenHashMap hidden) {
        final double distanceSqr = entity.distanceToSqr(eye.x, eye.y, eye.z);
        // what rides another is looked for with it: a stack is hidden whole, or not at all
        if (distanceSqr < forceVisibleRadiusSqr || distanceSqr > traceDistanceSqr || entity.isPassenger() || isStackAlwaysVisible(entity)) {
            return;
        }

        final int id = entity.getId();
        if (this.visibleUntil.get(id) > now) {
            return; // recently proven visible - pinned to avoid track/untrack flicker
        }

        final long hiddenAt = before.get(id);
        final int first = this.firstFor(distanceSqr);
        if (first < 0) {
            if (hiddenAt != 0L) {
                hide(entity, hiddenAt, hidden);
            }
            return;
        }

        final AABB box = DrawnBox.of(entity);
        final int boundingBoxLimit = DivineConfig.NetworkCategory.raytraceCullingBoundingBoxLimit;
        if (box == null || box.getXsize() > boundingBoxLimit || box.getYsize() > boundingBoxLimit || box.getZsize() > boundingBoxLimit) {
            return;
        }

        final double expansion = DivineConfig.NetworkCategory.raytraceCullingAabbExpansion;
        final long place = place(box);
        if (this.viewpoints.sees(box.minX - expansion, box.minY - expansion, box.minZ - expansion, box.maxX + expansion, box.maxY + expansion, box.maxZ + expansion,
            hiddenAt == place ? first : 0)) {
            this.visibleUntil.put(id, now + visibilityTimeoutMs);
        } else {
            hide(entity, place, hidden);
        }
    }

    /** Hides an entity with all that rides it. */
    private static void hide(final Entity entity, final long place, final Int2LongOpenHashMap hidden) {
        hidden.put(entity.getId(), place);
        for (final Entity passenger : entity.getPassengers()) {
            hide(passenger, place, hidden);
        }
    }

    /** Where a box is, never 0: what a map answers for an entity it does not have. */
    private static long place(final AABB box) {
        final long place = (Double.doubleToLongBits(box.minX) * 31 + Double.doubleToLongBits(box.minY)) * 31 + Double.doubleToLongBits(box.minZ) + Double.doubleToLongBits(box.maxY);
        return place == 0L ? 1L : place;
    }

    /** Runs on a culling worker thread: the chunk lookup is safe off the tick threads. */
    private long @Nullable [] solid(final int sectionX, final int sectionY, final int sectionZ) {
        final ServerLevel level = this.lastLevel;
        final LevelChunk chunk = level == null ? null : level.chunkSource.getChunkAtIfLoadedImmediately(sectionX, sectionZ);
        if (chunk == null) {
            return null;
        }
        final LevelChunkSection[] sections = chunk.getSections();
        final int index = sectionY - level.getMinSectionY();
        return index < 0 || index >= sections.length ? LevelChunkSection.SKYHAND$NOTHING_SOLID : sections[index].skyhand$solid();
    }

    private static boolean isStackAlwaysVisible(final Entity entity) {
        if (isAlwaysVisible(entity)) {
            return true;
        }
        for (final Entity passenger : entity.getPassengers()) {
            if (isStackAlwaysVisible(passenger)) {
                return true;
            }
        }
        return false;
    }

    /** What is made to be seen through walls, or cannot be hidden in time. */
    private static boolean isAlwaysVisible(final Entity entity) {
        // what a plugin shows to whom it chooses may well be where he looks from elsewhere
        if (entity.isRemoved() || !entity.visibleByDefault || entity.getType().raytraceCullingSkip) {
            return true;
        }
        if (entity instanceof Player) {
            // Spectators are already invisible to survival players
            return !DivineConfig.NetworkCategory.raytraceCullingCullPlayers || entity.isSpectator() || entity.isCustomNameVisible() || entity.isCurrentlyGlowing();
        }
        if (entity.isCurrentlyGlowing()) {
            return true; // rendered through walls on the client
        }
        if (entity instanceof final Display.TextDisplay text && (text.getFlags() & Display.TextDisplay.FLAG_SEE_THROUGH) != 0) {
            return true;
        }
        if (entity.isCustomNameVisible() && !DivineConfig.NetworkCategory.raytraceCullingCullNamed) {
            return true; // its name shows through walls on the client
        }
        // Projectiles and rod lines move too fast for a late re-track; a lightning bolt and the beam of an end crystal are drawn far
        // outside the entity's box; a boss is to be known of
        if (entity instanceof Projectile || entity instanceof LightningBolt || entity instanceof final EndCrystal crystal && crystal.getBeamTarget() != null
            || entity instanceof EnderDragon || entity instanceof WitherBoss) {
            return true;
        }
        // The knot of a leash: the animals tied to it may be seen, their rope is drawn from it. One that a player holds is drawn to him
        if (entity instanceof LeashFenceKnotEntity || DrawnBox.leashHolder(entity) instanceof Player) {
            return true;
        }
        return DivineConfig.NetworkCategory.raytraceCullingSkipMarkerArmorStands && entity instanceof ArmorStand && entity.isInvisible();
    }
}
