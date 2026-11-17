package com.codingchili.core.logging;

import io.vertx.core.json.JsonObject;

import java.util.function.Supplier;

import com.codingchili.core.listener.CoreListener;
import com.codingchili.core.listener.CoreService;


/**
 * Interface to generate logging messages.
 */
public interface Logger extends JsonLogger, StringLogger {

    /**
     * Creates a logging event using the loggers level.
     *
     * @param name the name of the event.
     * @return a LogMessage with a generated event, level, timestamp and context.
     */
    LogMessage event(String name);

    /**
     * Creates a logging event using a provided logger level.
     *
     * @param name  the name of the event.
     * @param level the level.
     * @return a LogMessage with a generated event, level, timestamp and context.
     */
    LogMessage event(String name, LogLevel level);

    /**
     * Emit when multiple attempts to initialize singleton.
     */
    void onAlreadyInitialized();

    /**
     * Emit when failing to load specified fileName;
     *
     * @param fileName handler of the file that failed to load
     */
    void onFileLoadError(String fileName);

    /**
     * Send METRICS_ENABLED to the logger.
     *
     * @param metrics a json object containing metrics data to be published
     */
    void onMetricsSnapshot(JsonObject metrics);

    /**
     * Throw when a requested handler was not found.
     *
     * @param target the target handler
     * @param route  the route of the handler
     */
    void onHandlerMissing(String target, String route);

    /**
     * Emit when a file has been loaded from the file-system.
     *
     * @param path a path to the loaded file.
     */
    void onFileLoaded(String path);

    /**
     * Emit when a configuration file was read and parsed on an event loop thread because it was not
     * loaded before it was used: preload it with {@link com.codingchili.core.files.Configurations#preload}
     * or use {@link com.codingchili.core.files.Configurations#load}. Emitted once per path.
     *
     * @param path the path of the configuration file.
     * @param ms   the time it took to load it, in milliseconds.
     */
    void onConfigurationBlocking(String path, long ms);

    /**
     * Emit when a configuration was not found on disk and its defaults was
     * loaded from memory.
     *
     * @param path  the path to the configurable that was not found.
     * @param clazz the class of the configurable.
     */
    void onConfigurationDefaultsLoaded(String path, Class<?> clazz);

    /**
     * Throw when a configuration was not found and the attempt to instantiate
     * default configuration from the given class has error.
     *
     * @param clazz a class that is not of Configurable type.
     */
    void onInvalidConfigurable(Class<?> clazz);

    /**
     * Emit when the cache of a component has been cleared.
     *
     * @param component the handler of the component.
     */
    void onCacheCleared(String component);

    /**
     * Emit when configuration is not reloaded when files change, as it has been disabled.
     *
     * @param component the component that is not reloaded.
     */
    void onReloadDisabled(String component);

    /**
     * Emit when a file has been saved to file.
     *
     * @param component the component that saved the file.
     * @param path      to the saved file.
     */
    void onFileSaved(String component, String path);

    /**
     * Emit when error to save file.
     *
     * @param fileName handler of the entity that failed saving.
     */
    void onFileSaveError(String fileName);

    /**
     * Log general errors.
     *
     * @param cause the cause for throw.
     */
    void onError(Throwable cause);


    /**
     * Emit when the interval of a periodic timer has changed.
     *
     * @param name     handler of the timer that changed interval
     * @param initial  the previous value of the interval
     * @param interval the new interval of the timer
     */
    void onTimerSourceChanged(String name, int initial, int interval);

    /**
     * Emit when a property in the security configuration is misconfigured.
     *
     * @param target     the handler of the target that is missing the requested property identifier.
     * @param identifier the secret that was requested
     */
    void onSecurityDependencyMissing(String target, String identifier);

    /**
     * Emit when a new server has started.
     *
     * @param service the service that was started
     */
    void onServiceStarted(CoreService service);

    /**
     * Emit when a server has stopped.
     *
     * @param service the service that was stopped
     */
    void onServiceStopped(CoreService service);

    /**
     * @param cause the reason why the name has failed.
     */
    void onServiceFailed(Throwable cause);

    /**
     * called when a listener is started.
     *
     * @param listener the listener that was started
     */
    void onListenerStarted(CoreListener listener);

    /**
     * called when a listener is stopped.
     *
     * @param listener the listener that was stopped
     */
    void onListenerStopped(CoreListener listener);

    /**
     * Sets a metadata value on the logger.
     *
     * @param key   the key to put the metadata value in.
     * @param value a supplier invoked when an event is created.
     * @return fluent.
     */
    Logger setMetadataValue(String key, Supplier<Object> value);

    /**
     * Sets a metadata value on the logger.
     *
     * @param name a supplier to a metadata object that will be merged into
     *              the root node when an event is created..
     * @param value the dynamic metadata to add to log events.
     * @return fluent.
     */
    Logger setMetadata(String name, Supplier<Object> value);

    /**
     * @param nameOrKey removes metadata with a matching name or key.
     * @return fluent.
     */
    Logger removeMetadata(String nameOrKey);

    /**
     * Shuts down the logger instance, frees any resources such as files or thread pools.
     */
    void close();
}
