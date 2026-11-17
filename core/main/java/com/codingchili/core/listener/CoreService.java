package com.codingchili.core.listener;

import java.util.Map;

import com.codingchili.core.configuration.Configurable;

/**
 * Specifies a handler bootstrapper.
 * <p>
 * A service initializes a set of handlers.
 */
public interface CoreService extends CoreDeployment {

    /**
     * @return the name of the service for logging purposes.
     */
    default String name() {
        return getClass().getName();
    }

    /**
     * The configuration files that the service reads: they are loaded on the blocking pool before the service is
     * initialized, so that its {@link #init} and {@link #start} read them with a lookup instead of on the event loop.
     * A file that fails to load fails the deployment.
     *
     * @return the paths of the files and their configurable class, none by default.
     */
    default Map<String, Class<? extends Configurable>> configurations() {
        return Map.of();
    }
}
