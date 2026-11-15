package com.codingchili.core.configuration.system;

import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;

import com.codingchili.core.protocol.Serializer;
import com.codingchili.core.security.SslEngine;

@RunWith(VertxUnitRunner.class)
public class SystemSettingsTest {
    @Test
    public void kryoUnsafeDisabledByDefault() {
        Assert.assertFalse(new SystemSettings().isUnsafe());
        Assert.assertEquals(
                "false",
                System.getProperty("kryo.unsafe")
        );
    }

    @Test
    public void nativeTransportAndOpenSslByDefault() {
        SystemSettings system = new SystemSettings();
        Assert.assertTrue(system.isNativeTransport());
        Assert.assertTrue(system.getOptions().getPreferNativeTransport());
        Assert.assertEquals(SslEngine.openssl, system.getSslEngine());
    }

    @Test
    public void nativeTransportAndSslEngineAreRead() {
        SystemSettings system = Serializer.unpack(new JsonObject()
                .put("nativeTransport", false)
                .put("sslEngine", "jdk"), SystemSettings.class);
        Assert.assertFalse(system.getOptions().getPreferNativeTransport());
        Assert.assertEquals(SslEngine.jdk, system.getSslEngine());
        Assert.assertEquals("jdk", Serializer.json(system).getString("sslEngine"));
    }
}
