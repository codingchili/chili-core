package com.codingchili.core.security;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.codingchili.core.files.Configurations;
import com.codingchili.core.storage.AttributeRegistry;
import com.codingchili.core.storage.Storable;
import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Used to authenticate requests between services and with clients.
 */
public class Token implements Serializable {
    /**
     * The expiry of a token that never expires: 9999-12-31T23:59:59Z in epoch seconds (the largest that every
     * client, Java's Instant and a JavaScript Date included, handles).
     */
    public static final long NEVER = 253402300799L;
    private Map<String, Object> properties = new HashMap<>();
    private String domain = unverified();
    private String key = "";
    private Long expiry;

    /**
     * Creates a new empty unverified token.
     */
    public Token() {
    }

    /**
     * @return the domain of a token until one is set: random, so that it names no account or service (a request
     * without a token gets an expired token with it). From a thread-local generator, not SecureRandom (UUID#randomUUID
     * takes its lock and reads /dev/urandom): it protects nothing, the token is never verified with it.
     */
    private static String unverified() {
        var random = ThreadLocalRandom.current();
        return new UUID(random.nextLong(), random.nextLong()).toString();
    }

    /**
     * Creates a new hmac token with the specified token factory.
     *
     * @param domain a unique identifier - username or service id.
     */
    public Token(String domain) {
        this.domain = domain;
    }

    /**
     * @return the cipher value of the token.
     */
    public String getKey() {
        return key;
    }

    /**
     * @param key the cipher value, this should be cryptographically generated and balidated.
     * @return fluent.
     */
    public Token setKey(String key) {
        this.key = key;
        return this;
    }

    /**
     * @return the time of expiry in epoch seconds.
     */
    public long getExpiry() {
        if (expiry == null) {
            expiry = Instant.now().getEpochSecond() +
                    Configurations.security().getTokenttl().toSeconds();
        }
        return expiry;
    }

    /**
     * @param expiry the time of expiry on epoch seconds.
     * @return fluent
     */
    public Token setExpiry(long expiry) {
        this.expiry = expiry;
        return this;
    }

    /**
     * Sets the expiry date of the token.
     *
     * @param value the number of time units the token is valid for from now.
     * @param unit  the time unit of the given value.
     * @return fluent.
     */
    public Token expires(long value, TimeUnit unit) {
        // the expiry is in epoch seconds (was set in milliseconds: a token never expired).
        this.expiry = Instant.now().getEpochSecond() + unit.toSeconds(value);
        return this;
    }

    /**
     * @return the domain in which this token is valid for authentication.
     */
    public String getDomain() {
        return domain;
    }

    /**
     * @param domain the domain where this token should be valid for authentication.
     * @return fluent.
     */
    public Token setDomain(String domain) {
        this.domain = domain;
        return this;
    }

    @JsonIgnore
    @SuppressWarnings("unchecked")
    public <T> T getProperty(String key) {
        return (T) properties.get(key);
    }

    /**
     * Adds a property to the token. This must be cryptographically incorporated in the {@link #getKey()}.
     *
     * @param key   the key of the property to set.
     * @param value the value of the property to set.
     * @return fluent.
     */
    public Token addProperty(String key, Object value) {
        properties.put(key, value);
        return this;
    }

    /**
     * @return all properties that are set on the token.
     */
    public Map<String, Object> getProperties() {
        return properties;
    }

    /**
     * @param properties a map of properties to set.
     * @return fluent.
     */
    public Token setProperties(Map<String, Object> properties) {
        this.properties = properties;
        return this;
    }
}