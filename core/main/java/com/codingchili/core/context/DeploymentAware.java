package com.codingchili.core.context;

import io.vertx.core.DeploymentOptions;

/**
 * Indicates that a deployable unit is capable of providing deployment options.
 */
public interface DeploymentAware {

    /**
     * @return number of instances to deploy of the given deployable.
     */
    int instances();

    /**
     * @param options the options of the deployment, with the {@link #instances()} set.
     * @return the options to deploy with: the given ones by default. A deployable may change them, for example to
     * run on a worker context ({@link io.vertx.core.ThreadingModel#WORKER}: its tasks run one at a time, in order)
     * on a named worker pool of its own.
     */
    default DeploymentOptions options(DeploymentOptions options) {
        return options;
    }
}
