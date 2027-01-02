/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.bootstrap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TCK: a changed configuration file reaches the callback registered for its key, whether the file is
 * edited in place or replaced the way Kubernetes updates a mounted ConfigMap.
 *
 * <p>The kubelet never writes to a mounted file. Each {@code app.properties} in the directory is a
 * link to {@code ..data/app.properties}, and {@code ..data} is a link to a directory of its own. An
 * update writes a new directory and renames a new link over {@code ..data}, so the only name that
 * changes in the watched directory is {@code ..data}.
 *
 * @since 1.0
 */
public abstract class AbstractConfigFileReloadTck {

    private static final String FILE = "app.properties";
    private static final String KEY = "network.port";
    private static final String DATA_LINK = "..data";

    /** Bounds a missed event; a delivered one arrives at once. */
    private static final long DELIVERY_TIMEOUT_SECONDS = 5L;

    private final LinkedBlockingQueue<String> delivered = new LinkedBlockingQueue<>();

    private Path directory;

    /** Creates the contract; subclasses supply the binding via {@link #watch}. */
    public AbstractConfigFileReloadTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Starts watching {@code directory} and delivers every new value of {@code key} in {@code file}.
     *
     * @param directory the configuration directory; it exists and already holds {@code file}
     * @param file      the file name the callback is registered for
     * @param key       the key to deliver
     * @param callback  receives the raw value after each change
     * @return the running watcher; closing it stops the delivery
     * @throws IOException if the directory cannot be watched
     */
    protected abstract AutoCloseable watch(Path directory, String file, String key, Consumer<String> callback)
            throws IOException;

    @BeforeEach
    void useDirectory(@TempDir Path temp) {
        directory = temp;
    }

    @Test
    @DisplayName("an edit in place is delivered")
    void editInPlaceIsDelivered() throws Exception {
        write(directory, "8080");

        try (AutoCloseable _ = watch(directory, FILE, KEY, delivered::add)) {
            write(directory, "9090");

            assertDelivered("9090");
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @DisplayName("a ConfigMap update is delivered, and so is the next one")
    void configMapUpdateIsDelivered() throws Exception {
        publish("..revision-1", "8080");
        Files.createSymbolicLink(directory.resolve(FILE), Path.of(DATA_LINK, FILE));

        try (AutoCloseable _ = watch(directory, FILE, KEY, delivered::add)) {
            publish("..revision-2", "9090");
            assertDelivered("9090");

            publish("..revision-3", "9191");
            assertDelivered("9191");
        }
    }

    /** Writes a revision directory and renames a link to it over {@code ..data}, as the kubelet does. */
    private void publish(String revision, String value) throws IOException {
        Path content = Files.createDirectory(directory.resolve(revision));
        write(content, value);
        Path link = Files.createSymbolicLink(directory.resolve("..data_tmp"), Path.of(revision));
        Files.move(link, directory.resolve(DATA_LINK),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void write(Path target, String value) throws IOException {
        Files.writeString(target.resolve(FILE), KEY + "=" + value + "\n");
    }

    /** One change may be reported more than once, so values are read until the expected one comes. */
    private void assertDelivered(String expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DELIVERY_TIMEOUT_SECONDS);
        String last = null;
        while (!expected.equals(last) && System.nanoTime() < deadline) {
            String next = delivered.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            last = next == null ? last : next;
        }
        assertThat(last).as("the value delivered after the change").isEqualTo(expected);
    }
}
