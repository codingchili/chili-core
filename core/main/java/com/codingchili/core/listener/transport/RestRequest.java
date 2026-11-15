package com.codingchili.core.listener.transport;

import io.netty.handler.codec.http.HttpResponseStatus;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

import java.util.*;

import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.configuration.Durations;
import com.codingchili.core.listener.*;
import com.codingchili.core.protocol.Response;
import com.codingchili.core.protocol.ResponseStatus;

import static com.codingchili.core.configuration.CoreStrings.PROTOCOL_CONNECTION;
import static com.codingchili.core.configuration.CoreStrings.PROTOCOL_FORWARDED_FOR;

/**
 * HTTP/REST request object.
 */
public class RestRequest extends AbstractRequest {
    private static final String HEADERS_SENT = "headersSent";
    private final HttpServerRequest request;
    private final ListenerSettings settings;
    private Connection connection;
    private JsonObject data;
    private int size;

    /**
     * @param context  the routing context for the request.
     * @param settings listener settings for the listener that created the request.
     */
    public RestRequest(RoutingContext context, ListenerSettings settings) {
        this.request = context.request();
        this.settings = settings;

        parseData(context);
        parseHeaders(context);
    }

    @Override
    public Connection connection() {
        if (connection == null) {
            connection = new Connection((object) -> {
                if (connection.isClosed()) {
                    // the response was committed when the connection closed (its close handler ends it).
                    return;
                }
                // write the status code if not already written.
                connection.getProperty(HEADERS_SENT).orElseGet(() -> {
                    request.response().setStatusCode(HttpResponseStatus.OK.code());
                    connection.setProperty(HEADERS_SENT, "1");

                    connection.onCloseHandler(() -> {
                        // commit the response when the connection is (pre-)closed.
                        request.response().end();
                    });
                    return null;
                });

                // write data without calling end - supports long polling.
                request.response().write(Response.buffer(object));
            }, UUID.randomUUID().toString())
                    .setProperty(PROTOCOL_CONNECTION, settings.proxies().client(
                            request.connection().remoteAddress().host(), request.headers().getAll(PROTOCOL_FORWARDED_FOR)));
        }

        return connection;
    }

    private void parseData(RoutingContext context) {
        Buffer body = context.body().buffer();

        if (body != null) {
            this.size = body.length();

            if (body.length() != 0) {
                data = new JsonObject(body);
            } else {
                data = new JsonObject();
            }
        } else {
            data = new JsonObject();
        }


        request.params().forEach(entry -> data.put(entry.getKey(), entry.getValue()));
        parseApi(context);

        boolean hasTarget = data.containsKey(CoreStrings.PROTOCOL_TARGET);
        boolean hasRoute = data.containsKey(CoreStrings.PROTOCOL_ROUTE);

        if (!hasTarget || !hasRoute) {
            List<String> segments = Arrays.stream(getPath().split("/"))
                    .filter(s -> !s.isEmpty())
                    .toList();

            if (!hasTarget) {
                data.put(CoreStrings.PROTOCOL_TARGET,
                        (segments.isEmpty()) ? settings.getDefaultTarget() : segments.getFirst());
            }

            if (!hasRoute) {
                data.put(CoreStrings.PROTOCOL_ROUTE,
                        String.join("/", segments.subList(Math.min(1, segments.size()), segments.size())));
            }
        }
    }

    private String getPath() {
        String path = request.path();
        String basePath = settings.getBasePath();

        if (basePath != null && !basePath.isEmpty()) {
            // literal match, avoids compiling the base path as a regex for every request.
            int index = path.indexOf(basePath);
            if (index != -1) {
                return path.substring(0, index) + path.substring(index + basePath.length());
            }
        }
        return path;
    }

    private void parseApi(RoutingContext context) {
        Map<String, Endpoint> api = settings.getApi();

        api.keySet().stream()
                .filter(route -> context.request().path().startsWith(route))
                .forEach(route -> {
                    Endpoint end = api.get(route);

                    if (end.getTarget() != null)
                        data.put(CoreStrings.PROTOCOL_TARGET, end.getTarget());

                    if (end.getRoute() != null)
                        data.put(CoreStrings.PROTOCOL_ROUTE, end.getRoute());
                });
    }

    private void parseHeaders(RoutingContext context) {
        context.request().headers().entries().forEach(entry ->
                data.put(entry.getKey(), entry.getValue()));
    }

    @Override
    public void write(Object message) {
        send(Response.buffer(message));
    }

    @Override
    public JsonObject data() {
        return data;
    }

    @Override
    public int timeout() {
        return Durations.millis(settings.getTimeout());
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public int maxSize() {
        return settings.getMaxRequestBytes();
    }

    protected void send(ResponseStatus status, Throwable e) {
        request.response().setStatusCode(status.code())
                .end(Response.error(target(), route(), status, e).encode());
    }

    protected void send(ResponseStatus status) {
        request.response().setStatusCode(status.code())
                .end(Response.status(target(), route(), status).encode());
    }

    private void send(Buffer buffer) {
        request.response().setStatusCode(HttpResponseStatus.OK.code()).end(buffer);
    }
}
