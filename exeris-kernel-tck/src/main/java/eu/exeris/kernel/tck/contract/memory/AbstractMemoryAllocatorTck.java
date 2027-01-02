/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.memory;

import eu.exeris.kernel.spi.exceptions.memory.MemoryExhaustedException;
import eu.exeris.kernel.spi.memory.AllocationHint;
import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import eu.exeris.kernel.spi.memory.MemoryStats;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import eu.exeris.kernel.tck.support.TckScope;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TCK: Abstract base for {@link MemoryAllocator} contract verification.
 *
 * <h2>TCK Pattern</h2>
 * <p>This class defines the <em>immutable contract</em> that every {@link MemoryAllocator}
 * implementation MUST satisfy. It tests only SPI interfaces — it has zero knowledge of
 * {@code Community}, {@code Enterprise}, or any implementation detail.
 *
 * <h2>How to use</h2>
 * <p>In the {@code community} or {@code enterprise} module, create a single concrete subclass:
 * {@snippet lang="java" :
 * class CommunityAllocatorTest extends AbstractMemoryAllocatorTck {
 *     @Override
 *     protected MemoryAllocator createAllocator() {
 *         return new CommunityMemoryProvider().createAllocator(MemoryProviderConfig.defaults());
 *     }
 * }
 * }
 *
 * <h2>The Wall</h2>
 * <p>This class imports ONLY from {@code exeris-kernel-spi}. It must never import
 * {@code eu.exeris.kernel.community.*} or {@code eu.exeris.kernel.enterprise.*}.
 *
 * @since 0.5
 */
public abstract class AbstractMemoryAllocatorTck {

    private static final String EXHAUSTION_EVENT = "eu.exeris.kernel.telemetry.MemoryExhaustion";

    /** More than any address space holds, so every allocator fails to provide it. */
    private static final long UNOBTAINABLE_BYTES = 1L << 62;

    private static final int DEFAULT_AVALANCHE_THREADS = 100_000;

    /**
     * Subclass supplies the allocator under test. Called once before each test.
     *
     * @return allocator; must not be {@code null}
     */
    protected abstract MemoryAllocator createAllocator();

    /**
     * Override to reduce the number of concurrent Virtual Threads in the avalanche test.
     * Enterprise implementations with a fixed slab budget should return a value
     * that fits within their pool capacity (e.g. slab count in TRANSPORT_TCP partition).
     *
     * <p>Default: {@value #DEFAULT_AVALANCHE_THREADS}.
     *
     * @return number of concurrent Virtual Threads to run in the avalanche test
     */
    protected int avalancheThreadCount() {
        return DEFAULT_AVALANCHE_THREADS;
    }

    /**
     * Override to return {@code true} if the allocator has a fixed slab budget
     * (Enterprise tier). When {@code true}, the {@code oomBehaviourIsExhaustion()}
     * test is enabled; when {@code false}, it is skipped.
     *
     * <p>Default: {@code false} (Community: no hard limit).
     *
     * @return {@code true} if the allocator under test enforces a fixed slab budget
     */
    protected boolean hasFixedSlabBudget() {
        return false;
    }

    /**
     * Override to return the number of slabs available in the TRANSPORT_TCP partition.
     * Used only when {@link #hasFixedSlabBudget()} returns {@code true}.
     *
     * @return number of slabs available in the TRANSPORT_TCP partition
     */
    protected int fixedSlabCount() {
        return 0;
    }

    private MemoryAllocator allocator;

    /**
     * Creates the contract; subclasses supply the {@link MemoryAllocator} under test via
     * {@link #createAllocator()}.
     */
    public AbstractMemoryAllocatorTck() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    @BeforeEach
    final void setUpAllocator() {
        allocator = createAllocator();
    }

    @AfterEach
    final void tearDownAllocator() {
        allocator.close();
    }

    // =========================================================================
    // L1: Basic Allocation Contract
    // =========================================================================

    @Nested
    @DisplayName("Basic Allocation Contract")
    class BasicAllocationContract {

        /**
         * Groups the assertions for the basic allocation contract.
         */
        BasicAllocationContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("allocate(MICRO) returns non-null buffer with capacity >= 512 bytes")
        void allocateMicroReturnsValidBuffer() {
            try (LoanedBuffer buf = allocator.allocate(AllocationHint.MICRO)) {
                assertThat(buf).isNotNull();
                assertThat(buf.capacity()).isGreaterThanOrEqualTo(AllocationHint.MICRO.sizeBytes());
                assertThat(buf.isAlive()).isTrue();
            }
        }

