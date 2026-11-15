package com.codingchili.core.listener.transport;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketServerExtensionHandler;
import io.netty.util.AttributeKey;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.http.impl.http1.Http1ServerConnection;
import io.vertx.core.internal.http.WebSocketInternal;

import java.util.function.Function;

/**
 * The raw websockets of a {@link WebsocketListener}, see {@link WebsocketListener#raw(Function)}: Vert.x negotiates
 * permessage-deflate per server, this handler decides it per connection. It sits in the pipeline of an HTTP/1.x
 * connection in front of Vert.x's extension handler and looks at the websocket upgrade request: when the selector
 * names a protocol for it, the request loses its extension offer (Sec-WebSocket-Extensions) before the extension
 * handler reads it, so nothing is negotiated, and the channel is marked with the protocol. It leaves the pipeline
 * after the upgrade request, the frames that follow pass by it.
 */
final class RawWebsocket extends ChannelInboundHandlerAdapter {
    private static final String NAME = "chili-core-raw-websocket";
    private static final AttributeKey<String> PROTOCOL = AttributeKey.valueOf(RawWebsocket.class, "protocol");
    private final Function<String, String> selector;

    private RawWebsocket(Function<String, String> selector) {
        this.selector = selector;
    }

    /**
     * @param selector given the uri of an upgrade request, the raw protocol of the websocket or null.
     * @return the connection handler of a server that serves the websockets the selector names raw.
     */
    static Handler<HttpConnection> installer(Function<String, String> selector) {
        return connection -> {
            // websockets are upgraded HTTP/1.x requests: HTTP/2 connections are left as they are.
            if (connection instanceof Http1ServerConnection http) {
                // the context of Vert.x's handler; the extension handler is in front of it when compression is on.
                var vertx = http.channelHandlerContext();
                var pipeline = vertx.pipeline();
                var extensions = pipeline.context(WebSocketServerExtensionHandler.class);
                pipeline.addBefore((extensions != null ? extensions : vertx).name(), NAME, new RawWebsocket(selector));
            }
        };
    }

    /**
     * @param socket a websocket of a server with raw websockets.
     * @return the raw protocol it is served with, null when it is served as configured.
     */
    static String protocol(ServerWebSocket socket) {
        if (socket instanceof WebSocketInternal internal) {
            return internal.channelHandlerContext().channel().attr(PROTOCOL).get();
        }
        return null;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof HttpRequest request &&
                request.headers().containsValue(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true)) {
            var protocol = selector.apply(request.uri());
            if (protocol != null) {
                request.headers().remove(HttpHeaderNames.SEC_WEBSOCKET_EXTENSIONS);
                ctx.channel().attr(PROTOCOL).set(protocol);
            }
            ctx.pipeline().remove(this);
        }
        ctx.fireChannelRead(msg);
    }
}
