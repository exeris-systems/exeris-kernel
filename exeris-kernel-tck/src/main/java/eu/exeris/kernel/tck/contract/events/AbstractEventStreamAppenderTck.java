/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.events;

import eu.exeris.kernel.spi.events.AppendResult;
import eu.exeris.kernel.spi.events.EventDescriptor;
import eu.exeris.kernel.spi.events.EventPayload;
import eu.exeris.kernel.spi.events.EventStreamAppender;
import eu.exeris.kernel.spi.events.StreamId;
import eu.exeris.kernel.spi.exceptions.events.EventStreamAppendConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

/**
 * TCK: Abstract base for {@link EventStreamAppender} contract verification — per-stream
 * total ordering and optimistic-concurrency control (ADR-049).
 *
 * <h2>Verified Constraints</h2>
 * <ol>
 *   <li>{@link EventStreamAppender#append(StreamId, long, EventDescriptor, EventPayload)} with a
 *       valid triple and {@link EventStreamAppender#ANY_VERSION} returns a non-null
 *       {@link AppendResult} whose {@code committedSequence} is {@code >= 1}.</li>
 *   <li><b>Per-stream total order (ADR-049):</b> successive appends to the same {@link StreamId}
 *       return strictly monotonically increasing {@code committedSequence} values.</li>
 *   <li><b>Optimistic concurrency (ADR-049):</b> the first OCC append uses {@code expectedVersion == 0}
 *       and commits at {@code 1}; passing the previous {@code committedSequence} as the next
 *       {@code expectedVersion} commits at {@code +1}.</li>
 *   <li><b>Conflict is fail-closed (ADR-049):</b> a stale {@code expectedVersion} raises
 *       {@link EventStreamAppendConflictException} ({@code EX-EVENT-6008}); this suite does not
 *       verify that the head is left unadvanced by the rejected append.</li>
 *   <li>The appender takes ownership of the supplied {@link EventPayload}: after a successful call
 *       the payload's effective refCount has been adjusted by the binding (the caller MUST NOT call
 *       {@code close()} on the same reference). Enforced via a tracking payload asserting at least
 *       one {@code close()} downstream.</li>
 *   <li>Null arguments raise {@link NullPointerException}.</li>
 *   <li><b>{@code ANY_VERSION} is unconditional under contention:</b> {@value #WRITERS} concurrent
 *       appends to one stream all commit, at the sequences {@code 1..}{@value #WRITERS}.</li>
 *   <li><b>One winner per expected version:</b> of {@value #WRITERS} concurrent appends with the same
 *       {@code expectedVersion} exactly one commits and the rest raise the conflict.</li>
 * </ol>
 *
 * <h2>Usage</h2>
 * {@snippet lang="java" :
 * class CommunityKafkaEventStreamAppenderTckIT extends AbstractEventStreamAppenderTck {
 *     @Override protected EventStreamAppender createAppender() { return kafkaAppenderFromTestcontainer(); }
 * }
 * }
 *
 * @since 0.7
 * @see EventStreamAppender
 * @see AppendResult
 * @see StreamId
 */
@DisplayName("EventStreamAppender TCK — durable append + ordering/OCC contract")
public abstract class AbstractEventStreamAppenderTck {

    private static final int WRITERS = 32;

    /**
     * Creates a fresh, ready-to-use {@link EventStreamAppender}.
     *
     * @return a fresh {@link EventStreamAppender}
     */
    protected abstract EventStreamAppender createAppender();

    private EventStreamAppender appender;

    /**
     * Creates the contract; subclasses supply the {@link EventStreamAppender} under test via
     * {@link #createAppender()}.
     */
    public AbstractEventStreamAppenderTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    @BeforeEach
    final void setUp() {
        appender = createAppender();
    }

    @AfterEach
    final void tearDown() {
        appender = null;
    }

    private static StreamId freshStreamId() {
        UUID id = UUID.randomUUID();
        return new StreamId(id.getMostSignificantBits(), id.getLeastSignificantBits(), "AppenderTck");
    }

    private static EventDescriptor descriptor(StreamId streamId) {
        UUID eventId = UUID.randomUUID();
        return new EventDescriptor(
                eventId.getMostSignificantBits(), eventId.getLeastSignificantBits(),
                streamId.streamIdHigh(), streamId.streamIdLow(),
                /* eventTypeOrdinal */ 7_777,
                EventDescriptor.FLAG_PERSISTENT,
                System.currentTimeMillis());
    }

    @Test
    @DisplayName("append() with ANY_VERSION returns a committed sequence >= 1")
    void appendWithAnyVersionReturnsSequence() {
        StreamId streamId = freshStreamId();

        AppendResult result = appender.append(
                streamId, EventStreamAppender.ANY_VERSION, descriptor(streamId), EventPayload.empty());

        assertThat(result)
                .as("append() MUST return a non-null AppendResult")
                .isNotNull();
        assertThat(result.committedSequence())
                .as("committedSequence MUST be a 1-based per-stream head")
                .isGreaterThanOrEqualTo(1L);
    }

    @Test
    @DisplayName("Successive appends to one stream return strictly monotonic sequences (ADR-049)")
    void appendReturnsMonotonicSequencePerStream() {
        StreamId streamId = freshStreamId();

        long s1 = appender.append(streamId, EventStreamAppender.ANY_VERSION,
                descriptor(streamId), EventPayload.empty()).committedSequence();
        long s2 = appender.append(streamId, EventStreamAppender.ANY_VERSION,
                descriptor(streamId), EventPayload.empty()).committedSequence();
        long s3 = appender.append(streamId, EventStreamAppender.ANY_VERSION,
                descriptor(streamId), EventPayload.empty()).committedSequence();

        assertThat(s2).as("per-stream sequence MUST strictly increase").isGreaterThan(s1);
        assertThat(s3).as("per-stream sequence MUST strictly increase").isGreaterThan(s2);
    }

