package com.codingchili.core.listener.transport;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketFrame;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;
import org.junit.runner.RunWith;

import java.util.concurrent.TimeUnit;

import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.listener.CoreHandler;
import com.codingchili.core.listener.ListenerSettings;
import com.codingchili.core.listener.Request;
import com.codingchili.core.testing.ContextMock;

/**
 * One websocket listener serves a connection as configured (permessage-deflate, text frames) and a raw one (no
 * extension, binary frames) on the same port, decided by the uri of the upgrade request.
 */
@RunWith(VertxUnitRunner.class)
public class RawWebsocketTest {
    private static final String RAW = "raw-1";
    private static final String EXTENSIONS = "sec-websocket-extensions";
    private ContextMock context;
    private WebSocketClient client;
    private int port;

    @Rule
    public Timeout timeout = new Timeout(60, TimeUnit.SECONDS);

    @Before
    public void setUp(TestContext test) {
        context = new ContextMock();
        // the browsers' offer: permessage-deflate, which the server negotiates by default.
        client = context.vertx().createWebSocketClient(new WebSocketClientOptions().setTryUsePerMessageCompression(true));
        var settings = new ListenerSettings()
                .setPort(0)
                .setSecure(false)
                .setBinaryWebsockets(false)
                .setHttpOptions(new HttpServerConfig());
        context.listener(() -> new WebsocketListener()
                        .raw(uri -> uri.contains("wire=raw") ? RAW : null)
                        .settings(settings)
                        .handler(new Echo()))
                .onComplete(test.asyncAssertSuccess(id -> port = settings.getListenPorts().iterator().next()));
    }

    @After
    public void tearDown(TestContext test) {
        // closes the client and the listener too.
        context.close().onComplete(test.asyncAssertSuccess());
    }

    @Test
    public void aConnectionIsServedAsConfigured(TestContext test) {
        exchange("/").onComplete(test.asyncAssertSuccess(reply -> {
            test.assertTrue(reply.extensions().contains("permessage-deflate"), reply.extensions());
            test.assertTrue(reply.frame().isText());
            test.assertEquals("", reply.frame().binaryData().toJsonObject().getString(CoreStrings.PROTOCOL_RAW));
        }));
    }

    @Test
    public void aRawConnectionOnTheSamePort(TestContext test) {
        exchange("/?wire=raw").onComplete(test.asyncAssertSuccess(reply -> {
            test.assertEquals("", reply.extensions());
            test.assertTrue(reply.frame().isBinary());
            test.assertEquals(RAW, reply.frame().binaryData().toJsonObject().getString(CoreStrings.PROTOCOL_RAW));
        }));
    }

    @Test
    public void bothAtOnceAndAgain(TestContext test) {
        // the decision is per connection: raw, as configured and raw again on the same listener.
        Future.all(exchange("/?wire=raw"), exchange("/"), exchange("/?wire=raw"))
                .onComplete(test.asyncAssertSuccess(all -> {
                    Reply first = all.resultAt(0);
                    Reply second = all.resultAt(1);
                    Reply third = all.resultAt(2);
                    test.assertTrue(first.frame().isBinary());
                    test.assertTrue(second.frame().isText());
                    test.assertTrue(third.frame().isBinary());
                    test.assertTrue(second.extensions().contains("permessage-deflate"));
                    test.assertEquals("", first.extensions() + third.extensions());
                }));
    }

    @Test
    public void aRawConnectionReadsBinaryFrames(TestContext test) {
        // the client may send binary frames too: read as any other message.
        client.connect(port, CoreStrings.getLoopbackAddress(), "/?wire=raw").compose(socket -> {
            var reply = Promise.<WebSocketFrame>promise();
            socket.frameHandler(reply::tryComplete);
            return socket.writeBinaryMessage(Buffer.buffer(new JsonObject().put(CoreStrings.PROTOCOL_ROUTE, "echo").encode()))
                    .compose(v -> reply.future());
        }).onComplete(test.asyncAssertSuccess(frame -> {
            test.assertTrue(frame.isBinary());
            test.assertEquals(RAW, frame.binaryData().toJsonObject().getString(CoreStrings.PROTOCOL_RAW));
        }));
    }

    private Future<Reply> exchange(String uri) {
        return client.connect(port, CoreStrings.getLoopbackAddress(), uri).compose(socket -> {
            var reply = Promise.<WebSocketFrame>promise();
            socket.frameHandler(reply::tryComplete);
            return socket.writeTextMessage(new JsonObject().put(CoreStrings.PROTOCOL_ROUTE, "echo").encode())
                    .compose(v -> reply.future())
                    .map(frame -> new Reply(extensions(socket), frame));
        });
    }

    private static String extensions(WebSocket socket) {
        var value = socket.headers().get(EXTENSIONS);
        return (value == null) ? "" : value;
    }

    private record Reply(String extensions, WebSocketFrame frame) {
    }

    // answers with the raw protocol of the connection, an empty string when it has none.
    private static class Echo implements CoreHandler<Request> {
        @Override
        public void handle(Request request) {
            request.write(new JsonObject().put(CoreStrings.PROTOCOL_RAW,
                    request.connection().getProperty(CoreStrings.PROTOCOL_RAW).orElse("")));
        }

        @Override
        public String address() {
            return "raw.websocket.test";
        }
    }
}
