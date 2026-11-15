package com.codingchili.core.listener;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.*;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.*;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.Timeout;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.*;
import org.junit.runner.RunWith;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.context.SystemContext;
import com.codingchili.core.files.Configurations;
import com.codingchili.core.listener.transport.RestListener;
import com.codingchili.core.listener.transport.TcpListener;
import com.codingchili.core.listener.transport.WebsocketListener;
import com.codingchili.core.protocol.ResponseStatus;
import com.codingchili.core.security.SslEngine;
import com.codingchili.core.testing.ContextMock;

/**
 * The TLS engine of the secure listeners (system.yaml sslEngine) and the native transport, over loopback: the servers
 * use the engine that is set, HTTP/2 is negotiated with ALPN, and the listeners serve requests with either engine.
 */
@RunWith(VertxUnitRunner.class)
public class SslEngineIT {
    private static final String HOST = CoreStrings.getLoopbackAddress();
    private static final String OPENSSL_SESSION = "OpenSsl";
    private final List<Supplier<Future<?>>> clients = new CopyOnWriteArrayList<>();
    private SslEngine configured;
    private ContextMock context;

    @Rule
    public Timeout timeout = new Timeout(30, TimeUnit.SECONDS);

    @Before
    public void setUp() {
        configured = Configurations.system().getSslEngine();
        // the default keystore is generated: a self-signed certificate.
        Configurations.security().addKeystore().setAuto().build();
        context = new ContextMock();
    }

    @After
    public void tearDown(TestContext test) {
        Configurations.system().setSslEngine(configured);
        Future.join(clients.stream().<Future<?>>map(Supplier::get).toList())
                .transform(closed -> context.close())
                .onComplete(test.asyncAssertSuccess());
    }

    @Test
    public void testNativeTransportOnLinux() {
        Assume.assumeTrue(isLinux());
        Assert.assertTrue(context.vertx().isNativeTransportEnabled());
        Assert.assertEquals("epoll", SystemContext.transport(context.vertx()));
    }

    @Test
    public void testOpenSslIsActiveOnLinux() {
        Assume.assumeTrue(isLinux());
        Assert.assertEquals(SslEngine.openssl, SslEngine.openssl.active());
        Assert.assertTrue(SslEngine.openssl.options() instanceof OpenSSLEngineOptions);
        Assert.assertTrue(SslEngine.openssl.describe(), SslEngine.openssl.describe().contains("BoringSSL"));
    }

    @Test
    public void testJdkEngine() {
        Assert.assertEquals(SslEngine.jdk, SslEngine.jdk.active());
        Assert.assertTrue(SslEngine.jdk.options() instanceof JdkSSLEngineOptions);
    }

    @Test
    public void testNotSecureHasNoEngine() {
        Assert.assertNull(new ListenerSettings().setSecure(false).getSslEngine());
    }

    @Test
    public void testHttpServerWithOpenSsl(TestContext test) {
        assumeOpenSsl();
        httpSession(SslEngine.openssl).onComplete(test.asyncAssertSuccess(session ->
                test.assertTrue(session.contains(OPENSSL_SESSION), session)));
    }

    @Test
    public void testHttpServerWithJdk(TestContext test) {
        httpSession(SslEngine.jdk).onComplete(test.asyncAssertSuccess(session ->
                test.assertFalse(session.contains(OPENSSL_SESSION), session)));
    }

    @Test
    public void testTcpServerWithOpenSsl(TestContext test) {
        assumeOpenSsl();
        tcpSession(SslEngine.openssl).onComplete(test.asyncAssertSuccess(session ->
                test.assertTrue(session.contains(OPENSSL_SESSION), session)));
    }

    @Test
    public void testTcpServerWithJdk(TestContext test) {
        tcpSession(SslEngine.jdk).onComplete(test.asyncAssertSuccess(session ->
                test.assertFalse(session.contains(OPENSSL_SESSION), session)));
    }

    @Test
    public void testListenersWithOpenSsl(TestContext test) {
        assumeOpenSsl();
        listeners(SslEngine.openssl).onComplete(test.asyncAssertSuccess());
    }

    @Test
    public void testListenersWithJdk(TestContext test) {
        listeners(SslEngine.jdk).onComplete(test.asyncAssertSuccess());
    }

    /**
     * @return the class of the TLS session of the server, over HTTP/2.
     */
    private Future<String> httpSession(SslEngine engine) {
        ListenerSettings settings = secure(engine, true);
        HttpServer server = settings.createHttpServer(context.vertx()).requestHandler(request ->
                request.response().end(request.version() + " " + request.connection().sslSession().getClass().getName()));
        clients.add(server::close);

        return server.listen(0, HOST).compose(listening -> http().request(HttpMethod.GET, listening.actualPort(), HOST, "/"))
                .compose(HttpClientRequest::send)
                .compose(HttpClientResponse::body)
                .map(Buffer::toString)
                .map(body -> {
                    Assert.assertTrue(body, body.startsWith(HttpVersion.HTTP_2.name()));
                    return body;
                });
    }

