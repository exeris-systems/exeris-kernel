/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.config;

/**
 * How much of the trace context sent by an inbound caller is trusted (ADR-117).
 *
 * <p>The policy is one value for the whole process. It concerns an inbound request that carries a
 * valid {@code traceparent}; with none, a new trace starts under every policy. Whatever the policy,
 * a trace id is never an identity and never an authorization input.
 *
 * @since 1.0
 */
public enum InboundTracePolicy {

    /**
     * The inbound trace id is adopted, the inbound parent id becomes the parent of the server
     * span and {@code tracestate} is kept. The inbound sampled flag is ignored: the sampling
     * decision is made locally.
     */
    CONTINUE,

    /**
     * As {@link #CONTINUE}, and the inbound sampled flag is followed too. For a process whose
     * every inbound caller is inside the trust boundary.
     */
    TRUSTED,

    /**
     * A new trace starts. The inbound trace id and parent id are kept as the server span's link,
     * the inbound sampled flag is ignored and {@code tracestate} is dropped.
     */
    RESTART
}
