package com.codingchili.core.listener.transport;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.codingchili.core.listener.Messageable;

import static com.codingchili.core.configuration.CoreStrings.PROTOCOL_CONNECTION;

/**
 * Represents the stateful connection over which requests may be passed.
 * For stateless requests such as ClusterRequest and RestRequest the
 * client may only live during a single request.
 * <p>
 * Thread safe: the properties, the close handlers and the close may be used from any thread (a listener that runs
 * on several event loops, the handlers of other contexts that look a connection up).
 * <p>
 * The close handlers run once, in the order they were added (a handler added again under its name keeps its place),
 * when the transport reports the close ({@link #runCloseHandlers()}) or at {@link #close()} without a transport. A
 * handler added after that runs at once: work that completes after the client left (a login, a join) cleans up after
 * itself.
 */
public class Connection implements Messageable {
    public static final String ID = "id";
    private final Map<String, String> properties = new ConcurrentHashMap<>();
    // the close handlers in the order they were added, null once they ran: guarded by itself.
    private Map<String, Runnable> closeHandlers = new LinkedHashMap<>();
    private final Object closing = new Object();
    private final Consumer<Object> writer;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile BiConsumer<Consumer<Object>, Object> proxy;
    private volatile Runnable closer;
    // the largest message the listener accepts from this connection, checked before decoding; 0 = the listener's.
    private volatile int maxRequestBytes;
    // true while the transport holds more unsent bytes than its write queue allows, set by the listener.
    private volatile BooleanSupplier writeQueueFull = () -> false;

    /**
     * Creates a new stateful connection that properly implements the ID method.
     *
     * @param writer a method that writes outbound messages to the remote peer.
     * @param id     the unique id of this connection.
     */
    public Connection(Consumer<Object> writer, String id) {
        this.writer = writer;
        setProperty(ID, id);
    }

    /**
     * Allows all writing to this connection to be handled by a proxy.
     *
     * @param proxy the method that will invoke the writer.
     * @return fluent.
     */
    public Connection proxy(BiConsumer<Consumer<Object>, Object> proxy) {
        this.proxy = proxy;
        return this;
    }

    @Override
    public void write(Object object) {
        var proxy = this.proxy;
        if (proxy == null) {
            writer.accept(object);
        } else {
            proxy.accept(writer, object);
        }
    }

    /**
     * @return the unique identifier of this connection.
     */
    public String id() {
        return properties.get(ID);
    }

    /**
     * A textual representation of the sending party. This is typically the IP address
     * retrieved from the underlying connection.
     *
     * @return the sending party represented as a string.
     */
    public String remote() {
        return getProperty(PROTOCOL_CONNECTION).orElse("");
    }

    /**
     * Creates a unnamed close handler that cannot be removed.
     *
     * @param runnable called after the connection is closed.
     * @return fluent.
     */
    public Connection onCloseHandler(Runnable runnable) {
        onCloseHandler(UUID.randomUUID().toString(), runnable);
        return this;
    }

    /**
     * Adds a listener for the close event. The handlers run in the order they were added; one added again under its
     * name is replaced in its place. Added after the close handlers ran, it runs at once on the calling thread.
     *
     * @param name         the name of the close handler so that it can be removed or updated.
     * @param closeHandler called after the connection is closed.
     * @return fluent.
     */
    public Connection onCloseHandler(String name, Runnable closeHandler) {
        synchronized (closing) {
            if (closeHandlers != null) {
                closeHandlers.put(name, closeHandler);
                return this;
            }
        }
        closeHandler.run();
        return this;
    }

    /**
     * @param name the name of the close handler to remove.
     * @return fluent.
     */
    public Connection removeCloseHandler(String name) {
        synchronized (closing) {
            if (closeHandlers != null) {
                closeHandlers.remove(name);
            }
        }
        return this;
    }

