package org.bxteam.divinemc.chunk;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SkyHand: fewer updates of the chunks a player sees from far away or does not see at all. A client rebuilds the mesh of
 * a section and of its neighbours for each block or light packet about it, and a machine sends some every tick.
 * <ul>
 * <li>Border chunks: the outermost ring a player was sent is never drawn (a client only draws a chunk whose neighbours
 * it has), and it is also the only one whose light the server sends. Its changes wait up to {@code border-interval}
 * ticks.</li>
 * <li>Far chunks, drawn but farther than {@code distance}: their block changes wait up to {@code interval} ticks.</li>
 * </ul>
 * The first change of a calm chunk leaves at once; the next ones within the interval leave together, each block once with
 * its state at that time. A player with changes waiting gets them on the tick he comes near, before anything else can
 * use these blocks. Below {@link #MIN_BLOCK_DISTANCE} blocks a client also plays the pistons it is told about (up to 64
 * blocks away, 12 blocks pushed) and needs every block change on time, so only light may wait there.
 * <p>
 * One instance per chunk holder that needs it, only used where the level broadcasts its changed chunks.
 */
@NullMarked
public final class FarChunkUpdates {
    public static final int MIN_BLOCK_DISTANCE = 80;
    /** A chunk this close to the player's own is only a border while its neighbours are still being sent. */
    private static final int NEVER_BORDER_RADIUS = 2;

    private final ChunkHolder holder;
    private final Group far = new Group(false);
    private final Group border = new Group(true);
    private final List<ServerPlayer> blockPlayers = new ArrayList<>();
    private final List<ServerPlayer> lightPlayers = new ArrayList<>();
    private final List<ServerPlayer> farViewers = new ArrayList<>();
    private final List<ServerPlayer> borderViewers = new ArrayList<>();
    private final List<ServerPlayer> borderFarViewers = new ArrayList<>();

    public FarChunkUpdates(final ChunkHolder holder) {
        this.holder = holder;
    }