        @Test
        @DisplayName("allocate(SMALL) returns buffer with capacity >= 4096 bytes")
        void allocateSmallReturnsValidBuffer() {
            try (LoanedBuffer buf = allocator.allocate(AllocationHint.SMALL)) {
                assertThat(buf.capacity()).isGreaterThanOrEqualTo(AllocationHint.SMALL.sizeBytes());
            }
        }

        @Test
        @DisplayName("allocate(MEDIUM) returns buffer with capacity >= 16384 bytes")
        void allocateMediumReturnsValidBuffer() {
            try (LoanedBuffer buf = allocator.allocate(AllocationHint.MEDIUM)) {
                assertThat(buf.capacity()).isGreaterThanOrEqualTo(AllocationHint.MEDIUM.sizeBytes());
            }
        }

        @Test
        @DisplayName("Buffer write-read round-trip is correct (no memory aliasing)")
        void writeReadRoundTrip() {
            try (LoanedBuffer buf = allocator.allocate(AllocationHint.SMALL)) {
                buf.segment().set(ValueLayout.JAVA_LONG, 0, 0xCAFEBABEDEADL);
                long read = buf.segment().get(ValueLayout.JAVA_LONG, 0);
                assertThat(read).isEqualTo(0xCAFEBABEDEADL);
            }
        }

        @Test
        @DisplayName("Two concurrent allocations return non-overlapping buffers")
        void concurrentAllocationsAreIsolated() {
            try (LoanedBuffer a = allocator.allocate(AllocationHint.MICRO);
                 LoanedBuffer b = allocator.allocate(AllocationHint.MICRO)) {
                a.segment().set(ValueLayout.JAVA_INT, 0, 0xAAAA);
                b.segment().set(ValueLayout.JAVA_INT, 0, 0xBBBB);

                assertThat(a.segment().get(ValueLayout.JAVA_INT, 0)).isEqualTo(0xAAAA);
                assertThat(b.segment().get(ValueLayout.JAVA_INT, 0)).isEqualTo(0xBBBB);
            }
        }

        @Test
        @DisplayName("Buffer is closed after try-with-resources exits")
        void bufferIsClosedAfterTwr() {
            LoanedBuffer buf;
            try (LoanedBuffer tmp = allocator.allocate(AllocationHint.MICRO)) {
                buf = tmp;
                assertThat(buf.isAlive()).isTrue();
            }
            assertThat(buf.isAlive()).isFalse();
        }
    }

    // =========================================================================
    // L2: Stats Contract
    // =========================================================================

    @Nested
    @DisplayName("MemoryStats Contract")
    class MemoryStatsContract {

        /**
         * Groups the assertions for the {@link MemoryStats} contract.
         */
        MemoryStatsContract() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("allocationCount increments on each allocate()")
        void allocationCountIncrements() {
            long before = allocator.stats().allocationCount();
            try (var _ = allocator.allocate(AllocationHint.MICRO)) {
                assertThat(allocator.stats().allocationCount()).isEqualTo(before + 1);
            }
        }

        @Test
        @DisplayName("releaseCount equals allocationCount after all buffers are closed")
        void releaseCountEqualsAllocationCountAfterClose() {
            int ops = 10;
            for (int i = 0; i < ops; i++) {
                allocator.allocate(AllocationHint.MICRO).close();
            }
            MemoryStats stats = allocator.stats();
            assertThat(stats.releaseCount())
                    .as("releaseCount must match allocationCount — no leaks")
                    .isEqualTo(stats.allocationCount());
        }

        @Test
        @DisplayName("allocatedBytes is 0 after all buffers are released")
        void allocatedBytesIsZeroAfterRelease() {
            allocator.allocate(AllocationHint.MICRO).close();
            assertThat(allocator.stats().allocatedBytes()).isZero();
        }
    }

    // =========================================================================
    // L3: Virtual Thread Avalanche
    // =========================================================================

    @Nested
    @DisplayName("Virtual Thread Avalanche")
    class VirtualThreadAvalanche {

