/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.config;

import eu.exeris.kernel.core.config.jfr.DynamicReloadEvent;
import eu.exeris.kernel.core.config.jfr.ImmutableReloadEvent;
import eu.exeris.kernel.spi.exceptions.KernelErrorCodes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Core: NIO.2 {@link WatchService}-based hot-reload driver for {@code @Dynamic} config fields.
 *
 * <h2>Architecture</h2>
 * <p>This class owns a single background Virtual Thread that blocks on
 * {@link WatchService#take()} — a blocking JVM call that parks the VT on its carrier
 * without pinning it. On file change, it delegates to
 * {@link KernelConfigRegistry#fireReload(String, String, String)} which invokes
 * all registered callbacks in order, each atomically updating its own VarHandle field.
 *
 * <h2>L0 Mandate: No ExecutorService</h2>
 * <p>The background task is started via {@code Thread.ofVirtual().start(Runnable)} —
 * a single, named Virtual Thread. Using {@code ExecutorService} or
 * {@code ScheduledThreadPoolExecutor} is banned by the Performance Contract.
 * A {@link java.util.concurrent.StructuredTaskScope} is not used here because the
 * watcher loop is a long-lived daemon, not a bounded concurrent subtask.
 *
 * <h2>Config file parsing</h2>
 * <p>This class does NOT parse the config file itself. It only reads the raw content and
 * delegates extraction to a provided {@link RawValueExtractor}. The built-in extractor is
 * intentionally NIO-only and avoids legacy java.io reader APIs.
 *
 * <h2>Zero-Downtime guarantee</h2>
 * <p>If the file cannot be read on a change event ({@code EX-CFG-1003}), the previous
 * stable value is preserved in all VarHandle fields — the watcher logs a WARNING and
 * emits a JFR {@code DynamicReloadFailedEvent}. No callback is invoked on failure.
 *
 * <h2>Mounted ConfigMaps</h2>
 * <p>Kubernetes does not write to a mounted file. It renames a link named {@code ..data} that every
 * file in the directory leads through, so that rename is the one event an update causes. The watcher
 * answers it, and an overflow of the event queue, by reading every file in the directory again. A file
 * mounted with {@code subPath} is not updated by Kubernetes and therefore never reloads.
 *
 * <h2>Lifecycle</h2>
 * <pre>
 *   start()  — registers the watch dir, starts the VT watcher loop
 *   close()  — interrupts the VT, closes the WatchService (called in shutdown())
 * </pre>
 *
 * @since 0.5
 * @see KernelConfigRegistry
 */
// CyclomaticComplexity: this class is a thin NIO.2 watcher/event pump. The branching
// comes from OS watch events and lifecycle rollback, not business logic; extracting
// helper layers here would add ceremony without reducing kernel risk.
// CloseResource: activeWatchService is closed in close() — lifecycle is explicit.
// TooManyMethods: the method count reflects two cohesive enforcement domains on one
// watch loop — @Dynamic reload dispatch and @Immutable refusal — plus lifecycle, not
// inflation; splitting them across classes would fragment a single OS-event consumer.
@SuppressWarnings({
    "PMD.CyclomaticComplexity",
    "PMD.TooManyMethods",
    "PMD.CloseResource"
})
public final class DynamicConfigFileWatcher implements AutoCloseable {

    private static final System.Logger LOG =
            System.getLogger(DynamicConfigFileWatcher.class.getName());

    // =========================================================================
    // Fields — ALL at top-of-class per DeclarationOrder
    // =========================================================================

    /** The link Kubernetes swaps to update a mounted ConfigMap or Secret. */
    private static final String CONFIG_MAP_DATA_LINK = "..data";

    /** Names Kubernetes keeps for itself in a mount: the link, its temporary form, the revisions. */
    private static final String CONFIG_MAP_INTERNAL_PREFIX = "..";

    private final Path                 watchDir;
    private final KernelConfigRegistry registry;
    private final RawValueExtractor    extractor;
    private final AtomicBoolean        running = new AtomicBoolean(false);

    /**
     * Boot-time on-disk values for {@code @Immutable} keys, used to detect a runtime
     * mutation of a sealed trust anchor. Keyed by {@code file + '\0' + key}.
     *
     * <p>Seeded once on the thread calling {@link #start()} (before the watcher VT is
     * spawned), then read/written exclusively on that single watcher VT. The
     * {@code Thread.start()} happens-before edge publishes the seeded entries safely, so a
     * plain {@link HashMap} is sufficient — no further cross-thread access occurs.
     */
    private final Map<String, String> immutableBaselines = new HashMap<>();

    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile WatchService activeWatchService;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile Thread       watcherVt;

    // =========================================================================
    // Functional interface — RawValueExtractor
    // =========================================================================

    /**
     * Functional interface for extracting a raw value from the changed config file.
     *
     * <p>Implementations MUST be pure: no side effects, no I/O beyond reading
     * the provided file path, no caching. Called on the watcher VT for each
     * registered key that matches the changed file.
     *
     * @since 0.5
     */
    @FunctionalInterface
    public interface RawValueExtractor {

        /**
         * Extracts the raw string value for {@code key} from the file at {@code filePath}.
         *
         * @param filePath absolute path to the changed config file
         * @param key      dot-path key to extract (e.g., {@code "network.idleTimeoutMillis"})
         * @return raw string value, or {@code null} if the key is absent in the file
         * @throws IOException if the file cannot be read
         */
        String extract(Path filePath, String key) throws IOException;
    }

    // =========================================================================
    // Constructor (Zero-Magic DI — pure constructor)
    // =========================================================================

    /**
     * Constructs the watcher.
     *
     * @param watchDir  directory to watch (typically {@code /etc/exeris/config})
     * @param registry  the config registry that receives reload callbacks
     * @param extractor strategy for extracting a key value from the changed file
     */
    public DynamicConfigFileWatcher(Path watchDir,
                                    KernelConfigRegistry registry,
                                    RawValueExtractor extractor) {
        this.watchDir  = Objects.requireNonNull(watchDir,  "watchDir");
        this.registry  = Objects.requireNonNull(registry,  "registry");
        this.extractor = Objects.requireNonNull(extractor, "extractor");
    }

    // =========================================================================
    // Factory
    // =========================================================================

    /**
     * Convenience factory: resolves the config directory from the process configuration
     * and builds a watcher using a simple line-based key/value extractor.
     *
     * <p>The config directory is resolved in order:
     * <ol>
     *   <li>{@code exeris.config.dir} system property</li>
     *   <li>{@code EXERIS_CONFIG_DIR} environment variable</li>
     *   <li>Default: {@code /etc/exeris/config}</li>
     * </ol>
     *
     * @param registry config registry to dispatch callbacks to
     * @return a ready-to-start watcher, or {@code null} if the config dir does not exist
     */
    public static DynamicConfigFileWatcher forRegistry(KernelConfigRegistry registry) {
        Path dir = resolveConfigDir();
        if (!Files.isDirectory(dir)) {
            LOG.log(System.Logger.Level.INFO,
                    "DynamicConfigFileWatcher: config dir ''{0}'' does not exist — hot-reload disabled",
                    dir);
            return null;
        }
        return new DynamicConfigFileWatcher(dir, registry, PropertiesExtractor.INSTANCE);
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    /**
     * Starts the background Virtual Thread that watches the config directory.
     *
     * <p>This method is idempotent — calling it twice is a no-op.
     *
     * @throws IOException if the {@link WatchService} cannot be created or the directory
     *                     cannot be registered
     */
    public void start() throws IOException {
        if (!registry.isSealed()) {
            throw new IllegalStateException("DynamicConfigFileWatcher requires a sealed KernelConfigRegistry");
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        WatchService watchService = null;
        boolean published = false;
        try {
            watchService = FileSystems.getDefault().newWatchService();
            watchDir.register(watchService,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_CREATE);
            final WatchService startedWatchService = watchService;

            // Capture the boot-time value of every sealed @Immutable key on the calling
            // thread, before the watcher VT can observe a change — so the first runtime
            // mutation is detected and refused (no seed-vs-event race).
            seedImmutableBaselines(registry.immutableRegistrations());

            Thread watcherThread = Thread.ofVirtual()
                    .name("exeris-config-watcher")
                .start(() -> watchLoop(startedWatchService));

            activeWatchService = watchService;
            watcherVt = watcherThread;
            published = true;

            LOG.log(System.Logger.Level.INFO,
                    "DynamicConfigFileWatcher: watching ''{0}''", watchDir);
        } finally {
            if (!published) {
                running.set(false);
                closeUnpublishedWatchService(watchService);
            }
        }
    }

    /**
     * Stops the watcher — interrupts the VT and closes the {@link WatchService}.
     * Called during kernel shutdown. Never throws.
     */
    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Thread currentVt = watcherVt;
        Thread currentThread = Thread.currentThread();
        if (currentVt != null && !Objects.equals(currentVt, currentThread)) {
            currentVt.interrupt();
        }
        WatchService currentWs = activeWatchService;
        if (currentWs != null) {
            try {
                currentWs.close();
            } catch (IOException ex) {
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: error closing WatchService — {0}",
                        ex.getMessage());
            }
        }
        if (currentVt != null && !Objects.equals(currentVt, currentThread)) {
            try {
                currentVt.join(2000);
                if (currentVt.isAlive()) {
                    LOG.log(System.Logger.Level.WARNING,
                            "DynamicConfigFileWatcher: watcher thread did not terminate within timeout");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: interrupted while waiting for watcher shutdown");
            }
        }
        LOG.log(System.Logger.Level.INFO, "DynamicConfigFileWatcher: stopped");
    }

    /**
     * Returns {@code true} if the watcher is currently running.
     *
     * @return running state
     */
    public boolean isRunning() {
        return running.get();
    }

    // =========================================================================
    // Watch loop — executed on the dedicated VT
    // =========================================================================

    /**
     * Blocks on {@link WatchService#take()}, dispatching each MODIFY/CREATE event
     * to {@link KernelConfigRegistry#fireReload(String, String, String)}.
     *
     * <p>{@link WatchService#take()} parks the Virtual Thread without pinning the
     * carrier — it is one of the JDK's well-known VT-safe blocking operations.
     */
    private void watchLoop(WatchService watchService) {
        final Iterable<KernelConfigRegistry.Registration> registrationsSnapshot =
                registry.registrations();
        final Iterable<KernelConfigRegistry.ImmutableRegistration> immutableSnapshot =
                registry.immutableRegistrations();
        while (running.get()) {
            WatchKey key;
            try {
                key = watchService.take();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException ex) {
                if (!running.get()) {
                    break;
                }
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: WatchService closed unexpectedly [{0}]",
                        KernelErrorCodes.EX_CFG_1003);
                break;
            }

            for (Path changedPath : changedFiles(key.pollEvents())) {
                dispatchFileChange(changedPath, changedPath.getFileName().toString(),
                        registrationsSnapshot, immutableSnapshot);
            }

            if (!key.reset()) {
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: WatchKey invalidated — directory removed?");
                break;
            }
        }
    }

    /**
     * The files to read again after {@code events}: those the events name, or every file in the
     * directory when the events cannot name them.
     */
    private List<Path> changedFiles(List<WatchEvent<?>> events) {
        List<Path> changed = new ArrayList<>();
        for (WatchEvent<?> event : events) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                return allConfigFiles();
            }
            String fileName = event.context().toString();
            if (CONFIG_MAP_DATA_LINK.equals(fileName)) {
                return allConfigFiles();
            }
            if (!fileName.startsWith(CONFIG_MAP_INTERNAL_PREFIX)) {
                changed.add(watchDir.resolve(fileName));
            }
        }
        return changed;
    }

    private List<Path> allConfigFiles() {
        try (Stream<Path> entries = Files.list(watchDir)) {
            return entries
                    .filter(entry -> !entry.getFileName().toString().startsWith(CONFIG_MAP_INTERNAL_PREFIX))
                    .filter(Files::isRegularFile)
                    .toList();
        } catch (IOException | UncheckedIOException ex) {
            LOG.log(System.Logger.Level.WARNING,
                    "DynamicConfigFileWatcher: failed to list ''{0}'' — {1} [{2}]",
                    watchDir, ex.getMessage(), KernelErrorCodes.EX_CFG_1003);
            return List.of();
        }
    }

    /**
     * For each unique key registered for {@code fileName}, reads the new value and
     * calls {@link KernelConfigRegistry#fireReload(String, String, String)}.
     *
     * <p>On read failure, logs {@code EX-CFG-1003} and emits a JFR failure event.
     * The previous stable value is preserved — no callback is invoked on failure.
     */
    @SuppressWarnings("unused") // retained for compatibility and test hooks
    private void dispatchFileChange(Path filePath, String fileName) {
        dispatchFileChange(filePath, fileName,
                registry.registrations(), registry.immutableRegistrations());
    }

    private void dispatchFileChange(Path filePath,
                                    String fileName,
                                    Iterable<KernelConfigRegistry.Registration> registrationsSnapshot,
                                    Iterable<KernelConfigRegistry.ImmutableRegistration> immutableSnapshot) {
        // Sealed trust anchors first: refuse (and audit) any runtime mutation of an
        // @Immutable key before any @Dynamic reload in the same file is applied.
        refuseImmutableReloads(filePath, fileName, immutableSnapshot);

        Set<String> seenKeys = new HashSet<>();
        for (KernelConfigRegistry.Registration registration : registrationsSnapshot) {
            if (registration.file() != null && !registration.file().equals(fileName)) {
                continue;
            }

            String key = registration.key();
            if (!seenKeys.add(key)) {
                continue;
            }

            // Defense in depth: the compile-time processor rejects a key carrying both
            // @Immutable and @Dynamic, but if a contradictory binding ever reaches the
            // runtime, the sealed intent wins — never hot-reload a guarded key.
            if (isImmutableKey(fileName, key, immutableSnapshot)) {
                continue;
            }

            try {
                String newValue = extractor.extract(filePath, key);
                if (newValue != null) {
                    registry.fireReload(fileName, key, newValue);
                } else {
                    LOG.log(System.Logger.Level.DEBUG,
                            "DynamicConfigFileWatcher: key ''{0}'' absent in ''{1}'' — skipping",
                            key, fileName);
                }
            } catch (IOException ex) {
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: failed to read ''{0}'' — {1} [{2}]",
                        fileName, ex.getMessage(), KernelErrorCodes.EX_CFG_1003);
                DynamicReloadEvent.emitFailed(fileName, key, ex.getClass());
            }
        }
    }

    // =========================================================================
    // @Immutable enforcement — refuse runtime mutation of sealed trust anchors
    // =========================================================================

    /**
     * Captures the boot-time on-disk value of every concrete-file {@code @Immutable} key,
     * so the first post-start change can be detected and refused. Guards declared against
     * any file ({@code file == null}) are baselined lazily on first sighting.
     */
    private void seedImmutableBaselines(
            Iterable<KernelConfigRegistry.ImmutableRegistration> immutableSnapshot) {
        for (KernelConfigRegistry.ImmutableRegistration guard : immutableSnapshot) {
            if (guard.file() == null) {
                continue;
            }
            Path filePath = watchDir.resolve(guard.file());
            if (!Files.isRegularFile(filePath)) {
                continue;
            }
            try {
                String value = extractor.extract(filePath, guard.key());
                if (value != null) {
                    immutableBaselines.put(baselineKey(guard.file(), guard.key()), value);
                }
            } catch (IOException ex) {
                LOG.log(System.Logger.Level.DEBUG,
                        "DynamicConfigFileWatcher: could not seed @Immutable baseline for ''{0}'' — {1}",
                        guard.key(), ex.getMessage());
            }
        }
    }

    /**
     * For each {@code @Immutable} key matching the changed file, refuses any value change:
     * the sealed boot-time value is preserved and an {@code EX-CFG-1004} audit event is
     * emitted. First sighting of an any-file guard seeds the baseline silently.
     *
     * <p><strong>One refusal per detection, not per mutation.</strong> Two things make the count
     * unusable as an attempt count, and only the second is deterministic. A single logical edit is
     * several filesystem modifications — {@code Files.writeString} with
     * {@code TRUNCATE_EXISTING} is a truncate and a write — which {@code WatchService} usually but
     * not always merges into one event: measured over 20 runs, 19 delivered one
     * {@code ENTRY_MODIFY} with {@code count()==2} and one delivered two distinct events, and this
     * loop dispatches per event. More importantly the baseline is deliberately never updated, so
     * any later change to an <em>unrelated</em> key in the same file re-audits the sealed one for
     * as long as the file holds the rejected value — measured directly: one refusal after the
     * mutation, two after a subsequent edit that left the sealed key untouched on disk.
     *
     * <p>The intended reading is therefore a state and not a tally: the sealed key is still wrong
     * on disk. Whether that should be coalesced is an open question, not a settled design — see
     * {@code docs/rfc/RFC-2026-09-03-immutable-refusal-event-granularity.md}.
     */
    private void refuseImmutableReloads(
            Path filePath,
            String fileName,
            Iterable<KernelConfigRegistry.ImmutableRegistration> immutableSnapshot) {
        Set<String> seenKeys = new HashSet<>();
        for (KernelConfigRegistry.ImmutableRegistration guard : immutableSnapshot) {
            if (guard.file() != null && !guard.file().equals(fileName)) {
                continue;
            }
            String key = guard.key();
            if (!seenKeys.add(key)) {
                continue;
            }
            String onDisk;
            try {
                onDisk = extractor.extract(filePath, key);
            } catch (IOException ex) {
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: failed to read sealed ''{0}'' in ''{1}'' — {2} [{3}]",
                        key, fileName, ex.getMessage(), KernelErrorCodes.EX_CFG_1003);
                continue;
            }
            if (onDisk == null) {
                continue; // key absent in this file — nothing sealed here
            }
            String baselineKey = baselineKey(fileName, key);
            String baseline = immutableBaselines.get(baselineKey);
            if (baseline == null) {
                immutableBaselines.put(baselineKey, onDisk); // seal the first observed value
            } else if (!baseline.equals(onDisk)) {
                LOG.log(System.Logger.Level.WARNING,
                        "DynamicConfigFileWatcher: refused runtime reload of @Immutable key ''{0}'' "
                                + "in ''{1}'' — sealed value preserved [{2}]",
                        key, fileName, KernelErrorCodes.EX_CFG_1004);
                ImmutableReloadEvent.emitRefused(fileName, key);
                // baseline intentionally NOT updated — the key stays sealed at its boot value
            }
        }
    }

    private static boolean isImmutableKey(
            String fileName,
            String key,
            Iterable<KernelConfigRegistry.ImmutableRegistration> immutableSnapshot) {
        for (KernelConfigRegistry.ImmutableRegistration guard : immutableSnapshot) {
            if (guard.matches(fileName, key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Composite key for {@link #immutableBaselines}. The {@code '\0'} separator is the only
     * collision-proof choice: NUL cannot appear in a POSIX filename or a dot-notation config key,
     * so {@code (file, key)} pairs map injectively (a space separator would let
     * {@code ("a b","c")} collide with {@code ("a","b c")} and silently cross-seal). Package-private
     * for the injectivity guard test — do NOT change the separator without updating that test.
     */
    /* default */ static String baselineKey(String fileName, String key) {
        return fileName + '\0' + key;
    }

    // =========================================================================
    // Config dir resolution
    // =========================================================================

    private static Path resolveConfigDir() {
        String sysProp = System.getProperty("exeris.config.dir");
        if (sysProp != null && !sysProp.isBlank()) {
            return Path.of(sysProp);
        }
        String envVar = System.getenv("EXERIS_CONFIG_DIR");
        if (envVar != null && !envVar.isBlank()) {
            return Path.of(envVar);
        }
        return Path.of("/etc/exeris/config");
    }

    private static void closeUnpublishedWatchService(WatchService watchService) {
        if (watchService == null) {
            return;
        }
        try {
            watchService.close();
        } catch (IOException ignored) {
            // Unpublished startup resources are best-effort cleanup only.
        }
    }

    // =========================================================================
    // Built-in extractor: minimal .properties parser on top of NIO
    // =========================================================================

    /**
     * Simple line-based extractor for key/value config files using NIO.
     *
     * <p>Supported syntax:
     * lines in {@code key=value} or {@code key:value} form, with comments prefixed
     * by {@code #} or {@code !}. This parser does not implement
     * {@code java.util.Properties} escaping or continuation-line semantics.
     *
     * <p>This is the Community-grade default. Enterprise implementations may replace
     * this with a JSON or YAML extractor via the constructor.
     */
    // CommentDefaultAccessModifier: package-private enum with explicit modifier below.
    /* default */ enum PropertiesExtractor implements RawValueExtractor {
        INSTANCE;

        private static final String[] EMPTY_KEY_VALUE = new String[0];

        @Override
        public String extract(Path filePath, String key) throws IOException {
            try (Stream<String> lines = Files.lines(filePath)) {
                return lines.map(String::trim)
                        .filter(line -> !line.isEmpty())
                        .filter(line -> !line.startsWith("#") && !line.startsWith("!"))
                        .map(PropertiesExtractor::splitKeyValue)
                        .filter(parts -> parts.length == 2)
                        .filter(parts -> key.equals(parts[0]))
                        .map(parts -> parts[1])
                        .findFirst()
                        .orElse(null);
            }
        }

        private static String[] splitKeyValue(String line) {
            int separator = line.indexOf('=');
            if (separator < 0) {
                separator = line.indexOf(':');
            }
            if (separator < 0) {
                return EMPTY_KEY_VALUE;
            }
            String parsedKey = line.substring(0, separator).trim();
            String parsedValue = line.substring(separator + 1).trim();
            return new String[]{parsedKey, parsedValue};
        }
    }
}

