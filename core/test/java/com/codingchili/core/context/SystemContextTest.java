package com.codingchili.core.context;

import io.vertx.core.DeploymentOptions;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.Async;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.Timeout;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import org.junit.*;
import org.junit.runner.RunWith;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.codingchili.core.configuration.system.SystemSettings;
import com.codingchili.core.files.Configurations;
import com.codingchili.core.listener.CoreHandler;
import com.codingchili.core.listener.Request;
import com.codingchili.core.logging.AbstractLogger;
import com.codingchili.core.logging.Logger;
import com.codingchili.core.testing.ContextMock;

/**
 * Tests the timers and metrics in the system context.
 */
@RunWith(VertxUnitRunner.class)
public class SystemContextTest {
    private SystemContext context;
    private OnMetricListener listener = metrics -> { };
    private SystemSettings settings;

    @Rule
    public Timeout timeout = new Timeout(10, TimeUnit.SECONDS);

    @Before
    public void setUp() {
        this.settings = Configurations.system();

        settings.getMetrics().setRate(Duration.ofMillis(100));
        settings.getMetrics().setEnabled(true);

        this.context = new ContextMock() {
            @Override
            public Logger logger(Class aClass) {
                return new AbstractLogger(getClass()) {
                    @Override
                    public void onMetricsSnapshot(JsonObject metrics) {
                        listener.onMetric(metrics);
                    }
                };
            }

            @Override
            public SystemSettings system() {
                return settings;
            }
        };
    }

    @After
    public void tearDown(TestContext test) {
        context.close().onComplete(test.asyncAssertSuccess());
    }

    @Test
    public void testMetricsEnabled(TestContext test) {
        Async async = test.async();
        this.listener = metrics -> async.complete();
    }

    @Test
    public void testMetricsDisabled(TestContext test) {
        Async async = test.async();

        settings.getMetrics().setEnabled(false);
        this.listener = metrics -> test.fail("Metrics was not disabled.");

        delayMS(async, (int) settings.getMetrics().getRate().toMillis() * 2);
    }

    @Test
    public void testCancelTimer(TestContext test) {
        Async async = test.async();

        long id = context.timer(settings.getMetrics().getRate().toMillis(), handler -> {
            test.fail("The timer was not cancelled.");
        });

        context.cancel(id);

        delayMS(async, (int) settings.getMetrics().getRate().toMillis() * 2);
    }

    @Test
    public void exceptionsDoesNotExhaustBlockingPool(TestContext test) {
        int poolSize = Configurations.system().getOptions().getInternalBlockingPoolSize();
        Async async = test.async(poolSize * 2);
        for (int i = 0; i < poolSize * 2; i++) {
            context.blocking(() -> {
                throw new RuntimeException();
            }).onComplete(complete -> async.countDown());
        }
    }

    private void delayMS(Async async, int ms) {
        context.timer(ms, handler -> async.complete());
    }

    @Test
    public void testTimerCalled(TestContext test) {
        Async async = test.async();
        context.timer(1, event -> async.complete());
    }

    @Test
    public void testPeriodic(TestContext test) {
        Async async = test.async();
        AtomicInteger countdown = new AtomicInteger(3);
        int interval = 50;

        context.periodic(TimerSource.of(interval).setName("test"), event -> {
            countdown.getAndDecrement();
        });

        context.timer(185, event -> {
            test.assertTrue(0 == countdown.get());
            async.complete();
        });
    }

    @Test
    public void testPeriodicIntervalChanged(TestContext test) {
        Async async = test.async();
        AtomicInteger countdown = new AtomicInteger(3);
        AtomicInteger interval = new AtomicInteger(50);

        // assert the periodic is only triggered twice.
        context.timer(400, event -> {
            test.assertEquals(1, countdown.get());
            async.complete();
        });

        // executes once, timer changes, executes again, notices change.
        context.periodic(TimerSource.of(interval::get).setName("test"), event -> {
            interval.set(1000);
            countdown.decrementAndGet();
        });
    }

    @Test
    public void aDeployableChoosesItsOptions(TestContext test) {
        // a handler is deployed in a cluster listener, which passes the options of the handler on.
        var started = new AtomicReference<String>();
        context.handler(() -> new WorkerHandler(started)).onComplete(test.asyncAssertSuccess(id -> {
            test.assertNotNull(started.get(), "started on a worker context");
            test.assertTrue(started.get().startsWith(WorkerHandler.POOL), "on a thread of its pool: " + started.get());
        }));
    }

    /**
     * Deployed on a worker context of a named pool: records the thread it started on.
     */
    private static class WorkerHandler implements CoreHandler<Request>, DeploymentAware {
        private static final String POOL = "system-context-test";
        private final AtomicReference<String> started;

        private WorkerHandler(AtomicReference<String> started) {
            this.started = started;
        }

        @Override
        public String address() {
            return POOL;
        }

        @Override
        public void handle(Request request) {
        }

        @Override
        public int instances() {
            return 1;
        }

        @Override
        public DeploymentOptions options(DeploymentOptions options) {
            return options.setThreadingModel(ThreadingModel.WORKER).setWorkerPoolName(POOL).setWorkerPoolSize(1);
        }

        @Override
        public void start(Promise<Void> start) {
            if (Vertx.currentContext().isWorkerContext()) {
                started.set(Thread.currentThread().getName());
            }
            start.complete();
        }
    }

    @FunctionalInterface
    interface OnMetricListener {
        void onMetric(JsonObject metrics);
    }
}
