package com.codingchili.core.listener.transport;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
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
 */
public class Connection implements Messageable {
    public static final String ID = "id";
    private final Map<String, String> properties = new ConcurrentHashMap<>();
    private final Map<String, Runnable> closeHandlers = new ConcurrentHashMap<>();
    private final Consumer<Object> writer;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile BiConsumer<Consumer<Object>, Object> proxy;
    private volatile Runnable closer;
    // the largest message the listener accepts from this connection, checked before decoding; 0 = the listener's.
    private volatile int maxRequestBytes;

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
     * Adds a listener for the close event.
     *
     * @param name         the name of the close handler so that it can be removed or updated.
     * @param closeHandler called after the connection is closed.
     * @return fluent.
     */
    public Connection onCloseHandler(String name, Runnable closeHandler) {
        closeHandlers.put(name, closeHandler);
        return this;
    }

    /**
     * @param name the name of the close handler to remove.
     * @return fluent.
     */
    public Connection removeCloseHandler(String name) {
        closeHandlers.remove(name);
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
     * @return true if {@link #close()} was called.
     */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * executes the close handlers registered on the connection. Does not actually
     * close the connection itself, see {@link #close()}. This method is primarily intended to be called by
     * the listener which created the connection.
     */
    public void runCloseHandlers() {
        closeHandlers.values().forEach(Runnable::run);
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
