package com.codingchili.core.listener.transport;

import io.netty.handler.codec.http.HttpResponseStatus;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.http.WebSocketFrameType;
import io.vertx.core.http.impl.websocket.WebSocketFrameImpl;
import io.vertx.core.internal.buffer.BufferInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;

import java.util.UUID;
import java.util.function.Function;

import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.configuration.RestHelper;
import com.codingchili.core.context.CoreContext;
import com.codingchili.core.context.CoreRuntimeException;
import com.codingchili.core.listener.*;
import com.codingchili.core.logging.Logger;
import com.codingchili.core.protocol.*;
import com.codingchili.core.protocol.Response;
import com.codingchili.core.protocol.ResponseStatus;
import com.codingchili.core.protocol.exception.RequestPayloadSizeException;

import static com.codingchili.core.configuration.CoreStrings.*;

/**
 * Websocket transport listener.
 */
public class WebsocketListener implements CoreListener {
    private ListenerSettings settings = ListenerSettings.getDefaultSettings();
    private CoreContext core;
    private CoreHandler handler;
    private Logger logger;
    // names the raw protocol of an upgrade request, null: every websocket as configured.
    private Function<String, String> raw;

    @Override
    public void init(CoreContext core) {
        this.core = core;
        this.logger = ListenerExceptionLogger.create(core, this, handler);
        handler.init(core);
    }

    @Override
    public Class<?> configType() {
        return HttpServerConfig.class;
    }

    @Override
    public CoreListener settings(ListenerSettings settings) {
        this.settings = settings;
        return this;
    }

    @Override
    public CoreListener handler(CoreHandler handler) {
        this.handler = handler;
        return this;
    }

    /**
     * Serves some websockets raw: in binary frames and without permessage-deflate (or deflate-frame), also when the
     * client offers it, for an application that compresses its messages itself (with a dictionary, a message for
     * many clients once). The other websockets of the listener are served as configured, on the same port. The
     * client asks for it in its upgrade request, by its uri (a query parameter, a path). Decided per upgrade
     * request on the event loop of the connection, before the extensions are negotiated: the selector may answer
     * differently from one connection to the next (a setting that is reloaded), a connection keeps what it got.
     * <p>
     * The raw protocol is the property {@link CoreStrings#PROTOCOL_RAW} of the connection. Its messages from the
     * client are read as in any other (text or binary frames), the writes to it are binary frames.
     *
     * @param raw given the uri of an upgrade request (its path and query, as the client sent it), the name of the
     *            raw protocol to serve the websocket with, null to serve it as configured. Must not throw.
     *            Set before the listener starts.
     * @return fluent
     */
    public WebsocketListener raw(Function<String, String> raw) {
        this.raw = raw;
        return this;
    }

    @Override
    public void start(Promise<Void> start) {
        try {
            // fails the deployment when a trusted proxy is not valid.
            settings.proxies();
        } catch (CoreRuntimeException e) {
            start.fail(e);
            return;
        }
        listen(start);
    }

    private void listen(Promise<Void> start) {
        Router router = Router.router(core.vertx());
        router.route().handler(BodyHandler.create()
                .setBodyLimit(settings.getMaxRequestBytes())
                .setHandleFileUploads(false)
        );
        RestHelper.addHeaders(router, settings.isSecure());

        router.routeWithRegex(".*").handler(request -> {
            // handle all attempts at performing a HTTP request.
            request.response()
                    .setStatusCode(HttpResponseStatus.ACCEPTED.code())
                    .end(new JsonObject()
                            .put(PROTOCOL_STATUS, ResponseStatus.ACCEPTED)
                            .put(ID_MESSAGE, CoreStrings.getRestNotSupportedByWebsocketListener())
                            .encodePrettily());
        });

        var handlerPromise = Promise.<Void>promise();
        handlerPromise.future()
                .compose(v -> settings.createHttpServer(core.vertx())
                        .exceptionHandler(ListenerExceptionLogger.handler(logger))
                        .connectionHandler((raw == null) ? null : RawWebsocket.installer(raw))
                        .webSocketHandler(socket -> {
                            Connection connection = connected(socket);

                            socket.handler(data -> handle(connection, data));
                            socket.closeHandler(closed -> connection.runCloseHandlers());
                            socket.exceptionHandler(ListenerExceptionLogger.handler(logger));
                            handler.connected(connection);

                        }).requestHandler(router)
                        .listen(settings.getPort(), getBindAddress()))
                .onSuccess(result -> {
                    settings.addListenPort(result.actualPort());
                    start.complete();
                })
                .onFailure(start::fail);
        handler.start(handlerPromise);
    }

    private Connection connected(ServerWebSocket socket) {
        if (settings.getWriteQueueBytes() > 0) {
            socket.setWriteQueueMaxSize(settings.getWriteQueueBytes());
        }
        var protocol = (raw == null) ? null : RawWebsocket.protocol(socket);
        boolean isBinary = settings.isBinaryWebsockets() || protocol != null;

        return new Connection((msg) -> {
            if (isBinary) {
                socket.write(Response.buffer(msg));
            } else {
                if (msg instanceof String) {
                    socket.writeTextMessage((String) msg);
                } else {
                    var buffer = Response.buffer(msg);
                    // a text frame of the bytes of the buffer, not a copy of them: a buffer written to several
                    // connections is shared by their frames (read only, each frame has its own indices).
                    socket.writeFrame(new WebSocketFrameImpl(
                            WebSocketFrameType.TEXT, ((BufferInternal) buffer).getByteBuf(), true));
                }
            }
        }, UUID.randomUUID().toString())
                .closer(socket::close)
                .writeQueueFull(() -> {
                    try {
                        return socket.writeQueueFull();
                    } catch (IllegalStateException closed) {
                        return false;
                    }
                })
                .setProperty(PROTOCOL_CONNECTION, settings.proxies().client(
                        socket.remoteAddress().host(), socket.headers().getAll(PROTOCOL_FORWARDED_FOR)))
                .setProperty(PROTOCOL_RAW, protocol);
    }

    private void handle(Connection connection, Buffer buffer) {
        var limit = connection.maxRequestBytesOr(settings.getMaxRequestBytes());
        if (buffer.length() > limit) {
            // not decoded: answered from the size alone (the connection's limit, else the listener's).
            connection.write(Response.error(null, null, ResponseStatus.BAD, new RequestPayloadSizeException(limit)));
            return;
        }
        WebsocketRequest request;
        try {
            request = new WebsocketRequest(connection, buffer, settings);
        } catch (RuntimeException e) {
            // not json, or nested beyond the parser's limit: the client's mistake, answered and not logged.
            connection.write(Response.error(null, null, ResponseStatus.BAD, e));
            return;
        }
        handler.handle(request);
    }

    @Override
    public void stop(Promise<Void> stop) {
        handler.stop(stop);
    }

    @Override
    public String toString() {
        return handler.getClass().getSimpleName() + LOG_AT + handler.address() + " port :" +
                settings.getPort();
    }
}