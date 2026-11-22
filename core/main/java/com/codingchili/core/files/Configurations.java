package com.codingchili.core.files;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import com.codingchili.core.configuration.Configurable;
import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.configuration.Durations;
import com.codingchili.core.configuration.exception.InvalidConfigurableException;
import com.codingchili.core.configuration.system.*;
import com.codingchili.core.context.CoreContext;
import com.codingchili.core.context.StartupListener;
import com.codingchili.core.context.TimerSource;
import com.codingchili.core.files.exception.*;
import com.codingchili.core.logging.ConsoleLogger;
import com.codingchili.core.logging.Logger;
import com.codingchili.core.protocol.Serializer;
import com.codingchili.core.security.EncryptedValue;

import static com.codingchili.core.configuration.CoreStrings.*;

/**
 * <p>
 * Handles loading and parsing of the configuration files.
 * <p>
 * A loaded configurable is a snapshot: never change what {@link #get(String, Class)} returns. A reload of a
 * changed file reads and parses it on the blocking pool and then replaces the snapshot of the path at once,
 * a file that fails to parse keeps the previous snapshot. Services load their files before they are used, with
 * {@link #preload(CoreContext, Map)} or {@link #load(CoreContext, String, Class)}, so that {@link #get(String, Class)}
 * is a map lookup on the event loop.
 */
public abstract class Configurations {
    private static final ConcurrentHashMap<String, ConfigEntry> configs = new ConcurrentHashMap<>();
    // one lock per path: files of different paths are read in parallel, two reads of a path are one.
    private static final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    // the paths that were read on an event loop, logged once each.
    private static final Set<String> blockingLogged = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, List<ReloadListener>> reloadListeners = new ConcurrentHashMap<>();
    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    // the files that were loaded with encrypted values: never saved, that would write the decrypted values.
    private static final Set<String> encrypted = ConcurrentHashMap.newKeySet();
    private static Logger logger = new ConsoleLogger(Configurations.class);

    /*
      When uninitialized default in-memory configuration is used, this configuration is
      flushed on initialization. This allows testing against the default configuration and
      without file access or modification to configuration paths when testing.
      Also allows configuration files to not be present at startup and reset.
     */
    static {
        init();
        reloadAll();

        StartupListener.subscribe(core -> {
            if (initialized.get()) {
                logger.onAlreadyInitialized();
            } else {
                logger = core.logger(Configurations.class);

                if (system().isConfigurationReload()) {
                    new FileWatcherBuilder(core)
                            .rate(TimerSource.of(Configurations::getConfigurationPoll))
                            .onDirectory(Paths.get(launcher().getConfigurationDirectory()).toString())
                            .withListener(new ConfigurationFileWatcher())
                            .blocking()
                            .build();

                    // the files laid over the configuration (ConfigurationFactory.OVERRIDE_PROPERTY) reload as well.
                    ConfigurationFactory.overrideDirectory().filter(directory -> new File(directory).isDirectory())
                            .ifPresent(directory -> new FileWatcherBuilder(core)
                                    .rate(TimerSource.of(Configurations::getConfigurationPoll))
                                    .onDirectory(Paths.get(directory).toString())
                                    .withListener(new ConfigurationFileWatcher())
                                    .blocking()
                                    .build());
                } else {
                    logger.onReloadDisabled(ID_CONFIGURATION);
                }

                initialized.set(true);
            }
        });
    }

    private static void init() {
        configs.put(PATH_LAUNCHER, new ConfigEntry(new LauncherSettings(), LauncherSettings.class));
        configs.put(PATH_SECURITY, new ConfigEntry(new SecuritySettings(), SecuritySettings.class));
        configs.put(PATH_SYSTEM, new ConfigEntry(new SystemSettings(), SystemSettings.class));
        configs.put(PATH_STORAGE, new ConfigEntry(new StorageSettings(), StorageSettings.class));
    }

    private static void reloadAll() {
        loaded().forEach(configurable -> reload(configurable.getPath()));
    }

    private static int getConfigurationPoll() {
        return Durations.millis(system().getConfigurationPoll());
    }

