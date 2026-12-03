package org.bxteam.divinemc.util;

import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoEventLoop;
import io.netty.channel.IoEventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SingleThreadIoEventLoop;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * SkyHand: a packet written without a flush does not wake its Netty thread.
 * <p>
 * During a tick flushing is suspended, so every packet a tick thread sends is queued on the connection's event loop as
 * its own write task, and Netty wakes the event loop thread for each one when it is waiting (a system call writing its
 * eventfd): in a crowd that is one system call per packet and per player watching. While enabled, such a write task is
 * queued without waking the thread. The thread runs it as soon as it wakes for anything else: the player's own packets,
 * or the flush queued after it at the end of the tick, which wakes it as before; nothing reaches the player later than
 * that flush, as before. The task still goes through the channel's event loop, so an event loop proxy (ProtocolLib) sees
 * every packet as it did; a task the proxy queues itself before handing over ours (a listener sending another packet)
 * wakes its loop as usual.
 */
@NullMarked
public final class LazyWakeups {
    private static final ThreadLocal<Deferral> DEFERRAL = ThreadLocal.withInitial(Deferral::new);
    private static final List<Loop> LOOPS = new CopyOnWriteArrayList<>();

    private LazyWakeups() {
    }

    /** An event loop group whose loops can queue a task without waking up; they behave as Netty's otherwise. */
    public static EventLoopGroup newGroup(final ThreadFactory threadFactory, final IoHandlerFactory ioHandlerFactory) {
        return new Group(threadFactory, ioHandlerFactory);
    }

    /** Queues a write task on the channel's event loop (or its proxy) without waking the loop thread. */
    public static void execute(final EventLoop eventLoop, final Runnable task) {
        final Deferral deferral = DEFERRAL.get();
        final boolean outerActive = deferral.active;
        final @Nullable Loop outerLast = deferral.last;
        deferral.active = true;
        deferral.last = null;
        try {
            eventLoop.execute(task);
        } finally {
            deferral.active = outerActive;
            deferral.last = outerLast;
        }
    }

    /** Wakes the loops still holding a task queued without a wake-up; called once a tick, after the flushes. */
    public static void wakeDeferred() {
        for (final Loop loop : LOOPS) {
            loop.wakeIfDeferred();
        }
    }

    private static final class Deferral {
        private boolean active;
        private @Nullable Loop last;
    }

    private static final class Group extends MultiThreadIoEventLoopGroup {
        private Group(final ThreadFactory threadFactory, final IoHandlerFactory ioHandlerFactory) {
            super(threadFactory, ioHandlerFactory);
        }

        @Override
        protected IoEventLoop newChild(final Executor executor, final IoHandlerFactory ioHandlerFactory, final Object... args) {
            final Loop loop = new Loop(this, executor, ioHandlerFactory);
            LOOPS.add(loop);
            return loop;
        }
    }

    private static final class Loop extends SingleThreadIoEventLoop {
        private final AtomicBoolean deferred = new AtomicBoolean();

        private Loop(final IoEventLoopGroup parent, final Executor executor, final IoHandlerFactory ioHandlerFactory) {
            super(parent, executor, ioHandlerFactory);
        }

        @Override
        protected boolean wakesUpForTask(final Runnable task) {
            final Deferral deferral = DEFERRAL.get();
            if (!deferral.active) {
                return true;
            }
            final @Nullable Loop previous = deferral.last;
            if (previous != null) {
                // queued earlier within the same call (a proxy's listener): not the deferred write
                previous.wakeup(previous.inEventLoop());
            }
            deferral.last = this;
            if (!this.deferred.getPlain()) {
                this.deferred.setRelease(true);
            }
            return false;
        }

        private void wakeIfDeferred() {
            if (this.deferred.getAcquire() && this.deferred.compareAndSet(true, false) && !this.isShuttingDown()) {
                this.wakeup(this.inEventLoop());
            }
        }
    }
}