    /** Whether one of the players who have the chunk may have to wait for its changes (checked before creating an instance). */
    public static boolean appliesTo(final @Nullable ServerPlayer[] players, final int count, final ChunkPos pos) {
        for (int i = 0; i < count; i++) {
            final ServerPlayer player = players[i];
            if (player != null && chunkDistance(player, pos) > NEVER_BORDER_RADIUS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Sorts the players who have the chunk between those who get this tick's changes now ({@link #blockPlayers()},
     * {@link #lightPlayers()}) and those who wait.
     *
     * @return whether some changes are now waiting
     */
    public boolean split(final @Nullable ServerPlayer[] players, final int count, final ServerLevel level, final @Nullable ShortSet[] blocks, final boolean blocksChanged, final BitSet sky, final BitSet block) {
        this.forgetReceivers();
        final ChunkPos pos = this.holder.getPos();
        final boolean lightChanged = !sky.isEmpty() || !block.isEmpty();
        for (int i = 0; i < count; i++) {
            final ServerPlayer player = players[i];
            if (player == null) {
                continue;
            }
            final boolean close = chunkDistance(player, pos) <= NEVER_BORDER_RADIUS;
            final boolean onBorder = (!close || lightChanged) && isBorder(level, player, pos);
            if (close) {
                this.blockPlayers.add(player);
                if (onBorder) {
                    this.lightPlayers.add(player);
                }
            } else if (!isFar(player, pos)) {
                this.blockPlayers.add(player);
                if (onBorder) {
                    this.borderViewers.add(player);
                }
            } else if (onBorder) {
                this.borderViewers.add(player);
                this.borderFarViewers.add(player);
            } else {
                this.farViewers.add(player);
            }
        }

        final int now = MinecraftServer.currentTick;
        if (blocksChanged && !this.farViewers.isEmpty()) {
            if (this.far.isCalm(now)) {
                this.far.lastSent = now;
                this.blockPlayers.addAll(this.farViewers);
            } else {
                this.far.addBlocks(blocks, this.farViewers);
            }
        }
        final boolean borderBlocks = blocksChanged && !this.borderFarViewers.isEmpty();
        final boolean borderLight = lightChanged && !this.borderViewers.isEmpty();
        if (borderBlocks || borderLight) {
            if (this.border.isCalm(now)) {
                this.border.lastSent = now;
                this.blockPlayers.addAll(this.borderFarViewers);
                this.lightPlayers.addAll(this.borderViewers);
            } else {
                if (borderBlocks) {
                    this.border.addBlocks(blocks, this.borderFarViewers);
                }
                if (borderLight) {
                    this.border.addLight(sky, block, this.borderViewers);
                }
            }
        }
        return this.far.waiting || this.border.waiting;
    }

    /** Once this tick's changes are sent: a chunk that stays loaded and calm must not keep its last viewers in memory. */
    public void forgetReceivers() {
        this.blockPlayers.clear();
        this.lightPlayers.clear();
        this.farViewers.clear();
        this.borderViewers.clear();
        this.borderFarViewers.clear();
    }

    public List<ServerPlayer> blockPlayers() {
        return this.blockPlayers;
    }

    public List<ServerPlayer> lightPlayers() {
        return this.lightPlayers;
    }

    /**
     * Sends the waiting changes that are due, or that one of their players can no longer wait for.
     *
     * @return whether nothing is waiting any more
     */
    public boolean flush(final ServerLevel level) {
        final int now = MinecraftServer.currentTick;
        final boolean farDone = this.far.flush(level, now);
        final boolean borderDone = this.border.flush(level, now);
        return farDone && borderDone;
    }

    private static int chunkDistance(final ServerPlayer player, final ChunkPos pos) {
        return Math.max(Math.abs((player.getBlockX() >> 4) - pos.x()), Math.abs((player.getBlockZ() >> 4) - pos.z()));
    }

    /** Horizontal distance from the player to the nearest edge of the chunk. */
    private static boolean isFar(final ServerPlayer player, final ChunkPos pos) {
        final double dx = Math.max(Math.max(pos.getMinBlockX() - player.getX(), player.getX() - (pos.getMinBlockX() + 16)), 0.0D);
        final double dz = Math.max(Math.max(pos.getMinBlockZ() - player.getZ(), player.getZ() - (pos.getMinBlockZ() + 16)), 0.0D);
        return dx * dx + dz * dz >= DivineConfig.NetworkCategory.farChunkUpdatesDistanceSquared;
    }

    private static boolean isBorder(final ServerLevel level, final ServerPlayer player, final ChunkPos pos) {
        return ((ChunkSystemServerLevel) level).moonrise$getPlayerChunkLoader().isChunkSentBorderOnly(player, pos.x(), pos.z());
    }

    private final class Group {
        private final boolean onBorder;
        private final ReferenceOpenHashSet<ServerPlayer> blockPlayers = new ReferenceOpenHashSet<>();
        private final ReferenceOpenHashSet<ServerPlayer> lightPlayers = new ReferenceOpenHashSet<>();
        private @Nullable ShortSet @Nullable [] blocks;
        private final BitSet sky = new BitSet();
        private final BitSet block = new BitSet();
        private boolean waiting;
        private int lastSent = Integer.MIN_VALUE / 2;

        private Group(final boolean onBorder) {
            this.onBorder = onBorder;
        }

        private int interval() {
            return this.onBorder ? DivineConfig.NetworkCategory.farChunkUpdatesBorderInterval : DivineConfig.NetworkCategory.farChunkUpdatesInterval;
        }

        private boolean isCalm(final int now) {
            return !this.waiting && now - this.lastSent >= this.interval();
        }

        private void addBlocks(final @Nullable ShortSet[] changed, final List<ServerPlayer> viewers) {
            if (this.blocks == null) {
                this.blocks = new ShortSet[changed.length];
            }
            for (int i = 0; i < changed.length; i++) {
                final ShortSet section = changed[i];
                if (section == null) {
                    continue;
                }
                final ShortSet waitingSection = this.blocks[i];
                if (waitingSection == null) {
                    this.blocks[i] = new ShortOpenHashSet(section);
                } else {
                    waitingSection.addAll(section);
                }
            }
            this.blockPlayers.addAll(viewers);
            this.waiting = true;
        }

        private void addLight(final BitSet changedSky, final BitSet changedBlock, final List<ServerPlayer> viewers) {
            this.sky.or(changedSky);
            this.block.or(changedBlock);
            this.lightPlayers.addAll(viewers);
            this.waiting = true;
        }

        /** A far player who came near, or a player for whom a border chunk is no longer one, needs the changes now. */
        private boolean isNeededNow(final ServerLevel level) {
            return this.isNeededNow(level, this.blockPlayers, true) || this.isNeededNow(level, this.lightPlayers, false);
        }

        private boolean isNeededNow(final ServerLevel level, final ReferenceOpenHashSet<ServerPlayer> players, final boolean blocks) {
            final ChunkPos pos = FarChunkUpdates.this.holder.getPos();
            for (final ServerPlayer player : players) {
                if (!FarChunkUpdates.this.holder.moonrise$hasChunkBeenSent(player)) {
                    continue;
                }
                if (blocks && !isFar(player, pos) || this.onBorder && !isBorder(level, player, pos)) {
                    return true;
                }
            }
            return false;
        }

        private boolean flush(final ServerLevel level, final int now) {
            if (!this.waiting) {
                return true;
            }
            if (DivineConfig.NetworkCategory.farChunkUpdatesEnabled && now - this.lastSent < this.interval() && !this.isNeededNow(level)) {
                return false;
            }

            final List<ServerPlayer> blockReceivers = this.stillHaveTheChunk(this.blockPlayers);
            final List<ServerPlayer> lightReceivers = this.stillHaveTheChunk(this.lightPlayers);
            if (!blockReceivers.isEmpty() || !lightReceivers.isEmpty()) {
                final LevelChunk chunk = FarChunkUpdates.this.holder.getChunkToSend();
                if (chunk == null) {
                    return false;
                }
                if (!lightReceivers.isEmpty()) {
                    broadcast(lightReceivers, new ClientboundLightUpdatePacket(chunk.getPos(), level.getLightEngine(), this.sky, this.block));
                }
                if (!blockReceivers.isEmpty() && this.blocks != null) {
                    this.sendBlocks(level, chunk, this.blocks, blockReceivers);
                }
            }

            this.blockPlayers.clear();
            this.lightPlayers.clear();
            this.blocks = null;
            this.sky.clear();
            this.block.clear();
            this.waiting = false;
            this.lastSent = now;
            return true;
        }

        private List<ServerPlayer> stillHaveTheChunk(final ReferenceOpenHashSet<ServerPlayer> players) {
            final List<ServerPlayer> receivers = new ArrayList<>(players.size());
            for (final ServerPlayer player : players) {
                if (FarChunkUpdates.this.holder.moonrise$hasChunkBeenSent(player)) {
                    receivers.add(player);
                }
            }
            return receivers;
        }

        /** Same packets as {@link ChunkHolder#broadcastChanges(LevelChunk)}, which also sends the light first. */
        private void sendBlocks(final ServerLevel level, final LevelChunk chunk, final @Nullable ShortSet[] blocks, final List<ServerPlayer> receivers) {
            for (int i = 0; i < blocks.length; i++) {
                final ShortSet changed = blocks[i];
                if (changed == null) {
                    continue;
                }
                final SectionPos section = SectionPos.of(chunk.getPos(), level.getSectionYFromSectionIndex(i));
                if (changed.size() == 1) {
                    final BlockPos pos = section.relativeToBlockPos(changed.iterator().nextShort());
                    final BlockState state = level.getBlockState(pos);
                    broadcast(receivers, new ClientboundBlockUpdatePacket(pos, state));
                    FarChunkUpdates.this.holder.broadcastBlockEntityIfNeeded(receivers, level, pos, state);
                } else {
                    final ClientboundSectionBlocksUpdatePacket packet = new ClientboundSectionBlocksUpdatePacket(section, changed, chunk.getSection(i));
                    broadcast(receivers, packet);
                    packet.runUpdates((pos, state) -> FarChunkUpdates.this.holder.broadcastBlockEntityIfNeeded(receivers, level, pos, state));
                }
            }
        }
    }

    private static void broadcast(final List<ServerPlayer> players, final Packet<?> packet) {
        for (final ServerPlayer player : players) {
            player.connection.send(packet);
        }
    }
}
