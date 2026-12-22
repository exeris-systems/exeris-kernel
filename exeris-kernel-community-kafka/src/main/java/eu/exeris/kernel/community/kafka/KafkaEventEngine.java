/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.kafka;

import eu.exeris.kernel.core.events.InMemoryEventBus;
import eu.exeris.kernel.core.events.isolation.CoreIsolationKeyRegistry;
import eu.exeris.kernel.core.events.isolation.IsolationStamp;
import eu.exeris.kernel.spi.events.EventBatchProcessor;
import eu.exeris.kernel.spi.events.EventBus;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventEngine;
import eu.exeris.kernel.spi.events.EventEngineConfig;
import eu.exeris.kernel.spi.events.EventEngineStats;
import eu.exeris.kernel.spi.events.EventHandler;
import eu.exeris.kernel.spi.events.EventLoop;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventQueue;
import eu.exeris.kernel.spi.events.EventRegistry;
import eu.exeris.kernel.spi.events.EventTypeSpec;
import eu.exeris.kernel.spi.events.IsolationKeyRegistry;
import eu.exeris.kernel.spi.events.SubscriptionToken;
import eu.exeris.kernel.spi.exceptions.events.EventBusException;
import eu.exeris.kernel.spi.exceptions.events.EventEngineException;

