/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import org.jctools.queues.MpscUnboundedArrayQueue;

import java.io.IOException;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reactor loop owning a single {@link Selector} plus its FD-set, draining
 * registration / write-interest / cancel requests off a single MPSC queue,
 * and dispatching READ / WRITE events back to the hosting carrier.
 *
 * <p>A top-level, package-private class holding a {@link NativeTcpCarrier} reference for
 * callbacks (ingress read, egress flush, key teardown, async failure, stream resolution) — the
 * reactor drives the selector and defers every read/write/lifecycle decision back to the carrier
 * that owns them.
 *
 * <p>Threading model:
 * <ul>
 *   <li>Single consumer of {@link #pendingRequests} — the reactor thread
 *       in {@link #runLoop()}.</li>
 *   <li>Multiple producers — any caller of {@link #enqueueRegistration},
 *       {@link #enqueueWriteInterest}, {@link #cancelKey}.</li>
 *   <li>Selector wake-up coalescing via {@link #wakeupPending} — at most
 *       one outstanding {@code wakeup()} per drain cycle.</li>
 * </ul>
 *
 * <p><b>Allocation:</b> allocates one {@link ReactorRequest} record per registration /
 * write-interest / cancel call; per select-loop iteration the only allocation is the
 * {@link Iterator} returned by {@link Selector#selectedKeys()}{@code .iterator()} — no
 * {@code ReactorRequest}, buffer, or other application object is created there.
 * <p><b>Thread confinement:</b> owner thread — {@link #pendingRequests} is drained, the
 * {@link Selector} is polled, and {@link #idleReaper} is advanced only on this reactor's own
 * platform thread; every other method here — the registration / write-interest / cancel enqueues,
 * {@link #wakeup()}, {@link #join(long)}, {@link #closeSelector()} — is safe to call from any
 * thread.
 * <p><b>Ownership:</b> owns the {@link Selector} it was constructed with and closes it from
 * {@link #closeSelector()}; it never owns the streams or channels registered on it — those are
 * released through {@link NativeTcpCarrier#closeKeyStream} and the stream's own {@code close()}.
 */
@SuppressWarnings({
    "PMD.AvoidCatchingGenericException", // selector loop must catch RuntimeException from key dispatch.
    "PMD.CloseResource",                 // Selector lifetime is owned by NativeTcpCarrier.closeSelectorAndChannels.
    "PMD.CyclomaticComplexity",          // reactor lifecycle (start/drain/loop/cancel) is intrinsically cohesive.
    "PMD.GodClass",                      // WMC tipped +1 by extracting dispatchSelectedKey (lower per-method
                                         // cognitive complexity); the reactor orchestrator stays cohesive.
    "PMD.TooManyMethods"                 // selector + MPSC queue + interest set lifecycle co-located by design.
})
final class NativeTcpReactor {

    /** Bound for the whole life of every reactor thread; unbound everywhere else. */
    /* default */ static final ScopedValue<Boolean> REACTOR_THREAD = ScopedValue.newInstance();

    private final NativeTcpCarrier host;
    private final int index;
    private final Selector selector;

    // PERF-063: MpscUnboundedArrayQueue replaces ConcurrentLinkedQueue. Multiple producer
    // threads (any caller of enqueueRegistration / enqueueWriteInterest / cancelKey) feed a
    // single consumer (the reactor thread in runLoop). MPSC semantics match exactly; chunked
    // allocation (size 128) avoids per-element node alloc churn under burst arrivals; offer()
    // on the unbounded variant always returns true so no backpressure handling is required at
    // the call site (parity with the existing pattern in NativeTcpStream's outboundQueue).
    private final Queue<ReactorRequest> pendingRequests = new MpscUnboundedArrayQueue<>(128);
    private final Set<SocketChannel> pendingWriteInterest = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean wakeupPending = new AtomicBoolean(false);

    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile Thread thread;

    // One reaper per reactor, not one per carrier: it carries a next-sweep cursor that is only
    // ever touched by this reactor's thread, which is what keeps the sweep lock-free.
    private final NativeTcpIdleReaper idleReaper;

    /* default */ NativeTcpReactor(NativeTcpCarrier host, int index, Selector selector) {
        this.host = host;
        this.index = index;
        this.selector = selector;
        this.idleReaper = NativeTcpIdleReaper.forTimeout(host.idleTimeoutMillis());
    }

    /* default */ void start() {
        this.thread = Thread.ofPlatform()
                .name("carrier/native-tcp/reactor/" + index)
                .start(() -> ScopedValue.where(REACTOR_THREAD, Boolean.TRUE).run(this::runLoop));
    }

    /**
     * Whether the calling thread is a reactor thread. A reactor thread serves every stream it owns,
     * so it never blocks on one stream's peer: a write on it queues past the stream's outbound bound
     * instead of parking.
     */
    /* default */ static boolean isReactorThread() {
        return REACTOR_THREAD.isBound();
    }

    /* default */ void enqueueRegistration(SocketChannel channel) {
        enqueueRequest(new ReactorRequest(ReactorRequestType.REGISTER, channel));
    }

    /* default */ void enqueueWriteInterest(SocketChannel channel) {
        enqueueRequest(new ReactorRequest(ReactorRequestType.ENABLE_WRITE, channel));
    }

    /* default */ void cancelKey(SocketChannel channel) {
        enqueueRequest(new ReactorRequest(ReactorRequestType.CANCEL, channel));
    }

    /* default */ void wakeup() {
        signalSelector();
    }

    /* default */ void join(long timeoutMs) {
        Thread localThread = thread;
        if (localThread == null) {
            return;
        }
        try {
            localThread.join(timeoutMs);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /* default */ void closeSelector() {
        try {
            selector.close();
        } catch (IOException _) {
            // best effort
        }
    }

    private void enqueueRequest(ReactorRequest request) {
        pendingRequests.offer(request);
        signalSelector();
    }

    private void signalSelector() {
        if (wakeupPending.compareAndSet(false, true)) {
            selector.wakeup();
        }
    }

    @SuppressWarnings("PMD.CognitiveComplexity") // selector loop drains MPSC + polls keys; per-key
    // dispatch extracted to dispatchSelectedKey (PERF-073) so cyclomatic complexity no longer trips.
    private void runLoop() {
        while (host.isReactorActive()) {
            try {
                boolean drainedRequests = drainPendingRequests();
                if (!host.isReactorActive()) {
                    return;
                }

                if (drainedRequests) {
                    selector.selectNow();
                } else {
                    selector.select(100L);
                }

                drainPendingRequests();
                Iterator<SelectionKey> iterator = selector.selectedKeys().iterator();
                while (iterator.hasNext()) {
                    SelectionKey key = iterator.next();
                    iterator.remove();

                    try {
                        dispatchSelectedKey(key);
                    } catch (CancelledKeyException _) {
                        // channel closed concurrently by VT handler path
                    } catch (RuntimeException ex) {
                        // JFR-first: surface the unrecoverable per-stream fault before abortive
                        // teardown. A recurring fault here is the signature of a reactor spin that
                        // a zero-alloc, stack-trace-less sentinel cause hides from exception sampling.
                        NativeTcpStream faulted = (NativeTcpStream) key.attachment();
                        if (faulted != null && faulted.isClosed() && !faulted.hasPendingData()) {
                            // A close on another thread released the TLS engine under this read, and
                            // already owns the socket; resetting it would cut off what it lingers for.
                            continue;
                        }
                        CommunityReactorDispatchFaultEvent.emit(
                                faulted != null ? faulted.streamId() : -1L, index, ex.getClass().getName());
                        host.closeKeyStream(key);
                    }
                }

                // After dispatch, so a key serviced this turn carries its fresh stamp into the
                // sweep rather than being judged on the previous turn's. Self-gated to the sweep
                // interval; on a disabled timeout this is one predictable branch per select.
                idleReaper.sweep(selector, host, index, System.nanoTime());
            } catch (IOException e) {
                if (host.isReactorActive()) {
                    host.handleAsyncFailure("reactor/" + index, e);
                }
                return;
            }
        }
    }

    // PERF-073: dispatch a single selected key by reading the stream off key.attachment()
    // (set at registerChannel) instead of a per-event runtimeByChannel lookup. Extracted from
    // runLoop so the select loop stays low-complexity.
    private void dispatchSelectedKey(SelectionKey key) {
        if (!key.isValid()) {
            return;
        }
        NativeTcpStream attached = (NativeTcpStream) key.attachment();
        if (attached == null) {
            // Degenerate (stream null at register): clear write interest so the key does not
            // re-fire writable every select cycle (matches the pre-attachment flushStream path).
            if (key.isWritable()) {
                key.interestOps(SelectionKey.OP_READ);
            }
            return;
        }
        if (attached.linger().isLingering()) {
            // Nothing is left to flush; input is discarded, never handed to the stream.
            attached.linger().discardInput();
            if (key.isValid()) {
                key.interestOps(SelectionKey.OP_READ);
            }
            return;
        }
        if (key.isReadable()) {
            host.readIngress(attached);
        }
        if (key.isWritable()) {
            host.flushStream(attached, key);
        }
        if (attached.isRemoteClosed() && key.isValid()) {
            // A socket at end-of-stream stays readable on a level-triggered selector. With nothing
            // left to read, OP_READ would select the key on every turn until the stream closes.
            key.interestOps(key.interestOps() & ~SelectionKey.OP_READ);
        }
    }

    private boolean drainPendingRequests() {
        boolean drainedAny = false;
        ReactorRequest request = pendingRequests.poll();
        while (request != null) {
            drainedAny = true;
            processPendingRequest(request);
            request = pendingRequests.poll();
        }

        wakeupPending.set(false);
        if (!pendingRequests.isEmpty()) {
            signalSelector();
            return true;
        }
        return drainedAny;
    }

    private void processPendingRequest(ReactorRequest request) {
        SocketChannel channel = request.channel();
        switch (request.type()) {
            case REGISTER -> registerChannel(channel);
            case ENABLE_WRITE -> enableWriteInterest(channel);
            case CANCEL -> cancelSelection(channel);
        }
    }

    private void registerChannel(SocketChannel channel) {
        try {
            if (channel.isOpen()) {
                NativeTcpStream stream = host.resolveStream(channel);
                boolean enableWriteOnRegister = pendingWriteInterest.remove(channel)
                        || (stream != null && stream.hasPendingData());
                int interestOps = enableWriteOnRegister
                        ? SelectionKey.OP_READ | SelectionKey.OP_WRITE
                        : SelectionKey.OP_READ;
                // PERF-073: attach the stream so runLoop reads key.attachment() instead of a
                // per-event runtimeByChannel lookup; the maps stay authoritative for off-reactor callers.
                channel.register(selector, interestOps, stream);
                if (stream != null) {
                    stream.markRegistrationReady();
                }
            } else {
                pendingWriteInterest.remove(channel);
            }
        } catch (IOException _) {
            pendingWriteInterest.remove(channel);
            NativeTcpStream stream = host.resolveStream(channel);
            if (stream != null) {
                stream.close();
            }
        }
    }

    private void enableWriteInterest(SocketChannel channel) {
        SelectionKey key = channel.keyFor(selector);
        if (key == null || !key.isValid()) {
            pendingWriteInterest.add(channel);
            return;
        }
        pendingWriteInterest.remove(channel);
        try {
            key.interestOps(key.interestOps() | SelectionKey.OP_WRITE | SelectionKey.OP_READ);
        } catch (RuntimeException _) {
            pendingWriteInterest.add(channel);
        }
    }

    private void cancelSelection(SocketChannel channel) {
        pendingWriteInterest.remove(channel);
        SelectionKey key = channel.keyFor(selector);
        if (key != null) {
            key.cancel();
        }
    }

    /* default */ enum ReactorRequestType {
        REGISTER,
        ENABLE_WRITE,
        CANCEL
    }

    /* default */ record ReactorRequest(ReactorRequestType type, SocketChannel channel) {
    }
}
