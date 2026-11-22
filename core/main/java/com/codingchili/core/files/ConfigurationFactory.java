package com.codingchili.core.files;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import com.codingchili.core.configuration.CoreStrings;
import com.codingchili.core.context.CoreRuntimeException;
import com.codingchili.core.files.exception.NoFileStoreRegisteredException;
import com.codingchili.core.files.exception.NoSuchResourceException;

/**
 * Supports reading/writing to multiple configuration formats.
 */
public class ConfigurationFactory {
    /**
     * The system property that names a directory laid over the configuration directory ({@code conf/}): a file
     * of it takes the place of the file of the same path under {@code conf/}, as a whole (no keys are merged). Read
     * and written files resolve to it, see {@link #resolve(String)}. The environment variable {@link #OVERRIDE_ENV} is
     * used when the property is not set.
     */
    public static final String OVERRIDE_PROPERTY = "override.dir";
    public static final String OVERRIDE_ENV = "OVERRIDE_DIR";
    private static final String HIDDEN_FILE_PREFIX = ".";
    private static final Map<String, FileStore> implementations = new HashMap<>();

    static {
        add(new JsonFileStore());
        add(new YamlFileStore());
    }

    /**
     * @param store the new implementation to add.
     */
    public static void add(FileStore store) {
        store.getExtensions().forEach(ext -> implementations.put(ext, store));
    }

    /**
     * @return a set of all supported file extensions. The file
     * extension should include the dot if appropriate, for example .yaml.
     */
    public static Set<String> supported() {
        Set<String> supported = new HashSet<>();
        implementations.values().forEach(implementation -> {
            supported.addAll(implementation.getExtensions());
        });
        return supported;
    }

    /**
     * @param path contains the file extension that is mapped to a filestore implementation
     * @return a filestore that is capable of handling the file extension, throws an
     * exception if none is registered.
     */
    public static FileStore get(String path) {
        Optional<String> extension = extension(path);

        if (extension.isPresent()) {
            if (implementations.containsKey(extension.get())) {
                return implementations.get(extension.get());
            } else {
                throw new NoFileStoreRegisteredException(path, extension.get());
            }
        } else {
            throw new NoFileStoreRegisteredException(path, "<missing>");
        }
    }

    /**
     * Reads a JsonObject from a specified application-relative path.
     *
     * @param path the path from where to load the json object. If the file does not exist
     *             or if it does not contain an extension - all supported extensions will
     *             be attempted.
     * @return the loaded json object.
     */
    public static JsonObject readObject(String path) {
        AtomicReference<String> detectedExtension = new AtomicReference<>("");
        Optional<Buffer> buffer = new Resource(resolve(path)).read();

        // not found - attempt all supported extensions.
        if (buffer.isEmpty()) {
            // but only if the path does not include an extension.
            if (extension(path).isEmpty()) {
                buffer = supported().stream()
                        .map(extension -> {
                            detectedExtension.set(extension);
                            return new Resource(resolve(path + extension)).read();
                        })
                        .filter(Optional::isPresent)
                        .findFirst().orElse(Optional.empty());
            }

            if (buffer.isEmpty()) {
                throw new NoSuchResourceException(path);
            }
        }
        try {
            return get(path + detectedExtension.get()).readObject(buffer.get());
        } catch (Exception e) {
            throw new ConfigurationParseException(path, e);
        }
    }

    /**
     * Lists all items in the given directory of type file.
     *
     * @param directory the directory to enumerate
     * @param subdirs   include subdirectories to the given directory.
     * @return a list of absolute file paths.
     */
    public static Stream<String> enumerate(String directory, boolean subdirs) {
        File[] files = new File(directory).listFiles(file -> !file.isDirectory() || subdirs);

        if (files == null) {
            return Stream.empty();
        } else {
            return Arrays.stream(files)
                    .parallel()
                    .filter(file -> !file.getName().startsWith(HIDDEN_FILE_PREFIX))
                    .flatMap(file -> {
                        if (file.isDirectory()) {
                            return enumerate(file.getPath(), subdirs);
                        } else {
                            return Stream.of(file.getPath());
                        }
                    }).filter(Objects::nonNull);
        }
    }

    /**
     * Like {@link #readDirectory(String)} but includes all subdirectories not starting with a '.'
     *
     * @param path the path to a directory tree to read.
     * @return a list of json objects where each object corresponds to a file.
     */
    public static Stream<JsonObject> readDirectoryTree(String path) {
        return enumerate(path, true)
                .map(ConfigurationFactory::readObject);
    }

    /**
     * Reads a directory of json-files formatted as JsonObjects, ignores files starting with a '.'
     *
     * @param path the application-relative directory to read from.
     * @return a list of json objects where each object corresponds to a file.
     * returns nothing when more than zero files fails to load.
     */
    public static Stream<JsonObject> readDirectory(String path) {
        return enumerate(path, false)
                .map(ConfigurationFactory::readObject);
    }

