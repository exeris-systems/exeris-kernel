/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.transport;

import eu.exeris.kernel.community.crypto.CommunityTlsEngine;
import eu.exeris.kernel.community.crypto.SocketChannelFdAccess;
import eu.exeris.kernel.community.telemetry.CommunityJfrEventCatalogue;
import eu.exeris.kernel.core.crypto.tls.TlsFailureDetail;
import eu.exeris.kernel.core.crypto.tls.TlsPeerIdentity;
import eu.exeris.kernel.core.memory.MemoryMaintenanceTask;
import eu.exeris.kernel.core.memory.ResourceArbiter;
import eu.exeris.kernel.core.memory.WatermarkLevel;
import eu.exeris.kernel.core.memory.WatermarkManager;
import eu.exeris.kernel.core.telemetry.jfr.CoreJfrEventCatalogue;
import eu.exeris.kernel.core.transport.scheduler.AdmissionController;
import eu.exeris.kernel.core.transport.scheduler.PaqsScheduler;
import eu.exeris.kernel.core.transport.scheduler.StreamLoadShedder;
import eu.exeris.kernel.spi.contract.ContractKernelProviders;
import eu.exeris.kernel.spi.contract.WorkloadAdmission;
import eu.exeris.kernel.spi.context.KernelProviders;
import eu.exeris.kernel.spi.crypto.CryptoProviderConfig;
import eu.exeris.kernel.spi.crypto.KernelCryptoProvider;
import eu.exeris.kernel.spi.crypto.TlsEngine;
import eu.exeris.kernel.spi.exceptions.crypto.TlsHandshakeException;
import eu.exeris.kernel.spi.exceptions.transport.TransportException;
import eu.exeris.kernel.spi.exceptions.transport.TransportStreamClosedException;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.transport.ConnectionHandler;
import eu.exeris.kernel.spi.transport.StreamHandler;
import eu.exeris.kernel.spi.transport.StreamPriority;
import eu.exeris.kernel.spi.transport.TransportConfig;
import eu.exeris.kernel.spi.transport.TransportConnection;
import eu.exeris.kernel.spi.transport.TransportEngine;
import eu.exeris.kernel.spi.transport.TransportMode;
import eu.exeris.kernel.spi.transport.TransportStats;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Community native TCP carrier: the {@link TransportEngine} that owns the listening socket (or
 * outbound reactors, in client mode), the reactor loops that drive all socket I/O, and the
 * per-connection / per-stream bookkeeping that ties an accepted or dialled socket to a
 * {@link NativeTcpStream} and a {@link NativeTcpConnection}.
 *
 * <p>One acceptor platform thread runs {@link #runAcceptorLoop()} in SERVER/DUAL mode; one or more
 * {@link NativeTcpReactor} platform threads each own a {@link Selector} and dispatch READ/WRITE
 * events back into this carrier ({@link #readIngress}, {@link #flushStream}, {@link #closeKeyStream}).
 * Every stream admitted from an accepted inbound connection is then served by its own virtual
 * thread through PAQS, never by the acceptor or a reactor thread; an outbound stream returned by
 * {@link #connect(String, int)}, in contrast, bypasses PAQS entirely and is driven by the caller's
 * own thread.
 *
 * <p><b>Allocation:</b> one {@link NativeTcpReactor} plus {@link Selector} per configured reactor
 * at start; one {@link NativeTcpConnection} / {@link NativeTcpStream} pair per accepted or dialled
 * socket, not per byte. {@link #readIngress} additionally allocates one {@link LoanedBuffer} per
 * plaintext read to receive the incoming bytes; on the TLS fd-owner path it allocates none itself
 * and the buffer comes from {@link NativeTcpStream} instead.
 * <p><b>Thread confinement:</b> {@link #acceptsObserved} and the accept-retry streak are confined
 * to the single acceptor thread; each reactor's selector is selected on and its keys iterated only
 * by that reactor's own thread (see {@link NativeTcpReactor}) — other threads may call its
 * {@code wakeup()} but never {@code select()}. Every counter or flag read across these threads
 * ({@code running}, {@code draining}, {@code closed}, the stream/connection counters) is an
 * atomic.
 * <p><b>Ownership:</b> owns the listening {@link ServerSocketChannel} and every
 * {@link NativeTcpReactor} (and the {@link Selector} each one owns); {@link #stop()} closes the
 * listener first and the reactors last, in the phase order documented there. The
 * {@link NativeTcpSocketBackend}'s native socket handles are released separately, from
 * {@link #close()}, which runs {@link #stop()} and then the backend's own close — the terminal,
 * idempotent teardown path — and then releases the client trust store, if this carrier dials TLS.
 *
 * <p><b>TLS:</b> accepted connections are served with the listener's material; outbound connections
 * follow the carrier's {@link NativeTcpClientTls} decision: a verified TLS client for the dialled
 * authority, plaintext, or a refusal.
 *
 * @since 0.5
 */
@SuppressWarnings({
    "PMD.TooManyMethods",
    "PMD.ExcessiveImports",
    "PMD.CouplingBetweenObjects",
    "PMD.GodClass",
    "PMD.CyclomaticComplexity",
    "PMD.ExceptionAsFlowControl",
    "PMD.AvoidCatchingGenericException",
    "PMD.CloseResource",
    "PMD.LawOfDemeter",
    "PMD.AvoidInstantiatingObjectsInLoops"
})
public final class NativeTcpCarrier implements TransportEngine {

    /**
     * Accepts that may fail in a row before the listener is given up on. With the backoff below the
     * streak spans roughly a minute, which is long enough for descriptors to come back under any
     * load that is actually draining and short enough that a condition which never clears does not
     * hold a dead listener open forever.
     */
    /* default */ static final int MAX_CONSECUTIVE_ACCEPT_FAILURES = 64;

    private static final System.Logger LOG = System.getLogger(NativeTcpCarrier.class.getName());

    /** How often a server-mode carrier re-samples its allocator for the level its admission arbiter reads. */
    private static final long WATERMARK_REFRESH_INTERVAL_MS = 1_000L;
    private static final long ACCEPT_RETRY_BASE_MILLIS = 25L;
    private static final long ACCEPT_RETRY_MAX_MILLIS = 1_000L;
    private static final String ENGINE_NAME = "CommunityNativeTcpCarrier";
    /** What {@link #connect} says, as an {@code IllegalStateException}, when the engine is not running. */
    private static final String ENGINE_NOT_RUNNING = "Engine is not running";
    private static final int MIN_LISTENER_BACKLOG = 64;
    private static final int MAX_LISTENER_BACKLOG = 1_024;
    // Advisory TCP reset code for an abortive teardown driven by a reactor dispatch fault
    // (see closeKeyStream). The peer observes a RST; the value carries no application semantics.
    private static final long DISPATCH_FAULT_RESET_CODE = 0L;
    // Fairness cap on TLS records drained per readable event (see readIngress / PERF-062 in
    // docs/subsystems/transport.md). Overridable for field tuning, mirroring
    // exeris.transport.queueBackpressureEnabled.
    private static final int MAX_TLS_RECORDS_PER_READ = readMaxTlsRecordsPerRead();
    // Optional SO_SNDBUF override for accepted sockets (bytes). 0 = leave OS default. A small send
    // buffer tightens egress backpressure so a slow/stalled peer parks the writer sooner; used by the
    // streaming backpressure TCK probe and available for field tuning. Mirrors the other
    // exeris.transport.* knobs.
    private static final int ACCEPTED_SEND_BUFFER_BYTES =
            Integer.getInteger("exeris.transport.acceptedSendBufferBytes", 0);
    private final TransportConfig config;
    private final MemoryAllocator allocator;
    private final KernelCryptoProvider cryptoProvider;
    /**
     * Bound around every TLS engine build. An engine takes the allocator of the thread that builds it,
     * and the acceptor is a platform thread that inherits no bindings, so without this a session's
     * memory would come from an allocator outside this carrier's budget.
     */
    private final ScopedValue.Carrier engineBindings;
    private final CryptoProviderConfig listenerCryptoConfig;
    private final NativeTcpClientTls clientTls;
    private final NativeTcpSocketBackend backend;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final AtomicLong streamSeq = new AtomicLong(1);
    private final AtomicLong connectionSeq = new AtomicLong(1);
    private final AtomicLong activeConnections = new AtomicLong();
    private final AtomicLong activeStreams = new AtomicLong();
    private final AtomicLong totalAccepted = new AtomicLong();
    private final AtomicLong refusedConnections = new AtomicLong();
    /** Connections the workload gate refused; kept apart because {@link #refusedConnections} reports the ceiling. */
    private final AtomicLong gateRefusedConnections = new AtomicLong();
    private final AtomicLong acceptFaults = new AtomicLong();

    /**
     * The developer-licence gate every inbound connection is admitted through. Read once from the
     * kernel scope in {@link #start()}, which runs inside it: the acceptor and reactor threads are
     * platform threads that inherit no binding, so a read there would find none and admit everything.
     */
    private final AtomicReference<WorkloadAdmission> workloadAdmission =
            new AtomicReference<>(WorkloadAdmission.UNGATED);
    private final AtomicBoolean workloadAdmissionEnforced = new AtomicBoolean();

    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile StreamHandler streamHandler;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile ConnectionHandler connectionHandler = connection -> {
    };

    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile ServerSocketChannel serverChannel;
    /**
     * Accepts that returned a socket, including ones the connection cap then refused — what it
     * witnesses is the listener working, which is a different question from whether the connection
     * was served. Acceptor-thread-confined: the loop and the pass it runs share one platform thread,
     * so this needs no atomic.
     */
    private long acceptsObserved;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile Thread acceptorThread;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile PaqsScheduler paqs;
    /** The manager the arbiter reads and the task that refreshes it; each {@link #start()} builds both afresh. */
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile WatermarkManager watermarkManager;
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile MemoryMaintenanceTask watermarkRefresh;
    private volatile long watermarkRefreshIntervalMs = WATERMARK_REFRESH_INTERVAL_MS;
    /** The drain's deadline, counted from its start, as it applies to queued writes and lingering sockets. */
    private volatile long drainDeadlineNanos = PaqsScheduler.DRAIN_DEADLINE_NANOS;
    private final List<NativeTcpReactor> reactors = new ArrayList<>();
    private final AtomicInteger nextReactorIndex = new AtomicInteger(0);

    private final ChannelRuntimeRegistry channelRuntimeRegistry = new ChannelRuntimeRegistry();

    /** Runs in {@link #connect} once the stream is registered; a test seam, a no-op otherwise. */
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile Runnable afterClientRegistration = () -> {
    };
    /** Runs on the acceptor just before an accepted stream is registered; a test seam, a no-op otherwise. */
    @SuppressWarnings("java:S3077") // safe publication; the referent owns its thread-safety
    private volatile Runnable beforeAcceptedRegistration = () -> {
    };

    /**
     * Compatibility mirrors retained for diagnostics and existing transport tests.
     */
    private final ConcurrentMap<SocketChannel, ChannelRuntimeRegistry.ChannelRuntimeState> runtimeByChannel =
            channelRuntimeRegistry.runtimeByChannel;
    private final ConcurrentMap<SocketChannel, NativeTcpStream> streamByChannel =
            channelRuntimeRegistry.streamByChannel;
    private final ConcurrentMap<SocketChannel, NativeTcpReactor> channelOwner =
            channelRuntimeRegistry.channelOwner;

    /**
     * Creates a carrier that is not running: it binds no listener and dials nothing until
     * {@link #start()}.
     *
     * @param config               the transport configuration
     * @param allocator            the allocator every stream borrows from
     * @param cryptoProvider       the provider that builds listener engines, or {@code null}
     * @param listenerCryptoConfig the listener's TLS configuration, or {@code null} to serve plaintext
     * @param clientTls            what outbound connections do; owned by the carrier from here on
     */
    /* default */ NativeTcpCarrier(TransportConfig config,
                     MemoryAllocator allocator,
                     KernelCryptoProvider cryptoProvider,
                     CryptoProviderConfig listenerCryptoConfig,
                     NativeTcpClientTls clientTls) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.allocator = Objects.requireNonNull(allocator, "allocator must not be null");
        this.cryptoProvider = cryptoProvider;
        this.engineBindings = ScopedValue.where(KernelProviders.MEMORY_ALLOCATOR, this.allocator);
        this.listenerCryptoConfig = listenerCryptoConfig;
        this.clientTls = Objects.requireNonNull(clientTls, "clientTls must not be null");
        if (clientTls.armed() || clientTls.refusesOutbound()) {
            warmOutboundTlsClasses();
        }
        this.backend = new NativeTcpSocketBackend();
        LOG.log(System.Logger.Level.INFO, () ->
                "[NativeTcpCarrier] Community socket backend mode="
                        + backend.requestedSocketBackend()
                        + ", active=" + backend.activeSocketBackend()
                        + ", ffmArmed=" + backend.isFfmSocketBackendArmed()
                        + " - " + backend.detail());
    }

    @Override
    public void setStreamHandler(StreamHandler handler) {
        if (running.get()) {
            throw new IllegalStateException("Cannot set stream handler after start()");
        }
        this.streamHandler = Objects.requireNonNull(handler, "handler must not be null");
    }

    @Override
    public void setConnectionHandler(ConnectionHandler handler) {
        if (running.get()) {
            throw new IllegalStateException("Cannot set connection handler after start()");
        }
        this.connectionHandler = Objects.requireNonNull(handler, "handler must not be null");
    }

    /**
     * Starts the carrier: in SERVER/DUAL mode, binds the listener and starts the acceptor and
     * reactor threads; in CLIENT mode, starts the reactor(s) that {@link #connect} registers
     * outbound channels against. A second call while already running is a no-op.
     *
     * @throws IllegalStateException if the engine is already closed, or SERVER/DUAL mode is
     *                                started without a stream handler set
     * @throws TransportException    if the listener could not be bound ({@code EX-NET-4005})
     */
    @Override
    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("Engine is closed");
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        channelRuntimeRegistry.unseal();

        try {
            boolean serverRole = mode() == TransportMode.SERVER || mode() == TransportMode.DUAL;
            if (serverRole && streamHandler == null) {
                throw new IllegalStateException("StreamHandler must be set before start() in SERVER/DUAL mode");
            }

            // After the preconditions and inside the try: an engine that is going to throw must not
            // pay fourteen class loads first, and a warm-up that throws anything JfrEventWarmup does
            // not swallow must leave running clear. Still before the first stream exists, which is
            // the point — a JFR event class that first initialises on a virtual thread pins its
            // carrier for the whole <clinit>. The orchestrator warms the Core group too when it
            // starts the transport subsystem; this covers an engine built without one, and the
            // window inside this method, since the orchestrator's call lands after start() returns.
            //
            // Both groups warm in both roles. Roughly half of the fourteen — the PAQS and acceptor
            // events — are unreachable in CLIENT mode, and that is a cost this accepts rather than
            // a property it wants: splitting the group by role needs a catalogue key that is not a
            // Subsystem name. That telemetry-bootstrap mechanism is not implemented; it is tracked in
            // docs/ROADMAP.md ("Telemetry: a contract for events the kernel did not define").
            CoreJfrEventCatalogue.warmHotPath("transport");
            CommunityJfrEventCatalogue.warmHotPath("transport");

            if (serverRole) {
                WorkloadAdmission admission = ContractKernelProviders.workloadAdmission();
                workloadAdmission.set(admission);
                workloadAdmissionEnforced.set(admission.enforced());
                initPaqs();
                startServerRuntime();
                // After the listener is up: a start that fails to bind leaves no refresh thread to clean up.
                MemoryMaintenanceTask refresh = MemoryMaintenanceTask.watermarkRefreshOnly(
                        watermarkManager, watermarkRefreshIntervalMs);
                watermarkRefresh = refresh;
                refresh.start();
            } else {
                // CLIENT mode: there is no acceptor/PAQS, but outbound channels still need a reactor
                // to drive non-blocking ingress and egress (TCK-064). Stand up the reactor loop(s)
                // here so connect() can register channels against them.
                startClientRuntime();
            }
        } catch (RuntimeException ex) {
            stopWatermarkRefresh();
            running.set(false);
            // A failed bind leaves an open, unbound channel, and stop() returns early on an engine that
            // never ran.
            closeQuietly(serverChannel);
            reactors.forEach(NativeTcpReactor::wakeup);
            throw ex;
        }
    }

    /**
     * Graceful stop per the {@code TransportEngine.stop()} contract: stop accepting, drain in-flight
     * streams for a bounded period, then force-close whatever is left.
     *
     * <p>The drain is {@link NativeTcpCarrierDrain#await}: no stream busy, then no stream holding
     * queued writes, then every socket released by its lingering close, under one 60-second hard
     * deadline. The three phases below run in a load-bearing order: draining must happen while the
     * reactors are still serving, not after teardown — a
     * response flushed once the sockets are already closed reaches no peer, so the client sees the
     * connection close with no reply and, if idempotent, retries into a listener that is already
     * gone.
     *
     * <p>Ingress closes first, the reactors stay up to carry responses out, the drain runs while
     * they can still flush, and only then does anything get torn down.
     */
    @Override
    public void stop() {
        // Claim the stop before clearing `running`, and in this order. The reactors' liveness
        // predicate is `running || draining`, so raising `draining` second would leave a window where
        // both read false and a reactor could exit before the drain has even begun — the very failure
        // this method exists to prevent, at instruction scale. Entering through the
        // `draining` CAS also makes the guard atomic: a concurrent second stop() loses the race here
        // and returns, instead of both threads passing a separate check.
        if (!draining.compareAndSet(false, true)) {
            return;
        }
        if (!running.compareAndSet(true, false)) {
            // Not running — nothing to drain, and `draining` must not stay raised or the reactors of a
            // subsequent start() would never be allowed to exit. An async failure clears `running`
            // without passing Phase 3, so the refresh thread is released here too.
            draining.set(false);
            stopWatermarkRefresh();
            return;
        }

        try {
            // Phase 1 — close ingress. No new connections; the reactors keep serving admitted ones.
            closeQuietly(serverChannel);

            Thread acceptor = acceptorThread;
            if (acceptor != null) {
                try {
                    acceptor.join(2_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            // Phase 2 — drain in-flight streams while the write path is still alive.
            NativeTcpCarrierDrain.await(paqs, engineName(), runtimeByChannel.values(), drainDeadlineNanos);
        } finally {
            // Phase 3 — the drain is over by completion, by deadline, or by a throw above; either way
            // the loops come down. In a finally because `draining` is this method's own re-entry
            // guard: leaving it raised makes the engine permanently unstoppable. The reactors' liveness
            // predicate is `running || draining`, `running` is already false, and a second stop() loses
            // the entry CAS and returns — so the reactors would spin forever and every accepted fd
            // would leak, with no recovery short of restarting the JVM.
            draining.set(false);
            for (NativeTcpReactor reactor : reactors) {
                reactor.wakeup();
            }
            for (NativeTcpReactor reactor : reactors) {
                reactor.join(2_000L);
            }

            // After the reactors: admission reads the level for as long as they can accept a stream.
            stopWatermarkRefresh();
            closeSelectorAndChannels();
        }
    }

    /** Stops and forgets the refresh task, if any; idempotent. The null records absence. */
    @SuppressWarnings("PMD.NullAssignment")
    private void stopWatermarkRefresh() {
        MemoryMaintenanceTask refresh = watermarkRefresh;
        watermarkRefresh = null;
        if (refresh != null) {
            refresh.stop();
        }
    }

    /**
     * Opens an outbound TCP connection and its single bidirectional stream, in CLIENT or DUAL mode.
     *
     * <p>When this carrier dials TLS, the connection's engine verifies the server against
     * {@code host}: a DNS name against the certificate's DNS entries, sent as the server name
     * indication, an IP literal against its IP entries. The handshake runs on the stream's first
     * read or write, which throws {@code TlsHandshakeException} ({@code EX-NET-2001}) if it fails.
     *
     * @param host remote host name or IP address to connect to
     * @param port remote port to connect to
     * @return the established connection, with its stream already registered on a reactor; its
     *         {@link TransportConnection#remoteAddress()} is the address {@code host} resolved to,
     *         not {@code host} itself
     * @throws IllegalStateException if the mode does not support outbound connect, or the engine
     *                                is not running, including one closed while this connect was
     *                                in flight
     * @throws TransportException    if the connection could not be established ({@code EX-NET-4001}),
     *                                including, before any socket opens, a {@code host} that is
     *                                neither a DNS name nor an IP literal while this carrier dials
     *                                TLS, and a carrier whose crypto provider cannot verify an
     *                                outbound peer; each with a {@code TlsHandshakeException} cause
     */
    @Override
    public TransportConnection connect(String host, int port) {
        if (mode() != TransportMode.CLIENT && mode() != TransportMode.DUAL) {
            throw new IllegalStateException("Transport mode does not support outbound connect");
        }
        if (!running.get()) {
            throw new IllegalStateException(ENGINE_NOT_RUNNING);
        }
        if (clientTls.refusesOutbound()) {
            throw TransportException.bindFailure(engineName(), port,
                    new TlsHandshakeException(-1, TlsFailureDetail.NO_PEER_VERIFIER));
        }
        TlsPeerIdentity peer = null;
        if (clientTls.armed()) {
            try {
                peer = TlsPeerIdentity.of(host);
            } catch (TlsHandshakeException invalidHost) {
                throw TransportException.bindFailure(engineName(), port, invalidHost);
            }
        }

        SocketChannel channel = null;
        TlsEngine tlsEngine = null;
        NativeTcpConnection connection = null;
        NativeTcpStream stream = null;
        boolean connected = false;
        try {
            backend.validateClientSocketBackendOnce(allocator, host, port);
            channel = SocketChannel.open();
            // Connect blocking (avoids OP_CONNECT handling), then flip the connected channel to
            // non-blocking UNCONDITIONALLY before reactor registration. This is the TCK-064 root
            // cause fix: a blocking plain client FD makes seamRead's EAGAIN->0 path unreachable, so
            // native recv() blocks and pins the VT carrier. Non-blocking recv yields cleanly to the
            // reactor instead. TLS-FD channels were already flipped here; plain channels now are too.
            channel.configureBlocking(true);
            channel.connect(new InetSocketAddress(host, port));
            channel.configureBlocking(false);
            if (peer != null) {
                tlsEngine = newClientEngine(peer);
            }
            bindTlsFdIfRequired(tlsEngine, channel);
            final SocketChannel connectedChannel = channel;

            // The connection reports the address the channel reached, as an accepted connection
            // does: TransportConnection#remoteAddress is the peer's address, and the host name the
            // caller dialled stays the caller's. A layer that needs the name, such as an HTTP client
            // writing Host, takes it from its own request rather than from the connection.
            InetSocketAddress reached = resolveRemoteAddress(connectedChannel);
            connection = new NativeTcpConnection(
                    connectionSeq.getAndIncrement(),
                    reached.getAddress().getHostAddress(),
                    reached.getPort());

            stream = new NativeTcpStream(
                    engineName(),
                    streamSeq.getAndIncrement(),
                    connectedChannel,
                    connection,
                    allocator,
                    tlsEngine,
                    () -> requestWriteInterest(connectedChannel),
                    () -> onStreamClosed(connectedChannel),
                    backend.socketHandles(),
                    NativeTcpHandshakeBackoff.PARK,
                    config.maxQueuedWriteBytes());
            if (tlsEngine instanceof CommunityTlsEngine) {
                stream.markTlsBoundFromCarrier();
            }

            connection.bindSingleStream(stream);
            // Refused once stop() has sealed the registry; admitted before that, the stream is in
            // the set stop() closes. Counted as soon as it is registered, because from then on its
            // close — by stop(), by the release below, or by the caller — is what uncounts it.
            ChannelRuntimeRegistry.ChannelRuntimeState runtime = registerRuntime(stream, connectedChannel);
            afterClientRegistration.run();
            activeConnections.incrementAndGet();
            activeStreams.incrementAndGet();
            registerClientChannel(runtime, connectedChannel);
            totalAccepted.incrementAndGet();
            connected = true;
            return connection;
        } catch (IOException e) {
            throw TransportException.bindFailure(engineName(), port, e);
        } finally {
            // Whatever ended the connect early, including an Error, releases what it had built.
            if (!connected) {
                releaseFailedConnect(connection, stream, tlsEngine, channel);
            }
        }
    }

    /**
     * Closes what a connect that failed holds, each resource once, through its owner at that point,
     * as {@link #releaseFailedAccept} does for an accepted socket. A stream bound to the connection
     * closes through the connection; a stream built but not bound closes itself. A stream owns the
     * socket and the TLS engine, so closing it releases both with its own buffers, and removes its
     * registry entry if it has one; without a stream, the engine and the socket are closed here.
     *
     * @param connection the connection built for the connect, or {@code null} if it failed before that
     * @param stream     the stream built for the connect, or {@code null} if it failed before that
     * @param tlsEngine  the client engine, or {@code null}
     * @param channel    the socket, or {@code null}
     */
    private static void releaseFailedConnect(NativeTcpConnection connection,
                                             NativeTcpStream stream,
                                             TlsEngine tlsEngine,
                                             SocketChannel channel) {
        if (connection != null) {
            connection.close();
        }
        if (stream != null) {
            stream.close();
            return;
        }
        closeQuietly(tlsEngine);
        closeQuietly(channel);
    }

    /**
     * A client engine that verifies the server against {@code peer}. {@link #close()} closes the
     * client TLS only after {@link #stop()}, so an engine build refused once the client TLS is
     * closed belongs to a connect that lost to that close, and is reported as the engine not running.
     *
     * @param peer the identity the server must present
     * @return a new engine the caller owns
     * @throws IllegalStateException ({@code Engine is not running}) if the client TLS was closed
     */
    private TlsEngine newClientEngine(TlsPeerIdentity peer) {
        try {
            return engineBindings.call(() -> clientTls.newEngine(peer));
        } catch (IllegalStateException refused) {
            if (clientTls.isClosed()) {
                throw new IllegalStateException(ENGINE_NOT_RUNNING, refused);
            }
            throw refused;
        }
    }

    @Override
    public TransportMode mode() {
        return config.mode();
    }

    /**
     * Returns a point-in-time snapshot of accept, connection and stream counters.
     *
     * @return the current snapshot, or {@link TransportStats#EMPTY} when the engine has not been
     *         started
     */
    @Override
    public TransportStats stats() {
        if (!running.get()) {
            return TransportStats.EMPTY;
        }
        // Both refusal paths, not just the PAQS one. A caller reading totalRejected is asking "is
        // this server turning work away", and an accept-time refusal is the most total form of that.
        long rejected = refusedConnections.get() + gateRefusedConnections.get();
        PaqsScheduler localPaqs = paqs;
        if (localPaqs != null) {
            rejected += localPaqs.loadShedder().shedCount();
        }
        return new TransportStats(
                (int) activeConnections.get(),
                activeStreams.get(),
                totalAccepted.get(),
                rejected,
                0,
                0,
                acceptFaults.get()
        );
    }

    @Override
    public String engineName() {
        return ENGINE_NAME;
    }

    /**
     * Terminal, idempotent shutdown: runs {@link #stop()}, then releases the socket backend's native
     * handles, then the client trust store. Engines already built keep their own reference to the
     * store. Safe to call more than once, and safe to call without a prior {@link #start()}.
     */
    @Override
    // An ordered teardown of fields, each released even if the one before it threw.
    @SuppressWarnings("PMD.UseTryWithResources")
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            stop();
        } finally {
            try {
                backend.close();
            } finally {
                clientTls.close();
            }
        }
    }

    /* default */ void afterClientRegistration(Runnable hook) {
        this.afterClientRegistration = Objects.requireNonNull(hook, "hook must not be null");
    }

    /* default */ void beforeAcceptedRegistration(Runnable hook) {
        this.beforeAcceptedRegistration = Objects.requireNonNull(hook, "hook must not be null");
    }

    /* default */ int registeredChannelCount() {
        return runtimeByChannel.size();
    }

    /* default */ boolean isRunning() {
        return running.get();
    }

    /** Test seam: the refresh interval; refused once running. */
    /* default */ void watermarkRefreshIntervalMs(long intervalMs) {
        if (running.get()) {
            throw new IllegalStateException("Cannot change the watermark refresh interval after start()");
        }
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("intervalMs must be > 0");
        }
        this.watermarkRefreshIntervalMs = intervalMs;
    }

    /** Test seam: the deadline for queued writes and lingering sockets; refused once running. */
    /* default */ void drainDeadlineNanos(long nanos) {
        if (running.get()) {
            throw new IllegalStateException("Cannot change the drain deadline after start()");
        }
        if (nanos <= 0) {
            throw new IllegalArgumentException("nanos must be > 0");
        }
        this.drainDeadlineNanos = nanos;
    }

    /** The level the admission arbiter reads; {@code NORMAL} before the first server start. */
    /* default */ WatermarkLevel watermarkLevel() {
        WatermarkManager manager = watermarkManager;
        return manager == null ? WatermarkLevel.NORMAL : manager.currentLevel();
    }

    /* default */ boolean watermarkRefreshRunning() {
        MemoryMaintenanceTask refresh = watermarkRefresh;
        return refresh != null && refresh.isRunning();
    }

    /**
     * Whether the reactor loops should keep selecting.
     *
     * <p>Distinct from {@link #isRunning()} because a graceful stop has two phases, and collapsing
     * them is what broke the drain: {@code running} goes false the instant {@link #stop()} decides to
     * stop <em>accepting</em>, while the reactors must keep flushing responses for streams already
     * admitted. A reactor that exits on {@code running} alone takes the write path down with it, so
     * the drain that follows has nothing left to drain through.
     *
     * <p>These are two independent reads, not one atomic state, so {@link #stop()} owes them an
     * ordering invariant: at least one of the two flags reads true from the moment a stop is claimed
     * until the drain has finished. {@code stop()} raises {@code draining} <em>before</em> clearing
     * {@code running} for exactly that reason — the reverse order leaves a window, however narrow, in
     * which both read false and a reactor exits ahead of the drain.
     */
    /* default */ boolean isReactorActive() {
        return running.get() || draining.get();
    }

    /* default */ String requestedSocketBackend() {
        return backend.requestedSocketBackend();
    }

    /* default */ String activeSocketBackend() {
        return backend.activeSocketBackend();
    }

    /* default */ boolean isFfmSocketBackendArmed() {
        return backend.isFfmSocketBackendArmed();
    }

    /* default */ boolean isServerSocketValidationSuccessful() {
        return backend.isServerSocketValidationSuccessful();
    }

    /* default */ boolean isClientSocketValidationSuccessful() {
        return backend.isClientSocketValidationSuccessful();
    }

    /* default */ int listenerBacklog() {
        return computeListenerBacklog(config.maxConnections());
    }

    private static int computeListenerBacklog(int maxConnections) {
        if (maxConnections <= 0) {
            return MIN_LISTENER_BACKLOG;
        }
        return Math.clamp(maxConnections, MIN_LISTENER_BACKLOG, MAX_LISTENER_BACKLOG);
    }

    private static int readMaxTlsRecordsPerRead() {
        String raw = System.getProperty("exeris.transport.maxTlsRecordsPerRead", "32");
        try {
            int parsed = Integer.parseInt(raw);
            // A non-positive cap would silently disable per-readable record draining (the drain loop
            // never iterates), starving every connection on this carrier — reject it like a malformed
            // value rather than honouring the foot-gun.
            if (parsed <= 0) {
                LOG.log(System.Logger.Level.WARNING,
                        "exeris.transport.maxTlsRecordsPerRead must be positive (was \"{0}\"); using default 32", raw);
                return 32;
            }
            return parsed;
        } catch (NumberFormatException _) {
            // A malformed tuning flag must not fail class init — fall back to the documented default.
            LOG.log(System.Logger.Level.WARNING,
                    "Invalid exeris.transport.maxTlsRecordsPerRead=\"{0}\"; using default 32", raw);
            return 32;
        }
    }

    private void initPaqs() {
        WatermarkManager manager = new WatermarkManager(allocator);
        // The arbiter reads a cached level. Without a first sample here, an engine started under
        // memory pressure would admit until the first periodic refresh.
        manager.refresh();
        // Built under the TimeSource bound by this start(), which times the arbiter's startup grace.
        ResourceArbiter arbiter = new ResourceArbiter(manager);
        this.watermarkManager = manager;
        AdmissionController admissionController =
                new AdmissionController(arbiter, config.maxActiveStreams());
        StreamLoadShedder shedder = new StreamLoadShedder(engineName());
        this.paqs = new PaqsScheduler(
                admissionController,
                shedder,
                streamHandler,
                stream -> StreamPriority.NORMAL,
                engineName());
    }

    /**
     * Builds and starts {@code reactorCount} reactor loops, replacing any prior set.
     * Shared by SERVER/DUAL bootstrap and CLIENT bootstrap so both roles drive the same
     * non-blocking selector model.
     */
    private void startReactors(int reactorCount) throws IOException {
        reactors.clear();
        for (int i = 0; i < reactorCount; i++) {
            reactors.add(new NativeTcpReactor(this, i, Selector.open()));
        }
        nextReactorIndex.set(0);
        for (NativeTcpReactor reactor : reactors) {
            reactor.start();
        }
    }

    /** Whether the listening channel is open; for tests. */
    /* default */ boolean listenerOpen() {
        ServerSocketChannel listener = serverChannel;
        return listener != null && listener.isOpen();
    }

    private void startServerRuntime() {
        try {
            backend.validateServerSocketBootstrapOnce(allocator);

            serverChannel = ServerSocketChannel.open();
            serverChannel.configureBlocking(true);
            serverChannel.bind(new InetSocketAddress(config.bindAddress(), config.port()), listenerBacklog());

            startReactors(Math.max(1, config.reactorCount()));

            acceptorThread = Thread.ofPlatform()
                    .name("carrier/native-tcp/acceptor")
                    .start(this::runAcceptorLoop);
        } catch (IOException e) {
            throw TransportException.engineStartFailure(engineName(), config.port(), e);
        }
    }

    private void startClientRuntime() {
        try {
            // CLIENT/DUAL outbound paths multiplex a small number of channels; a single reactor
            // is sufficient and intentionally avoids spawning surplus reactor platform threads.
            // Surplus client reactors would oversubscribe constrained cores (2-vCPU CI) and starve
            // the VT carriers running stream handlers — the same class of stall TCK-064 fixes.
            startReactors(1);
        } catch (IOException e) {
            throw TransportException.engineStartFailure(engineName(), config.port(), e);
        }
    }

    private void runAcceptorLoop() {
        acceptorLoop(this::acceptPendingConnections, () -> acceptsObserved);
    }

    /**
     * One pass over the listener — accepts until it would block on nothing, or throws.
     *
     * <p>A seam so a test can drive the loop below with a pass that fails and then recovers,
     * proving the loop continues rather than exits: asserting the retry classification in
     * isolation would test the judgement and not the consequence.
     */
    /* default */ @FunctionalInterface
    interface AcceptPass {
        void run() throws IOException;
    }

    /**
     * Runs accept passes until the carrier stops, retrying a failed accept instead of ending the
     * listener.
     *
     * <p>An {@link IOException} from {@code accept()} is retried rather than treated as fatal: it
     * is how descriptor exhaustion surfaces — {@code EMFILE} is an {@code IOException} with nothing
     * in its type to distinguish it — and the condition is transient by nature, since descriptors
     * come back as connections close. Ending the listener on it would demand a process restart to
     * serve again, for a condition that clears on its own.
     *
     * <p><b>Every {@code IOException} is retried, rather than a list of transient ones.</b> Java
     * gives no typed signal here, so classifying would mean matching on the message, and a message
     * that does not match leaves exactly this failure mode unhandled — on a different JDK, OS or
     * locale. The two directions are not symmetric: retrying a fatal condition costs a bounded delay
     * before the same outcome, while refusing to retry a transient one loses the listener. So the
     * bound does the work classification would have: {@link #MAX_CONSECUTIVE_ACCEPT_FAILURES}
     * accepts in a row that all fail is a condition that is not clearing, and the fatal path is
     * taken then.
     *
     * @param pass             one accept pass
     * @param acceptsObserved  running count of accepts that returned a socket, so a pass that
     *                         served a connection before throwing can be told apart from one that
     *                         served nothing
     */
    /* default */ void acceptorLoop(AcceptPass pass, LongSupplier acceptsObserved) {
        acceptorLoop(pass, acceptsObserved, MAX_CONSECUTIVE_ACCEPT_FAILURES);
    }

    /**
     * Overload of {@link #acceptorLoop(AcceptPass, LongSupplier)} exposing the failure ceiling as a
     * parameter, for tests that need to reach the fatal path directly.
     *
     * @param pass             one accept pass
     * @param acceptsObserved  running count of accepts that returned a socket
     * @param ceiling          consecutive failures tolerated before the fatal path; a parameter so
     *                         a test can reach the bound without spending the real backoff of the
     *                         shipped one
     */
    /* default */ void acceptorLoop(AcceptPass pass, LongSupplier acceptsObserved, int ceiling) {
        int consecutiveFailures = 0;
        while (running.get()) {
            long acceptsBefore = acceptsObserved.getAsLong();
            try {
                pass.run();
                consecutiveFailures = 0;
            } catch (AsynchronousCloseException ignored) {
                // shutdown path
                return;
            } catch (IOException e) {
                if (!running.get()) {
                    return;
                }
                // Progress is read from the counter rather than from how the pass returned, and the
                // difference is not cosmetic: a pass that accepts a connection and then throws while
                // probing for the next one leaves by the THROW, skipping any return value. Under the
                // pressure this fix exists to survive — descriptors freeing one at a time — that is
                // the normal shape, and a streak built from return values would climb to the ceiling
                // while the listener was demonstrably still serving.
                boolean served = acceptsObserved.getAsLong() > acceptsBefore;
                consecutiveFailures = served ? 1 : consecutiveFailures + 1;
                if (!retryAccept(e, consecutiveFailures, ceiling)) {
                    return;
                }
            }
        }
    }

    /**
     * Decides whether the acceptor pauses and tries again, and pauses if so.
     *
     * @return {@code false} when the loop must end — the streak passed the ceiling, or the pause was
     *         interrupted
     */
    private boolean retryAccept(IOException failure, int streak, int ceiling) {
        if (streak > ceiling) {
            handleAsyncFailure("acceptor", failure);
            return false;
        }
        long backoffMillis = Math.min(ACCEPT_RETRY_BASE_MILLIS * streak, ACCEPT_RETRY_MAX_MILLIS);
        CommunityAcceptRetryEvent.emit(config.bindAddress(), config.port(),
                failure.getClass().getName(), streak, backoffMillis);
        try {
            Thread.sleep(backoffMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            // Symmetric with the ceiling above rather than a quiet return: the acceptor thread is
            // ending either way, and leaving `running` true would advertise a listener that is gone.
            handleAsyncFailure("acceptor", failure);
            return false;
        }
        return true;
    }

    /* default */ void handleAsyncFailure(String stage, Exception error) {
        boolean wasRunning = running.getAndSet(false);
        closeQuietly(serverChannel);
        for (NativeTcpReactor reactor : reactors) {
            reactor.wakeup();
        }
        if (wasRunning) {
            LOG.log(System.Logger.Level.WARNING, "Async transport failure in " + stage, error);
        }
    }

    /**
     * Records a connection refused at the {@code maxConnections} ceiling.
     *
     * <p>Observability only — the refusal itself is unchanged. Whether an accept-time cap is the
     * right mechanism, and whether its default is right, are separate decisions; this makes the
     * existing behaviour visible so they can be taken on evidence.
     */
    private void recordRefusal() {
        long total = refusedConnections.incrementAndGet();
        CommunityConnectionRefusedEvent.emit(
                config.bindAddress(), config.port(), activeConnections.get(),
                config.maxConnections(), total);
    }

    /**
     * Records a connection that was accepted and then failed during setup.
     *
     * <p>Recovery is unchanged — continuing the accept loop after a per-connection failure is
     * correct, and making this fatal would trade a silent drop for an availability regression. Only
     * the silence is removed.
     */
    private void recordAcceptFault(RuntimeException exception) {
        long total = acceptFaults.incrementAndGet();
        CommunityAcceptFaultEvent.emit(
                config.bindAddress(), config.port(), exception.getClass().getName(), total);
    }


    private boolean tryReserveConnectionSlot() {
        long maxConnections = config.maxConnections();
        while (true) {
            long current = activeConnections.get();
            if (current >= maxConnections) {
                return false;
            }
            if (activeConnections.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * The configured idle timeout in milliseconds, {@code 0} when reclamation is disabled.
     *
     * <p>Read once per reactor at construction to build its {@link NativeTcpIdleReaper}. It comes
     * straight off {@code TransportConfig}, which is where {@code transport.idleTimeoutMillis}
     * and {@code http.idleTimeoutMillis} both land.
     *
     * @return the timeout carried on this carrier's transport configuration
     */
    /* default */ long idleTimeoutMillis() {
        return config.idleTimeoutMillis();
    }

    /* default */ void closeKeyStream(SelectionKey key) {
        // Two callers, both on the reactor thread, and both wanting the same teardown. First, the
        // select-loop catch(RuntimeException) (NativeTcpReactor) after a per-key dispatch
        // (read-ingress or flush) faulted — most often an unwrap-on-closed TlsDecryptException once
        // the stream's TLS engine is already closed. Second, NativeTcpIdleReaper, when a connection
        // has moved no bytes for transport.idleTimeoutMillis. The first connection is unrecoverable
        // and the second is unattended; neither can be waited on, so both tear down ABORTIVELY.
        // Point 2 below is why the idle path in particular must not take a graceful close: a peer
        // quiet enough to be reclaimed is a peer that may never drain the queue that close waits on.
        //  1. cancel the key synchronously — removes it from this reactor's selector so the
        //     level-triggered dead channel cannot re-fire (read OR write) and busy-spin the reactor
        //     while teardown completes. Direct cancel honours the single-consumer key protocol
        //     (this runs on the reactor thread); a graceful interest-narrow does not suffice because
        //     a closed-engine stream's queued egress is undrainable and would keep OP_WRITE armed.
        //  2. reset() rather than close(): reset abandons the undrainable queue and sets
        //     resetRequested — the designed escape hatch (issue #180) that lets finishCloseIfDrained
        //     bypass its drain gate, finalize, and deregister the channel, including under
        //     slot-owner deferral via the deferred-abort wake. A graceful close() would defer
        //     forever here.
        if (key.isValid()) {
            key.cancel();
        }
        if (!(key.channel() instanceof SocketChannel channel)) {
            return;
        }
        NativeTcpStream stream = resolveStream(channel);
        if (stream == null) {
            return;
        }
        stream.markRemoteClosed();
        stream.reset(DISPATCH_FAULT_RESET_CODE);
    }

    private void acceptPendingConnections() throws IOException {
        SocketChannel acceptedChannel = acceptOne();
        while (acceptedChannel != null && running.get()) {
            SocketChannel currentChannel = acceptedChannel;
            NativeTcpConnection connection = null;
            NativeTcpStream stream = null;
            boolean slotReserved = false;
            WorkloadAdmission admittedBy = null;
            boolean streamBound = false;
            boolean connectionManagedByStreamLifecycle = false;
            try {
                // The workload gate decides first and the connection is closed untouched: no byte is
                // written and no handshake starts, so a refused connection costs the peer nothing to
                // read and the carrier nothing to unwind.
                WorkloadAdmission gateInForce = workloadAdmission.get();
                GateOutcome gate = admitThroughGate(gateInForce);
                admittedBy = admittingGate(gate, gateInForce);
                slotReserved = gate != GateOutcome.REFUSED && tryReserveConnectionSlot();
                if (!slotReserved) {
                    refuseAtAccept(currentChannel, gate);
                    acceptedChannel = acceptOne();
                    continue;
                }
                configureAcceptedChannel(currentChannel);

                InetSocketAddress remote = resolveRemoteAddress(currentChannel);
                connection = new NativeTcpConnection(
                        connectionSeq.getAndIncrement(),
                        remote.getAddress().getHostAddress(),
                        remote.getPort());

                stream = buildAcceptedStream(currentChannel, connection);
                connection.bindSingleStream(stream);
                streamBound = true;
                beforeAcceptedRegistration.run();
                ChannelRuntimeRegistry.ChannelRuntimeState runtime =
                        registerRuntime(stream, currentChannel, admittedBy);
                // Registered: the slot and the admission are released by the stream's close from here
                // on, not by the finally below. A refused registration leaves them to the finally.
                connectionManagedByStreamLifecycle = true;
                registerConnection(connection, stream, currentChannel, runtime);
            } catch (RuntimeException exception) {
                recordAcceptFault(exception);
                releaseFailedAccept(currentChannel, connection, stream, streamBound);
            } finally {
                if (!connectionManagedByStreamLifecycle) {
                    releaseUnmanaged(slotReserved, admittedBy);
                }
            }
            acceptedChannel = acceptOne();
        }
    }

    /** What the workload gate decided for one accepted connection. */
    private enum GateOutcome {
        /** The gate is not enforced; the connection is not counted against it. */
        NOT_ENFORCED,
        /** The gate admitted the connection, which now holds one admission. */
        ADMITTED,
        /** The gate refused the connection, which holds nothing. */
        REFUSED
    }

    /** The gate that holds the connection's admission, or {@code null} when the connection holds none. */
    private static WorkloadAdmission admittingGate(GateOutcome outcome, WorkloadAdmission gateInForce) {
        return outcome == GateOutcome.ADMITTED ? gateInForce : null;
    }

    private GateOutcome admitThroughGate(WorkloadAdmission gateInForce) {
        if (!workloadAdmissionEnforced.get()) {
            return GateOutcome.NOT_ENFORCED;
        }
        if (gateInForce.tryAdmitConnection()) {
            return GateOutcome.ADMITTED;
        }
        gateRefusedConnections.incrementAndGet();
        return GateOutcome.REFUSED;
    }

    /** Closes an accepted connection the gate or the connection ceiling refused, before it is touched. */
    private void refuseAtAccept(SocketChannel channel, GateOutcome gate) {
        if (gate != GateOutcome.REFUSED) {
            recordRefusal();
        }
        closeQuietly(channel);
    }

    /**
     * Releases what an accepted connection holds when its setup ended before a stream took ownership of
     * the slot and the admission; the admission goes back to the gate that granted it.
     */
    private void releaseUnmanaged(boolean slotReserved, WorkloadAdmission admittedBy) {
        if (slotReserved) {
            activeConnections.decrementAndGet();
        }
        if (admittedBy != null) {
            admittedBy.connectionClosed();
        }
    }

    /**
     * One {@code accept()}, counted.
     *
     * <p>Every probe goes through here, not only the first: the counter is what tells the loop the
     * listener is alive, and a probe that succeeds after an earlier one in the same pass is exactly
     * as much evidence of that as the first was.
     */
    private SocketChannel acceptOne() throws IOException {
        SocketChannel accepted = serverChannel.accept();
        if (accepted != null) {
            acceptsObserved++;
        }
        return accepted;
    }

    private static void configureAcceptedChannel(SocketChannel channel) throws IOException {
        channel.configureBlocking(false);
        channel.socket().setTcpNoDelay(true);
        if (ACCEPTED_SEND_BUFFER_BYTES > 0) {
            channel.setOption(java.net.StandardSocketOptions.SO_SNDBUF, ACCEPTED_SEND_BUFFER_BYTES);
        }
    }

    /**
     * Closes what an accepted connection whose setup threw holds, each resource once, through its
     * owner at that point: a stream bound to the connection closes through the connection, and
     * closes the socket and its TLS engine with it; a stream built but not bound closes itself; with
     * no stream, the socket is closed here. The connection owns no resource of its own, so closing
     * it without a stream only marks it closed.
     *
     * @param channel     the accepted socket
     * @param connection  the connection built for it, or {@code null} if setup failed before that
     * @param stream      the stream built for it, or {@code null} if setup failed before that
     * @param streamBound whether {@code stream} is bound to {@code connection}
     */
    private static void releaseFailedAccept(SocketChannel channel,
                                            NativeTcpConnection connection,
                                            NativeTcpStream stream,
                                            boolean streamBound) {
        if (connection != null) {
            connection.close();
        }
        if (stream == null) {
            closeQuietly(channel);
        } else if (!streamBound) {
            stream.close();
        }
    }

    /**
     * Builds the stream for an accepted socket, with a listener TLS engine when the carrier serves
     * TLS. The returned stream owns the engine. If anything after the engine is created throws, the
     * engine is closed before the failure propagates; the socket stays the caller's.
     *
     * @param channel    the accepted socket
     * @param connection the connection the stream belongs to
     * @return the stream, which owns {@code channel}'s TLS engine if there is one
     */
    private NativeTcpStream buildAcceptedStream(SocketChannel channel, NativeTcpConnection connection) {
        TlsEngine tlsEngine = createListenerTlsEngine();
        try {
            bindTlsFdIfRequired(tlsEngine, channel);
            NativeTcpStream stream = new NativeTcpStream(
                    engineName(),
                    streamSeq.getAndIncrement(),
                    channel,
                    connection,
                    allocator,
                    tlsEngine,
                    () -> requestWriteInterest(channel),
                    () -> onStreamClosed(channel),
                    backend.socketHandles(),
                    NativeTcpHandshakeBackoff.PARK,
                    config.maxQueuedWriteBytes());
            if (tlsEngine instanceof CommunityTlsEngine) {
                stream.markTlsBoundFromCarrier();
            }
            return stream;
        } catch (RuntimeException | Error failure) {
            closeQuietly(tlsEngine);
            throw failure;
        }
    }

    /**
     * Registers the stream with a reactor and arms the one-shot established hook, then returns
     * immediately — the acceptor thread never blocks on the TLS handshake.
     *
     * <p>The hook ({@link #completeEstablished}) fires on the reactor thread once the connection
     * is established: plaintext as soon as the key is armed, TLS once the reactor-driven handshake
     * reaches ACTIVE. Handshakes therefore do not queue behind one another on the single acceptor
     * thread, while preserving the {@code onConnectionEstablished} → {@code schedule}
     * ordering. Slot accounting stays lifecycle-based (released on stream close), so a failed/aborted
     * handshake that closes the stream releases the slot without acceptor involvement.
     */
    private void registerConnection(NativeTcpConnection connection,
                                    NativeTcpStream stream,
                                    SocketChannel currentChannel,
                                    ChannelRuntimeRegistry.ChannelRuntimeState runtime) {
        // Counted before anything below can throw: the stream is registered, so its close uncounts it.
        activeStreams.incrementAndGet();
        NativeTcpReactor owner = selectReactor();
        runtime.markRegistrationPending();
        runtime.bindOwner(owner);

        // Arm the established hook BEFORE enqueueing registration so the reactor can fire it the
        // instant a plaintext key is armed (no lost-wakeup window).
        stream.onEstablished(() -> completeEstablished(connection, stream));

        totalAccepted.incrementAndGet();

        owner.enqueueRegistration(currentChannel);
    }

    /**
     * Fired once on the reactor thread when a connection is established: notifies the connection
     * handler (contractually non-blocking) and schedules the stream in PAQS, in that order. Any
     * failure closes the connection (and releases its slot via the stream close path).
     */
    private void completeEstablished(NativeTcpConnection connection, NativeTcpStream stream) {
        try {
            connectionHandler.onConnectionEstablished(connection);
        } catch (RuntimeException handlerFailure) {
            LOG.log(System.Logger.Level.WARNING,
                    "ConnectionHandler.onConnectionEstablished failed; closing connection", handlerFailure);
            connection.close();
            return;
        }
        try {
            paqs.schedule(stream);
        } catch (RuntimeException scheduleFailure) {
            LOG.log(System.Logger.Level.WARNING,
                    "PAQS schedule rejected stream on establish; closing connection", scheduleFailure);
            connection.close();
        }
    }

    /**
     * Registers an outbound (client) channel with a reactor exactly like an accepted server
     * channel: bind the owner, mark registration pending, and enqueue the REGISTER request so the
     * reactor arms OP_READ (and OP_WRITE when there is already-queued data) on its own thread. This
     * is the TCK-064 fix — client ingress is now reactor-driven against a non-blocking FD instead of
     * a blocking native {@code recv()} on a VT (which pinned the carrier). Egress is unified onto the
     * same key via {@link #requestWriteInterest}: the stream's write callback arms OP_WRITE and the
     * reactor thread runs {@link #flushStream}. No separate ingress/writer VT survives for either
     * plain or TLS-FD client channels.
     */
    private void registerClientChannel(ChannelRuntimeRegistry.ChannelRuntimeState runtime,
                                       SocketChannel channel) {
        NativeTcpReactor owner = selectReactor();
        runtime.markRegistrationPending();
        runtime.bindOwner(owner);
        owner.enqueueRegistration(channel);
    }

    /**
     * A reactor for a new outbound channel. A connect that races {@link #stop()} can read the reactor
     * list while it is being cleared, which shows as an index past the end or an empty slot; either
     * means the engine has stopped, and is reported as such.
     *
     * @throws IllegalStateException if the engine has no reactors, or stopped while this ran
     */
    private NativeTcpReactor selectReactor() {
        int size = reactors.size();
        if (size == 0) {
            throw new IllegalStateException("No reactor loops initialized");
        }
        int index = Math.floorMod(nextReactorIndex.getAndIncrement(), size);
        NativeTcpReactor reactor;
        try {
            reactor = reactors.get(index);
        } catch (IndexOutOfBoundsException cleared) {
            throw new IllegalStateException(ENGINE_NOT_RUNNING, cleared);
        }
        if (reactor == null) {
            throw new IllegalStateException(ENGINE_NOT_RUNNING);
        }
        return reactor;
    }

    private ChannelRuntimeRegistry.ChannelRuntimeState registerRuntime(NativeTcpStream stream,
                                                                       SocketChannel channel) {
        return channelRuntimeRegistry.registerRuntime(stream, channel, ENGINE_NOT_RUNNING);
    }

    private ChannelRuntimeRegistry.ChannelRuntimeState registerRuntime(NativeTcpStream stream,
                                                                       SocketChannel channel,
                                                                       WorkloadAdmission admittedBy) {
        return channelRuntimeRegistry.registerRuntime(stream, channel, ENGINE_NOT_RUNNING, admittedBy);
    }

    private ChannelRuntimeRegistry.ChannelRuntimeState resolveRuntime(SocketChannel channel) {
        return channelRuntimeRegistry.resolveRuntime(channel);
    }

    /* default */ NativeTcpStream resolveStream(SocketChannel channel) {
        return channelRuntimeRegistry.resolveStream(channel);
    }

    /* default */ void readIngress(NativeTcpStream stream) {
        if (stream.usesFdOwnerTls()) {
            // PERF-062: drain all buffered TLS records in one readable event (loop until null =
            // WANT_READ / backpressure / close), bounded by MAX_TLS_RECORDS_PER_READ for fairness.
            // See docs/subsystems/transport.md. The level-triggered selector re-reports any remainder.
            for (int drained = 0; drained < MAX_TLS_RECORDS_PER_READ; drained++) {
                LoanedBuffer offered = stream.readTlsIngressFromFd();
                if (offered == null) {
                    break;
                }
                stream.offerIngress(offered);
            }
            stream.flushPendingAfterIngress();
            return;
        }

        try (LoanedBuffer slab = allocator.allocateCarrierSlab(0)) {
            int read = stream.readPlainIngress(slab.segment(), (int) slab.capacity());
            if (read > 0) {
                if (stream.isClosed()) {
                    return;
                }
                slab.setSize(read);
                LoanedBuffer offered = adaptTlsIfNeeded(stream, slab, read);
                if (offered != null) {
                    stream.offerIngress(offered);
                }
                return;
            }
            if (read < 0) {
                stream.markRemoteClosed();
            }
        } catch (IOException e) {
            stream.markRemoteClosed();
            stream.close();
        }
    }

    private LoanedBuffer adaptTlsIfNeeded(NativeTcpStream stream, LoanedBuffer slab, int read) {
        if (stream.tlsEngine() == null) {
            slab.retain();
            return slab;
        }
        return stream.decryptIngress(slab, read);
    }

    /* default */ void flushStream(NativeTcpStream stream, SelectionKey key) {
        boolean drained;
        try {
            drained = stream.flushPendingWrites();
        } catch (TransportStreamClosedException _) {
            // The peer ended the stream: the abort already released the queue and the stream finishes
            // its own close and cancels the key, so this is not a dispatch fault. The writer's next
            // call reports the signal.
            return;
        }
        if (drained && !stream.hasPendingData() || stream.hasPendingData() && stream.stalledOnRead()) {
            key.interestOps(SelectionKey.OP_READ);
        }
    }

    private void requestWriteInterest(SocketChannel channel) {
        ChannelRuntimeRegistry.ChannelRuntimeState runtime = resolveRuntime(channel);
        NativeTcpReactor owner = runtime != null ? runtime.owner() : channelOwner.get(channel);
        if (owner == null) {
            return;
        }
        owner.enqueueWriteInterest(channel);
    }

    private void onStreamClosed(SocketChannel channel) {
        ChannelRuntimeRegistry.ChannelRuntimeState runtime = runtimeByChannel.remove(channel);
        if (runtime == null) {
            NativeTcpReactor owner = channelOwner.remove(channel);
            if (owner != null) {
                owner.cancelKey(channel);
            }
            if (streamByChannel.remove(channel) != null) {
                activeStreams.decrementAndGet();
                activeConnections.decrementAndGet();
            }
            return;
        }

        NativeTcpReactor owner = runtime.detachOwner();
        if (owner != null) {
            owner.cancelKey(channel);
        }

        streamByChannel.remove(channel, runtime.stream());
        channelOwner.remove(channel);

        if (runtime.beginLifecycleCleanup()) {
            activeStreams.decrementAndGet();
            activeConnections.decrementAndGet();
            // Once per lifecycle, like the slot above, and only for a connection the gate admitted:
            // an outbound connection never took an admission.
            WorkloadAdmission admittedBy = runtime.admittedBy();
            if (admittedBy != null) {
                admittedBy.connectionClosed();
            }
        }
    }

    private TlsEngine createListenerTlsEngine() {
        if (cryptoProvider == null || listenerCryptoConfig == null) {
            return null;
        }
        return engineBindings.call(() -> cryptoProvider.createTlsEngine(listenerCryptoConfig));
    }

    /**
     * Initialises, on the constructing thread, the classes {@link #connect} and the stream's failure
     * reporting use, so no class initialiser runs on a connecting virtual thread.
     */
    private static void warmOutboundTlsClasses() {
        TlsPeerIdentity.of("localhost");
        TlsPeerIdentity.of(java.net.InetAddress.getLoopbackAddress().getHostAddress());
        new NativeTcpTlsFailure(-1, -1L).toException();
        TransportException.bindFailure(ENGINE_NAME, 0,
                new TlsHandshakeException(-1, TlsFailureDetail.NO_PEER_VERIFIER));
    }

    private static void bindTlsFdIfRequired(TlsEngine tlsEngine, SocketChannel channel) {
        if (!(tlsEngine instanceof CommunityTlsEngine communityTlsEngine)) {
            return;
        }
        communityTlsEngine.bindFileDescriptor(SocketChannelFdAccess.requireFd(channel));
    }

    private void closeSelectorAndChannels() {
        // Sealed in the same step as the snapshot, so a connect still in flight is either in it or
        // refused its registration, and closes its own stream.
        for (ChannelRuntimeRegistry.ChannelRuntimeState runtime : channelRuntimeRegistry.sealAndSnapshot()) {
            NativeTcpCarrierDrain.closeStream(runtime.stream());
        }
        runtimeByChannel.clear();
        streamByChannel.clear();
        channelOwner.clear();

        for (NativeTcpReactor reactor : reactors) {
            reactor.closeSelector();
        }
        reactors.clear();
    }

    private static InetSocketAddress resolveRemoteAddress(SocketChannel channel) throws IOException {
        return (InetSocketAddress) channel.getRemoteAddress();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // best effort
        }
    }

}
