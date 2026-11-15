package com.codingchili.core.listener;

import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import com.codingchili.core.listener.transport.Connection;

/**
 * Tests closing a connection from the server side, and its use from several threads.
 */
public class ConnectionTest {

    @Test
    public void theWriteQueueIsFullWhenTheTransportSays() {
        Connection connection = new Connection(message -> {}, "id");
        Assert.assertFalse("a transport that does not tell", connection.writeQueueFull());
        var full = new java.util.concurrent.atomic.AtomicBoolean();
        connection.writeQueueFull(full::get);
        Assert.assertFalse(connection.writeQueueFull());
        full.set(true);
        Assert.assertTrue(connection.writeQueueFull());
    }

    @Test
    public void closeRunsTheCloserOnce() {
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger handlers = new AtomicInteger();
        Connection connection = new Connection(message -> {}, "id")
                .closer(closed::incrementAndGet)
                .onCloseHandler(handlers::incrementAndGet);

        connection.close();
        connection.close();

        Assert.assertTrue(connection.isClosed());
        Assert.assertEquals(1, closed.get());
        // the transport runs the close handlers when it reports the close.
        Assert.assertEquals(0, handlers.get());
    }

    @Test
    public void closeWithoutTransportRunsTheHandlersOnce() {
        AtomicInteger handlers = new AtomicInteger();
        Connection connection = new Connection(message -> {}, "id")
                .onCloseHandler(handlers::incrementAndGet);

        Assert.assertFalse(connection.isClosed());
        connection.close();
        connection.close();

        Assert.assertTrue(connection.isClosed());
        Assert.assertEquals(1, handlers.get());
    }

    @Test
    public void aNullPropertyRemovesIt() {
        Connection connection = new Connection(message -> {}, "id")
                .setProperty("character", "a");
        connection.setProperty("character", null);

        Assert.assertTrue(connection.getProperty("character").isEmpty());
        Assert.assertNull(new Connection(message -> {}, null).id());
    }

    @Test
    public void usedFromSeveralThreads() throws InterruptedException {
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger handlers = new AtomicInteger();
        Connection connection = new Connection(message -> {}, "id");
        int threads = 4;
        int properties = 1_000;
        connection.closer(() -> {
            closed.incrementAndGet();
            connection.runCloseHandlers();
        });
        // all start together, and all close together once every handler is added.
        var barrier = new CyclicBarrier(threads);
        var workers = new ArrayList<Thread>();
        for (int t = 0; t < threads; t++) {
            var thread = t;
            workers.add(Thread.ofPlatform().start(() -> {
                try {
                    barrier.await();
                    for (int i = 0; i < properties; i++) {
                        connection.setProperty(thread + "." + i, "value");
                        connection.onCloseHandler(thread + "." + i, handlers::incrementAndGet);
                        connection.getProperty(((thread + 1) % threads) + "." + i);
                    }
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                connection.close();
            }));
        }
        for (var worker : workers) {
            worker.join();
        }
        // nothing lost, closed once.
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < properties; i++) {
                Assert.assertTrue(connection.getProperty(t + "." + i).isPresent());
            }
        }
        Assert.assertEquals(1, closed.get());
        Assert.assertEquals(threads * properties, handlers.get());
    }

    @Test
    public void handlersRunInTheOrderTheyWereAdded() {
        var ran = new ArrayList<String>();
        Connection connection = new Connection(message -> {}, "id");
        for (var name : List.of("e", "b", "d", "a", "c", "remove-connection", "leave-instances")) {
            connection.onCloseHandler(name, () -> ran.add(name));
        }
        // replaced in its place, removed ones do not run.
        connection.onCloseHandler("d", () -> ran.add("d2"));
        connection.removeCloseHandler("a");

        connection.runCloseHandlers();

        Assert.assertEquals(List.of("e", "b", "d2", "c", "remove-connection", "leave-instances"), ran);
    }

    @Test
    public void aPeerCloseClosesTheConnectionOnce() {
        AtomicInteger closer = new AtomicInteger();
        AtomicInteger handlers = new AtomicInteger();
        Connection connection = new Connection(message -> {}, "id")
                .closer(closer::incrementAndGet)
                .onCloseHandler(handlers::incrementAndGet);

        // the transport reports a close by the peer, twice.
        connection.runCloseHandlers();
        connection.runCloseHandlers();
        Assert.assertTrue(connection.isClosed());
        // closed already: the transport is not closed again.
        connection.close();

        Assert.assertEquals(0, closer.get());
        Assert.assertEquals(1, handlers.get());
    }

    @Test
    public void aHandlerAddedAfterTheCloseRunsAtOnce() {
        AtomicInteger handlers = new AtomicInteger();
        Connection connection = new Connection(message -> {}, "id");
        connection.runCloseHandlers();

        connection.onCloseHandler("late", handlers::incrementAndGet);
        Assert.assertEquals(1, handlers.get());
        connection.removeCloseHandler("late");
        connection.runCloseHandlers();
        Assert.assertEquals(1, handlers.get());
    }

    @Test
    public void aHandlerAddedWhileTheTransportClosesRunsWhenItReports() {
        AtomicInteger handlers = new AtomicInteger();
        // the close is reported later, as by a socket that closes.
        Connection connection = new Connection(message -> {}, "id").closer(() -> {});
        connection.close();
        connection.onCloseHandler(handlers::incrementAndGet);
        Assert.assertEquals(0, handlers.get());

        connection.runCloseHandlers();
        Assert.assertEquals(1, handlers.get());
    }

    @Test
    public void aFailingHandlerDoesNotStopTheOthers() {
        var ran = new ArrayList<String>();
        Connection connection = new Connection(message -> {}, "id")
                .onCloseHandler("a", () -> {
                    throw new IllegalStateException("a");
                })
                .onCloseHandler("b", () -> ran.add("b"));
        try {
            connection.runCloseHandlers();
            Assert.fail("the error of the handler is thrown");
        } catch (IllegalStateException e) {
            Assert.assertEquals("a", e.getMessage());
        }
        Assert.assertEquals(List.of("b"), ran);
    }

    /**
     * A handler added on one thread while the transport reports the close on another runs exactly once: with the
     * others, or at once when it came too late (a login that completes after the client left).
     */
    @Test
    public void aHandlerAddedDuringTheCloseRunsOnce() throws Exception {
        for (int i = 0; i < 200; i++) {
            Connection connection = new Connection(message -> {}, "id");
            var ran = new CopyOnWriteArrayList<String>();
            connection.onCloseHandler("first", () -> ran.add("first"));
            var barrier = new CyclicBarrier(2);
            var adder = Thread.ofPlatform().start(() -> {
                await(barrier);
                for (int h = 0; h < 50; h++) {
                    var name = "late-" + h;
                    connection.onCloseHandler(name, () -> ran.add(name));
                }
            });
            await(barrier);
            connection.runCloseHandlers();
            adder.join();

            Assert.assertTrue(connection.isClosed());
            Assert.assertEquals("iteration " + i + ": " + ran, 51, ran.size());
            Assert.assertEquals(51, ran.stream().distinct().count());
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
