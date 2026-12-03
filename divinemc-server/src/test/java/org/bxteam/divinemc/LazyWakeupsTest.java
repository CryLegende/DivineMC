package org.bxteam.divinemc;

import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.bukkit.support.environment.VanillaFeature;
import org.bxteam.divinemc.util.LazyWakeups;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write task queued by LazyWakeups must not wake its sleeping event loop, even through an event loop proxy that wraps
 * every task (ProtocolLib does), and must run before anything queued after it once the loop wakes.
 */
@VanillaFeature
class LazyWakeupsTest {
    private final EventLoopGroup group = LazyWakeups.newGroup(task -> new Thread(task, "test event loop"), NioIoHandler.newFactory());
    private final List<String> ran = Collections.synchronizedList(new ArrayList<>());

    @AfterEach
    void shutdown() throws InterruptedException {
        this.group.shutdownGracefully(0, 1, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
    }

    @Test
    void deferredTaskWaitsForTheNextWakeUp() throws Exception {
        final EventLoop loop = this.asleep();
        LazyWakeups.execute(loop, () -> this.ran.add("deferred"));
        Thread.sleep(300);
        assertTrue(this.ran.isEmpty(), "the loop woke up for a deferred task");

        loop.execute(() -> this.ran.add("immediate"));
        this.await(2);
        assertEquals(List.of("deferred", "immediate"), this.ran);
    }

    @Test
    void deferredThroughAProxyThatWrapsTasks() throws Exception {
        final EventLoop loop = this.asleep();
        final EventLoop proxy = (EventLoop) Proxy.newProxyInstance(EventLoop.class.getClassLoader(), new Class<?>[] {EventLoop.class},
            (self, method, args) -> {
                if (method.getName().equals("execute") && args != null && args.length == 1) {
                    final Runnable task = (Runnable) args[0];
                    final Runnable wrapped = () -> task.run();
                    return method.invoke(loop, wrapped);
                }
                return method.invoke(loop, args);
            });
        LazyWakeups.execute(proxy, () -> this.ran.add("deferred"));
        Thread.sleep(300);
        assertTrue(this.ran.isEmpty(), "the loop woke up for a deferred task queued through a proxy");

        LazyWakeups.wakeDeferred();
        this.await(1);
        assertEquals(List.of("deferred"), this.ran);
    }

    @Test
    void aTaskTheProxyQueuesBeforeOursStillWakes() throws Exception {
        final EventLoop loop = this.asleep();
        EventLoop next = this.group.next();
        while (next == loop) {
            next = this.group.next();
        }
        final EventLoop other = next;
        final EventLoop proxy = (EventLoop) Proxy.newProxyInstance(EventLoop.class.getClassLoader(), new Class<?>[] {EventLoop.class},
            (self, method, args) -> {
                if (method.getName().equals("execute") && args != null && args.length == 1) {
                    other.execute(() -> this.ran.add("sent by a listener"));
                    final Runnable task = (Runnable) args[0];
                    return method.invoke(loop, (Runnable) () -> task.run());
                }
                return method.invoke(loop, args);
            });
        LazyWakeups.execute(proxy, () -> this.ran.add("deferred"));
        this.await(1);
        Thread.sleep(300);
        assertEquals(List.of("sent by a listener"), this.ran);

        LazyWakeups.wakeDeferred();
        this.await(2);
        assertEquals(List.of("sent by a listener", "deferred"), this.ran);
    }

    @Test
    void otherTasksStillWakeTheLoop() throws Exception {
        final EventLoop loop = this.asleep();
        loop.execute(() -> this.ran.add("immediate"));
        this.await(1);
        assertEquals(List.of("immediate"), this.ran);
    }

    private EventLoop asleep() throws Exception {
        final EventLoop loop = this.group.next();
        loop.submit(() -> { }).sync();
        Thread.sleep(200);
        return loop;
    }

    private void await(final int size) throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (this.ran.size() < size && System.nanoTime() < end) {
            Thread.sleep(10);
        }
    }
}
