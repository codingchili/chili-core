package com.codingchili.core.listener;

import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import com.codingchili.core.listener.transport.Connection;

/**
 * Tests closing a connection from the server side, and its use from several threads.
 */
public class ConnectionTest {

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
}
