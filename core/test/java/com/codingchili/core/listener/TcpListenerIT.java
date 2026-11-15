package com.codingchili.core.listener;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetSocket;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.Test;
import org.junit.runner.RunWith;

import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.listener.transport.TcpListener;
import com.codingchili.core.protocol.ResponseStatus;

/**
 * Test cases for TCP transport.
 */
@RunWith(VertxUnitRunner.class)
public class TcpListenerIT extends ListenerTestCases {

    public TcpListenerIT() {
        super(TcpListener::new);
    }

    @Test
    public void theHandlerIsToldOfAConnectionWhenItOpens(TestContext test) {
        // before the client sends anything; its requests then carry the same connection.
        client().connect(port, HOST).compose(socket -> opened.future().compose(connection ->
                request(socket, new JsonObject().put(CoreStrings.PROTOCOL_ROUTE, ROUTE_OPENED))))
                .onComplete(test.asyncAssertSuccess(response ->
                        test.assertEquals(ResponseStatus.ACCEPTED, status(response))));
    }

    @Override
    public Future<JsonObject> sendRequest(JsonObject data) {
        return client().connect(port, HOST).compose(socket -> request(socket, data));
    }

    private NetClient client() {
        return keep(context.vertx().createNetClient(), NetClient::close);
    }

    private Future<JsonObject> request(NetSocket socket, JsonObject data) {
        Promise<JsonObject> response = Promise.promise();
        Buffer received = Buffer.buffer();

        // the response is not framed and TCP may split it: read until the bytes are a whole json object.
        socket.handler(buffer -> {
            received.appendBuffer(buffer);
            try {
                response.tryComplete(received.toJsonObject());
            } catch (DecodeException incomplete) {
                // wait for the rest of the response.
            }
        });
        socket.closeHandler(closed -> response.tryFail(CLOSED_BEFORE_RESPONSE));
        socket.exceptionHandler(response::tryFail);
        socket.write(data.encode()).onFailure(response::tryFail);
        return response.future();
    }
}
