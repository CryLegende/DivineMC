package org.bxteam.divinemc.chunk;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SkyHand - client-paced chunk sending, one per connection.
 *
 * <p>Moonrise sends chunks at {@code player-max-chunk-send-rate} with bursts, whatever the player's line can take: on a slow line a teleport
 * queues hundreds of kilobytes of chunks in front of every other packet (seconds of ping, rubber-banding). The chunks sent to a player are
 * wrapped in small vanilla chunk batches, which the client acknowledges once it has received and handled each, and the chunks in flight
 * (sent, not acknowledged) are kept to what the line delivers within {@code target-delay-ms} of queueing.</p>
 *
 * <p>The window is counted in kilobytes of block data (a void chunk weighs 1, a built one tens), so a window learned on heavy chunks still
 * holds after a stay among light ones. Each acknowledged batch tells what was in flight when it left and how long it took: slower than the
 * lowest round trip plus the target, the window shrinks to what would have met the target; faster while the window was what held chunks back,
 * it may double. A line that never queues never gets a window, so the Moonrise rate limit stays the only limit.</p>
 *
 * <p>Pacing starts with the client's first acknowledgement. Before that, and for a client that never acknowledges, chunks go out as before
 * (batches stop once {@link #CAPACITY} are unanswered). A client that stops acknowledging for {@code stall-timeout-ms} with chunks in flight
 * gets them at the plain rate again until it has acknowledged everything.</p>
 *
 * <p>The acknowledgement handler (main thread) only touches {@link #acks} and {@link #lastAckNanos}; everything else runs in the player's
 * chunk loader tick, on the thread that owns the player.</p>
 */
@NullMarked
public final class ChunkSendPacing {
    private static final Logger LOGGER = LoggerFactory.getLogger("DivineMC Chunk Pacing");
    public static final int CAPACITY = 64;
    private static final int MASK = CAPACITY - 1;
    private static final int BATCH_WEIGHT = 64;
    private static final long MIN_RTT_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long DEBUG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final AtomicInteger acks = new AtomicInteger();
    private volatile long lastAckNanos;

    private final long[] sentAt = new long[CAPACITY];
    private final int[] chunks = new int[CAPACITY];
    private final int[] weight = new int[CAPACITY];
    private final int[] flight = new int[CAPACITY];
    private final boolean[] windowLimited = new boolean[CAPACITY];
    private int head;
    private int size;

    private int inFlightChunks;
    private int inFlightWeight;
    private int openChunks;
    private int openWeight;
    private boolean stoppedByWindow;

    private boolean acking;
    private boolean fallback;
    private long lastProgress;
    private double window = Double.POSITIVE_INFINITY;
    private long minRtt = Long.MAX_VALUE;
    private long lastRtt;
    private long nextDebug;

    /** The client acknowledged the oldest unacknowledged batch. Main thread. */
    public void acknowledged() {
        this.lastAckNanos = System.nanoTime();
        this.acks.incrementAndGet();
    }

    /** Before the send loop of the chunk loader tick: takes in the acknowledgements, checks for a stall. */
    public void startTick(final ServerGamePacketListenerImpl connection) {
        if (this.openChunks > 0) {
            this.finishBatch(connection, false);
        }
        final int received = this.acks.getAndSet(0);
        if (received > 0) {
            this.consume(received, this.lastAckNanos);
        }
        if (!DivineConfig.NetworkCategory.chunkPacingEnabled || !this.acking) {
            return;
        }
        final long now = System.nanoTime();
        if (this.fallback) {
            if (this.size == 0) {
                this.fallback = false;
                this.lastProgress = now;
            }
        } else if (this.size > 0 && now - Math.max(this.lastProgress, this.sentAt[this.head]) > TimeUnit.MILLISECONDS.toNanos(DivineConfig.NetworkCategory.chunkPacingStallTimeoutMs)) {
            this.fallback = true;
            LOGGER.info("{} acknowledged no chunk batch for {} ms with {} chunks in flight: its chunks go out at the normal rate until it catches up",
                connection.player.getScoreboardName(), TimeUnit.NANOSECONDS.toMillis(now - Math.max(this.lastProgress, this.sentAt[this.head])), this.inFlightChunks);
        }
        if (DivineConfig.NetworkCategory.chunkPacingDebug && !this.fallback && this.size > 0 && now - this.nextDebug >= 0) {
            this.nextDebug = now + DEBUG_INTERVAL_NANOS;
            LOGGER.info("{}: window {}, in flight {} KB / {} chunks / {} batches, round trip {} ms (lowest {} ms)",
                connection.player.getScoreboardName(), this.window == Double.POSITIVE_INFINITY ? "unlimited" : Math.round(this.window) + " KB",
                this.inFlightWeight, this.inFlightChunks, this.size, TimeUnit.NANOSECONDS.toMillis(this.lastRtt), TimeUnit.NANOSECONDS.toMillis(this.minRtt));
        }
    }

    /** Whether {@code chunk} may be sent now; puts it in the open batch, or in a new one. */
    public boolean trySend(final ServerGamePacketListenerImpl connection, final LevelChunk chunk) {
        if (!DivineConfig.NetworkCategory.chunkPacingEnabled) {
            return true;
        }
        if (this.acking && !this.fallback) {
            final int chunksInFlight = this.inFlightChunks + this.openChunks;
            if (chunksInFlight >= DivineConfig.NetworkCategory.chunkPacingMaxWindow) {
                return false;
            }
            if (chunksInFlight >= DivineConfig.NetworkCategory.chunkPacingMinWindow && this.inFlightWeight + this.openWeight >= this.window) {
                this.stoppedByWindow = true;
                return false;
            }
        }
        final int chunkWeight = weight(chunk);
        // one batch per tick would be acknowledged only once its last chunk lands: on a slow line the window would empty before
        // the acknowledgement came back, so a tick's chunks go in several small batches
        if (this.openChunks > 0 && this.openWeight + chunkWeight > Math.min(BATCH_WEIGHT, this.window / 4.0)) {
            this.finishBatch(connection, false);
        }
        if (this.openChunks == 0) {
            if (this.size == CAPACITY) {
                return true;
            }
            connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
        }
        this.openChunks++;
        this.openWeight += chunkWeight;
        return true;
    }

    /** After the send loop: closes the tick's last batch. {@code backlogged}: chunks were still waiting to be sent. */
    public void endTick(final ServerGamePacketListenerImpl connection, final boolean backlogged) {
        if (this.openChunks > 0) {
            this.finishBatch(connection, backlogged && this.stoppedByWindow);
        }
        this.stoppedByWindow = false;
    }

    private void finishBatch(final ServerGamePacketListenerImpl connection, final boolean limited) {
        connection.send(new ClientboundChunkBatchFinishedPacket(this.openChunks));
        final int slot = (this.head + this.size) & MASK;
        this.inFlightChunks += this.openChunks;
        this.inFlightWeight += this.openWeight;
        this.sentAt[slot] = System.nanoTime();
        this.chunks[slot] = this.openChunks;
        this.weight[slot] = this.openWeight;
        this.flight[slot] = this.inFlightWeight;
        this.windowLimited[slot] = limited;
        this.size++;
        this.openChunks = 0;
        this.openWeight = 0;
    }

    private void consume(int received, final long ackNanos) {
        this.acking = true;
        this.lastProgress = ackNanos;
        int last = -1;
        while (received-- > 0 && this.size > 0) {
            last = this.head;
            this.inFlightChunks -= this.chunks[last];
            this.inFlightWeight -= this.weight[last];
            this.head = (this.head + 1) & MASK;
            this.size--;
        }
        if (last < 0) {
            return;
        }
        // acknowledgements come in batch order: the time of the last one is exact for the newest batch it covers
        final long rtt = Math.max(MIN_RTT_NANOS, ackNanos - this.sentAt[last]);
        final long targetDelay = TimeUnit.MILLISECONDS.toNanos(DivineConfig.NetworkCategory.chunkPacingTargetDelayMs);
        this.lastRtt = rtt;
        if (rtt < this.minRtt) {
            if (this.minRtt != Long.MAX_VALUE && this.window != Double.POSITIVE_INFINITY) {
                this.window *= (double) (rtt + targetDelay) / (double) (this.minRtt + targetDelay);
            }
            this.minRtt = rtt;
        }
        if (this.fallback) {
            return;
        }
        final long target = this.minRtt + targetDelay;
        final double desired = (double) this.flight[last] * (double) target / (double) rtt;
        if (rtt > target) {
            this.window = Math.max(1.0, Math.min(this.window, desired));
        } else if (this.windowLimited[last]) {
            this.window = Math.max(this.window, Math.min(desired, 2.0 * this.flight[last]));
        }
    }

    /** Kilobytes of packed block data, the bulk of a chunk packet once compressed; at least 1. */
    private static int weight(final LevelChunk chunk) {
        int bits = 0;
        for (final LevelChunkSection section : chunk.getSections()) {
            bits += section.getStates().bitsPerEntry();
        }
        return 1 + (bits >> 1);
    }
}