    /**
     * @return the class of the TLS session of the TCP server.
     */
    private Future<String> tcpSession(SslEngine engine) {
        ListenerSettings settings = secure(engine, false);
        NetServer server = settings.createNetServer(context.vertx())
                .connectHandler(socket -> socket.end(Buffer.buffer(socket.sslSession().getClass().getName())));
        clients.add(server::close);

        return server.listen(0, HOST).compose(listening -> tcp().connect(listening.actualPort(), HOST))
                .compose(socket -> {
                    Promise<String> session = Promise.promise();
                    Buffer received = Buffer.buffer();
                    socket.handler(received::appendBuffer);
                    socket.endHandler(end -> session.tryComplete(received.toString()));
                    socket.exceptionHandler(session::tryFail);
                    return session.future();
                });
    }

    /**
     * Deploys the REST, websocket and TCP listeners with TLS, each is sent a ping.
     */
    private Future<Void> listeners(SslEngine engine) {
        JsonObject ping = new JsonObject()
                .put(CoreStrings.PROTOCOL_TARGET, "router.node")
                .put(CoreStrings.PROTOCOL_ROUTE, CoreStrings.ID_PING);

        Future<JsonObject> rest = listen(new RestListener(), engine).compose(port ->
                http().request(HttpMethod.GET, port, HOST, String.format("/?%s=%s&%s=%s",
                                CoreStrings.PROTOCOL_ROUTE, CoreStrings.ID_PING, CoreStrings.PROTOCOL_TARGET, "router.node"))
                        .compose(HttpClientRequest::send)
                        .compose(HttpClientResponse::body)
                        .map(Buffer::toJsonObject));

        Future<JsonObject> websocket = listen(new WebsocketListener(), engine).compose(port ->
                websocket().connect(port, HOST, CoreStrings.DIR_SEPARATOR).compose(socket -> {
                    Promise<JsonObject> response = Promise.promise();
                    socket.handler(message -> response.tryComplete(message.toJsonObject()));
                    socket.exceptionHandler(response::tryFail);
                    socket.write(Buffer.buffer(ping.encode()));
                    return response.future();
                }));

        Future<JsonObject> tcp = listen(new TcpListener(), engine).compose(port ->
                tcp().connect(port, HOST).compose(socket -> {
                    Promise<JsonObject> response = Promise.promise();
                    Buffer received = Buffer.buffer();
                    socket.handler(buffer -> {
                        received.appendBuffer(buffer);
                        try {
                            response.tryComplete(received.toJsonObject());
                        } catch (RuntimeException incomplete) {
                            // wait for the rest of the response.
                        }
                    });
                    socket.exceptionHandler(response::tryFail);
                    socket.write(ping.encode());
                    return response.future();
                }));

        return Future.all(rest, websocket, tcp).map(all -> {
            for (Future<JsonObject> response : List.of(rest, websocket, tcp)) {
                Assert.assertEquals(ResponseStatus.ACCEPTED.name(),
                        response.result().getString(CoreStrings.PROTOCOL_STATUS));
            }
            return null;
        });
    }

    private Future<Integer> listen(CoreListener listener, SslEngine engine) {
        ListenerSettings settings = secure(engine, !(listener instanceof TcpListener));
        return context.listener(() -> listener.settings(settings).handler(new AcceptingHandler()))
                .map(id -> settings.getListenPorts().iterator().next());
    }

    /**
     * Secure with the default keystore, which is generated: a self-signed certificate. HTTP without HTTP/3.
     */
    private ListenerSettings secure(SslEngine engine, boolean http) {
        Configurations.system().setSslEngine(engine);
        ListenerSettings settings = new ListenerSettings().setPort(0).setSecure(true);
        return (http) ? settings.setConfig(new JsonObject().put("versions", List.of("HTTP_1_1", "HTTP_2"))) : settings;
    }

    private HttpClientAgent http() {
        HttpClientConfig config = new HttpClientConfig().setVersions(HttpVersion.HTTP_2, HttpVersion.HTTP_1_1).setSsl(true);
        HttpClientAgent client = context.vertx().createHttpClient(config, new ClientSSLOptions()
                .setTrustAll(true).setHostnameVerificationAlgorithm("").setUseAlpn(true));
        clients.add(client::close);
        return client;
    }

    private WebSocketClient websocket() {
        WebSocketClient client = context.vertx().createWebSocketClient(new WebSocketClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false));
        clients.add(client::close);
        return client;
    }

    private NetClient tcp() {
        NetClient client = context.vertx().createNetClient(new NetClientOptions()
                .setSsl(true).setTrustAll(true).setHostnameVerificationAlgorithm(""));
        clients.add(client::close);
        return client;
    }

    private static boolean isLinux() {
        String arch = System.getProperty("os.arch");
        return System.getProperty("os.name").toLowerCase().contains("linux") &&
                (arch.equals("amd64") || arch.equals("x86_64") || arch.equals("aarch64"));
    }

    private static void assumeOpenSsl() {
        Assume.assumeTrue("OpenSSL is not available", OpenSSLEngineOptions.isAvailable());
    }

    private static class AcceptingHandler implements CoreHandler<Request> {
        @Override
        public void handle(Request request) {
            request.accept();
        }

        @Override
        public String address() {
            return "accepting.handler";
        }
    }
}
