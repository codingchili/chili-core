package com.codingchili.core.listener;

import com.codingchili.core.context.CoreRuntimeException;
import com.codingchili.core.listener.transport.Connection;
import com.codingchili.core.protocol.Address;

/**
 * A simplified handler that may be deployed directly.
 * <p>
 * Supports DeploymentAware and ListenerAware.
 */
public interface CoreHandler<T extends Request> extends Receiver<T>, CoreDeployment {

    /**
     * @return the address of the handler. If not implemented the @Address
     * annotation will be used, if missing an error is thrown.
     * <p>
     * Could potentially lead to Runtime errors but is allowed here as
     * this is called during deployment. Reconsider this decision later.
     */
    default String address() {
        Address annotation = getClass().getAnnotation(Address.class);
        if (annotation != null) {
            return annotation.value();
        } else {
            throw new CoreRuntimeException("Class " + getClass().getName() + " does not" +
                    " implement CoreHandler::address nor is annotated with @Address.");
        }
    }

    /**
     * Called when a client opens a connection to a listener that keeps connections (websocket, tcp, quic): on the
     * event loop of the connection, before its first message and before its close handlers can run. A handler sees
     * a client that never sends here only, for example to close it when it stays silent. The listeners without
     * connections (rest, udp, cluster) do not call it. Does nothing by default.
     *
     * @param connection the connection that opened, the same that its requests carry.
     */
    default void connected(Connection connection) {
    }
}