/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.bootstrap;

import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.transport.ConnectionHandler;
import eu.exeris.kernel.spi.transport.StreamHandler;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportProvider;
import eu.exeris.kernel.spi.transport.TransportStats;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link TransportEngine} that exists at {@code initialize()} and is built at {@code start()}.
 *
 * <p>Bootstrap binds what a subsystem provides only after every {@code initialize()} has run, and the
 * Community engine resolves {@code MEMORY_ALLOCATOR} and {@code CRYPTO_PROVIDER} when it is constructed.
 * The reference must still exist by then, because {@code providerBindings()} publishes it — the problem
 * {@link DeferredHttpServerEngine} answers the same way.
 *
 * <p>The stream handler runs with {@code MEMORY_ALLOCATOR} bound to the allocator the built engine uses, on
 * the stream's own thread: streams arrive as soon as the listener is up, before the application's
 * {@code kernelMain} could hand the handler anything.
 */
@SuppressWarnings("PMD.CloseResource")
final class DeferredTransportEngine implements TransportEngine {

    private static final String NOT_RUNNING = "Engine is not running";

    private final TransportProvider provider;
    private final TransportConfig config;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<TransportEngine> delegate = new AtomicReference<>();
    private final AtomicReference<MemoryAllocator> allocator = new AtomicReference<>();
    private final AtomicReference<StreamHandler> streamHandler = new AtomicReference<>();
    private final AtomicReference<ConnectionHandler> connectionHandler = new AtomicReference<>();

    /* default */ DeferredTransportEngine(TransportProvider provider, TransportConfig config) {
        this.provider = provider;
        this.config = config;
    }

    @Override
    public synchronized void setStreamHandler(StreamHandler handler) {
        Objects.requireNonNull(handler, "handler must not be null");
        TransportEngine engine = delegate.get();
        if (engine != null) {
            // The built engine refuses this once it has started.
            engine.setStreamHandler(withAllocator(handler));
        }
        streamHandler.set(handler);
    }

    @Override
    public synchronized void setConnectionHandler(ConnectionHandler handler) {
        Objects.requireNonNull(handler, "handler must not be null");
        TransportEngine engine = delegate.get();
        if (engine != null) {
            engine.setConnectionHandler(handler);
        }
        connectionHandler.set(handler);
    }

    @Override
    public synchronized void start() {
        if (closed.get()) {
            throw new IllegalStateException("Engine is closed");
        }
        TransportEngine engine = delegate.get();
        if (engine == null) {
            engine = provider.createEngine(config);
            // Bound, or createEngine would have refused.
            allocator.set(KernelProviders.MEMORY_ALLOCATOR.get());
            StreamHandler streams = streamHandler.get();
            if (streams != null) {
                engine.setStreamHandler(withAllocator(streams));
            }
            ConnectionHandler connections = connectionHandler.get();
            if (connections != null) {
                engine.setConnectionHandler(connections);
            }
            // Published before start(): a stream accepted during start() may ask the engine for its state,
            // and the close() the subsystem makes when start() throws has to reach this engine.
            delegate.set(engine);
        }
        engine.start();
    }

    private StreamHandler withAllocator(StreamHandler handler) {
        MemoryAllocator bound = allocator.get();
        return stream -> ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, bound)
                .run(() -> handler.handle(stream));
    }

    @Override
    public void stop() {
        TransportEngine engine = delegate.get();
        if (engine != null) {
            engine.stop();
        }
    }

    @Override
    public TransportConnection connect(String host, int port) {
        TransportEngine engine = delegate.get();
        if (engine == null) {
            throw new IllegalStateException(NOT_RUNNING);
        }
        return engine.connect(host, port);
    }

    @Override
    public TransportMode mode() {
        return config.mode();
    }

    @Override
    public TransportStats stats() {
        TransportEngine engine = delegate.get();
        return engine == null ? TransportStats.EMPTY : engine.stats();
    }

    @Override
    public String engineName() {
        TransportEngine engine = delegate.get();
        return engine == null ? provider.providerName() + "/bootstrap" : engine.engineName();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            TransportEngine engine = delegate.get();
            if (engine != null) {
                engine.close();
            }
        }
    }
}
