package com.codingchili.core.security;

import io.netty.handler.ssl.OpenSsl;
import io.vertx.core.net.JdkSSLEngineOptions;
import io.vertx.core.net.OpenSSLEngineOptions;
import io.vertx.core.net.SSLEngineOptions;

/**
 * The TLS engine of the secure listeners, system.yaml sslEngine.
 */
public enum SslEngine {
    /**
     * OpenSSL: BoringSSL from netty-tcnative (chili-core has its natives for Linux), with ALPN. Falls back to
     * {@link #jdk} where it does not load.
     */
    openssl,
    /**
     * The SSLEngine of the JDK.
     */
    jdk;

    /**
     * @return the engine in use for this setting: openssl if its native library is loaded and supports ALPN, else jdk.
     */
    public SslEngine active() {
        return (this == openssl && OpenSSLEngineOptions.isAvailable() && OpenSSLEngineOptions.isAlpnAvailable()) ?
                openssl : jdk;
    }

    /**
     * @return the options of the {@link #active()} engine for a Vert.x server.
     */
    public SSLEngineOptions options() {
        return (active() == openssl) ? new OpenSSLEngineOptions() : new JdkSSLEngineOptions();
    }

    /**
     * @return the active engine, with the version of the library or the reason why openssl is not used.
     */
    public String describe() {
        if (active() == openssl) {
            return openssl + " (" + OpenSsl.versionString() + ")";
        } else if (this == openssl) {
            Throwable cause = OpenSsl.unavailabilityCause();
            return jdk + " (openssl unavailable: " + ((cause != null) ? cause.getMessage() : "no ALPN") + ")";
        } else {
            return jdk.name();
        }
    }
}
