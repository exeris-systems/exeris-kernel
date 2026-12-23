/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;

import java.lang.foreign.MemorySegment;

/**
 * Community: per-connection HTTP/1.1 read-side state carried across keep-alive iterations — the
 * aggregate read buffer, the pipelining and request counters, and how long the current aggregate has
 * been held open.
 *
 * <p>One instance is opened in a try-with-resources around the whole keep-alive loop by
 * {@link CommunityHttpRequestProcessor#process}; {@link #close()} releases whichever aggregate
 * buffer is still held when the connection ends, whether idle, mid-request, or torn down by an
 * error.
 *
 * <p><b>Allocation:</b> allocates one aggregate {@link LoanedBuffer} lazily, on {@link #ensureAggregate}'s
 * first call, and replaces it with a larger one, doubling toward the caller-supplied bound, only
 * when {@link #ensureAggregateCapacity} finds the current one too small for a pending request; it is
 * never reallocated per request while the existing capacity suffices.
 * <p><b>Thread confinement:</b> owner thread — confined to the virtual thread executing
 * {@link CommunityHttpRequestProcessor#process} for one connection; it is a local resource of that
 * call and never escapes into shared state or another connection's loop.
 * <p><b>Ownership:</b> owns the aggregate buffer between {@link #ensureAggregate} and whichever of
 * {@link #forceReleaseAggregate}, {@link #releaseAggregateIfIdle} or {@link #close()} releases it; a
 * caller must not close the buffer returned by {@link #aggregate()} directly.
 */
// CyclomaticComplexity: a class total over one-branch accessors and lifecycle steps.
@SuppressWarnings({"PMD.TooManyMethods", "PMD.CyclomaticComplexity"})
/* default */ final class ProcessingState implements AutoCloseable {
    private LoanedBuffer aggregate;
    private boolean aggregateActive;
    private long bufferedBytes;
    private long aggregateAllocationTimeNs;
    private long pipelinedRequestCount;
    private long totalRequestCount;
    private boolean servedRequest;

    /* default */ LoanedBuffer aggregate() {
        return aggregateActive ? aggregate : null;
    }

    /* default */ long bufferedBytes() {
        return bufferedBytes;
    }

    /* default */ long aggregateAllocationTimeNs() {
        return aggregateAllocationTimeNs;
    }

    /* default */ long pipelinedRequestCount() {
        return pipelinedRequestCount;
    }

    /* default */ long totalRequestCount() {
        return totalRequestCount;
    }

    /* default */ boolean hasAggregate() {
        return aggregateActive;
    }

    /* default */ void ensureAggregate(MemoryAllocator allocator, int initialAggregateBytes) {
        if (!aggregateActive) {
            aggregate = allocator.allocateNetwork(initialAggregateBytes);
            aggregateActive = true;
        }
    }

    /* default */ void ensureAggregateCapacity(MemoryAllocator allocator,
                                               long requiredBytes,
                                               int maxAggregateBytes) {
        if (!aggregateActive || requiredBytes <= aggregate.capacity()) {
            return;
        }

        replaceAggregate(allocateExpandedAggregate(allocator, aggregate, requiredBytes, maxAggregateBytes));
    }

    private void replaceAggregate(LoanedBuffer expanded) {
        closeAggregate();
        aggregate = expanded;
        aggregateActive = true;
    }

    private static LoanedBuffer allocateExpandedAggregate(MemoryAllocator allocator,
                                                          LoanedBuffer current,
                                                          long requiredBytes,
                                                          int maxAggregateBytes) {
        long targetCapacity = current.capacity();
        while (targetCapacity < requiredBytes) {
            if (targetCapacity >= maxAggregateBytes) {
                throw new IllegalStateException("HTTP aggregate exceeds configured maximum");
            }
            targetCapacity = Math.min(targetCapacity << 1, maxAggregateBytes);
        }

        try (AggregateExpansion expansion = new AggregateExpansion(
                allocator.allocateNetwork(Math.toIntExact(targetCapacity)))) {
            expansion.copyFrom(current);
            return expansion.take();
        }
    }

    /* default */ void resetBufferForNewAggregate() {
        bufferedBytes = 0;
        aggregateAllocationTimeNs = System.nanoTime();
    }

    /**
     * Whether this connection has had a request to serve. Unlike {@link #totalRequestCount()}, which
     * restarts with each aggregate buffer as part of the pipelining statistic, it never goes back to
     * {@code false}.
     */
    /* default */ boolean hasServedRequest() {
        return servedRequest;
    }

    /* default */ void recordRequest() {
        servedRequest = true;
        totalRequestCount++;
        if (bufferedBytes > 0 && totalRequestCount > 1) {
            pipelinedRequestCount++;
        }
    }

    /* default */ void updateBufferedBytes(long newBufferedBytes) {
        bufferedBytes = newBufferedBytes;
    }

    /* default */ void forceReleaseAggregate() {
        closeAggregate();
        aggregateAllocationTimeNs = 0;
        pipelinedRequestCount = 0;
        totalRequestCount = 0;
    }

    /* default */ void releaseAggregateIfIdle() {
        if (bufferedBytes == 0) {
            closeAggregate();
        }
    }

    @Override
    public void close() {
        closeAggregate();
    }

    private void closeAggregate() {
        if (aggregateActive && aggregate != null) {
            aggregate.close();
            aggregateActive = false;
        }
    }

    private static final class AggregateExpansion implements AutoCloseable {
        private final LoanedBuffer buffer;
        private boolean taken;

        private AggregateExpansion(LoanedBuffer buffer) {
            this.buffer = buffer;
        }

        private void copyFrom(LoanedBuffer current) {
            long currentSize = current.size();
            if (currentSize > 0) {
                MemorySegment.copy(current.segment(), 0, buffer.segment(), 0, currentSize);
                buffer.setSize(currentSize);
            }
        }

        private LoanedBuffer take() {
            taken = true;
            return buffer;
        }

        @Override
        public void close() {
            if (!taken) {
                buffer.close();
            }
        }
    }
}