import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetCommitCallback;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * Community Kafka {@link EventEngine} binding.
 *
 * <h2>Wire Model</h2>
 * <ul>
 *   <li>{@link EventBus#publish} delegates to a Kafka {@link Producer}; the Kafka topic is the
 *       registered type's binding-agnostic {@code topic} override when present, else the
 *       name-derived {@code KafkaEventConfig.topicFor(spec.name())} default (ADR-050). The
 *       partition key is the 16-byte stream UUID (so events for the same saga land on the same
 *       partition).</li>
 *   <li>Subscribers register against an internal {@link InMemoryEventBus}; nothing is delivered
 *       locally on publish — events surface to local subscribers only after a Kafka roundtrip,
 *       which gives the same semantics as a remote subscriber.</li>
 *   <li>{@link EventLoop#start} spins up a virtual thread that runs a Kafka
 *       {@link KafkaConsumer} poll loop. Each polled record is decoded, wrapped in a fresh
 *       {@link KafkaHeapEventPayload}, and published onto the internal in-memory bus for
 *       local fan-out.</li>
 * </ul>
 *
 * <p>The bus is therefore {@linkplain EventBus#isBrokered() brokered}.
 * {@link EventBus#publishAndAwait} returns once the broker has acknowledged the record — from every
 * in-sync replica when {@link KafkaEventConfig#requireAllAcks()} is true ({@code acks=all}), from
 * the partition leader otherwise ({@code acks=1}) — and awaits no handler, local or remote. Both
 * publishing methods encode the caller's payload into the record and close it exactly once, on
 * success or refusal; local handlers receive a fresh payload per consumed record.
 *
 * <h2>The Wall</h2>
 * <p>{@code org.apache.kafka.clients.*} is referenced ONLY in this package
 * ({@code eu.exeris.kernel.community.kafka}). Core's {@code OutboxBrokerPort} and the SPI
 * remain implementation-blind; the {@link KafkaEventBrokerPort} adapter bridges the two
 * worlds without exposing Kafka types upstream.
 *
 * <h2>Commit Modes</h2>
 * <p>The mode is decided once, from the effective consumer properties: <em>manual</em> when
 * {@code enable.auto.commit} is {@code false} (set through
 * {@link KafkaEventConfig#consumerOverrides()}), otherwise <em>auto</em> (the default). In auto mode
 * each record is published onto the in-process bus fire-and-forget and the Kafka client commits on
 * its own schedule, which is at-most-once on the consume side: a handler that fails after the
 * record was handed over loses it. In manual mode each record is delivered with
 * {@link EventBus#publishAndAwait} from the poll thread, which waits for every handler, and the loop calls {@code commitAsync()}
 * after every non-empty batch whose records were all handled; any failure ends the loop without
 * committing that batch (see {@link #loopFailure()}), so the batch is redelivered, and a final
 * {@code commitSync} runs on a clean stop. At-least-once covers <em>consumption</em>, not the output
 * a handler produces: a batch's commit can precede the acknowledgement of sends its handlers made,
 * and a failed asynchronous send is surfaced by stopping the loop, not by redelivery.
 *
 * <h2>Shutdown</h2>
 * <p>{@link #close()} is terminal and idempotent. It stops the loop without interrupting it; the
 * loop thread then flushes the producer, commits (manual mode, no failure), and closes the consumer,
 * and the caller closes the producer last. The commit and the two closes are each bounded by
 * {@link KafkaEventConfig#closeTimeout()}; the flush is bounded only by the producer's own
 * {@code delivery.timeout.ms}.
 * A loop that does not finish in time is interrupted as an escalation, and that is not reported as a
 * failure.
 *
 * <h2>Raw Records</h2>
 * <p>{@link #records()} exposes an opt-in {@link KafkaRecordChannel} for topics whose records carry
 * no Exeris header: a {@link KafkaRecordHandler} receives the Kafka {@code ConsumerRecord} itself, and
 * {@link KafkaRecordChannel#send} produces a record as given. The channel bypasses the in-memory
 * {@link EventBus}, and with it the ADR-101 isolation scoping and the Exeris wire header; topics of
 * registered event types and the event-log topic are refused in both directions. Raw handlers run on
 * the consumer loop thread, in offset order per partition (ordering is per partition, not across
 * them), in both commit modes, and are not counted in {@link EventEngineStats#processedTotal()}. Its
 * rebalance hooks are an observation surface for partition-owned state, not a coordination
 * mechanism: the kernel commits nothing when partitions are revoked. With no raw subscription the
 * engine behaves exactly as without the channel.
 *
 * <h2>Scope</h2>
 * <p>This engine covers publish + consume roundtrip and at-least-once on <em>produce</em>
 * via {@code acks=all} (when {@link KafkaEventConfig#requireAllAcks()} is true).
 *
 * <p>This engine's own {@link EventBus#publish} / {@link EventLoop} pair goes
 * producer&nbsp;→&nbsp;consumer directly and does not use the durable event log; the
 * separate {@link eu.exeris.kernel.spi.events.EventStreamReader} / {@code EventStreamAppender}
 * bindings ({@link KafkaEventStreamReader}, {@link KafkaEventStreamAppender}) cover
 * ordered, replayable append against that log. DLQ rebalance handling and the
 * {@link KafkaEventBrokerPort}-driven outbox-orchestrator delivery path (the adapter
 * exists but is not yet wired into a runtime path) remain deferred to a follow-up.
 *
 * @since 0.7
 */
@SuppressWarnings({
        // KafkaEventEngine bundles publish + consume + producer + consumer wiring intentionally;
        // splitting it would dilute the single Kafka-binding entry point. Package-private client
        // property builders are co-located here for centralized native-image metadata derivation.
        "PMD.ExcessiveImports",
        "PMD.CouplingBetweenObjects",
        "PMD.TooManyMethods",
        // The raw-record dispatch and the rebalance delegation add branches to the same loop.
        "PMD.CyclomaticComplexity"
})
public final class KafkaEventEngine implements EventEngine {

    private final EventEngineConfig spiConfig;
    private final KafkaEventRegistry registry;
    private final CoreIsolationKeyRegistry isolationRegistry;
    private final InMemoryEventBus  localDelegate;
    private final EventBus          publishBus;
    private final NoOpQueue         queue;
    private final ConsumerLoop      loop;
    private final Producer<byte[], byte[]> producer;
    private final KafkaRawRecordChannel rawChannel;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicLong publishedTotal = new AtomicLong(0L);
    private final AtomicLong publishFailedTotal = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    // Set when an asynchronous producer send fails; in manual-commit mode the loop reads it.
    private final AtomicBoolean sendFailed = new AtomicBoolean(false);
    private final Duration closeTimeout;

    /**
     * Constructs the engine from SPI and Kafka-specific configuration: creates the underlying
     * Kafka {@link Producer}, the local delegate bus, and the consumer poll loop. Consuming does
     * not begin until {@link #start()} is called.
     *
     * @param spiConfig   engine-agnostic SPI configuration (engine name, queue capacity)
     * @param kafkaConfig Kafka-specific binding configuration (bootstrap servers, topics, timeouts)
     */
    public KafkaEventEngine(EventEngineConfig spiConfig, KafkaEventConfig kafkaConfig) {
        // Arguments evaluate left to right, so spiConfig is checked before a producer exists.
        this(Objects.requireNonNull(spiConfig, "spiConfig"), kafkaConfig,
                createProducer(Objects.requireNonNull(kafkaConfig, "kafkaConfig")));
    }

    // Package-private seam: a unit test injects a mock Producer to exercise the publish failure
    // paths without a broker. The engine owns the producer and closes it on close().
    /* default */ KafkaEventEngine(EventEngineConfig spiConfig, KafkaEventConfig kafkaConfig,
                                   Producer<byte[], byte[]> producer) {
        this(spiConfig, kafkaConfig, producer, KafkaConsumer::new);
    }

    // Package-private seam: a unit test that starts the engine injects a consumer that reaches no
    // broker. The loop thread builds the consumer from the factory and closes it when the loop ends.
    /* default */ KafkaEventEngine(EventEngineConfig spiConfig, KafkaEventConfig kafkaConfig,
                                   Producer<byte[], byte[]> producer,
                                   Function<Properties, Consumer<byte[], byte[]>> consumerFactory) {
        this.spiConfig = Objects.requireNonNull(spiConfig, "spiConfig");
        Objects.requireNonNull(kafkaConfig, "kafkaConfig");
        this.registry          = new KafkaEventRegistry();
        this.isolationRegistry = new CoreIsolationKeyRegistry();
        this.localDelegate     = new InMemoryEventBus(registry, isolationRegistry);
        this.queue             = new NoOpQueue(spiConfig.queueCapacity());
        this.producer          = Objects.requireNonNull(producer, "producer");
        this.publishBus        = new KafkaPublishBus(spiConfig.engineName(),
                                                     producer, registry, isolationRegistry, kafkaConfig,
                                                     localDelegate, publishedTotal, publishFailedTotal,
                                                     sendFailed);
        this.closeTimeout  = kafkaConfig.closeTimeout();
        this.rawChannel    = new KafkaRawRecordChannel(registry, kafkaConfig, producer, sendFailed);
        // The reverse of the channel's own check: a type cannot be registered onto a raw topic.
        registry.registrationGuard(rawChannel::rejectRawTopic);
        this.loop          = new ConsumerLoop(spiConfig.engineName(), kafkaConfig,
                                              registry, localDelegate, producer, sendFailed, rawChannel,
                                              Objects.requireNonNull(consumerFactory, "consumerFactory"));
    }

    /**
     * Returns this engine's raw record channel: consume and produce on topics whose records carry no
     * Exeris header. See the <em>Raw Records</em> section of the class documentation.
     *
     * @return the engine's one channel, never {@code null}
     * @since 0.13
     */
    public KafkaRecordChannel records() {
        return rawChannel;
    }

    @Override
    public EventBus bus() {
        return publishBus;
    }

    @Override
    public EventQueue queue() {
        return queue;
    }

    @Override
    public EventLoop loop() {
        return loop;
    }

    @Override
    public EventRegistry registry() {
        return registry;
    }

    /**
     * Returns this engine's tenant isolation key registry (ADR-101). Keys are resolved here before
     * a publication is stamped, and the consumer side reads the ordinal back from the record header.
     *
     * @return the non-null isolation key registry
     */
    @Override
    public IsolationKeyRegistry isolationRegistry() {
        return isolationRegistry;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException when the engine has been closed
     */
    @Override
    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("engine is closed");
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        // On this thread, before the loop runs: a virtual thread inside a <clinit> pins its carrier
        // for the whole of it, and both of these events fire from a virtual thread. The appender's
        // event is not warmed here — this engine neither builds nor holds an appender, so it warms
        // its own at construction.
        KafkaJfrEventCatalogue.warmEngine();
        loop.start();
    }

    /**
     * Stops the loop, waits for its ordered shutdown (producer flush, final commit in manual mode,
     * consumer close) for a time derived from {@link KafkaEventConfig#closeTimeout()}, interrupting
     * it as an escalation when it does not finish, then closes the producer. Terminal and
     * idempotent; also closes the producer of an engine that was never started. Called from the loop
     * thread (a raw handler or a failure listener), or from a handler the loop is waiting for in
     * manual-commit mode, it does not wait: the loop thread closes the producer when it ends.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (loop.loopAwaitsCaller()) {
            loop.closeProducerOnExit(closeTimeout);
            loop.stop();
            return;
        }
        loop.stop();
        closeProducer(producer, closeTimeout);
    }

    private static void closeProducer(Producer<byte[], byte[]> producer, Duration timeout) {
        try {
            producer.close(timeout);
        } catch (RuntimeException _) { //NOPMD AvoidCatchingGenericException — best-effort producer shutdown
            // best-effort producer shutdown
        }
    }

    /**
     * Returns why the consumer loop died, if it did. A stop requested through {@link #close()} or
     * {@link EventLoop#stop()} is never a failure.
     *
     * @return the first failure that ended the loop, or empty
     * @since 0.13
     */
    public Optional<Throwable> loopFailure() {
        return loop.failure();
    }

    /**
     * Registers a listener for the death of the consumer loop. It is invoked at most once, on the
     * loop thread, after the consumer has been closed; a listener registered once that has already
     * happened is invoked immediately on the registering thread. A listener must not block, and may
     * call {@link #close()}.
     *
     * @param listener receives the failure cause
     * @since 0.13
     */
    public void onLoopFailure(java.util.function.Consumer<Throwable> listener) {
        loop.onFailure(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Returns the number of per-batch asynchronous commits the broker did not accept. Such a failure
     * does not end the consumer loop: a later commit covers the same positions, and until one
     * succeeds a restart redelivers from the last committed offset. Always {@code 0} in auto-commit
     * mode, where the Kafka client commits on its own.
     *
     * @return the failed asynchronous commit count
     * @since 0.13
     */
    public long commitFailedTotal() {
        return loop.commitFailedTotal();
    }

    // Package-private: the latch an asynchronous send failure sets, framed publish and raw send alike.
    /* default */ AtomicBoolean sendFailureLatch() {
        return sendFailed;
    }

    @Override
    public EventEngineStats stats() {
        return new EventEngineStats(
                publishedTotal.get(),
                publishFailedTotal.get(),
                loop.processedTotal(),
                loop.failedTotal(),       // framed-event handler failures (manual-commit mode)
                0,                        // local queue depth — Kafka-driven
                spiConfig.queueCapacity(),
                0L,                       // no local dispatch latency tracked
                loop.isRunning());
    }

    /**
     * Builds standard Kafka producer configuration properties for the given binding configuration.
     *
     * @param cfg Kafka binding configuration
     * @return populated producer properties
     */
    /* default */ static Properties producerProperties(KafkaEventConfig cfg) {
        Properties props = new Properties();
        props.put("bootstrap.servers",  cfg.bootstrapServers());
        props.put("key.serializer",     ByteArraySerializer.class.getName());
        props.put("value.serializer",   ByteArraySerializer.class.getName());
        props.put("acks",               cfg.requireAllAcks() ? "all" : "1");
        props.put("linger.ms",          Long.toString(cfg.producerLingerMs()));
        if (!cfg.clientId().isEmpty()) {
            props.put("client.id", cfg.clientId());
        }
        props.putAll(cfg.producerOverrides());
        return props;
    }

    /**
     * Builds standard Kafka consumer configuration properties for the given binding configuration.
     *
     * @param config Kafka binding configuration
     * @return populated consumer properties
     */
    /* default */ static Properties consumerProperties(KafkaEventConfig config) {
        Properties props = new Properties();
        props.put("bootstrap.servers",  config.bootstrapServers());
        props.put("group.id",           config.consumerGroupId());
        props.put("key.deserializer",   ByteArrayDeserializer.class.getName());
        props.put("value.deserializer", ByteArrayDeserializer.class.getName());
        props.put("enable.auto.commit", "true");
        props.put("auto.offset.reset",  "earliest");
        if (!config.clientId().isEmpty()) {
            props.put("client.id", config.clientId());
        }
        props.putAll(config.consumerOverrides());
        return props;
    }

    private static Producer<byte[], byte[]> createProducer(KafkaEventConfig cfg) {
        return new KafkaProducer<>(producerProperties(cfg));
    }

    /**
     * Resolves the concrete Kafka topic for a registered event type (ADR-050): the spec's
     * binding-agnostic {@code topic} override when present, else the default derived from the
     * event-type {@code name}. The <b>same</b> resolution feeds both the publish path
     * ({@code KafkaPublishBus.buildRecord}) and the subscribe path
     * ({@code ConsumerLoop.refreshSubscriptions}), so a topic-overridden type produces and
     * consumes on the same topic instead of splitting across the name-derived default.
     */
    /* default */ static String effectiveTopic(EventTypeSpec spec, KafkaEventConfig config) {
        return config.topicFor(spec.hasTopic() ? spec.topic() : spec.name());
    }

    // =========================================================================
    // Internal: KafkaPublishBus — publish via producer, subscribe via local delegate
    // =========================================================================

    private static final class KafkaPublishBus implements EventBus {

        private static final String UNKNOWN_TOPIC = "<unknown>";
        /** {@code EX-EVENT-6009} reason: the producer's send failed. */
        private static final String REASON_DELIVERY_FAILED = "delivery-failed";
        /** {@code EX-EVENT-6009} reason: the descriptor's ordinal is not registered. */
        private static final String REASON_UNREGISTERED_TYPE = "unregistered-type";

        private final String                   engineName;
        private final Producer<byte[], byte[]> producer;
        private final KafkaEventRegistry       registry;
        private final IsolationKeyRegistry     isolationRegistry;
        private final KafkaEventConfig         config;
        private final EventBus                 localDelegate;
        private final AtomicLong               publishedTotal;
        private final AtomicLong               publishFailedTotal;
        private final AtomicBoolean            sendFailed;

        private KafkaPublishBus(String engineName,
                                Producer<byte[], byte[]> producer,
                                KafkaEventRegistry registry,
                                IsolationKeyRegistry isolationRegistry,
                                KafkaEventConfig config,
                                EventBus localDelegate,
                                AtomicLong publishedTotal,
                                AtomicLong publishFailedTotal,
                                AtomicBoolean sendFailed) {
            this.engineName         = engineName;
            this.producer           = producer;
            this.registry           = registry;
            this.isolationRegistry  = isolationRegistry;
            this.config             = config;
            this.localDelegate      = localDelegate;
            this.publishedTotal     = publishedTotal;
            this.publishFailedTotal = publishFailedTotal;
            this.sendFailed         = sendFailed;
        }

        @Override
        public void publish(EventDescriptor descriptor, EventPayload payload) {
            Objects.requireNonNull(descriptor, "descriptor");
            Objects.requireNonNull(payload,    "payload");
            // Kafka surfaces driver errors as KafkaException (RuntimeException); the bus
            // contract is to wrap them in EventBusException. payload.close() is auto-run
            // via try-with-resources to satisfy the RAII ownership transfer. publishedTotal
            // is incremented only after producer.send returns so failed publishes do not
            // inflate the counter. A rejection the producer reports before send returns is refused
            // here like a synchronous throw; one reported after the return is recorded by the
            // callback instead, because publish promises acceptance, not acknowledgement.
            try (payload) {
                EventDescriptor stamped = IsolationStamp.stamp(descriptor, isolationRegistry);
                ProducerRecord<byte[], byte[]> producerRecord = buildRecord(stamped, payload);
                AsyncFailureRecorder recorder = new AsyncFailureRecorder(engineName,
                        producerRecord.topic(), stamped.eventTypeOrdinal(), publishFailedTotal, sendFailed);
                producer.send(producerRecord, recorder);
                recorder.sendReturned();
                recorder.throwIfRejectedBeforeReturn();
                publishedTotal.incrementAndGet();
            } catch (EventBusException ex) {
                // The stamp and buildRecord throw EventBusException for refused isolation and
                // unregistered ordinals — propagate it unchanged; the generic Kafka-failure wrap
                // below would mask the real cause.
                throw ex;
            } catch (RuntimeException ex) { //NOPMD AvoidCatchingGenericException
                // JFR-091: post-mortem trail for publish-side failures (timeout, broker
                // disconnect, authorisation, etc.). Topic resolved best-effort — if the
                // ordinal is unregistered (rare on this path since buildRecord would have
                // thrown EventBusException first), emit "<unknown>" rather than masking the
                // real Kafka failure with a registry NPE.
                KafkaPublishFailedEvent.emit(engineName, resolveTopicSafe(descriptor),
                        descriptor.eventTypeOrdinal(), "publish",
                        ex.getClass().getName(), String.valueOf(ex.getMessage()));
                throw EventBusException.publishFailed(
                        descriptor.eventTypeOrdinal(), REASON_DELIVERY_FAILED, ex);
            }
        }

        @Override
        public void publishAndAwait(EventDescriptor descriptor, EventPayload payload)
                throws InterruptedException {
            Objects.requireNonNull(descriptor, "descriptor");
            Objects.requireNonNull(payload,    "payload");
            try (payload) {
                EventDescriptor stamped = IsolationStamp.stamp(descriptor, isolationRegistry);
                ProducerRecord<byte[], byte[]> producerRecord = buildRecord(stamped, payload);
                producer.send(producerRecord).get();
                publishedTotal.incrementAndGet();
            } catch (EventBusException ex) {
                // Surface stamp and unregistered-ordinal refusals unchanged — the generic
                // Kafka-failure wrap below would mask the real cause.
                throw ex;
            } catch (ExecutionException | RuntimeException ex) { //NOPMD KafkaException is RuntimeException
                // JFR-091: same publish-side failure post-mortem as publish() above; "publishAndAwait"
                // mode differentiates the two call paths in operator JFR analysis.
                KafkaPublishFailedEvent.emit(engineName, resolveTopicSafe(descriptor),
                        descriptor.eventTypeOrdinal(), "publishAndAwait",
                        ex.getClass().getName(), String.valueOf(ex.getMessage()));
                throw EventBusException.publishFailed(
                        descriptor.eventTypeOrdinal(), REASON_DELIVERY_FAILED, ex);
            }
        }

        /**
         * The callback of one publish. A completion the producer delivers on the publishing thread
         * before {@code send} returns is a rejection of the record: it is kept for {@code publish} to
         * refuse, and nothing is recorded. Any other completion is an asynchronous failure: it is
         * counted and emitted from the producer's I/O thread, which does not block.
         *
         * <p>The two mutable fields are read and written only on the publishing thread, so they need
         * no synchronisation: an I/O-thread completion never reads them, because it is not the
         * publishing thread.
         */
        private static final class AsyncFailureRecorder implements Callback {

            private final Thread publisher = Thread.currentThread();
            private final String engineName;
            private final String topic;
            private final int eventTypeOrdinal;
            private final AtomicLong publishFailedTotal;
            private final AtomicBoolean sendFailed;
            private boolean sending = true;
            private Exception rejection;

            private AsyncFailureRecorder(String engineName,
                                         String topic,
                                         int eventTypeOrdinal,
                                         AtomicLong publishFailedTotal,
                                         AtomicBoolean sendFailed) {
                this.engineName = engineName;
                this.topic = topic;
                this.eventTypeOrdinal = eventTypeOrdinal;
                this.publishFailedTotal = publishFailedTotal;
                this.sendFailed = sendFailed;
            }

            @Override
            public void onCompletion(RecordMetadata metadata, Exception exception) {
                if (exception == null) {
                    return;
                }
                if (publisher.equals(Thread.currentThread()) && sending) {
                    rejection = exception;
                    return;
                }
                publishFailedTotal.incrementAndGet();
                sendFailed.set(true);
                // "publishAsync" names a send the producer completed exceptionally after publish
                // returned; "publish" and "publishAndAwait" name the paths that refuse the call.
                KafkaPublishFailedEvent.emit(engineName, topic, eventTypeOrdinal, "publishAsync",
                        exception.getClass().getName(), String.valueOf(exception.getMessage()));
            }

            /** Marks the end of {@code send} on the publishing thread; later completions are asynchronous. */
            private void sendReturned() {
                sending = false;
            }

            /**
             * Rethrows a rejection the producer reported on the publishing thread, so that the caller's
             * synchronous-failure handling refuses the publish exactly as it does for a thrown send.
             */
            private void throwIfRejectedBeforeReturn() {
                if (rejection == null) {
                    return;
                }
                if (rejection instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new KafkaException(rejection);
            }
        }

        /**
         * Best-effort topic resolution for failure-side JFR emission — returns
         * {@code "<unknown>"} when the ordinal is not registered, so JFR emit never NPEs
         * inside the catch block and the real cause exception propagates unchanged.
         */
        private String resolveTopicSafe(EventDescriptor descriptor) {
            EventTypeSpec spec = registry.specOfOrdinal(descriptor.eventTypeOrdinal());
            return spec == null ? UNKNOWN_TOPIC : effectiveTopic(spec, config);
        }

        /**
         * {@inheritDoc}
         *
         * @return {@code true}: a publication reaches the local subscribers only through the
         *         broker, after the consumer loop has polled it back
         */
        @Override
        public boolean isBrokered() {
            return true;
        }

        @Override
        public SubscriptionToken subscribe(String eventType, EventHandler handler) {
            return localDelegate.subscribe(eventType, handler);
        }

        @Override
        public SubscriptionToken subscribeScoped(String eventType, EventHandler handler) {
            return localDelegate.subscribeScoped(eventType, handler);
        }

        @Override
        public void unsubscribe(SubscriptionToken token) {
            localDelegate.unsubscribe(token);
        }

        private ProducerRecord<byte[], byte[]> buildRecord(EventDescriptor descriptor, EventPayload payload) {
            EventTypeSpec spec = registry.specOfOrdinal(descriptor.eventTypeOrdinal());
            if (spec == null) {
                throw EventBusException.publishFailed(
                        descriptor.eventTypeOrdinal(), REASON_UNREGISTERED_TYPE, null);
            }
            String topic = effectiveTopic(spec, config);   // ADR-050: honour the topic override
            byte[] key   = KafkaEventCodec.streamKey(descriptor);
            byte[] value = KafkaEventCodec.encode(descriptor, payload);
            ProducerRecord<byte[], byte[]> producerRecord = new ProducerRecord<>(topic, key, value);
            KafkaIsolationHeader.write(producerRecord.headers(), descriptor.isolationOrdinal());
            return producerRecord;
        }
    }

    // =========================================================================
    // Internal: ConsumerLoop — virtual-thread Kafka consumer poll loop
    // =========================================================================

    @SuppressWarnings({"PMD.GodClass", "PMD.CyclomaticComplexity"})
    private static final class ConsumerLoop implements EventLoop {

        // The extra time, beyond the bounded shutdown steps, that close() waits for the loop thread.
        private static final Duration JOIN_SLACK = Duration.ofSeconds(1);

        // The loop whose batch the current thread is handling. Bound in manual-commit mode only: there
        // publishAndAwait forks each handler into a subtask, which inherits the binding, and the loop
        // thread waits for it. A stop requested by such a handler must not wait for the loop in turn.
        private static final ScopedValue<ConsumerLoop> AWAITING_LOOP = ScopedValue.newInstance();

        private final String              engineName;
        private final KafkaEventConfig    config;
        private final KafkaEventRegistry  registry;
        private final EventBus            localDelegate;
        private final Producer<byte[], byte[]> producer;
        private final AtomicBoolean       sendFailed;
        private final KafkaRawRecordChannel rawChannel;
        private final Map<String, KafkaRecordHandler> rawHandlers;
        private final DriverRebalanceListener driverListener = new DriverRebalanceListener();
        private final Function<Properties, Consumer<byte[], byte[]>> consumerFactory;
        private final boolean             manualCommit;
        private final Duration            closeTimeout;
        private final AtomicReference<Thread> loopThread = new AtomicReference<>();
        private final AtomicBoolean       running = new AtomicBoolean(false);
        private final AtomicBoolean       stopping = new AtomicBoolean(false);
        private final AtomicLong          processedTotal = new AtomicLong(0L);
        private final AtomicLong          failedTotal = new AtomicLong(0L);
        private final AtomicLong          commitFailedTotal = new AtomicLong(0L);
        // One shared callback, so a commit allocates nothing. The client invokes it on this loop's
        // thread, from a later poll, commit or close.
        private final OffsetCommitCallback commitCallback = (_, exception) -> {
            if (exception != null) {
                commitFailedTotal.incrementAndGet();
            }
        };
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicReference<Duration> producerCloseOnExit = new AtomicReference<>();
        private final List<FailureListener> listeners = new CopyOnWriteArrayList<>();
        private volatile boolean          consumerClosed;
        private final Set<String>         subscribedTopics = new HashSet<>();
        private boolean                   everSubscribed;
        private int                       lastRegisteredVersion = -1;
        private int                       lastRawVersion = -1;

        private ConsumerLoop(String engineName,
                             KafkaEventConfig config,
                             KafkaEventRegistry registry,
                             EventBus localDelegate,
                             Producer<byte[], byte[]> producer,
                             AtomicBoolean sendFailed,
                             KafkaRawRecordChannel rawChannel,
                             Function<Properties, Consumer<byte[], byte[]>> consumerFactory) {
            this.engineName      = engineName;
            this.config          = config;
            this.registry        = registry;
            this.localDelegate   = localDelegate;
            this.producer        = producer;
            this.sendFailed      = sendFailed;
            this.rawChannel      = rawChannel;
            this.rawHandlers     = rawChannel.handlers();
            this.consumerFactory = consumerFactory;
            this.manualCommit    = isManualCommit(consumerProperties(config));
            this.closeTimeout    = config.closeTimeout();
        }

        private static boolean isManualCommit(Properties props) {
            String value = props.getProperty("enable.auto.commit");
            return value != null && "false".equalsIgnoreCase(value.trim());
        }

        /**
         * Starts the consumer loop on a new thread. A call made while the loop is running does
         * nothing.
         *
         * @throws EventEngineException ({@code EX-EVENT-6001}) when the previous consumer loop
         *         thread has not finished stopping
         */
        @Override
        public void start() {
            Thread previous = loopThread.get();
            if (previous != null && previous.isAlive() && !running.get()) {
                // A stop issued from the loop thread returns before the loop has closed its consumer.
                throw new EventEngineException("the consumer loop is still stopping");
            }
            if (!running.compareAndSet(false, true)) {
                return;
            }
            stopping.set(false);
            String threadName = "exeris-kafka-consumer-" + config.consumerGroupId();
            Runnable body = manualCommit
                    ? () -> ScopedValue.where(AWAITING_LOOP, this).run(this::run)
                    : this::run;
            Thread thread = config.loopThread() == KafkaEventConfig.LoopThread.PLATFORM
                    ? Thread.ofPlatform().name(threadName).daemon(true).unstarted(body)
                    : Thread.ofVirtual().name(threadName).unstarted(body);
            // Published before it runs, so a stop() racing the start always finds the thread to join.
            loopThread.set(thread);
            thread.start();
        }

        /**
         * Asks the loop to stop and waits for it. Does not interrupt it and does not wake the
         * consumer: the loop sees the flag within one poll timeout, and handlers in flight finish.
         * If it has not finished after a time derived from the close timeout, the thread is
         * interrupted as an escalation (and what that causes is not a failure). From the loop
         * thread itself, or from a handler the loop is waiting for, it only signals.
         */
        @Override
        public void stop() {
            running.set(false);
            Thread thread = loopThread.get();
            if (thread == null) {
                return;
            }
            LockSupport.unpark(thread);
            if (loopAwaitsCaller()) {
                return;
            }
            Duration wait = closeTimeout.multipliedBy(2L).plus(config.consumerPollTimeout()).plus(JOIN_SLACK);
            boolean finished = false;
            try {
                finished = thread.join(wait);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            if (!finished) {
                stopping.set(true);
                thread.interrupt();
            }
        }

        // True on the loop thread and in a handler subtask it is joining: waiting for the loop from
        // either would deadlock.
        /* default */ boolean loopAwaitsCaller() {
            return Thread.currentThread().equals(loopThread.get())
                    || AWAITING_LOOP.isBound() && AWAITING_LOOP.get().equals(this);
        }

        /* default */ void closeProducerOnExit(Duration timeout) {
            producerCloseOnExit.set(timeout);
        }

        /* default */ Optional<Throwable> failure() {
            return Optional.ofNullable(failure.get());
        }

        /* default */ void onFailure(java.util.function.Consumer<Throwable> listener) {
            FailureListener slot = new FailureListener(listener);
            listeners.add(slot);
            // Either this thread sees the loop's closed flag and fires, or the loop thread's
            // iteration (which starts after the flag is set) sees the slot; the slot fires once.
            if (consumerClosed) {
                Throwable cause = failure.get();
                if (cause != null) {
                    slot.fire(cause);
                }
            }
        }

        /* default */ long failedTotal() {
            return failedTotal.get();
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }

        @Override
        public void registerProcessor(String eventType, EventBatchProcessor processor) {
            // Kafka driver dispatches directly via localDelegate.subscribe(...);
            // batch processors are not part of the Kafka MVP path. This is a no-op so
            // higher-level wiring (e.g., outbox flush) can register without throwing.
        }

        /* default */ long processedTotal() {
            return processedTotal.get();
        }

        /* default */ long commitFailedTotal() {
            return commitFailedTotal.get();
        }

        // PMD.CloseResource — the consumer is closed by closeConsumer, bounded by the close timeout.
        @SuppressWarnings("PMD.CloseResource")
        private void run() {
            Consumer<byte[], byte[]> consumer = null;
            boolean clean = false;
            try {
                consumer = consumerFactory.apply(consumerProperties(config));
                pollUntilStopped(consumer);
                clean = true;
            } catch (InterruptedException ex) {
                // Same rule as below; the flag is restored so the shutdown that follows is hurried.
                Thread.currentThread().interrupt();
                if (!stopping.get()) {
                    fail(ex);
                }
            } catch (Throwable ex) { //NOPMD AvoidCatchingThrowable — any escape ends the loop, with a cause
                // A stop's escalation interrupt is not a failure; everything else is, and operators
                // rely on the JFR event to see silent consumer-thread death.
                if (!stopping.get()) {
                    fail(ex);
                }
            }
            try {
                if (consumer != null) {
                    if (clean) {
                        flushAndCommit(consumer);
                    }
                    closeConsumer(consumer);
                }
            } finally {
                consumerClosed = true;
                running.set(false);
                notifyListeners();
                Duration producerTimeout = producerCloseOnExit.get();
                if (producerTimeout != null) {
                    closeProducer(producer, producerTimeout);
                }
            }
        }

        private void pollUntilStopped(Consumer<byte[], byte[]> consumer) throws InterruptedException {
            Duration pollTimeout = config.consumerPollTimeout();
            long pollNanos = pollTimeout.toNanos();
            while (running.get()) {
                refreshSubscriptions(consumer);
                driverListener.replayIfNeeded(consumer);
                // KafkaConsumer.poll() throws IllegalStateException when called with no
                // subscriptions and no manual assignments (kafka-clients 3.x behavior).
                // Pre-subscribed-state is normal during engine warm-up: start() launches
                // the consumer loop before any caller has registered an event type.
                // Park on a no-op tick of the same duration as poll() so the loop stays
                // responsive to a register() that bumps the registry version.
                if (subscribedTopics.isEmpty()) {
                    LockSupport.parkNanos(pollNanos);
                    if (Thread.interrupted()) {
                        throw new InterruptedException("consumer loop interrupted");
                    }
                    continue;
                }
                ConsumerRecords<byte[], byte[]> batch = consumer.poll(pollTimeout);
                handleBatch(batch);
                Runnable afterPoll = rawChannel.hooks().afterPoll();
                if (afterPoll != null) {
                    afterPoll.run();
                }
                if (manualCommit && !batch.isEmpty()) {
                    throwIfSendFailed();
                    consumer.commitAsync(commitCallback);
                }
            }
        }

        private void handleBatch(ConsumerRecords<byte[], byte[]> batch) throws InterruptedException {
            for (ConsumerRecord<byte[], byte[]> consumerRecord : batch) {
                dispatch(consumerRecord);
            }
        }

        private void throwIfSendFailed() {
            if (sendFailed.get()) {
                throw new IllegalStateException(
                        "an asynchronous producer send failed (see publishFailedTotal); "
                        + "the consumer loop stops rather than commit past it");
            }
        }

        // Runs on the loop thread after the poll loop ended cleanly: drain the producer, then commit
        // the positions (equal to the handled records) unless something already went wrong.
        private void flushAndCommit(Consumer<byte[], byte[]> consumer) {
            try {
                producer.flush();
                if (manualCommit && everSubscribed && failure.get() == null) {
                    throwIfSendFailed();
                    consumer.commitSync(closeTimeout);
                }
            } catch (Throwable ex) { //NOPMD AvoidCatchingThrowable — recorded as the loop's failure
                if (!stopping.get()) {
                    fail(ex);
                }
            }
        }

        private void closeConsumer(Consumer<byte[], byte[]> consumer) {
            try {
                consumer.close(CloseOptions.timeout(closeTimeout));
            } catch (Throwable ex) { //NOPMD AvoidCatchingThrowable — recorded as the loop's failure
                if (!stopping.get()) {
                    fail(ex);
                }
            }
        }

        // Records the first failure only. The JFR event is secret-safe: bootstrap.servers and
        // credentials are never included.
        private void fail(Throwable cause) {
            if (failure.compareAndSet(null, cause)) {
                KafkaConsumerLoopFailedEvent.emit(
                        engineName,
                        config.consumerGroupId(),
                        cause.getClass().getName(),
                        cause.getMessage());
            }
        }

        private void notifyListeners() {
            Throwable cause = failure.get();
            if (cause == null) {
                return;
            }
            for (FailureListener listener : listeners) {
                listener.fire(cause);
            }
        }

        /** A registered listener that fires at most once, from whichever thread gets there first. */
        private static final class FailureListener {
            private final java.util.function.Consumer<Throwable> delegate;
            private final AtomicBoolean fired = new AtomicBoolean(false);

            private FailureListener(java.util.function.Consumer<Throwable> delegate) {
                this.delegate = delegate;
            }

            private void fire(Throwable cause) {
                if (!fired.compareAndSet(false, true)) {
                    return;
                }
                try {
                    delegate.accept(cause);
                } catch (Throwable _) { //NOPMD AvoidCatchingThrowable — a listener must not break the loop
                    // A throwing listener is its own problem; the loop's shutdown continues.
                }
            }
        }

        // Fast exit on unchanged registry version: this method runs once per poll-loop iteration
        // (the iteration cadence follows the configurable KafkaEventConfig.consumerPollTimeout),
        // and rebuilding the subscription set means allocating a fresh HashSet plus a
        // Set.copyOf() inside registry.registeredTypes(). The version counter is bumped only
        // when register() truly mutates state, so an unchanged version skips that allocation.
        private void refreshSubscriptions(Consumer<byte[], byte[]> consumer) {
            // Read before the topic sets: a change that lands in between is seen on the next iteration.
            int currentVersion = registry.registeredVersion();
            int rawVersion = rawChannel.version();
            if (currentVersion == lastRegisteredVersion && rawVersion == lastRawVersion) {
                return;
            }
            Set<String> registered = registry.registeredTypes();
            Set<String> desired = HashSet.newHashSet(registered.size() + rawHandlers.size());
            for (String type : registered) {
                // ADR-050: subscribe to the SAME topic the publish path produces to — the
                // spec's topic override when present, else the name-derived default. Splitting
                // these would strand a topic-overridden type (produced on the override, consumed
                // on the name-derived default).
                EventTypeSpec spec = registry.resolve(type);
                desired.add(spec != null ? effectiveTopic(spec, config) : config.topicFor(type));
            }
            // Raw topics are literal: no prefix, and the channel refuses any that a type maps to.
            desired.addAll(rawHandlers.keySet());
            if (!desired.equals(subscribedTopics)) {
                consumer.subscribe(desired, driverListener);
                subscribedTopics.clear();
                subscribedTopics.addAll(desired);
                everSubscribed |= !desired.isEmpty();
            }
            lastRegisteredVersion = currentVersion;
            lastRawVersion = rawVersion;
        }

        /**
         * The one rebalance listener of the loop's lifetime. It forwards to the user's listener, read
         * once per callback, and does nothing when there is none. It does not commit on revoke. A
         * listener exception propagates out of {@code poll} and ends the loop.
         *
         * <p>{@code notified} is the listener that has been told the current assignment, whether by a
         * callback or by a replay; it is touched on the loop thread only.
         */
        private final class DriverRebalanceListener implements ConsumerRebalanceListener {

            private ConsumerRebalanceListener notified;

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                ConsumerRebalanceListener user = rawChannel.hooks().rebalanceListener();
                if (user != null) {
                    notified = user;
                    user.onPartitionsAssigned(partitions);
                }
            }

            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                ConsumerRebalanceListener user = rawChannel.hooks().rebalanceListener();
                if (user != null) {
                    user.onPartitionsRevoked(partitions);
                }
            }

            @Override
            public void onPartitionsLost(Collection<TopicPartition> partitions) {
                ConsumerRebalanceListener user = rawChannel.hooks().rebalanceListener();
                if (user != null) {
                    user.onPartitionsLost(partitions);
                }
            }

            // A listener set after the assignment was delivered would otherwise never see it.
            // Identity, not equals(): a user's listener may define equals() loosely.
            @SuppressWarnings("PMD.CompareObjectsWithEquals")
            private void replayIfNeeded(Consumer<byte[], byte[]> consumer) {
                ConsumerRebalanceListener user = rawChannel.hooks().rebalanceListener();
                if (user == null || user == notified) {
                    return;
                }
                notified = user;
                Set<TopicPartition> assignment = consumer.assignment();
                if (!assignment.isEmpty()) {
                    user.onPartitionsAssigned(assignment);
                }
            }
        }

        // PMD.CloseResource — payload ownership is transferred to localDelegate.publish()/publishAndAwait()
        // per the EventBus RAII broadcast protocol; close happens in handlers.
        @SuppressWarnings("PMD.CloseResource")
        private void dispatch(ConsumerRecord<byte[], byte[]> consumerRecord) throws InterruptedException {
            // Raw records: handed over as they are, in both commit modes. With no raw subscription
            // this is one emptiness test; otherwise one map lookup per record.
            if (!rawHandlers.isEmpty()) {
                KafkaRecordHandler raw = rawHandlers.get(consumerRecord.topic());
                if (raw != null) {
                    raw.onRecord(consumerRecord);
                    return;
                }
            }
            byte[] frame = consumerRecord.value();
            if (frame == null || frame.length == 0) {
                return;
            }
            EventDescriptor descriptor = KafkaEventCodec.decodeDescriptor(frame,
                    KafkaIsolationHeader.read(consumerRecord.headers()));
            // PERF-071: zero-copy payload tail — slice over the consumer record's value array,
            // no fresh byte[] + arraycopy. Slice keeps the frame array reachable for GC for
            // the lifetime of the payload's reference count.
            KafkaHeapEventPayload payload =
                    KafkaHeapEventPayload.wrap(KafkaEventCodec.decodePayloadSegment(frame));
            if (manualCommit) {
                // Awaited on this thread, so the commit that follows the batch cannot precede a handler.
                try {
                    localDelegate.publishAndAwait(descriptor, payload);
                } catch (EventBusException ex) {
                    // An event whose handler failed: the one thing EventEngineStats.failedTotal
                    // counts, and the only EventBusException the in-memory delegate raises from
                    // publishAndAwait. A raw record is not an event, so a raw handler's failure is
                    // not here.
                    failedTotal.incrementAndGet();
                    throw ex;
                }
            } else {
                localDelegate.publish(descriptor, payload);
            }
            processedTotal.incrementAndGet();
        }
    }

    // =========================================================================
    // Internal: NoOpQueue — degenerate EventQueue (Kafka drives delivery, not local queue)
    //
    // The Kafka driver does not use a local EventQueue — Kafka itself is the durable queue
    // and KafkaPublishBus.publish goes producer → consumer directly. NoOpQueue.push therefore
    // fails loud rather than silently returning true: any caller that reaches it has reached
    // it by mistake (the SPI's queue() slot is a contract leak for this driver). The failure is
    // misuse of the engine, not a bus operation, so it is an EventEngineException carrying the
    // generic engine code EX-EVENT-6001 — inside the SPI's declared error hierarchy, unlike
    // UnsupportedOperationException, and not an EventBusException, whose codes describe what
    // happened to a publish or a subscription. Callers that expect a queue-backed engine should
    // use the in-memory CommunityEventEngine instead.
    // =========================================================================

    private value record NoOpQueue(int capacity) implements EventQueue {

        private static final String BYPASS_MESSAGE =
                "KafkaEventEngine bypasses the local EventQueue (Kafka itself is the durable "
                + "queue); publish via bus() instead of queue().push(...).";

        @Override
        public boolean push(EventDescriptor descriptor, EventPayload payload) {
            throw new EventEngineException(BYPASS_MESSAGE);
        }

        @Override
        public EventDescriptor poll(java.util.function.Consumer<EventPayload> sink) {
            return null;
        }

        @Override
        public int drain(java.util.function.BiConsumer<EventDescriptor, EventPayload> sink, int maxItems) {
            return 0;
        }

        @Override
        public int size() {
            return 0;
        }
    }
}