    /**
     * Writes a json-object to the given path. The file is replaced at once: the object is written to a temporary
     * file next to it (a hidden file, ignored by {@link #readDirectory(String)}) which is then moved over the target,
     * so that a reader, such as a configuration reload, never reads half a file. Where the target cannot be
     * replaced by a move (a file mounted on its own), it is written in place.
     *
     * @param json   the json-object to write.
     * @param target the path to where the json-object is written to.
     * @throws RuntimeException on failure to write.
     */
    public static void writeObject(JsonObject json, String target) {
        target = resolveWrite(target);
        Path path = Paths.get(target).toAbsolutePath();
        boolean pathExists = path.getParent().toFile().exists() || path.getParent().toFile().mkdirs();

        if (pathExists) {
            FileStore store = get(target);
            Path temporary = path.resolveSibling("." + path.getFileName() + "." + UUID.randomUUID() + ".tmp");
            try {
                store.writeObject(json, temporary);
                keepPermissions(path, temporary);
                replace(temporary, path);
            } catch (IOException | CoreRuntimeException e) {
                store.writeObject(json, path);
            } finally {
                temporary.toFile().delete();
            }
        } else {
            throw new CoreRuntimeException(CoreStrings.getErrorCreateDirectory(target));
        }
    }

    // the replaced file keeps the permissions of the file it replaces (configuration files may hold secrets).
    private static void keepPermissions(Path existing, Path replacement) {
        try {
            if (Files.exists(existing)) {
                Files.setPosixFilePermissions(replacement, Files.getPosixFilePermissions(existing));
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // not a posix file system: the default permissions.
        }
    }

    private static void replace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Deletes the file at the given path.
     *
     * @param path to the file to be deleted.
     * @return true if the file was deleted successfully.
     */
    public static boolean delete(String path) {
        File file = new File(resolveWrite(path));
        return file.delete();
    }

    private static Optional<String> extension(String path) {
        int index = path.lastIndexOf(".");

        if (index > 0) {
            return Optional.of(path.substring(index, path.length()));
        } else {
            return Optional.empty();
        }
    }

    /**
     * @param path the path to a file to check if it exists.
     * @return true if the file exists.
     */
    public static boolean exists(String path) {
        return present(path) || overrides(path).filter(ConfigurationFactory::present).isPresent();
    }

    // checks the file as it is, without the override.
    private static boolean present(String path) {
        boolean exists = Paths.get(path).toFile().exists();

        // make sure to check all supported file extensions if none is provided.
        if (extension(path).isEmpty()) {
            exists = supported().stream()
                    .anyMatch(ext -> Paths.get(path + ext)
                            .toFile().exists()
                    );
        }
        return exists;
    }

    /**
     * @return the directory laid over the configuration directory: the system property {@link #OVERRIDE_PROPERTY},
     * else the environment variable {@link #OVERRIDE_ENV}; empty when neither is set.
     */
    public static Optional<String> overrideDirectory() {
        String directory = System.getProperty(OVERRIDE_PROPERTY);
        if (directory == null || directory.isBlank()) {
            directory = System.getenv(OVERRIDE_ENV);
        }
        return (directory == null || directory.isBlank()) ? Optional.empty() : Optional.of(directory.trim());
    }

    // the path of the same file in the override directory, for a path under the configuration directory.
    private static Optional<String> overrides(String path) {
        if (path == null || !path.startsWith(CoreStrings.DIR_CONFIG)) {
            return Optional.empty();
        }
        return overrideDirectory().map(directory -> directory.replaceAll("[/\\\\]+$", "")
                + CoreStrings.DIR_SEPARATOR + path.substring(CoreStrings.DIR_CONFIG.length()));
    }

    /**
     * Where a configuration file is read from. A game or a deployment lays its own files over the configuration
     * of the engine by naming a directory ({@link #OVERRIDE_PROPERTY}): a file that exists there takes the place of the
     * file of the same path under {@code conf/} as a whole, nothing is merged; the others are read from {@code conf/}.
     *
     * @param path the path of a configuration file under {@code conf/}, with or without the extension.
     * @return the path in the override directory if the file exists there, else the path itself.
     */
    public static String resolve(String path) {
        return overrides(path).filter(ConfigurationFactory::present).orElse(path);
    }

    /**
     * Where a configuration file is written to: the override directory when there is one (what the server writes
     * belongs to the one that owns the files: the game), else the path itself.
     *
     * @param path the path of a configuration file under {@code conf/}.
     * @return the path in the override directory if it is set, else the path itself.
     */
    public static String resolveWrite(String path) {
        return overrides(path).orElse(path);
    }

    /**
     * @param file a changed file of the override directory.
     * @return the path under {@code conf/} that the file takes the place of, empty if it is not in the override directory.
     */
    static Optional<String> original(Path file) {
        return overrideDirectory().flatMap(directory -> {
            Path root = Paths.get(directory).toAbsolutePath().normalize();
            Path changed = file.toAbsolutePath().normalize();
            return changed.startsWith(root) ? Optional.of(CoreStrings.DIR_CONFIG
                    + root.relativize(changed).toString().replace('\\', '/')): Optional.empty();
        });
    }
}
