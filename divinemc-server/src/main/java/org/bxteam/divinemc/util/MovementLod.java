package org.bxteam.divinemc.util;

import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MoveSimulationType;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;

/**
 * SkyHand: movement level of detail. Players farther than {@code distance} from a mob get one of its movement updates
 * (moves, rotations, head rotation, velocity) out of {@code factor}: a single move carrying every position the mob went
 * through since their previous one, with the head rotation and the velocity only when they changed. Their client
 * replays the same path and lands on the same position as everyone else's. A player who missed updates gets an
 * absolute position sync as soon as he comes near, the mob stops changing, or the mob is no longer eligible (ridden,
 * leashed to a player...). Nearer players get every packet as before.
 * <p>
 * One instance per tracked entity, used only by that entity's tracker update, so it needs no locking.
 */
@NullMarked
public final class MovementLod implements ServerEntity.Synchronizer {
    private static final int MAX_STEPS = 32;
    private static final int MAX_STEP_TICKS = 20;

    private final Entity entity;
    private final Set<ServerPlayerConnection> tracked;
    private final ServerEntity.Synchronizer all;

    private boolean lod;
    private boolean updated;
    private int lastRun;
    private int updates;
    private final List<ServerPlayerConnection> sendTo = new ArrayList<>();
    private final List<ServerPlayerConnection> far = new ArrayList<>();
    private final List<ServerPlayerConnection> nearStale = new ArrayList<>();
    /** Players who missed updates, with the last logged state they have. */
    private final Reference2IntOpenHashMap<ServerPlayerConnection> stale = new Reference2IntOpenHashMap<>();
    /** State 0 is what every up to date player had when one fell behind, then the state after each update since. */
    private final Vec3[] stepPos = new Vec3[MAX_STEPS + 1];
    private final Vec3[] stepVelocity = new Vec3[MAX_STEPS + 1];
    private final byte[] stepHead = new byte[MAX_STEPS + 1];
    private final int[] stepTick = new int[MAX_STEPS + 1];
    private int steps;

    public MovementLod(final Entity entity, final Set<ServerPlayerConnection> tracked, final ServerEntity.Synchronizer all) {
        this.entity = entity;
        this.tracked = tracked;
        this.all = all;
    }

    public static boolean applies(final Entity entity) {
        return DivineConfig.NetworkCategory.movementLodEnabled
            && entity instanceof Mob mob && !(entity instanceof EnderDragon)
            && !entity.isPassenger() && !entity.isVehicle() && !entity.getRequiresPrecisePosition()
            && !(mob.getLeashHolder() instanceof Player)
            && entity.getMoveSimulationType() != MoveSimulationType.SERVER_AND_CLIENT;
    }

    /** Whether one of the players tracking the entity is beyond the distance (checked before creating the state). */
    public static boolean hasFarViewer(final Entity entity, final Set<ServerPlayerConnection> tracked) {
        final double farSq = DivineConfig.NetworkCategory.movementLodDistanceSquared;
        for (final ServerPlayerConnection connection : tracked) {
            if (connection.getPlayer().distanceToSqr(entity) > farSq) {
                return true;
            }
        }
        return false;
    }

    public boolean hasStale() {
        return !this.stale.isEmpty();
    }

    /**
     * Starts a tracker update, given what up to date players have of the mob. Movement packets sent through the returned
     * synchronizer only reach near, up to date players; it is the plain synchronizer when every player is near and up
     * to date.
     */
    public ServerEntity.Synchronizer startRun(final boolean lod, final int tick, final Vec3 position, final Vec3 velocity, final byte headRot) {
        final int previousRun = this.lastRun;
        this.lastRun = tick;
        if (this.stale.isEmpty()) {
            this.steps = 0;
            this.stepPos[0] = position;
            this.stepVelocity[0] = velocity;
            this.stepHead[0] = headRot;
            this.stepTick[0] = Math.max(previousRun, tick - this.entity.getType().updateInterval());
        }

        this.lod = lod;
        this.updated = false;
        this.sendTo.clear();
        this.far.clear();
        this.nearStale.clear();
        final double farSq = DivineConfig.NetworkCategory.movementLodDistanceSquared;
        final double x = this.entity.getX();
        final double y = this.entity.getY();
        final double z = this.entity.getZ();
        for (final ServerPlayerConnection connection : this.tracked) {
            if (lod) {
                final ServerPlayer player = connection.getPlayer();
                final double dx = player.getX() - x;
                final double dy = player.getY() - y;
                final double dz = player.getZ() - z;
                if (dx * dx + dy * dy + dz * dz > farSq) {
                    this.far.add(connection);
                    continue;
                }
            }
            if (this.stale.containsKey(connection)) {
                this.nearStale.add(connection);
            } else {
                this.sendTo.add(connection);
            }
        }
        return this.far.isEmpty() && this.stale.isEmpty() ? this.all : this;
    }

    @Override
    public void sendToTrackingPlayers(final Packet<? super ClientGamePacketListener> packet) {
        this.updated = true;
        for (int i = 0, size = this.sendTo.size(); i < size; i++) {
            this.sendTo.get(i).send(packet);
        }
    }

    @Override
    public void sendToTrackingPlayersAndSelf(final Packet<? super ClientGamePacketListener> packet) {
        this.all.sendToTrackingPlayersAndSelf(packet);
    }

