/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.transport;

import java.util.Optional;

/**
 * Kernel-scoped bindings of the standalone transport, for the deployment that boots the kernel.
 *
 * <p>An application supplies its {@link StreamHandler} by binding {@link #TRANSPORT_STREAM_HANDLER}
 * around {@code boot()}, on the booting thread:
 *
 * {@snippet lang="java" :
 * ScopedValue.where(TransportKernelProviders.TRANSPORT_STREAM_HANDLER, handler)
 *         .run(() -> KernelBootstrap.builder().build().boot(app::main));
 * }
 *
 * <p>The slot is read once, while the transport subsystem initialises. With {@code transport.mode}
 * {@code SERVER} or {@code DUAL} and nothing bound, the boot is refused; {@code CLIENT} accepts no
 * streams and needs no handler. A {@code boot()} has no later point at which a handler can be installed:
 * {@link TransportEngine#setStreamHandler} is refused once the engine has started, and it has when the
 * application's code runs. The HTTP and WebSocket servers own their transports and do not read this
 * slot.
 *
 * <p>The handler runs on a virtual thread of its own per stream, with
 * {@link eu.exeris.kernel.spi.context.KernelProviders#MEMORY_ALLOCATOR} bound to the transport's allocator,
 * as an HTTP handler has it. It carries none of the boot's other provider {@code ScopedValue} bindings.
 * Streams arrive as soon as the listener is up, which can be before {@code kernelMain} runs, so a handler
 * that needs another provider has to tolerate not having it yet.
 *
 * <p><b>Allocation:</b> none of its own, apart from the {@link Optional} that
 * {@link #transportStreamHandler()} returns.
 * <p><b>Thread confinement:</b> any thread. The slot is visible to the thread that bound it and to
 * threads that inherit its bindings.
 * <p><b>Ownership:</b> the application owns the handler. The kernel keeps a reference until the
 * transport has stopped, and does not close it.
 *
 * @since 1.0
 */
public final class TransportKernelProviders {

    /** The application's handler for inbound streams, supplied <em>into</em> the boot. */
    public static final ScopedValue<StreamHandler> TRANSPORT_STREAM_HANDLER = ScopedValue.newInstance();

    private TransportKernelProviders() {
    }

    /**
     * The application's stream handler, if it supplied one.
     *
     * @return the handler, or empty when none was bound
     */
    public static Optional<StreamHandler> transportStreamHandler() {
        return TRANSPORT_STREAM_HANDLER.isBound()
                ? Optional.of(TRANSPORT_STREAM_HANDLER.get())
                : Optional.empty();
    }
}