    /**
     * Gets the configurable of the path: the loaded snapshot, else it is read and parsed on the calling thread.
     * Services preload their files, a file read here on an event loop is logged once per path as
     * {@link CoreStrings#LOG_CONFIGURATION_BLOCKING}.
     *
     * @param <T>   type of the configurable bound by clazz
     * @param path  the path to the json configuration.
     * @param clazz a class with settings that extends a Configurable.
     * @return an instantiated configurable, never modify it.
     */
    public static <T extends Configurable> T get(String path, Class<T> clazz) {
        if (path == null) {
            throw new InvalidConfigurationPath(clazz);
        }
        T config = lookup(path, clazz);

        if (config == null) {
            long start = System.nanoTime();
            boolean loaded = false;

            // if not loaded: the lock of the path avoids multiple loads of a single file.
            synchronized (locks.computeIfAbsent(path, key -> new Object())) {
                // check again: for the second and later threads waiting.
                config = lookup(path, clazz);

                if (config == null) {
                    config = load(path, clazz);
                    loaded = true;
                }
            }
            if (loaded && Context.isOnEventLoopThread() && blockingLogged.add(path)) {
                logger.onConfigurationBlocking(path, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            }
        }
        return config;
    }

    /**
     * Loads the configurable of the path on the blocking pool, unless it is loaded already. The future
     * completes on the context of the caller.
     *
     * @param core  the context to read the file on.
     * @param path  the path to the configuration file.
     * @param clazz the configurable class of the file.
     * @param <T>   the type of the configurable.
     * @return a future completed with the configurable.
     */
    public static <T extends Configurable> Future<T> load(CoreContext core, String path, Class<T> clazz) {
        if (path == null) {
            return Future.failedFuture(new InvalidConfigurationPath(clazz));
        }
        T config = lookup(path, clazz);

        if (config != null) {
            return Future.succeededFuture(config);
        } else {
            // the lock of the path in get makes a second load of the path wait for the first read.
            return core.blocking(() -> get(path, clazz));
        }
    }

    /**
     * Loads the configuration files that are not loaded yet, in parallel on the blocking pool. Services
     * call it when they start, so that later calls to {@link #get(String, Class)} don't read files.
     *
     * @param core           the context to read the files on.
     * @param configurations the paths of the files and their configurable class.
     * @return a future completed when all files are loaded, failed when one of them fails to load.
     */
    public static Future<Void> preload(CoreContext core, Map<String, Class<? extends Configurable>> configurations) {
        List<Future<?>> loads = new ArrayList<>();
        configurations.forEach((path, clazz) -> {
            if (lookup(path, clazz) == null) {
                loads.add(load(core, path, clazz));
            }
        });
        return Future.all(loads).mapEmpty();
    }

    /**
     * Gets the configurable of the path if it is loaded, never reads a file.
     *
     * @param path  the path to the configuration file.
     * @param clazz the configurable class of the file.
     * @param <T>   the type of the configurable.
     * @return the loaded configurable, empty when the path is not loaded (or loaded as another class).
     */
    public static <T extends Configurable> Optional<T> cached(String path, Class<T> clazz) {
        return Optional.ofNullable(lookup(path, clazz));
    }

    /**
     * Registers a listener that is called with the new snapshot of the path after a reload replaced it,
     * on the context that registered it.
     *
     * @param core     the context to call the listener on.
     * @param path     the path of the configuration file.
     * @param clazz    the configurable class of the file.
     * @param listener called with the new snapshot.
     * @param <T>      the type of the configurable.
     * @return a registration that removes the listener when cancelled.
     */
    public static <T extends Configurable> Registration onReload(CoreContext core, String path, Class<T> clazz,
                                                                 Consumer<T> listener) {
        ReloadListener reload = new ReloadListener(core.vertx().getOrCreateContext(), clazz, listener);
        reloadListeners.compute(path, (key, listeners) -> {
            listeners = (listeners == null) ? new CopyOnWriteArrayList<>() : listeners;
            listeners.add(reload);
            return listeners;
        });
        return () -> reloadListeners.computeIfPresent(path, (key, listeners) -> {
            listeners.remove(reload);
            return listeners.isEmpty() ? null : listeners;
        });
    }

    /**
     * @param logger replaces the logger of the configurations, for tests.
     */
    static void setLogger(Logger logger) {
        Configurations.logger = logger;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Configurable> T lookup(String path, Class<T> clazz) {
        ConfigEntry entry = configs.get(path);
        if (entry != null && entry.clazz.equals(clazz)) {
            return (T) entry.configurable;
        } else {
            return null;
        }
    }

    /**
     * Inserts a configuration file from memory into the configuration store.
     *
     * @param configurable the configurable to be stored.
     */
    public static void put(Configurable configurable) {
        configs.put(configurable.getPath(), new ConfigEntry(configurable, configurable.getClass()));
    }

    /**
     * Disables monitoring of changes, saves all configurations back to disk.
     */
    static void shutdown() {
        initialized.set(false);
        saveAll();
        init();
    }

    private static void saveAll() {
        loaded().forEach(Configurations::save);
    }

    /**
     * Reads a configurable from the given path into loaded configurables. If the
     * given path does not resolve to a configuration file the configuration file
     * is instead instantiated from the given class. The snapshot is built before it
     * replaces the loaded one of the path.
     *
     * @param path  the path to the class to instantiate.
     * @param clazz the configurable class on the path.
     */
    private static <T extends Configurable> T load(String path, Class<T> clazz) {
        boolean defaultsLoaded = false;
        JsonObject fields = null;
        T config;

        if (ConfigurationFactory.exists(path)) {
            try {
                JsonObject json = ConfigurationFactory.readObject(path);
                // values written as enc:... are opened with the key of this node; a value it can't open fails the
                // load of this file (naming the file and key), files of services that don't run here aren't loaded.
                if (EncryptedValue.open(path, json)) {
                    encrypted.add(path);
                } else {
                    encrypted.remove(path);
                }
                fields = json;
                config = Serializer.unpack(json, clazz);
            } catch (NoSuchResourceException e) {
                logger.onFileLoadError(CoreStrings.getFileReadError(path));
                throw e;
            }
        } else {
            try {
                config = clazz.<T>getConstructor().newInstance();
                defaultsLoaded = true;
            } catch (ReflectiveOperationException e) {
                logger.onInvalidConfigurable(clazz);
                throw new InvalidConfigurableException(clazz);
            }
        }
        config.setPath(path);
        configs.put(path, new ConfigEntry(config, clazz));

        if (fields != null) {
            // which files the services of this JVM load: a file of another service with secrets is reported.
            ConfigurationGuard.loaded(path, fields.fieldNames());
        }

        if (defaultsLoaded) {
            if (!clazz.getName().equals(LauncherSettings.class.getName())) {
                // we cannot warn if the launcher defaults are loaded.
                if (launcher().isWarnOnDefaultsLoaded()) {
                    logger.onConfigurationDefaultsLoaded(path, clazz);
                }
            }
        } else {
            logger.onFileLoaded(path);
        }
        return config;
    }

    public static void reset() {
        configs.clear();
        encrypted.clear();
        blockingLogged.clear();
        reloadListeners.clear();
        ConfigurationGuard.reset();
        init();
        saveAll();
    }

    /**
     * Checks if an alternate file with the same name exists in another folder.
     *
     * @param rootDir     The root dir is the union of the path and override.
     * @param filePath    The file to check if exists in another directory.
     * @param overrideDir The other directory to check in.
     * @return a path to the overridden resource if exists or the filePath itself.
     */
    public static String override(String rootDir, String overrideDir, String filePath) {
        String overrideFile = filePath.replace(rootDir, overrideDir);

        File override = Paths.get(overrideFile).toFile();

        if (override.exists()) {
            return CoreStrings.format(override.toPath());
        } else {
            return filePath;
        }
    }

    /**
     * Reloads a configuration file from specified path: the new snapshot replaces the loaded one and the
     * listeners of {@link #onReload} are called with it. A file that fails to load keeps the loaded snapshot.
     * Called on the blocking pool by the file watcher.
     *
     * @param path of the configurable to reload.
     */
    @SuppressWarnings("unchecked")
    static void reload(String path) {
        ConfigEntry entry = configs.get(path);

        if (entry != null) {
            Configurable config;
            try {
                config = load(path, entry.clazz);
            } catch (RuntimeException e) {
                // the previous snapshot stays.
                logger.onError(e);
                return;
            }
            List<ReloadListener> listeners = reloadListeners.get(path);
            if (listeners != null) {
                listeners.forEach(listener -> listener.notify(config));
            }
        }
    }

    /**
     * Reloads a configuration file that has been changed or removed on disk, unless reloading is disabled
     * in the system settings. The setting is read from the loaded configuration, which means that once
     * disabled it cannot be enabled again by changing the system configuration file.
     *
     * @param path of the configurable that changed.
     */
    static void onChanged(String path) {
        if (system().isConfigurationReload()) {
            reload(path);
        }
    }

    /**
     * Saves a configuration to file without updating the cache.
     *
     * @param configurable the configurable to be written.
     */
    static void save(Configurable configurable) {
        if (encrypted.contains(configurable.getPath())) {
            logger.log(CoreStrings.getEncryptedConfigurationNotSaved(configurable.getPath()));
            return;
        }
        ConfigurationFactory.writeObject(configurable.serialize(), configurable.getPath());
        logger.onFileSaved(ID_CONFIGURATION, configurable.getPath());
    }

    /**
     * Get all loaded configurables, useful for modifying them before saving.
     *
     * @return a list of all the configurables loaded.
     */
    public static Collection<Configurable> loaded() {
        ArrayList<Configurable> loaded = new ArrayList<>();
        configs.values().forEach(entry -> loaded.add(entry.configurable));
        return loaded;
    }

    /**
     * List all available configuration files.
     *
     * @param path root path to search from.
     * @return a list of paths to configuration files.
     */
    public static Collection<String> available(String path) {
        try {
            return Files.walk(Paths.get(path))
                    .filter(file -> !file.toFile().isDirectory())
                    .map(Path::toString)
                    .map(text -> text.replaceAll("\\\\", CoreStrings.DIR_SEPARATOR))
                    .collect(Collectors.toList());
        } catch (IOException e) {
            throw new FileReadException(path);
        }
    }

    /**
     * List all available configuration files from the server configuration root.
     *
     * @return a list of paths to configuration files.
     */
    static Collection<String> available() {
        return available("");
    }

    /**
     * Clears all loaded configuration and reloads on next get.
     */
    static void unload() {
        configs.clear();
        init();
        logger.onCacheCleared(ID_CONFIGURATION);
    }

    /**
     * @return system settings stored in the cache.
     */
    public static SystemSettings system() {
        return get(PATH_SYSTEM, SystemSettings.class);
    }

    /**
     * @return security settings from the cache.
     */
    public static SecuritySettings security() {
        return get(PATH_SECURITY, SecuritySettings.class);
    }

    /**
     * @return launcher settings stored in the cache.
     */
    public static LauncherSettings launcher() {
        return get(PATH_LAUNCHER, LauncherSettings.class);
    }

    /**
     * @return storage settings stored in the cache.
     */
    public static StorageSettings storage() {
        return get(PATH_STORAGE, StorageSettings.class);
    }

    /**
     * @param plugin the plugin to get configurations for.
     * @return storage settings for the given plugin
     */
    public static RemoteStorage storage(Class<?> plugin) {
        return storage().getSettingsForPlugin(plugin);
    }

    private static class ConfigurationFileWatcher implements FileStoreListener {
        @Override
        public void onFileModify(Path path) {
            Configurations.onChanged(key(path));
        }

        @Override
        public void onFileRemove(Path path) {
            Configurations.onChanged(key(path));
        }

        // a file of the override directory is the configuration under conf/ that it takes the place of.
        private static String key(Path path) {
            return ConfigurationFactory.original(path)
                    .orElseGet(() -> path.toString().replaceAll("\\\\", DIR_ROOT));
        }
    }

    /**
     * A listener registered with {@link #onReload}.
     */
    @FunctionalInterface
    public interface Registration {
        /**
         * Removes the listener, it is not called for later reloads.
         */
        void cancel();
    }

    private record ReloadListener(Context context, Class<?> clazz, Consumer<? extends Configurable> listener) {
        @SuppressWarnings("unchecked")
        void notify(Configurable config) {
            if (clazz.isInstance(config)) {
                context.runOnContext(done -> ((Consumer<Configurable>) listener).accept(config));
            }
        }
    }

    private static class ConfigEntry {
        final Configurable configurable;
        final Class clazz;

        ConfigEntry(Configurable configurable, Class clazz) {
            this.configurable = configurable;
            this.clazz = clazz;
        }
    }
}