    @Override
    public void sendToTrackingPlayersFiltered(final Packet<? super ClientGamePacketListener> packet, final Predicate<ServerPlayer> predicate) {
        this.all.sendToTrackingPlayersFiltered(packet, predicate);
    }

    /**
     * Ends the tracker update, given what up to date players now have of the mob: far players get the update every
     * {@code factor} updates, players behind are caught up.
     */
    public void endRun(final int tick, final Vec3 position, final Vec3 velocity, final byte headRot, final boolean trackDelta) {
        if (this.updated) {
            this.steps++;
            this.stepPos[this.steps] = position;
            this.stepVelocity[this.steps] = velocity;
            this.stepHead[this.steps] = headRot;
            this.stepTick[this.steps] = tick;
        }
        if (!this.lod || !this.updated || this.steps == MAX_STEPS) {
            this.catchUp(trackDelta);
            return;
        }

        final boolean due = ++this.updates % DivineConfig.NetworkCategory.movementLodFactor == 0;
        Packet<?>[] moves = null;
        for (int i = 0, size = this.far.size(); i < size; i++) {
            final ServerPlayerConnection connection = this.far.get(i);
            final int known = this.stale.containsKey(connection) ? this.stale.getInt(connection) : this.steps - 1;
            if (due) {
                this.stale.removeInt(connection);
                if (moves == null) {
                    moves = new Packet<?>[this.steps];
                }
                if (moves[known] == null) {
                    moves[known] = this.update(known, trackDelta, false);
                }
                connection.send(moves[known]);
            } else {
                this.stale.put(connection, known);
            }
        }

        // players behind who are near again skipped this update's packets: send them where the mob is now
        for (int i = 0, size = this.nearStale.size(); i < size; i++) {
            final ServerPlayerConnection connection = this.nearStale.get(i);
            connection.send(this.update(this.stale.removeInt(connection), trackDelta, true));
        }

        if (!this.stale.isEmpty()) {
            this.stale.keySet().removeIf(connection -> !this.tracked.contains(connection));
        }
    }

    /**
     * The entity teleported: the tracker sends every viewer an absolute position, so players behind are first brought to
     * the newest logged state (head rotation and velocity included), then nobody is behind any more.
     */
    public void onTeleport(final boolean trackDelta) {
        this.catchUp(trackDelta);
    }

    private void catchUp(final boolean trackDelta) {
        if (this.stale.isEmpty()) {
            return;
        }
        final Packet<?>[] syncs = new Packet<?>[this.steps];
        for (final ObjectIterator<Reference2IntMap.Entry<ServerPlayerConnection>> it = this.stale.reference2IntEntrySet().fastIterator(); it.hasNext(); ) {
            final Reference2IntMap.Entry<ServerPlayerConnection> entry = it.next();
            final int known = entry.getIntValue();
            if (known >= this.steps || !this.tracked.contains(entry.getKey())) {
                continue;
            }
            if (syncs[known] == null) {
                syncs[known] = this.update(known, trackDelta, true);
            }
            entry.getKey().send(syncs[known]);
        }
        this.stale.clear();
    }

    /**
     * Brings a player who has state {@code known} to the newest one: one move along the logged positions (an absolute
     * position sync when asked, or when a step is too long for a relative move), then the head rotation and the
     * velocity if they changed.
     */
    private Packet<?> update(final int known, final boolean trackDelta, final boolean absolute) {
        final PositionPath positions;
        if (this.steps - known == 1) {
            positions = PositionPath.of(this.stepPos[this.steps]);
        } else {
            final List<PositionStep> path = new ArrayList<>(this.steps - known);
            for (int i = known + 1; i <= this.steps; i++) {
                path.add(new PositionStep(this.stepPos[i], Math.clamp(this.stepTick[i] - this.stepTick[i - 1], 1, MAX_STEP_TICKS)));
            }
            positions = PositionPath.stepped(path, false);
        }

        Packet<? super ClientGamePacketListener> move = null;
        if (!absolute) {
            final VecDeltaCodec codec = new VecDeltaCodec();
            codec.setBase(this.stepPos[known]);
            final VecDelta delta = codec.tryEncode(positions);
            if (delta != null) {
                move = new ClientboundMoveEntityPacket.PosRot(this.entity.getId(), delta, Mth.packDegrees(this.entity.getYRot()),
                    Mth.packDegrees(this.entity.getXRot()), this.entity.onGround());
            }
        }
        if (move == null) {
            move = ClientboundEntityPositionSyncPacket.of(this.entity, positions);
        }

        final boolean head = this.stepHead[this.steps] != this.stepHead[known];
        final boolean velocity = trackDelta && !this.stepVelocity[this.steps].equals(this.stepVelocity[known]);
        if (!head && !velocity) {
            return move;
        }
        final List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>(3);
        packets.add(move);
        if (head) {
            packets.add(new ClientboundRotateHeadPacket(this.entity, this.stepHead[this.steps]));
        }
        if (velocity) {
            packets.add(new ClientboundSetEntityMotionPacket(this.entity.getId(), this.stepVelocity[this.steps]));
        }
        return new ClientboundBundlePacket(packets);
    }
}