        /**
         * Groups the assertions for the virtual-thread avalanche stress test.
         */
        VirtualThreadAvalanche() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("100 000 Virtual Threads: allocate → write → verify → release — zero leaks")
        @Timeout(60)
        void avalanche() throws InterruptedException {
            AtomicLong errors = new AtomicLong(0);
            int threads = avalancheThreadCount();

            try (TckScope scope = TckScope.openFailFast()) {

                for (int i = 0; i < threads; i++) {
                    final int threadId = i;
                    scope.fork(() -> {
                        try (LoanedBuffer buf = allocator.allocate(AllocationHint.MICRO)) {
                            buf.segment().set(ValueLayout.JAVA_INT, 0, threadId);
                            int read = buf.segment().get(ValueLayout.JAVA_INT, 0);
                            if (read != threadId) {
                                errors.incrementAndGet();
                            }
                        }
                        return null;
                    });
                }

                scope.join();
            }

            assertThat(errors.get())
                    .as("Data corruption detected: %d buffers returned wrong value", errors.get())
                    .isZero();

            MemoryStats stats = allocator.stats();
            assertThat(stats.allocationCount()).isEqualTo(threads);
            assertThat(stats.releaseCount()).isEqualTo(threads);
            assertThat(stats.allocatedBytes()).isZero();
        }

        @Test
        @DisplayName("Mixed hint sizes: MICRO, SMALL, MEDIUM — no cross-thread corruption")
        @Timeout(60)
        void mixedHints() throws InterruptedException {
            AllocationHint[] hints = {AllocationHint.MICRO, AllocationHint.SMALL, AllocationHint.MEDIUM};

            int total = avalancheThreadCount();
            AtomicLong errors = new AtomicLong(0);

            try (TckScope scope = TckScope.openFailFast()) {

                for (int i = 0; i < total; i++) {
                    AllocationHint hint = hints[i % hints.length];
                    final long sentinel = i;
                    scope.fork(() -> {
                        try (LoanedBuffer buf = allocator.allocate(hint)) {
                            buf.segment().set(ValueLayout.JAVA_LONG, 0, sentinel);
                            long read = buf.segment().get(ValueLayout.JAVA_LONG, 0);
                            if (read != sentinel) {
                                errors.incrementAndGet();
                            }
                        }
                        return null;
                    });
                }

                scope.join();
            }

            assertThat(errors.get()).isZero();
        }
    }

    // =========================================================================
    // L3: Out-of-Memory Behaviour (tier-specific)
    // =========================================================================

    @Nested
    @DisplayName("OOM Behaviour")
    class OomBehaviour {

        /**
         * Groups the assertions for out-of-memory behaviour.
         */
        OomBehaviour() {
            // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
            super();
        }

        @Test
        @DisplayName("an allocation that cannot be met throws MemoryExhaustedException and is recorded in JFR")
        void exhaustionIsRecorded(@TempDir Path directory) throws IOException {
            Path dump = directory.resolve("exhaustion.jfr");
            try (Recording recording = new Recording()) {
                recording.enable(EXHAUSTION_EVENT);
                recording.start();

                assertThatThrownBy(() -> allocator.allocateInfrastructure(UNOBTAINABLE_BYTES))
                        .isInstanceOf(MemoryExhaustedException.class);

                recording.stop();
                recording.dump(dump);
            }

            // A recording also carries the JVM's own events.
            assertThat(RecordingFile.readAllEvents(dump))
                    .filteredOn(event -> EXHAUSTION_EVENT.equals(event.getEventType().getName()))
                    .as("an operator must see the exhaustion even where the caller handles the exception")
                    .singleElement()
                    .satisfies(event -> {
                        assertThat(event.getString("errorCode")).isEqualTo("EX-MEM-1001");
                        assertThat(event.getLong("requestedBytes")).isEqualTo(UNOBTAINABLE_BYTES);
                        assertThat(event.getString("component")).isNotBlank();
                    });
        }

        @Test
        @DisplayName("Enterprise: exhausting fixed slab budget throws MemoryExhaustedException")
        void oomBehaviourIsExhaustion() {
            if (!hasFixedSlabBudget()) {
                return;
            }

            int slabs = fixedSlabCount();
            LoanedBuffer[] held = new LoanedBuffer[slabs];
            try {
                for (int i = 0; i < slabs; i++) {
                    held[i] = allocator.allocate(AllocationHint.MICRO);
                }
                assertThatThrownBy(
                                () -> allocator.allocate(AllocationHint.MICRO))
                        .isInstanceOf(MemoryExhaustedException.class);
            } finally {
                for (LoanedBuffer b : held) {
                    if (b != null) {
                        b.close();
                    }
                }
            }
        }
    }
}