    @Test
    @DisplayName("Optimistic append: expectedVersion=0 commits at 1, then matching version commits at +1 (ADR-049)")
    void optimisticAppendSucceedsOnMatchingVersion() {
        StreamId streamId = freshStreamId();

        AppendResult first = appender.append(streamId, 0L, descriptor(streamId), EventPayload.empty());
        assertThat(first.committedSequence())
                .as("first OCC append (expectedVersion=0) MUST commit at 1")
                .isEqualTo(1L);

        AppendResult second = appender.append(
                streamId, first.committedSequence(), descriptor(streamId), EventPayload.empty());
        assertThat(second.committedSequence())
                .as("append at the observed head MUST commit at head+1")
                .isEqualTo(first.committedSequence() + 1L);
    }

    @Test
    @DisplayName("Optimistic append: a stale expectedVersion fails closed with EX-EVENT-6008 (ADR-049)")
    void optimisticAppendConflictOnStaleVersion() {
        StreamId streamId = freshStreamId();

        appender.append(streamId, 0L, descriptor(streamId), EventPayload.empty()); // head -> 1

        assertThatExceptionOfType(EventStreamAppendConflictException.class)
                .as("re-appending with the now-stale expectedVersion=0 MUST fail closed")
                .isThrownBy(() -> appender.append(streamId, 0L, descriptor(streamId), EventPayload.empty()));
    }

    @Test
    @DisplayName("append() takes ownership of the payload — at least one close() observed downstream")
    void appendTakesPayloadOwnership() {
        StreamId streamId = freshStreamId();
        AtomicInteger closeCalls = new AtomicInteger();
        EventPayload tracking = trackingPayload(closeCalls);

        appender.append(streamId, EventStreamAppender.ANY_VERSION, descriptor(streamId), tracking);

        assertThat(closeCalls.get())
                .as("append() MUST take ownership of the payload — caller's reference MUST be released "
                        + "by the appender or a downstream queue handoff (RAII contract from EventBus.publish)")
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("Null arguments raise NullPointerException")
    void nullArgsRaiseNpe() {
        StreamId streamId = freshStreamId();
        EventDescriptor descriptor = descriptor(streamId);

        assertThatNullPointerException()
                .isThrownBy(() -> appender.append(null, EventStreamAppender.ANY_VERSION, descriptor, EventPayload.empty()));
        assertThatNullPointerException()
                .isThrownBy(() -> appender.append(streamId, EventStreamAppender.ANY_VERSION, null, EventPayload.empty()));
        assertThatNullPointerException()
                .isThrownBy(() -> appender.append(streamId, EventStreamAppender.ANY_VERSION, descriptor, null));
    }

    @Test
    @DisplayName("append() with a valid triple completes without throwing")
    void appendWithValidArgsSucceeds() {
        StreamId streamId = freshStreamId();

        assertThatCode(() -> appender.append(
                streamId, EventStreamAppender.ANY_VERSION, descriptor(streamId), EventPayload.empty()))
                .as("append() with non-null args MUST complete without throwing")
                .doesNotThrowAnyException();
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    @DisplayName("concurrent ANY_VERSION appends to one stream all commit, with contiguous sequences")
    void concurrentUnconditionalAppendsAllCommit() throws InterruptedException {
        StreamId streamId = freshStreamId();
        Queue<Long> committed = new ConcurrentLinkedQueue<>();
        Queue<RuntimeException> refused = new ConcurrentLinkedQueue<>();

        race(streamId, EventStreamAppender.ANY_VERSION, committed, refused);

        assertThat(refused).as("an ANY_VERSION append MUST NOT be refused for losing a race").isEmpty();
        assertThat(committed)
                .containsExactlyInAnyOrderElementsOf(LongStream.rangeClosed(1, WRITERS).boxed().toList());
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    @DisplayName("concurrent appends with one expectedVersion have a single winner")
    void concurrentAppendsAtOneExpectedVersionHaveOneWinner() throws InterruptedException {
        StreamId streamId = freshStreamId();
        Queue<Long> committed = new ConcurrentLinkedQueue<>();
        Queue<RuntimeException> refused = new ConcurrentLinkedQueue<>();

        race(streamId, 0L, committed, refused);

        assertThat(committed).containsExactly(1L);
        assertThat(refused).hasSize(WRITERS - 1)
                .allSatisfy(e -> assertThat(e).isInstanceOf(EventStreamAppendConflictException.class));
    }

    /** Releases {@value #WRITERS} appends to one stream together and waits for all of them. */
    private void race(StreamId streamId, long expectedVersion,
                      Queue<Long> committed, Queue<RuntimeException> refused) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> writers = new ArrayList<>();
        for (int i = 0; i < WRITERS; i++) {
            writers.add(Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                    committed.add(appender.append(
                            streamId, expectedVersion, descriptor(streamId), EventPayload.empty())
                            .committedSequence());
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    refused.add(e);
                }
            }));
        }
        go.countDown();
        for (Thread writer : writers) {
            writer.join();
        }
    }

    private static EventPayload trackingPayload(AtomicInteger closeCalls) {
        return new EventPayload() {
            private volatile boolean alive = true;
            @Override public java.lang.foreign.MemorySegment segment() { return java.lang.foreign.MemorySegment.NULL; }
            @Override public int     length()    { return 0; }
            @Override public int     refCount()  { return alive ? 1 : 0; }
            @Override public boolean isAlive()   { return alive; }
            @Override public void    retain()    { /* tracking only */ }
            @Override public void    close() {
                alive = false;
                closeCalls.incrementAndGet();
            }
        };
    }
}
