package com.codingchili.core.security;

import io.vertx.core.json.JsonObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.codingchili.core.listener.Request;
import com.codingchili.core.protocol.Serializer;

import static com.codingchili.core.configuration.CoreStrings.ID_TOKEN;
import static org.junit.Assert.*;

/**
 * The token of a request without one: expired, with a random domain that names nothing, made without SecureRandom.
 */
public class UnverifiedTokenTest {
    @Rule
    public Timeout timeout = new Timeout(60, TimeUnit.SECONDS);

    @Test
    public void aRequestWithoutATokenGetsAnExpiredTokenWithItsOwnDomain() {
        var domains = new HashSet<String>();
        for (int i = 0; i < 1000; i++) {
            var token = Request.parseToken(new JsonObject());
            assertEquals(0, token.getExpiry());
            assertEquals("", token.getKey());
            // the format of before (a uuid), and no two alike.
            UUID.fromString(token.getDomain());
            assertTrue(domains.add(token.getDomain()));
        }
    }

    @Test
    public void aTokenOfARequestKeepsItsDomain() {
        var sent = new Token("bunny").setKey("key").setExpiry(Token.NEVER);
        var token = Request.parseToken(new JsonObject().put(ID_TOKEN, Serializer.json(sent)));
        assertEquals("bunny", token.getDomain());
        assertEquals("key", token.getKey());
        assertEquals(Token.NEVER, token.getExpiry());
        assertEquals("bunny", new Token("bunny").getDomain());
    }
}
