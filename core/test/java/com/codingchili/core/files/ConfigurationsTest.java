package com.codingchili.core.files;

import io.vertx.ext.unit.Async;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.Timeout;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.*;
import org.junit.runner.RunWith;

import io.vertx.core.Context;
import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;

import com.codingchili.core.configuration.BaseConfigurable;
import com.codingchili.core.configuration.Configurable;
import com.codingchili.core.configuration.ConfigurableTest;
import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.configuration.exception.InvalidConfigurableException;
import com.codingchili.core.context.CoreContext;
import com.codingchili.core.listener.CoreService;
import com.codingchili.core.logging.ConsoleLogger;
import com.codingchili.core.testing.ContextMock;

/**
 * Tests for the configuration system.
 */
@RunWith(VertxUnitRunner.class)
public class ConfigurationsTest {

    @Rule
    public Timeout timeout = new Timeout(4, TimeUnit.SECONDS);
    private CoreContext context;

    @Before
    public void setUp() {
        Configurations.shutdown();
        context = new ContextMock();
    }

    private static final String FIRST = CoreStrings.testFile("Configurations", "async-first.json");
    private static final String SECOND = CoreStrings.testFile("Configurations", "async-second.json");
    private static final String DATA = "data";

    @After
    public void tearDown(TestContext test) {
        Configurations.setLogger(new ConsoleLogger(Configurations.class));
        for (String path : List.of(FIRST, SECOND)) {
            try {
                Files.deleteIfExists(Paths.get(path));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        context.close().onComplete(test.asyncAssertSuccess());
        Configurations.reset();
        Configurations.shutdown();
    }

    @Test
    public void loadLauncherConfiguration() {
        Assert.assertNotNull(Configurations.launcher());
    }

    @Test
    public void loadSystemConfiguration() {
        Assert.assertNotNull(Configurations.system());
    }

    @Test
    public void loadSecurityConfiguration() {
        Assert.assertNotNull(Configurations.security());
    }

    @Test
    public void loadStorageConfiguration() {
        Assert.assertNotNull(Configurations.storage());
    }

    @Test
    public void testLoadInvalidConfigurable(TestContext test) {
        Async async = test.async();
        try {
            load("z", CoreStrings.class);
        } catch (InvalidConfigurableException e) {
            async.complete();
        }
    }

    @Test
    public void loadReadsOffTheEventLoop(TestContext test) {
        Async async = test.async();
        write(FIRST, "first");
        List<String> blocking = logBlocking();

        test.assertTrue(Configurations.cached(FIRST, ConfigurableTest.class).isEmpty());
        context.vertx().runOnContext(start -> {
            Context caller = context.vertx().getOrCreateContext();
            Configurations.load(context, FIRST, ConfigurableTest.class).onComplete(test.asyncAssertSuccess(config -> {
                test.assertEquals(caller, context.vertx().getOrCreateContext());
                test.assertEquals("first", config.getData());
                test.assertEquals(config, Configurations.cached(FIRST, ConfigurableTest.class).orElseThrow());
                // a second load and get on the event loop are lookups.
                test.assertEquals(config, Configurations.get(FIRST, ConfigurableTest.class));
                Configurations.load(context, FIRST, ConfigurableTest.class).onComplete(test.asyncAssertSuccess(again -> {
                    test.assertEquals(config, again);
                    test.assertTrue(blocking.isEmpty());
                    async.complete();
                }));
            }));
        });
    }

    @Test
    public void preloadLoadsEveryPath(TestContext test) {
        write(FIRST, "first");
        write(SECOND, "second");
        Map<String, Class<? extends Configurable>> files = Map.of(
                FIRST, ConfigurableTest.class,
                SECOND, ConfigurableTest.class);

        Configurations.preload(context, files).onComplete(test.asyncAssertSuccess(done -> {
            test.assertEquals("first", Configurations.cached(FIRST, ConfigurableTest.class).orElseThrow().getData());
            test.assertEquals("second", Configurations.cached(SECOND, ConfigurableTest.class).orElseThrow().getData());
        }));
    }

    @Test
    public void preloadFailsWhenAFileFails(TestContext test) {
        write(FIRST, "first");
        Map<String, Class<? extends Configurable>> files = Map.of(
                FIRST, ConfigurableTest.class,
                SECOND, NoDefaults.class);

        Configurations.preload(context, files).onComplete(test.asyncAssertFailure());
    }

    @Test
    public void cachedNeverReads(TestContext test) {
        write(FIRST, "first");
        test.assertTrue(Configurations.cached(FIRST, ConfigurableTest.class).isEmpty());
        test.assertTrue(Configurations.cached(FIRST, ConfigurableTest.class).isEmpty());
    }

    @Test
    public void reloadSwapsTheSnapshot(TestContext test) {
        Async async = test.async(2);
        write(FIRST, "first");
        ConfigurableTest before = Configurations.get(FIRST, ConfigurableTest.class);

        context.vertx().runOnContext(start -> {
            Context registered = context.vertx().getOrCreateContext();
            Configurations.onReload(context, FIRST, ConfigurableTest.class, config -> {
                test.assertEquals(registered, context.vertx().getOrCreateContext());
                test.assertEquals("changed", config.getData());
                async.countDown();
            });
            write(FIRST, "changed");
            context.blocking(() -> Configurations.reload(FIRST), true).onComplete(test.asyncAssertSuccess(done -> {
                ConfigurableTest after = Configurations.get(FIRST, ConfigurableTest.class);
                test.assertEquals("changed", after.getData());
                // the previous snapshot is not changed by the reload.
                test.assertEquals("first", before.getData());
                async.countDown();
            }));
        });
    }

    @Test
    public void cancelledListenerIsNotCalled(TestContext test) {
        write(FIRST, "first");
        Configurations.get(FIRST, ConfigurableTest.class);
        Configurations.onReload(context, FIRST, ConfigurableTest.class, config -> test.fail("cancelled")).cancel();
        write(FIRST, "changed");
        Configurations.reload(FIRST);
        test.assertEquals("changed", Configurations.get(FIRST, ConfigurableTest.class).getData());
    }

    @Test
    public void reloadOfABadFileKeepsTheSnapshot(TestContext test) throws IOException {
        write(FIRST, "first");
        ConfigurableTest before = Configurations.get(FIRST, ConfigurableTest.class);
        Configurations.onReload(context, FIRST, ConfigurableTest.class, config -> test.fail("not reloaded"));

        Files.writeString(Paths.get(FIRST), "{ \"data\": ");
        Configurations.reload(FIRST);

        test.assertTrue(before == Configurations.get(FIRST, ConfigurableTest.class));
    }

    @Test
    public void getOnTheEventLoopIsLoggedOnce(TestContext test) {
        Async async = test.async();
        write(FIRST, "first");
        write(SECOND, "second");
        List<String> blocking = logBlocking();

        context.vertx().runOnContext(start -> {
            Configurations.get(FIRST, ConfigurableTest.class);
            Configurations.get(FIRST, ConfigurableTest.class);
            Configurations.reload(FIRST);
            Configurations.unload();
            Configurations.get(FIRST, ConfigurableTest.class);
            test.assertEquals(List.of(FIRST), blocking);
            // a read on a worker is not logged.
            context.blocking(() -> Configurations.get(SECOND, ConfigurableTest.class)).onComplete(test.asyncAssertSuccess(done -> {
                test.assertEquals(List.of(FIRST), blocking);
                async.complete();
            }));
        });
    }

    @Test
    public void serviceConfigurationsAreLoadedBeforeInit(TestContext test) {
        write(FIRST, "first");
        List<String> blocking = logBlocking();

        context.service(() -> new CoreService() {
            @Override
            public Map<String, Class<? extends Configurable>> configurations() {
                return Map.of(FIRST, ConfigurableTest.class);
            }

            @Override
            public void init(CoreContext core) {
                test.assertTrue(Configurations.cached(FIRST, ConfigurableTest.class).isPresent());
            }
        }).onComplete(test.asyncAssertSuccess(id -> test.assertTrue(blocking.isEmpty())));
    }

    private List<String> logBlocking() {
        List<String> blocking = Collections.synchronizedList(new ArrayList<>());
        Configurations.setLogger(new ConsoleLogger(Configurations.class) {
            @Override
            public void onConfigurationBlocking(String path, long ms) {
                blocking.add(path);
            }
        });
        return blocking;
    }

    public static class NoDefaults extends BaseConfigurable {
        public NoDefaults(String path) {
            super(path);
        }
    }

    private static void write(String path, String data) {
        ConfigurationFactory.writeObject(new JsonObject().put(DATA, data), path);
    }

    @SuppressWarnings("unchecked")
    private Configurable load(String path, Class clazz) {
        return Configurations.get(path, (Class<Configurable>) clazz);
    }
}
