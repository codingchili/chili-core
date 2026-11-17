package com.codingchili.core.context;

import io.vertx.core.*;

import com.codingchili.core.files.Configurations;
import com.codingchili.core.listener.*;
import com.codingchili.core.logging.Logger;

/**
 * A wrapper for the Vertx api to a deployable service/handler/listener in chili-core.
 * Avoids having to deal with vertx specifics where it is not required.
 */
class CoreVerticle extends VerticleBase {
    private final CoreContext core;
    private final CoreDeployment deployment;
    private final Logger logger;

    public CoreVerticle(CoreDeployment deployment, CoreContext core) {
        this.deployment = deployment;
        this.core = core;
        this.logger = core.logger(core.getClass());
    }

    @Override
    public Future<?> start() {
        // the configuration of a service is loaded on the blocking pool before it is initialized.
        Future<Void> preload = (deployment instanceof CoreService service)
                ? Configurations.preload(core, service.configurations())
                : Future.succeededFuture();

        return preload.compose(loaded -> {
            Promise<Void> promise = Promise.promise();
            try {
                deployment.init(core);
                deployment.start(promise);
            } catch (Throwable e) {
                // a deployment that cannot start fails with the cause.
                promise.tryFail(e);
            }
            return promise.future();
        }).onSuccess(done -> {
            if (deployment instanceof CoreService) {
                logger.onServiceStarted((CoreService) deployment);
            } else if (deployment instanceof CoreListener) {
                logger.onListenerStarted((CoreListener) deployment);
            }
        });
    }

    @Override
    public Future<?> stop() {
        Promise<Void> promise = Promise.promise();
        try {
            deployment.stop(promise);
        } catch (Throwable e) {
            promise.tryFail(e);
        }

        return promise.future().onSuccess(done -> {
            if (deployment instanceof CoreService) {
                logger.onServiceStopped((CoreService) deployment);
            } else if (deployment instanceof CoreListener) {
                logger.onListenerStopped((CoreListener) deployment);
            }
        });
    }
}
