package com.codingchili.core.files;

import io.vertx.core.Context;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

import com.codingchili.core.context.CoreContext;
import com.codingchili.core.context.TimerSource;
import com.codingchili.core.logging.Logger;

import static java.nio.file.StandardWatchEventKinds.*;

/**
 * Watches changes to files in a registered directory and all its subdirectories.
 * <p>
 * All file watchers share a single thread that blocks on the {@link WatchService} and is woken by
 * the operating system, an idle watcher does not poll and does not allocate. Changes are collected
 * for a short time before the listener is notified so that a burst of events for one file, as
 * emitted by most editors on save, results in a single notification.
 */
public class FileWatcher {
    /**
     * the longest time that a change is held back before the listeners are notified.
     */
    static final int MAX_DEBOUNCE_MS = 500;
    private final CoreContext context;
    private final Logger logger;
    // only accessed by the watch thread.
    private Map<Path, Boolean> changes = new LinkedHashMap<>();
    private volatile boolean stopped = false;
    protected FileStoreListener listener;
    protected String directory;
    protected TimerSource rate;
    protected boolean blocking;
    // the context of the blocking listener: its ordered tasks run one at a time, in the order of the changes.
    private Context ordered;

    FileWatcher(CoreContext context) {
        this.context = context;
        this.logger = context.logger(getClass());
    }

    /**
     * Creates a new file watcher builder.
     *
     * @param core the core context to run on.
     * @return a new builder instance.
     */
    public static FileWatcherBuilder builder(CoreContext core) {
        return new FileWatcherBuilder(core);
    }

    /**
     * Stops the filewatcher.
     */
    public void stop() {
        stopped = true;
        WatchRegistry.unregister(this);
    }

    void initialize() {
        if (blocking) {
            // created here: from the watch thread every runOnContext would get a new context.
            ordered = context.vertx().getOrCreateContext();
        }
        try {
            Path path = Paths.get(directory);

            if (path.toFile().exists()) {
                Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                        WatchRegistry.register(FileWatcher.this, dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        } catch (IOException e) {
            logger.onError(e);
        }
    }

    /**
     * Collects the events of a watched directory, the most recent event of each file is kept.
     * Called by the watch thread.
     *
     * @param directory the directory that the events are for.
     * @param events    the events taken from its key, shared by all file watchers of the directory.
     */
    void collect(Path directory, List<WatchEvent<?>> events) {
        for (WatchEvent<?> event : events) {
            if (event.context() instanceof Path file) {
                Path path = directory.resolve(file);
                changes.remove(path);
                changes.put(path, event.kind().equals(ENTRY_DELETE));
            }
        }
    }

    /**
     * Notifies the listener of the collected changes on the context. Called by the watch thread.
     */
    void dispatch() {
        Map<Path, Boolean> batch = changes;
        changes = new LinkedHashMap<>();

        if (stopped) {
            return;
        }
        Runnable notify = () -> batch.forEach((path, removed) -> {
            if (removed) {
                listener.onFileRemove(path);
            } else if (!path.toFile().isDirectory()) {
                listener.onFileModify(path);
            }
        });
        try {
            if (blocking) {
                // ordered on the context of the watcher: two changes of a file are handled in order.
                ordered.runOnContext(done -> context.blocking(notify, true).onFailure(logger::onError));
            } else {
                context.vertx().runOnContext(done -> notify.run());
            }
        } catch (RejectedExecutionException e) {
            // the context was closed, there is nobody left to notify.
            stop();
        }
    }

    /**
     * @return the time in milliseconds to wait for more changes before notifying the listener.
     */
    int debounce() {
        return Math.min(rate.getMS(), MAX_DEBOUNCE_MS);
    }

    void setRate(TimerSource rate) {
        this.rate = rate;
    }

    void setDirectory(String directory) {
        this.directory = directory;
    }

    void setBlocking(boolean blocking) {
        this.blocking = blocking;
    }

    void setListener(FileStoreListener listener) {
        this.listener = listener;
    }
}