    /**
     * Sets how the underlying transport is closed: the listener that created the connection sets it, for example to
     * close the websocket. Closing the transport fires its close event, which runs the close handlers.
     *
     * @param closer closes the underlying transport.
     * @return fluent.
     */
    public Connection closer(Runnable closer) {
        this.closer = closer;
        return this;
    }

    /**
     * Closes the connection, for example to disconnect a client from the server side. A connection over a
     * stateful transport (websocket, tcp, quic) closes it, and the close handlers run when the transport reports the
     * close. A connection without a transport to close (rest, cluster, udp) runs its close handlers. Calling it more
     * than once does nothing.
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        var closer = this.closer;
        if (closer == null) {
            runCloseHandlers();
        } else {
            closer.run();
        }
    }

    /**
     * @param full true while the transport holds more unsent bytes than its write queue allows (a peer that does not
     *             read): set by the listener, see {@link com.codingchili.core.listener.ListenerSettings#getWriteQueueBytes()}.
     * @return fluent.
     */
    public Connection writeQueueFull(BooleanSupplier full) {
        this.writeQueueFull = full;
        return this;
    }

    /**
     * @return true while the transport holds more unsent bytes than its write queue allows: the peer does not read
     * what is written to it. False when the transport does not tell.
     */
    public boolean writeQueueFull() {
        return writeQueueFull.getAsBoolean();
    }

    /**
     * @return true if {@link #close()} was called or the transport reported the close.
     */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Executes the close handlers registered on the connection, once, in the order they were added: the connection
     * is closed from now on ({@link #isClosed()}) and a handler added later runs at once. Does not actually close the
     * connection itself, see {@link #close()}. This method is primarily intended to be called by the listener which
     * created the connection, when its transport closed (by the server or the peer). A handler that throws does not
     * keep the others from running: the first error is thrown once all ran.
     */
    public void runCloseHandlers() {
        Collection<Runnable> handlers;
        synchronized (closing) {
            if (closeHandlers == null) {
                return;
            }
            closed.set(true);
            handlers = closeHandlers.values();
            closeHandlers = null;
        }
        RuntimeException error = null;
        for (var handler : handlers) {
            try {
                handler.run();
            } catch (RuntimeException e) {
                if (error == null) {
                    error = e;
                } else {
                    error.addSuppressed(e);
                }
            }
        }
        if (error != null) {
            throw error;
        }
    }

    /**
     * Retrieves a value from the connection properties.
     *
     * @param key the property to retrieve.
     * @return an optional of the property value.
     */
    /**
     * @return the largest message in bytes that the listener accepts from this connection before decoding it, 0 when
     * the listener's maxRequestBytes applies.
     */
    public int maxRequestBytes() {
        return maxRequestBytes;
    }

    /**
     * Sets the limit of this connection, e.g. raised for an authenticated admin or lowered for a player: the
     * listener checks it before a message is decoded, so an oversized message costs no parsing.
     *
     * @param maxRequestBytes the largest message in bytes, 0 for the listener's maxRequestBytes.
     * @return fluent.
     */
    public Connection maxRequestBytes(int maxRequestBytes) {
        this.maxRequestBytes = maxRequestBytes;
        return this;
    }

    /**
     * @param fallback the limit of the listener.
     * @return the limit of this connection, or the fallback when it has none.
     */
    public int maxRequestBytesOr(int fallback) {
        var limit = maxRequestBytes;
        return (limit > 0) ? limit : fallback;
    }

    public Optional<String> getProperty(String key) {
        return Optional.ofNullable(properties.get(key));
    }

    /**
     * Sets a property that will exist for the connections duration.
     *
     * @param key   the key of the property to set.
     * @param value the value of the property to set, null removes it.
     * @return fluent.
     */
    public Connection setProperty(String key, String value) {
        if (value == null) {
            properties.remove(key);
        } else {
            properties.put(key, value);
        }
        return this;
    }

    @Override
    public int hashCode() {
        return id().hashCode();
    }

    @Override
    public boolean equals(Object other) {
        if (other instanceof Connection) {
            return ((Connection) other).id().equals(id());
        } else {
            return false;
        }
    }
}
